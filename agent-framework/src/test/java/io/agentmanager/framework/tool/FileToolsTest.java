package io.agentmanager.framework.tool;

import java.util.Base64;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.agentmanager.framework.config.AgentManagerProperties;
import io.agentmanager.framework.service.SandboxRuntime;
import io.agentmanager.framework.service.FileAssetStore;
import io.agentmanager.framework.service.WorkspaceReader;
import io.agentmanager.framework.service.storage.FileStorage;
import io.agentscope.core.agent.RuntimeContext;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * present_file 工具单测（UT-18~20）：路径校验、大小限制、落存储+落元数据、回滚。
 */
class FileToolsTest {

    private FileStorage fileStorage;
    private FileAssetStore fileAssetStore;
    private SandboxRuntime sandboxRuntime;
    private FileTools tools;

    @BeforeEach
    void setUp() {
        fileStorage = mock(FileStorage.class);
        fileAssetStore = mock(FileAssetStore.class);
        sandboxRuntime = mock(SandboxRuntime.class);
        when(sandboxRuntime.enabled()).thenReturn(false);
        var props = io.agentmanager.framework.controller.FileControllerTest.testProps();
        tools = new FileTools(fileAssetStore, fileStorage, props, sandboxRuntime,
            mock(WorkspaceReader.class));
    }

    private RuntimeContext ctx() {
        return RuntimeContext.builder().userId("alice").sessionId("s1").build();
    }

    /** 模拟 HarnessAgent.acquireForCall 预置：本 turn 沙箱放入 ctx（present_file 的寻址来源） */
    private RuntimeContext turnCtx(io.agentmanager.framework.sandbox.opensandbox.OpenSandbox sandbox) {
        var c = ctx();
        c.put(io.agentscope.harness.agent.sandbox.SandboxAcquireResult.class,
            io.agentscope.harness.agent.sandbox.SandboxAcquireResult.userManaged(sandbox));
        return c;
    }

    // ===== present_url（外部交付物登记，docs/design/oaf-tools-extraction-design.md）=====

    private FileTools toolsWithPrefixes(String prefixes) {
        var base = io.agentmanager.framework.controller.FileControllerTest.testProps();
        var f = base.file();
        var file = new AgentManagerProperties.FileConfig(f.uploadEnabled(), f.uploadMaxMb(),
            f.uploadMaxPending(), f.uploadAllowedMime(), f.imageMaxMb(), f.imageInlineTotalMb(),
            f.presentMaxMb(), f.downloadEnabled(), f.retentionDays(), f.storageType(),
            f.storageLocalDir(), f.storageS3Endpoint(), f.storageS3AccessKey(), f.storageS3SecretKey(),
            f.storageS3Bucket(), prefixes);
        var props = new AgentManagerProperties(base.llm(), base.server(), base.checkpoint(),
            "/config", "", base.cleanup(), file, base.sse(), base.harness());
        return new FileTools(fileAssetStore, fileStorage, props, sandboxRuntime, mock(WorkspaceReader.class));
    }

    @Test
    void presentUrlShouldRegisterExternalRow() throws Exception {
        var t = toolsWithPrefixes("http://platform-backend.agent-platform.svc.cluster.local:8080");
        var url = "http://platform-backend.agent-platform.svc.cluster.local:8080/api/v1/packages/3/download";
        var result = t.presentUrl(ctx(), "weather-agent.zip", url, "application/zip", 704L);

        assertTrue(result.contains("\"file_id\""), "返回 file_id: " + result);
        assertTrue(result.contains("weather-agent.zip"), "返回文件名: " + result);
        var captor = org.mockito.ArgumentCaptor.forClass(FileAssetStore.FileAsset.class);
        verify(fileAssetStore).insert(captor.capture());
        var row = captor.getValue();
        assertEquals("external", row.storageType(), "storage_type=external: " + row);
        assertEquals(url, row.storageKey(), "storage_key 即外部 URL: " + row);
        assertEquals(704L, row.size());
        assertEquals("generated", row.origin());
        // 外部交付物不写文件存储后端
        verify(fileStorage, org.mockito.Mockito.never()).write(anyString(), any(), any(Long.class), anyString());
    }

    @Test
    void presentUrlShouldFailWithoutPrefixes() {
        var result = tools.presentUrl(ctx(), "a.zip", "http://x/y", null, null);
        assertTrue(result.contains("FILE_EXTERNAL_URL_PREFIXES"), "未配置白名单应禁用: " + result);
    }

    @Test
    void presentUrlShouldRejectNonAllowlisted() {
        var t = toolsWithPrefixes("http://ok.example");
        assertTrue(t.presentUrl(ctx(), "a.zip", "http://evil.example/y", null, null)
            .contains("not in configured external prefixes"), "非白名单域应拒绝");
        // 前缀伪装（域名后缀拼接）同样拒绝
        assertTrue(t.presentUrl(ctx(), "a.zip", "http://ok.example.evil/y", null, null)
            .contains("not in configured external prefixes"), "前缀伪装应拒绝");
        // 非 http(s) 协议拒绝
        assertTrue(t.presentUrl(ctx(), "a.zip", "file:///etc/passwd", null, null)
            .contains("must be http(s)"), "非 http(s) 应拒绝");
    }

    @Test
    void presentUrlShouldRejectPathTraversalVariants() {
        var t = toolsWithPrefixes("http://ok.example/base");
        for (var url : new String[]{
                "http://ok.example/base/../secret",
                "http://ok.example/%2e%2e/secret",
                "http://ok.example/base/%2E%2E/secret",
                "http://ok.example/base/a%2fb",
                "http://ok.example/base/..%2fsecret",
                "http://ok.example/base/sub/../../secret",
                "http://ok.example/base/\\.\\secret"}) {
            assertTrue(t.presentUrl(ctx(), "a.zip", url, null, null)
                .contains("not in configured external prefixes"), "穿越变体应拒绝: " + url);
        }
    }

    @Test
    void presentUrlShouldRegisterNormalizedUrl() throws Exception {
        var t = toolsWithPrefixes("http://ok.example/base");
        t.presentUrl(ctx(), "a.zip", "http://ok.example/base/./x.zip", null, null);
        var captor = org.mockito.ArgumentCaptor.forClass(FileAssetStore.FileAsset.class);
        verify(fileAssetStore).insert(captor.capture());
        assertEquals("http://ok.example/base/x.zip", captor.getValue().storageKey(),
            "登记规范化 URL: " + captor.getValue().storageKey());
    }

    @Test
    void presentUrlShouldReuseFileIdOnDuplicate() {
        var t = toolsWithPrefixes("http://ok.example");
        org.mockito.Mockito.doThrow(new IllegalStateException("Duplicate entry"))
            .when(fileAssetStore).insert(any(FileAssetStore.FileAsset.class));
        when(fileAssetStore.findByStorage("external", "http://ok.example/a.zip"))
            .thenReturn(Optional.of(new FileAssetStore.FileAsset("existing-id", "bob", null, null,
                "a.zip", "a.zip", "application/zip", 1, "external", "http://ok.example/a.zip",
                "generated", "injected", java.time.LocalDateTime.now())));
        var result = t.presentUrl(ctx(), "a.zip", "http://ok.example/a.zip", null, null);
        assertTrue(result.contains("existing-id"), "同 URL 重复交付应复用 file_id: " + result);
    }

    @Test
    void presentUrlShouldSanitizeFileName() {
        var t = toolsWithPrefixes("http://ok.example");
        assertTrue(t.presentUrl(ctx(), "../evil name.zip", "http://ok.example/a.zip", null, null)
            .contains("evil name.zip"), "文件名取 basename");
        assertTrue(t.presentUrl(ctx(), "   ", "http://ok.example/a.zip", null, null)
            .contains("invalid file_name"), "空文件名拒绝");
    }

    @Test
    void presentFileShouldStoreAndRegister() throws Exception {
        var content = "RESULT-SENTINEL-77".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var result = tools.presentFile(ctx(), "outputs/report.txt",
            Base64.getEncoder().encodeToString(content));

        assertTrue(result.contains("\"file_id\""), "返回 file_id: " + result);
        assertTrue(result.contains("report.txt"), "返回文件名: " + result);
        assertTrue(result.contains("text/plain"), "mime 推断: " + result);
        verify(fileStorage).write(anyString(), any(), any(Long.class), anyString());
        // 验证 insert 时 sessionId 传 null（工具层不写 sessionId，由控制器层回写）
        var captor = org.mockito.ArgumentCaptor.forClass(FileAssetStore.FileAsset.class);
        verify(fileAssetStore).insert(captor.capture(), anyString(), eq(1));
        assertTrue(captor.getValue().sessionId() == null,
            "工具层 sessionId 应为 null，实际: " + captor.getValue().sessionId());
    }

    @Test
    void presentFileShouldRejectPathTraversal() {
        var result = tools.presentFile(ctx(), "../../etc/passwd", Base64.getEncoder().encodeToString(new byte[]{1}));
        assertTrue(result.contains("invalid path"), "穿越应拒绝: " + result);
    }

    @Test
    void presentFileShouldRejectAbsoluteNonWorkspace() {
        var result = tools.presentFile(ctx(), "/etc/passwd", Base64.getEncoder().encodeToString(new byte[]{1}));
        assertTrue(result.contains("invalid path"), "绝对路径应拒绝: " + result);
    }

    @Test
    void presentFileShouldAcceptWorkspaceAbsolute() {
        var result = tools.presentFile(ctx(), "/workspace/outputs/x.txt",
            Base64.getEncoder().encodeToString("hi".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        assertTrue(result.contains("x.txt"), "workspace 绝对路径应接受: " + result);
    }

    @Test
    void presentFileShouldRejectInvalidBase64() {
        var result = tools.presentFile(ctx(), "outputs/x.txt", "!!!not-base64!!!");
        assertTrue(result.contains("not valid base64"), "非法 base64 应拒绝: " + result);
    }

    @Test
    void presentFileSandboxModeRejectsBase64Param() {
        // 沙箱模式不再接受 file_content_base64（防大文件 base64 复述截断 → file_ready 静默丢失）：
        // 基类防御分支应直接报错，不做沙箱直读、不登记
        when(sandboxRuntime.enabled()).thenReturn(true);
        var result = tools.presentFile(ctx(), "outputs/x.txt", "aGVsbG8=");
        assertTrue(result.contains("error"), "沙箱模式传 base64 应报错: " + result);
        verify(fileAssetStore, org.mockito.Mockito.never()).insert(any());
    }

    @Test
    void sandboxSubclassSchemaShouldExposeSingleParamPresentFile() throws Exception {
        // 沙箱注册形态：present_file 仅 file_path 单参数（无 file_content_base64），
        // present_url 透传保留（Toolkit.registerTool 只扫 getDeclaredMethods，必须子类重声明）
        when(sandboxRuntime.enabled()).thenReturn(true);
        var props = io.agentmanager.framework.controller.FileControllerTest.testProps();
        var t = new FileTools.SandboxAwareFileTools(fileAssetStore, fileStorage, props,
            sandboxRuntime, mock(WorkspaceReader.class), null);

        var presentFileParams = new java.util.HashSet<String>();
        for (var p : t.getClass().getDeclaredMethod("presentFile",
                io.agentscope.core.agent.RuntimeContext.class, String.class).getParameters()) {
            var ann = p.getAnnotation(io.agentscope.core.tool.ToolParam.class);
            if (ann != null) presentFileParams.add(ann.name());
        }
        assertTrue(presentFileParams.contains("file_path"), "file_path 必须在 schema: " + presentFileParams);
        assertTrue(!presentFileParams.contains("file_content_base64"),
            "沙箱形态不得暴露 file_content_base64: " + presentFileParams);

        var names = new java.util.HashSet<String>();
        for (var m : t.getClass().getDeclaredMethods()) {
            var ann = m.getAnnotation(io.agentscope.core.tool.Tool.class);
            if (ann != null) names.add(ann.name());
        }
        assertTrue(names.contains("present_file") && names.contains("present_url"),
            "子类必须同时声明两个工具（getDeclaredMethods 不含继承）: " + names);
    }

    @Test
    void sandboxSubclassPresentFileReadsDirectlyFromSandbox() throws Exception {
        // 沙箱形态单参数调用 → 走沙箱直读并登记成功（大文件链路的实际入口）
        when(sandboxRuntime.enabled()).thenReturn(true);
        var sandbox = mock(io.agentmanager.framework.sandbox.opensandbox.OpenSandbox.class);
        when(sandbox.getUserKey()).thenReturn("alice");
        stubSandboxStream(sandbox, "outputs/big.pptx", 2 * 1024 * 1024);
        var props = io.agentmanager.framework.controller.FileControllerTest.testProps();
        var t = new FileTools.SandboxAwareFileTools(fileAssetStore, fileStorage, props,
            sandboxRuntime, mock(WorkspaceReader.class), null);

        var result = t.presentFile(turnCtx(sandbox), "/workspace/outputs/big.pptx");
        assertTrue(result.contains("\"file_id\""), "沙箱直读应登记成功: " + result);
        assertTrue(result.contains("\"size\":2097152"), "2MB 文件应完整登记: " + result);
        verify(sandbox).statWorkspaceFile("outputs/big.pptx");
        verify(sandbox).openWorkspaceStream("outputs/big.pptx");
        verify(fileStorage).writeBounded(anyString(), any(), anyLong(), anyString());
    }

    @Test
    void presentFileShouldRejectOversize() {
        var big = new byte[51 * 1024 * 1024];
        var result = tools.presentFile(ctx(), "outputs/big.bin",
            Base64.getEncoder().encodeToString(big));
        assertTrue(result.contains("limit"), "超限应拒绝: " + result);
    }

    @Test
    void presentFileShouldRollbackStorageOnMetadataFailure() throws Exception {
        org.mockito.Mockito.doThrow(new IllegalStateException("db down"))
            .when(fileAssetStore).insert(any(FileAssetStore.FileAsset.class), any(), anyInt());
        var result = tools.presentFile(ctx(), "outputs/x.txt",
            Base64.getEncoder().encodeToString("x".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        assertTrue(result.contains("metadata write failed"), "落库失败应报错: " + result);
        verify(fileStorage).delete(anyString());
    }

    /**
     * 存储末段字节预算（issue #499，与上传侧 #425 同预算同语义）：presentFile 的
     * storageKey 末段为 {uuid36}-{name}，LocalFileStorage 原子写再拼 .{uuid8}.tmp，
     * 预算 205 字节内才不触 ext4 单段 255 上限（214 字节中文名落盘 264 字节即
     * File name too long，file_ready 丢失）。file_name 与 storageKey 段须同源截断。
     */
    @Test
    void presentFileShouldBudgetLongChineseFileName() throws Exception {
        var longName = "测".repeat(70) + ".txt"; // 210+4=214 字节，ext4 合法、落盘超限
        var result = tools.presentFile(ctx(), "outputs/" + longName,
            Base64.getEncoder().encodeToString("r".getBytes(java.nio.charset.StandardCharsets.UTF_8)));

        assertTrue(result.contains("\"file_id\""), "长名应登记成功而非 storage write failed: " + result);
        var keyCaptor = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(fileStorage).write(keyCaptor.capture(), any(), any(Long.class), anyString());
        var lastSegment = keyCaptor.getValue().substring(keyCaptor.getValue().lastIndexOf('/') + 1);
        var storedName = lastSegment.substring(37); // {uuid36}- 前缀
        var budget = io.agentmanager.framework.util.FileNameBudget.MAX_FILE_NAME_BYTES;
        assertTrue(storedName.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= budget,
            "storageKey 末段名须在 " + budget + " 字节预算内: " + storedName);
        assertTrue(storedName.endsWith(".txt"), "截断保扩展名: " + storedName);
        assertFalse(storedName.contains("\uFFFD"), "字符边界截断不产生替换字符: " + storedName);

        var captor = org.mockito.ArgumentCaptor.forClass(FileAssetStore.FileAsset.class);
        verify(fileAssetStore).insert(captor.capture(), anyString(), eq(1));
        assertEquals(storedName, captor.getValue().fileName(),
            "登记 file_name 与 storageKey 段同源同截断");
        assertTrue(result.contains("\"file_name\":\"" + storedName + "\""),
            "返回 JSON file_name 与 storageKey 段一致: " + result);
    }

    @Test
    void presentFileNonSandboxReadsFromKv() {
        var ws = mock(WorkspaceReader.class);
        when(ws.readWorkspaceFile("alice", "outputs/kv.txt")).thenReturn(
            "from-kv".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var props = io.agentmanager.framework.controller.FileControllerTest.testProps();
        var t = new FileTools(fileAssetStore, fileStorage, props, sandboxRuntime, ws);

        var result = t.presentFile(ctx(), "outputs/kv.txt", null);
        assertTrue(result.contains("from-kv") || result.contains("\"file_id\""),
            "非沙箱 KV 读取路径应工作: " + result);
    }

    @Test
    void presentFileSandboxReadsFromSandboxWorkspace() throws Exception {
        // 沙箱模式：无 base64 时经本 turn 沙箱（ctx 的 SandboxAcquireResult）readWorkspaceFile 直读
        when(sandboxRuntime.enabled()).thenReturn(true);
        var sandbox = mock(io.agentmanager.framework.sandbox.opensandbox.OpenSandbox.class);
        when(sandbox.getUserKey()).thenReturn("alice");
        stubSandboxStream(sandbox, "outputs/pkg.zip", "PK\u0003\u0004fake-zip".getBytes(
            java.nio.charset.StandardCharsets.ISO_8859_1).length);
        var props = io.agentmanager.framework.controller.FileControllerTest.testProps();
        var t = new FileTools(fileAssetStore, fileStorage, props, sandboxRuntime,
            mock(WorkspaceReader.class));

        var result = t.presentFile(turnCtx(sandbox), "/workspace/outputs/pkg.zip", null);
        assertTrue(result.contains("\"file_id\""), "沙箱直读应登记成功: " + result);
        // 流式通道（issue #345）：stat 前置 + readStream → writeBounded，不经 readByteArray 整读
        verify(sandbox).statWorkspaceFile("outputs/pkg.zip");
        verify(sandbox).openWorkspaceStream("outputs/pkg.zip");
        verify(fileStorage).writeBounded(anyString(), any(), anyLong(), anyString());
    }

    /** 沙箱流式 seam 打桩：stat 给出精确 size，readStream 给出对应长度内容，writeBounded 消费并返回长度 */
    private void stubSandboxStream(io.agentmanager.framework.sandbox.opensandbox.OpenSandbox sandbox,
                                   String relPath, long size) throws Exception {
        when(sandbox.statWorkspaceFile(relPath)).thenReturn(size);
        var data = new byte[(int) size];
        when(sandbox.openWorkspaceStream(relPath)).thenReturn(
            new java.io.ByteArrayInputStream(data));
        when(fileStorage.writeBounded(anyString(), any(), anyLong(), anyString()))
            .thenAnswer(inv -> ((java.io.InputStream) inv.getArgument(1)).transferTo(
                java.io.OutputStream.nullOutputStream()));
    }

    @Test
    void presentFileSandboxShouldFastRejectOnStatOversize() throws Exception {
        // stat 前置（issue #345）：超限快速拒绝，不发起任何传输（旧实现先 readByteArray
        // 整读进堆后才拒 → 单请求 OOM 路径）
        when(sandboxRuntime.enabled()).thenReturn(true);
        var sandbox = mock(io.agentmanager.framework.sandbox.opensandbox.OpenSandbox.class);
        when(sandbox.getUserKey()).thenReturn("alice");
        when(sandbox.statWorkspaceFile("outputs/huge.bin")).thenReturn(60L * 1024 * 1024);
        var props = io.agentmanager.framework.controller.FileControllerTest.testProps();
        var t = new FileTools(fileAssetStore, fileStorage, props, sandboxRuntime,
            mock(WorkspaceReader.class));

        var result = t.presentFile(turnCtx(sandbox), "outputs/huge.bin", null);
        assertTrue(result.contains("exceeds"), "stat 超限应快速拒绝: " + result);
        verify(sandbox, never()).openWorkspaceStream(anyString());
        verify(fileStorage, never()).writeBounded(anyString(), any(), anyLong(), anyString());
        verify(fileAssetStore, never()).insert(any(FileAssetStore.FileAsset.class));
    }

    @Test
    void presentFileSandboxShouldRejectOnBoundedWriteOverflow() throws Exception {
        // stat 不可知（-1 降级）时由 writeBounded 兜底正确性：越限中止拒绝，无元数据落库
        when(sandboxRuntime.enabled()).thenReturn(true);
        var sandbox = mock(io.agentmanager.framework.sandbox.opensandbox.OpenSandbox.class);
        when(sandbox.getUserKey()).thenReturn("alice");
        when(sandbox.statWorkspaceFile("outputs/late.bin")).thenReturn(-1L);
        when(sandbox.openWorkspaceStream("outputs/late.bin")).thenReturn(
            new java.io.ByteArrayInputStream(new byte[1024]));
        when(fileStorage.writeBounded(anyString(), any(), anyLong(), anyString()))
            .thenThrow(new io.agentmanager.framework.service.storage.StorageOverflowException(
                50L * 1024 * 1024, 50L * 1024 * 1024 + 1));
        var props = io.agentmanager.framework.controller.FileControllerTest.testProps();
        var t = new FileTools(fileAssetStore, fileStorage, props, sandboxRuntime,
            mock(WorkspaceReader.class));

        var result = t.presentFile(turnCtx(sandbox), "outputs/late.bin", null);
        assertTrue(result.contains("exceeds"), "writeBounded 越限应拒绝: " + result);
        verify(fileAssetStore, never()).insert(any(FileAssetStore.FileAsset.class));
    }

    @Test
    void presentFileSandboxRejectsForeignUserSandbox() throws Exception {
        // userKey 不匹配（纵深防御）：本 turn 沙箱绑定键异常时不应读取，报错提示
        when(sandboxRuntime.enabled()).thenReturn(true);
        var sandbox = mock(io.agentmanager.framework.sandbox.opensandbox.OpenSandbox.class);
        when(sandbox.getUserKey()).thenReturn("other-user");
        var props = io.agentmanager.framework.controller.FileControllerTest.testProps();
        var t = new FileTools(fileAssetStore, fileStorage, props, sandboxRuntime,
            mock(WorkspaceReader.class));

        var result = t.presentFile(turnCtx(sandbox), "outputs/x.txt", null);
        assertTrue(result.contains("not readable"), "userKey 不匹配应拒绝读取: " + result);
        verify(sandbox, org.mockito.Mockito.never()).statWorkspaceFile(anyString());
        verify(sandbox, org.mockito.Mockito.never()).openWorkspaceStream(anyString());
    }

    @Test
    void presentFileSandboxWithoutTurnAcquireResultErrors() throws Exception {
        // 并发串沙箱回归：本 turn ctx 无 SandboxAcquireResult（acquire 失败/非 harness 链路）时
        // 不得回退读任何进程级「最近沙箱」——直接报 not readable（历史上 latestSandbox 指针
        // 会被并发用户的 create/resume 覆盖，指错沙箱导致归属校验误拒）
        when(sandboxRuntime.enabled()).thenReturn(true);
        var props = io.agentmanager.framework.controller.FileControllerTest.testProps();
        var t = new FileTools(fileAssetStore, fileStorage, props, sandboxRuntime,
            mock(WorkspaceReader.class), null);

        var result = t.presentFile(ctx(), "outputs/x.txt", null);
        assertTrue(result.contains("not readable"), "无本 turn 沙箱应报错而非读旧指针: " + result);
    }

    // ===== SessionKeyResolver 反查（issue #52：归属校验须用规范用户键）=====

    /** 6 参构造器 + 真实 SessionKeyResolver（生产装配形态） */
    private FileTools toolsWithResolver(io.agentmanager.framework.service.SessionUserStore store) {
        var props = io.agentmanager.framework.controller.FileControllerTest.testProps();
        return new FileTools(fileAssetStore, fileStorage, props, sandboxRuntime,
            mock(WorkspaceReader.class),
            new io.agentmanager.framework.service.SessionKeyResolver(store));
    }

    /**
     * Channel 链路反查命中：ctx.sessionId=gw-hash（同进程所有 peer 共享的网关路由键，session_user
     * 无此行），ctx.userId=前端 sid（登记行的 key）。反查落到真实用户 alice——若原样记 peer，
     * 沙箱归属比对恒不等 → 直读被误拒 / file_ready 丢失。
     */
    @Test
    void presentFileShouldUseCanonicalUserKeyResolvedFromPeerSession() {
        var store = mock(io.agentmanager.framework.service.SessionUserStore.class);
        when(store.findUserIdBySession("gw-3f20f08c5499")).thenReturn(null);
        when(store.findUserIdBySession("front-sid")).thenReturn("alice");
        var t = toolsWithResolver(store);
        var channelCtx = RuntimeContext.builder()
            .sessionId("gw-3f20f08c5499").userId("front-sid").build();

        var result = t.presentFile(channelCtx, "outputs/ch.txt",
            Base64.getEncoder().encodeToString("hi".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        assertTrue(result.contains("\"file_id\""), "应登记成功: " + result);

        var captor = org.mockito.ArgumentCaptor.forClass(FileAssetStore.FileAsset.class);
        verify(fileAssetStore).insert(captor.capture(), anyString(), eq(1));
        assertEquals("alice", captor.getValue().userKey(),
            "落库 userKey 必须是反查到的规范用户键，而非网关 peer");
    }

    /** 反查全未命中（A2A / direct invoke 等未登记形态）→ 回落 ctx.userId 原值，行为不变 */
    @Test
    void presentFileShouldFallBackToContextUserIdWhenResolverMisses() {
        var store = mock(io.agentmanager.framework.service.SessionUserStore.class);
        when(store.findUserIdBySession(anyString())).thenReturn(null);
        var t = toolsWithResolver(store);

        t.presentFile(ctx(), "outputs/fallback.txt",
            Base64.getEncoder().encodeToString("hi".getBytes(java.nio.charset.StandardCharsets.UTF_8)));

        var captor = org.mockito.ArgumentCaptor.forClass(FileAssetStore.FileAsset.class);
        verify(fileAssetStore).insert(captor.capture(), anyString(), eq(1));
        assertEquals("alice", captor.getValue().userKey(),
            "反查未命中时回落 ctx.userId 原值（A2A/invoke 行为不变）");
    }

    // ===== issue #408：非沙箱 present_file 跨用户隔离 =====

    /**
     * 非沙箱 present_file 只允许当前主体可证明归属的命名空间键（ctx.userId / ctx.sessionId /
     * session_user 反查的真实用户）。kv_sync_key 按 rel_path 全局唯一、无用户维度——B 用同路径
     * 反查出 A 的 userKey 并以 B 的身份交付 A 的文件（P0 跨用户泄露），该通道必须不存在。
     */
    @Test
    void presentFileMustNotReadForeignNamespaceViaKvSyncKeyLookup() {
        var ws = mock(WorkspaceReader.class);
        when(ws.readWorkspaceFile(eq("alice"), eq("outputs/secret.txt")))
            .thenReturn("alice-secret".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var props = io.agentmanager.framework.controller.FileControllerTest.testProps();
        var t = new FileTools(fileAssetStore, fileStorage, props, sandboxRuntime, ws);

        var bob = RuntimeContext.builder().userId("bob").sessionId("s-bob").build();
        var result = t.presentFile(bob, "outputs/secret.txt", null);

        assertTrue(result.contains("not readable"),
            "B 调 present_file 不得读到 A 的同路径 KV 文件: " + result);
        verify(ws, never()).readWorkspaceFile(eq("alice"), anyString());
    }

    /** file_asset 按 file_name 反查（session_id IS NULL 分支命中任意用户的未绑定上传行）同属跨用户通道 */
    @Test
    void presentFileMustNotReadForeignUploadViaFileNameLookup() {
        var ws = mock(WorkspaceReader.class);
        when(ws.readWorkspaceFile(eq("alice"), eq("uploads/notes.md")))
            .thenReturn("alice-notes".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var props = io.agentmanager.framework.controller.FileControllerTest.testProps();
        var t = new FileTools(fileAssetStore, fileStorage, props, sandboxRuntime, ws);

        var bob = RuntimeContext.builder().userId("bob").sessionId("s-bob").build();
        var result = t.presentFile(bob, "uploads/notes.md", null);

        assertTrue(result.contains("not readable"),
            "B 按文件名不得读到 A 的上传文件命名空间: " + result);
        verify(ws, never()).readWorkspaceFile(eq("alice"), anyString());
    }

    /**
     * 替代通道（D3 保留）：Channel 链路 ctx.userId=前端 sid、sessionId=gw-hash，经 session_user
     * 反查出真实用户 alice 后读其 KV——同一主体的两个身份，归属可证明，非跨用户。
     */
    @Test
    void presentFileNonSandboxResolvesRealUserFromSessionForKvRead() {
        var store = mock(io.agentmanager.framework.service.SessionUserStore.class);
        when(store.findUserIdBySession("gw-3f20f08c5499")).thenReturn(null);
        when(store.findUserIdBySession("front-sid")).thenReturn("alice");
        var ws = mock(WorkspaceReader.class);
        when(ws.readWorkspaceFile(eq("alice"), eq("outputs/kv.txt")))
            .thenReturn("from-kv".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var props = io.agentmanager.framework.controller.FileControllerTest.testProps();
        var t = new FileTools(fileAssetStore, fileStorage, props, sandboxRuntime, ws,
            new io.agentmanager.framework.service.SessionKeyResolver(store));

        var channelCtx = RuntimeContext.builder().sessionId("gw-3f20f08c5499").userId("front-sid").build();
        var result = t.presentFile(channelCtx, "outputs/kv.txt", null);

        assertTrue(result.contains("\"file_id\""),
            "Channel 链路经 session_user 反查真实用户后应读到 KV（D3 保留）: " + result);
        verify(ws).readWorkspaceFile("alice", "outputs/kv.txt");
    }

    // ===== issue #473：sessionId 伪造为他人 userId 不得成为 KV 命名空间候选 =====

    /**
     * Channel 链路攻击复现：u-2002 以 sessionId=u-1001（受害者 userId 格式串）发起
     * /threads/chat，入口 ownedBy 因无映射放行并 upsert("u-1001","u-2002")，网关把
     * ctx 改写为 userId=u-1001（peer=前端 sessionId）/sessionId=gw-hash。旧实现把
     * ctx.userId 原值加进候选 → 命中受害者 KV 命名空间。
     */
    @Test
    void presentFileMustNotReadVictimNamespaceViaSpoofedPeerUserId() {
        var store = mock(io.agentmanager.framework.service.SessionUserStore.class);
        when(store.findUserIdBySession("gw-3f20f08c5499")).thenReturn(null);
        when(store.findUserIdBySession("u-1001")).thenReturn("u-2002");
        var ws = mock(WorkspaceReader.class);
        when(ws.readWorkspaceFile(eq("u-1001"), eq("outputs/secret.txt")))
            .thenReturn("alice-secret".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var props = io.agentmanager.framework.controller.FileControllerTest.testProps();
        var t = new FileTools(fileAssetStore, fileStorage, props, sandboxRuntime, ws,
            new io.agentmanager.framework.service.SessionKeyResolver(store));

        var mallory = RuntimeContext.builder().sessionId("gw-3f20f08c5499").userId("u-1001").build();
        var result = t.presentFile(mallory, "outputs/secret.txt", null);

        assertTrue(result.contains("not readable"),
            "伪造 peer=受害者 userId 不得读到其 KV 命名空间: " + result);
        verify(ws, never()).readWorkspaceFile(eq("u-1001"), anyString());
    }

    /**
     * A2A 链路攻击复现（反查未登记/fail-soft 形态）：X-User-Id 强制覆盖后 ctx.userId=
     * 攻击者本人，但请求体 sessionId 仍客户端可控——旧实现把 ctx.sessionId 加进候选，
     * 设为受害者 userId 即命中其命名空间。修复后未命中回退 userId 原值，绝不用 sessionId。
     */
    @Test
    void presentFileMustNotReadVictimNamespaceViaSpoofedA2aSessionId() {
        var store = mock(io.agentmanager.framework.service.SessionUserStore.class);
        when(store.findUserIdBySession(anyString())).thenReturn(null);
        var ws = mock(WorkspaceReader.class);
        when(ws.readWorkspaceFile(eq("u-1001"), eq("outputs/secret.txt")))
            .thenReturn("alice-secret".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var props = io.agentmanager.framework.controller.FileControllerTest.testProps();
        var t = new FileTools(fileAssetStore, fileStorage, props, sandboxRuntime, ws,
            new io.agentmanager.framework.service.SessionKeyResolver(store));

        var mallory = RuntimeContext.builder().userId("u-2002").sessionId("u-1001").build();
        var result = t.presentFile(mallory, "outputs/secret.txt", null);

        assertTrue(result.contains("not readable"),
            "A2A sessionId=受害者 userId 不得命中其 KV 命名空间: " + result);
        verify(ws, never()).readWorkspaceFile(eq("u-1001"), anyString());
        verify(ws).readWorkspaceFile(eq("u-2002"), eq("outputs/secret.txt"));
    }

    /** A2A 常态（入口 ownedBy 放行 + upsert 自认领行后）：反查命中 = 攻击者本人，封堵成立 */
    @Test
    void presentFileResolvesSelfClaimedRowForSpoofedSessionId() {
        var store = mock(io.agentmanager.framework.service.SessionUserStore.class);
        when(store.findUserIdBySession("u-1001")).thenReturn("u-2002");
        var ws = mock(WorkspaceReader.class);
        when(ws.readWorkspaceFile(eq("u-1001"), eq("outputs/secret.txt")))
            .thenReturn("alice-secret".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var props = io.agentmanager.framework.controller.FileControllerTest.testProps();
        var t = new FileTools(fileAssetStore, fileStorage, props, sandboxRuntime, ws,
            new io.agentmanager.framework.service.SessionKeyResolver(store));

        var mallory = RuntimeContext.builder().userId("u-2002").sessionId("u-1001").build();
        var result = t.presentFile(mallory, "outputs/secret.txt", null);

        assertTrue(result.contains("not readable"),
            "反查命中自认领行后读取键必须是攻击者本人: " + result);
        verify(ws, never()).readWorkspaceFile(eq("u-1001"), anyString());
        verify(ws).readWorkspaceFile(eq("u-2002"), eq("outputs/secret.txt"));
    }

    /**
     * issue #558 路径 (a)：A2A 链路 ctx.userId 是网关头裁决后的受害者真实用户，
     * 攻击者抢注 session_user(session_id='u-1001') 后，旧实现按 userId 反查命中攻击者行
     * → 受害者文件访问以攻击者身份运行。修复后非 Channel 链路只按 sessionId 反查。
     */
    @Test
    void presentFileA2aMustNotResolveVictimViaPoisonedUserIdRow() {
        var store = mock(io.agentmanager.framework.service.SessionUserStore.class);
        when(store.findUserIdBySession("alice-private-sess")).thenReturn(null);
        when(store.findUserIdBySession("u-1001")).thenReturn("u-2002");
        var ws = mock(WorkspaceReader.class);
        when(ws.readWorkspaceFile(eq("u-1001"), eq("outputs/mine.txt")))
            .thenReturn("alice-own".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var props = io.agentmanager.framework.controller.FileControllerTest.testProps();
        var t = new FileTools(fileAssetStore, fileStorage, props, sandboxRuntime, ws,
            new io.agentmanager.framework.service.SessionKeyResolver(store));

        var alice = RuntimeContext.builder().userId("u-1001").sessionId("alice-private-sess").build();
        var result = t.presentFile(alice, "outputs/mine.txt", null);

        assertTrue(result.contains("\"file_id\""),
            "A2A 链路必须按受害者本人命名空间读取: " + result);
        verify(ws).readWorkspaceFile("u-1001", "outputs/mine.txt");
        verify(ws, never()).readWorkspaceFile(eq("u-2002"), anyString());
    }

    // ===== issue #424：返回 JSON 转义 + /workspace// 双斜杠绝对逃逸 =====

    /**
     * 含引号文件名（#344 %22→" 还原的真实场景）必须产出合法 JSON：旧实现手拼字符串
     * 不经 escape()，非法 JSON 使 ChatStreamController.parseFileResult 落入正则兜底、
     * file_name 在首个引号截断，file_ready 卡片丢失/文件名错误。
     */
    @Test
    void presentFileShouldEscapeQuotesInReturnedJson() throws Exception {
        var result = tools.presentFile(ctx(), "outputs/report\"final\".txt",
            Base64.getEncoder().encodeToString("hi".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        var node = new com.fasterxml.jackson.databind.ObjectMapper().readTree(result);
        assertEquals("report\"final\".txt", node.get("file_name").asText(),
            "file_name 经转义后可无损往返: " + result);
    }

    /** 构造 `a","error":"x` 形文件名不得注入 JSON 字段（使控制器丢弃 file_ready） */
    @Test
    void presentFileShouldNotAllowFieldNameInjectionViaFileName() throws Exception {
        var result = tools.presentFile(ctx(), "outputs/a\",\"error\":\"injected.txt",
            Base64.getEncoder().encodeToString("hi".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        var node = new com.fasterxml.jackson.databind.ObjectMapper().readTree(result);
        assertEquals("a\",\"error\":\"injected.txt", node.get("file_name").asText(),
            "注入名应整体作为 file_name 值: " + result);
        assertTrue(node.get("error") == null, "不得注入额外字段: " + result);
    }

    /** `/workspace//etc/passwd` 剥前缀后得绝对路径——一律拒绝，不得放行工作区约束 */
    @Test
    void presentFileShouldRejectWorkspaceDoubleSlashAbsoluteEscape() {
        var result = tools.presentFile(ctx(), "/workspace//etc/passwd", null);
        assertTrue(result.contains("invalid path"),
            "剥 /workspace/ 前缀后仍为绝对路径应拒绝: " + result);
    }

    /** 文件名含 < 0x20 控制字符（RFC 8259 禁止裸出现在 JSON 字符串）必须转义为合法 JSON 且无损往返 */
    @Test
    void presentFileShouldEscapeControlCharsInReturnedJson() throws Exception {
        var result = tools.presentFile(ctx(), "outputs/report\t1\nx\u0001y\u000c.txt",
            Base64.getEncoder().encodeToString("hi".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        var node = new com.fasterxml.jackson.databind.ObjectMapper().readTree(result);
        assertEquals("report\t1\nx\u0001y\u000c.txt", node.get("file_name").asText(),
            "控制字符文件名经转义后可无损往返: " + result);
    }

    /** err 分支（invalid path 拼原 filePath）含控制字符时同样必须返回合法 JSON */
    @Test
    void presentFileErrorResultShouldEscapeControlChars() throws Exception {
        var result = tools.presentFile(ctx(), "a\tb/../etc/passwd",
            Base64.getEncoder().encodeToString(new byte[]{1}));
        var node = new com.fasterxml.jackson.databind.ObjectMapper().readTree(result);
        assertTrue(node.get("error") != null, "拒绝路径应返回 error 字段: " + result);
        assertTrue(node.get("error").asText().contains("invalid path"), "error 语义保留: " + result);
    }

    /** present_url 文件名含引号经 sanitize（控制字符替换、引号保留）后必须产出合法 JSON */
    @Test
    void presentUrlShouldEscapeQuotesAndControlCharsInReturnedJson() throws Exception {
        var t = toolsWithPrefixes("http://ok.example/");
        var result = t.presentUrl(ctx(), "we\"ird\tname.zip", "http://ok.example/a.zip", null, null);
        var node = new com.fasterxml.jackson.databind.ObjectMapper().readTree(result);
        assertEquals("we\"ird_name.zip", node.get("file_name").asText(),
            "引号转义保留、控制字符 sanitize: " + result);
    }

    /** 沙箱直读路径同样不得收到剥前缀后的绝对路径（execd files API 可读容器任意文件） */
    @Test
    void presentFileSandboxMustNotOpenAbsoluteEscapePath() {
        when(sandboxRuntime.enabled()).thenReturn(true);
        var sandbox = mock(io.agentmanager.framework.sandbox.opensandbox.OpenSandbox.class);
        when(sandbox.getUserKey()).thenReturn("alice");
        var props = io.agentmanager.framework.controller.FileControllerTest.testProps();
        var t = new FileTools(fileAssetStore, fileStorage, props, sandboxRuntime,
            mock(WorkspaceReader.class), null);

        var result = t.presentFile(turnCtx(sandbox), "/workspace//etc/passwd", null);
        assertTrue(result.contains("invalid path"), "双斜杠绝对逃逸应拒绝: " + result);
        verify(sandbox, never()).statWorkspaceFile(anyString());
        verify(sandbox, never()).openWorkspaceStream(anyString());
    }

    @Test
    void presentFilesHandlesBatchDeduplicationPartialErrorAndCap() throws Exception {
        var workspaceReader = mock(io.agentmanager.framework.service.WorkspaceReader.class);
        when(workspaceReader.readWorkspaceFile("alice", "outputs/a.txt")).thenReturn("aa".getBytes());
        when(workspaceReader.readWorkspaceFile("alice", "outputs/b.pdf")).thenReturn("bb".getBytes());
        when(workspaceReader.readWorkspaceFile("alice", "outputs/missing.txt")).thenReturn(null);
        var batchTools = new FileTools(fileAssetStore, fileStorage, io.agentmanager.framework.controller.FileControllerTest.testProps(), sandboxRuntime, workspaceReader);
        var ctx = RuntimeContext.builder().userId("alice").sessionId("s1").build();

        var res = batchTools.presentFiles(ctx, java.util.List.of(
            "outputs/a.txt", "outputs/a.txt", "outputs/b.pdf", "outputs/missing.txt"));
        var node = new com.fasterxml.jackson.databind.ObjectMapper().readTree(res);
        assertEquals(2, node.get("files").size());
        assertEquals(1, node.get("errors").size());

        var tooMany = java.util.stream.IntStream.range(0, 21).mapToObj(i -> "outputs/f" + i + ".txt").toList();
        var capRes = batchTools.presentFiles(ctx, tooMany);
        assertTrue(capRes.contains("exceeds 20 files limit"));
    }

    @Test
    void presentFileShouldDeduplicateWhenSamePathAndContentHash() throws Exception {
        var store = mock(io.agentmanager.framework.service.SessionUserStore.class);
        when(store.findUserIdBySession("s1")).thenReturn("alice");
        var t = toolsWithResolver(store);
        var content = "same-content".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var sha = java.security.MessageDigest.getInstance("SHA-256").digest(content);
        var hash = java.util.HexFormat.of().formatHex(sha);
        var existingAsset = new FileAssetStore.FileAsset("existing-fid", "alice", "s1", "r1",
            "report.txt", "outputs/report.txt", "text/plain", content.length, "local",
            "generated/202612/existing-fid-report.txt", "generated", "injected", java.time.LocalDateTime.now());
        when(fileAssetStore.findLatestGeneratedByPath("s1", "outputs/report.txt"))
            .thenReturn(Optional.of(new FileAssetStore.VersionedAsset(existingAsset, hash, 1, null)));

        var result = t.presentFile(ctx(), "outputs/report.txt", Base64.getEncoder().encodeToString(content));

        assertTrue(result.contains("\"file_id\":\"existing-fid\""));
        verify(fileAssetStore, never()).insert(any(), any(), anyInt());
        verify(fileAssetStore, never()).supersede(anyString(), anyString());
        verify(fileStorage).delete(anyString());
    }

    @Test
    void presentFileShouldSupersedeAndBumpVersionWhenContentChanges() throws Exception {
        var store = mock(io.agentmanager.framework.service.SessionUserStore.class);
        when(store.findUserIdBySession("s1")).thenReturn("alice");
        var t = toolsWithResolver(store);
        var existingAsset = new FileAssetStore.FileAsset("v1-fid", "alice", "s1", "r1",
            "report.txt", "outputs/report.txt", "text/plain", 4, "local",
            "generated/202612/v1-fid-report.txt", "generated", "injected", java.time.LocalDateTime.now());
        when(fileAssetStore.findLatestGeneratedByPath("s1", "outputs/report.txt"))
            .thenReturn(Optional.of(new FileAssetStore.VersionedAsset(existingAsset, "oldhash", 1, null)));

        var newContent = "updated-content".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var result = t.presentFile(ctx(), "outputs/report.txt", Base64.getEncoder().encodeToString(newContent));

        var captor = org.mockito.ArgumentCaptor.forClass(FileAssetStore.FileAsset.class);
        verify(fileAssetStore).insert(captor.capture(), anyString(), eq(2));
        verify(fileAssetStore).supersede("v1-fid", captor.getValue().id());
        assertTrue(result.contains(captor.getValue().id()));
    }
}