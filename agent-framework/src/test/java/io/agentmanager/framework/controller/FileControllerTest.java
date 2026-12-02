package io.agentmanager.framework.controller;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.http.HttpStatus;

import io.agentmanager.framework.config.AgentManagerProperties;
import io.agentmanager.framework.service.FileAssetStore;
import io.agentmanager.framework.service.SessionUserStore;
import io.agentmanager.framework.service.storage.FileStorage;
import io.agentmanager.framework.util.FileNameBudget;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 文件上传/下载端点单测（file-upload-download-plan UT-07~09/UT-23）。
 */
public class FileControllerTest {

    private FileStorage fileStorage;
    private FileAssetStore fileAssetStore;
    private SessionUserStore sessionUserStore;
    private AgentManagerProperties props;
    private FileController controller;

    @BeforeEach
    void setUp() {
        fileStorage = mock(FileStorage.class);
        fileAssetStore = mock(FileAssetStore.class);
        sessionUserStore = mock(SessionUserStore.class);
        props = testProps();
        controller = new FileController(fileStorage, fileAssetStore, sessionUserStore, props);
    }

    public static AgentManagerProperties testProps() {
        return new AgentManagerProperties(
            new AgentManagerProperties.LLMConfig("", "", "", "openai", 0.7, 4096, 120, true, 0, "", null),
            new AgentManagerProperties.ServerConfig("0.0.0.0", 8100),
            new AgentManagerProperties.CheckpointConfig("jdbc:mysql://localhost:3306/cp", "u", "p", "cp"),
            "/config", "", new AgentManagerProperties.CleanupConfig(30, 60, 20, 30, 7),
            new AgentManagerProperties.FileConfig(true, 20, 20,
                AgentManagerProperties.FileConfig.DEFAULT_UPLOAD_ALLOWED_MIME,
                5, 15, 50, true, 7, "local", "/tmp/test-files", "", "", "", "agent-files", ""),
            new AgentManagerProperties.SseConfig(20, 5, 256, 300),
            AgentManagerProperties.HarnessConfig.defaults());
    }

    @Test
    void uploadShouldReturnFileIdAndMeta() throws Exception {
        var file = new MockMultipartFile("file", "report.csv", "text/csv",
            "a,b\n1,2".getBytes(StandardCharsets.UTF_8));
        var resp = controller.upload(file, "alice", "s1", null);
        assertEquals(HttpStatus.OK, resp.getStatusCode());
        assertNotNull(resp.getBody().get("file_id"));
        assertEquals("report.csv", resp.getBody().get("file_name"));
        assertEquals("text/csv", resp.getBody().get("mime_type"));
        assertEquals(7L, resp.getBody().get("size"));
        // 存储先行 + 元数据落库；状态机统一恒 pending（issue #345：交付在注入/写盘后才置 injected）
        var captor = org.mockito.ArgumentCaptor.forClass(FileAssetStore.FileAsset.class);
        verify(fileAssetStore).insert(captor.capture());
        assertEquals("pending", captor.getValue().status());
        assertEquals("s1", captor.getValue().sessionId());
        verify(fileStorage).write(anyString(), any(), anyLong(), anyString());
    }

    // ===== 会话归属校验（issue #411：upload 侧杜绝向他人会话沙箱投递文件）=====

    @Test
    void uploadShouldRejectForeignSession() throws Exception {
        // 他人会话（session_user 已映射到 bob）→ 404 session_not_found，零落行。
        // 404 口径对齐 SessionAccessGuard「不泄露会话存在性」惯例（ChatStreamController thread_not_found 同款）
        when(sessionUserStore.findUserIdBySession("s-bob")).thenReturn("bob");
        var file = new MockMultipartFile("file", "evil.csv", "text/csv", new byte[]{1});
        var resp = controller.upload(file, "alice", "s-bob", null);
        assertEquals(HttpStatus.NOT_FOUND, resp.getStatusCode());
        assertEquals("session_not_found", resp.getBody().get("error"));
        verify(fileAssetStore, never()).insert(any(FileAssetStore.FileAsset.class));
        verify(fileStorage, never()).write(anyString(), any(), anyLong(), anyString());
    }

    @Test
    void uploadShouldAcceptOwnSession() {
        when(sessionUserStore.findUserIdBySession("s1")).thenReturn("alice");
        var file = new MockMultipartFile("file", "report.csv", "text/csv",
            "a,b\n1,2".getBytes(StandardCharsets.UTF_8));
        var resp = controller.upload(file, "alice", "s1", null);
        assertEquals(HttpStatus.OK, resp.getStatusCode());
        var captor = org.mockito.ArgumentCaptor.forClass(FileAssetStore.FileAsset.class);
        verify(fileAssetStore).insert(captor.capture());
        assertEquals("s1", captor.getValue().sessionId());
    }

    @Test
    void uploadShouldAcceptSessionWithoutOwnershipMapping() {
        // session_user 无映射行（上传先于首聊的真实流）→ 放行（存量语义，与 chat 归属校验同口径）；
        // 注入侧 listPending user_key 双条件兜底异 user 行
        when(sessionUserStore.findUserIdBySession("s-new")).thenReturn(null);
        var file = new MockMultipartFile("file", "report.csv", "text/csv", new byte[]{1});
        var resp = controller.upload(file, "alice", "s-new", null);
        assertEquals(HttpStatus.OK, resp.getStatusCode());
        verify(fileAssetStore).insert(any(FileAssetStore.FileAsset.class));
    }

    @Test
    void uploadShouldNormalizeBlankSessionIdToNull() {
        // 空 sessionId 归一为 null（未绑定，交 bind-at-use）：消「空串 session_id 永久孤儿」——
        // listPending 按 session_id=? 精确匹配，空串行（sanitize 后永不等值）永不注入
        var file = new MockMultipartFile("file", "report.csv", "text/csv", new byte[]{1});
        var resp = controller.upload(file, "alice", "  ", null);
        assertEquals(HttpStatus.OK, resp.getStatusCode());
        var captor = org.mockito.ArgumentCaptor.forClass(FileAssetStore.FileAsset.class);
        verify(fileAssetStore).insert(captor.capture());
        assertNull(captor.getValue().sessionId());
    }

    @Test
    void fileCapInvariantUploadLessThanPresentMustHold() {
        // 守护不变量（issue #345）：FILE_UPLOAD_MAX_MB < FILE_PRESENT_MAX_MB——非沙箱无 Shell、
        // 文件源只有 ≤upload 上限的上传件与 write_file（LLM 输出上限），present 的 byte[] 整读
        // 才是安全的；若 upload cap 反超 present cap，「再 present 大上传件」会复现先读后拒的
        // OOM 路径。调整任一默认值/工厂值前必读本注释
        var cfg = testProps().file();
        assertTrue(cfg.uploadMaxMb() < cfg.presentMaxMb(),
            "uploadMaxMb(" + cfg.uploadMaxMb() + ") must be < presentMaxMb(" + cfg.presentMaxMb() + ")");
    }

    @Test
    void uploadShouldRejectUnsupportedMime() {
        var file = new MockMultipartFile("file", "evil.exe", "application/x-msdownload",
            new byte[]{1});
        var resp = controller.upload(file, "alice", null, null);
        assertEquals(HttpStatus.UNSUPPORTED_MEDIA_TYPE, resp.getStatusCode());
        assertEquals("unsupported_file_type", resp.getBody().get("error"));
    }

    @Test
    void uploadShouldAcceptHtmlAndMhtml() {
        // html：text/html 已入白名单
        var html = new MockMultipartFile("file", "page.html", "text/html",
            "<html><body>hi</body></html>".getBytes(StandardCharsets.UTF_8));
        var resp = controller.upload(html, "alice", null, null);
        assertEquals(HttpStatus.OK, resp.getStatusCode());
        assertEquals("text/html", resp.getBody().get("mime_type"));
        // mhtml：Chrome 走 RFC 2557 注册类型 multipart/related
        var mhtml = new MockMultipartFile("file", "page.mhtml", "multipart/related",
            new byte[]{1});
        resp = controller.upload(mhtml, "alice", null, null);
        assertEquals(HttpStatus.OK, resp.getStatusCode());
        assertEquals("multipart/related", resp.getBody().get("mime_type"));
        // mht：Firefox/WebKit 别名 application/x-mimearchive
        var mht = new MockMultipartFile("file", "page.mht", "application/x-mimearchive",
            new byte[]{1});
        resp = controller.upload(mht, "alice", null, null);
        assertEquals(HttpStatus.OK, resp.getStatusCode());
        assertEquals("application/x-mimearchive", resp.getBody().get("mime_type"));
    }

    @Test
    void uploadShouldRejectHtmlFakingPlainTextMime() {
        // 伪造 Content-Type: text/plain 绕白名单 → 扩展名交叉校验拒绝
        var file = new MockMultipartFile("file", "page.html", "text/plain", new byte[]{1});
        var resp = controller.upload(file, "alice", null, null);
        assertEquals(HttpStatus.BAD_REQUEST, resp.getStatusCode());
        assertEquals("extension_mime_mismatch", resp.getBody().get("error"));
    }

    @Test
    void uploadShouldRejectOversize() {
        var big = new byte[21 * 1024 * 1024];
        var file = new MockMultipartFile("file", "big.csv", "text/csv", big);
        var resp = controller.upload(file, "alice", null, null);
        assertEquals(HttpStatus.PAYLOAD_TOO_LARGE, resp.getStatusCode());
        assertEquals("file_too_large", resp.getBody().get("error"));
    }

    @Test
    void uploadShouldRejectTraversalFileName() {
        var file = new MockMultipartFile("file", "../escape.csv", "text/csv", new byte[]{1});
        var resp = controller.upload(file, "alice", null, null);
        // sanitize 后取 basename "escape.csv"，应通过白名单而非拒绝——验证 sanitize 生效
        assertEquals(HttpStatus.OK, resp.getStatusCode());
        assertEquals("escape.csv", resp.getBody().get("file_name"));
    }

    @Test
    void uploadShouldRollbackStorageOnMetadataFailure() throws Exception {
        var file = new MockMultipartFile("file", "ok.csv", "text/csv", new byte[]{1});
        doThrow(new IllegalStateException("db down")).when(fileAssetStore)
            .insert(any(FileAssetStore.FileAsset.class));
        var resp = controller.upload(file, "alice", null, null);
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, resp.getStatusCode());
        verify(fileStorage).delete(anyString());
    }

    @Test
    void uploadDisabledShouldReturn403() {
        var disabled = new AgentManagerProperties(
            props.llm(), props.server(), props.checkpoint(), "/config", "",
            props.cleanup(), new AgentManagerProperties.FileConfig(false, 20, 20,
                "image/*", 5, 15, 50, true, 7, "local", "/tmp", "", "", "", "b", ""),
            new AgentManagerProperties.SseConfig(20, 5, 256, 300),
            AgentManagerProperties.HarnessConfig.defaults());
        var c = new FileController(fileStorage, fileAssetStore, sessionUserStore, disabled);
        var file = new MockMultipartFile("file", "a.png", "image/png", new byte[]{1});
        assertEquals(HttpStatus.FORBIDDEN, c.upload(file, null, null, null).getStatusCode());
    }

    @Test
    void downloadMissingShouldReturn404() {
        when(fileAssetStore.get("550e8400-e29b-41d4-a716-446655440000")).thenReturn(java.util.Optional.empty());
        assertEquals(HttpStatus.NOT_FOUND, controller.download("550e8400-e29b-41d4-a716-446655440000", 0).getStatusCode());
    }

    @Test
    void downloadShouldReturnAttachmentStream() throws Exception {
        var asset = new FileAssetStore.FileAsset("550e8400-e29b-41d4-a716-446655440001", "alice", "s1", null, "report.pdf",
            "outputs/report.pdf", "application/pdf", 100, "local", "generated/k/id.pdf",
            "generated", "injected", java.time.LocalDateTime.now());
        when(fileAssetStore.get("550e8400-e29b-41d4-a716-446655440001")).thenReturn(java.util.Optional.of(asset));
        when(fileStorage.exists("generated/k/id.pdf")).thenReturn(true);
        when(fileStorage.read("generated/k/id.pdf")).thenReturn(
            new java.io.ByteArrayInputStream(new byte[100]));

        var resp = controller.download("550e8400-e29b-41d4-a716-446655440001", 0);
        assertEquals(HttpStatus.OK, resp.getStatusCode());
        var cd = resp.getHeaders().getFirst("Content-Disposition");
        assertTrue(cd != null && cd.contains("attachment"), "默认 attachment: " + cd);
        assertTrue(cd.contains("report.pdf"), "含文件名: " + cd);
        assertEquals(100L, resp.getHeaders().getContentLength());
    }

    @Test
    void downloadInlineForImage() throws Exception {
        var asset = new FileAssetStore.FileAsset("550e8400-e29b-41d4-a716-446655440002", "alice", null, null, "pic.png",
            null, "image/png", 10, "local", "upload/k/pic.png", "upload", "injected",
            java.time.LocalDateTime.now());
        when(fileAssetStore.get("550e8400-e29b-41d4-a716-446655440002")).thenReturn(java.util.Optional.of(asset));
        when(fileStorage.exists("upload/k/pic.png")).thenReturn(true);
        var resp = controller.download("550e8400-e29b-41d4-a716-446655440002", 1);
        assertEquals(HttpStatus.OK, resp.getStatusCode());
        assertTrue(resp.getHeaders().getFirst("Content-Disposition").contains("inline"),
            "inline=1 且 image/* → inline");
    }

    @Test
    void downloadInlineHtmlMustCarryCspSandbox() throws Exception {
        // issue #224：text/html 已入上传白名单，内联预览必须以 CSP sandbox 交付（不透明源+禁脚本）
        var asset = new FileAssetStore.FileAsset("550e8400-e29b-41d4-a716-446655440003", "alice", null, null, "page.html",
            null, "text/html", 30, "local", "upload/k/page.html", "upload", "injected",
            java.time.LocalDateTime.now());
        when(fileAssetStore.get("550e8400-e29b-41d4-a716-446655440003")).thenReturn(java.util.Optional.of(asset));
        when(fileStorage.exists("upload/k/page.html")).thenReturn(true);
        var resp = controller.download("550e8400-e29b-41d4-a716-446655440003", 1);
        assertEquals(HttpStatus.OK, resp.getStatusCode());
        assertTrue(resp.getHeaders().getFirst("Content-Disposition").contains("inline"),
            "方案 B 保留内联预览能力: " + resp.getHeaders().getFirst("Content-Disposition"));
        assertEquals("sandbox", resp.getHeaders().getFirst("Content-Security-Policy"),
            "text/html 内联必须带 CSP sandbox（issue #224）");
    }

    @Test
    void downloadInlineMhtmlStaysAttachment() throws Exception {
        // multipart/related 不在 forceInline 判据内（仅 image/* 与 text/* 内联），保持存量 attachment 行为；
        // needsCspSandbox 仍预置 mhtml 两别名——未来若放开 mhtml 内联预览，CSP 自动生效
        var asset = new FileAssetStore.FileAsset("550e8400-e29b-41d4-a716-446655440004", "alice", null, null, "archive.mhtml",
            null, "multipart/related", 30, "local", "upload/k/archive.mhtml", "upload", "injected",
            java.time.LocalDateTime.now());
        when(fileAssetStore.get("550e8400-e29b-41d4-a716-446655440004")).thenReturn(java.util.Optional.of(asset));
        when(fileStorage.exists("upload/k/archive.mhtml")).thenReturn(true);
        var resp = controller.download("550e8400-e29b-41d4-a716-446655440004", 1);
        assertTrue(resp.getHeaders().getFirst("Content-Disposition").contains("attachment"),
            "mhtml 维持存量 attachment 行为");
        assertNull(resp.getHeaders().getFirst("Content-Security-Policy"));
    }

    @Test
    void downloadInlineSvgMustCarryCspSandbox() throws Exception {
        // image/svg+xml：存量同类暴露（顶层导航即执行脚本），顺带收紧
        var asset = new FileAssetStore.FileAsset("550e8400-e29b-41d4-a716-446655440005", "alice", null, null, "logo.svg",
            null, "image/svg+xml", 10, "local", "upload/k/logo.svg", "upload", "injected",
            java.time.LocalDateTime.now());
        when(fileAssetStore.get("550e8400-e29b-41d4-a716-446655440005")).thenReturn(java.util.Optional.of(asset));
        when(fileStorage.exists("upload/k/logo.svg")).thenReturn(true);
        var resp = controller.download("550e8400-e29b-41d4-a716-446655440005", 1);
        assertTrue(resp.getHeaders().getFirst("Content-Disposition").contains("inline"));
        assertEquals("sandbox", resp.getHeaders().getFirst("Content-Security-Policy"),
            "image/svg+xml 内联必须带 CSP sandbox（issue #224）");
    }

    @Test
    void downloadInlinePlainTextKeepsInlineWithoutCsp() throws Exception {
        // text/plain 无脚本能力：内联行为不变，且不附加 CSP（最小影响面）
        var asset = new FileAssetStore.FileAsset("550e8400-e29b-41d4-a716-446655440006", "alice", null, null, "notes.txt",
            null, "text/plain", 10, "local", "upload/k/notes.txt", "upload", "injected",
            java.time.LocalDateTime.now());
        when(fileAssetStore.get("550e8400-e29b-41d4-a716-446655440006")).thenReturn(java.util.Optional.of(asset));
        when(fileStorage.exists("upload/k/notes.txt")).thenReturn(true);
        var resp = controller.download("550e8400-e29b-41d4-a716-446655440006", 1);
        assertTrue(resp.getHeaders().getFirst("Content-Disposition").contains("inline"));
        assertNull(resp.getHeaders().getFirst("Content-Security-Policy"),
            "无脚本类型内联不应附加 CSP");
    }

    @Test
    void downloadHtmlWithoutInlineStaysAttachment() throws Exception {
        // 不带 ?inline=1：html 默认 attachment 下载，不渲染不执行
        var asset = new FileAssetStore.FileAsset("550e8400-e29b-41d4-a716-446655440007", "alice", null, null, "page.html",
            null, "text/html", 30, "local", "upload/k/page.html", "upload", "injected",
            java.time.LocalDateTime.now());
        when(fileAssetStore.get("550e8400-e29b-41d4-a716-446655440007")).thenReturn(java.util.Optional.of(asset));
        when(fileStorage.exists("upload/k/page.html")).thenReturn(true);
        var resp = controller.download("550e8400-e29b-41d4-a716-446655440007", 0);
        assertTrue(resp.getHeaders().getFirst("Content-Disposition").contains("attachment"));
        assertNull(resp.getHeaders().getFirst("Content-Security-Policy"),
            "attachment 路径无需 CSP");
    }

    @Test
    void downloadStorageMissingShouldReturn502() throws Exception {
        var asset = new FileAssetStore.FileAsset("550e8400-e29b-41d4-a716-446655440003", "alice", null, null, "a.txt",
            null, "text/plain", 10, "local", "upload/k/a.txt", "upload", "injected",
            java.time.LocalDateTime.now());
        when(fileAssetStore.get("550e8400-e29b-41d4-a716-446655440003")).thenReturn(java.util.Optional.of(asset));
        when(fileStorage.exists("upload/k/a.txt")).thenReturn(false);
        assertEquals(HttpStatus.BAD_GATEWAY, controller.download("550e8400-e29b-41d4-a716-446655440003", 0).getStatusCode());
    }

    @Test
    void sanitizeFileNameShouldStripPath() {
        assertEquals("a.txt", FileController.sanitizeFileName("/path/to/a.txt"));
        assertEquals("a.txt", FileController.sanitizeFileName("..\\..\\a.txt"));
        assertNull(FileController.sanitizeFileName(".."));
        assertNull(FileController.sanitizeFileName(""));
    }

    @Test
    void sanitizeFileNameShouldRestoreClientEscapedQuote() {
        // 浏览器/curl 按 WHATWG 规范把文件名中的 " 转义为 %22（Content-Disposition
        // quoted-string 无法原样表示引号），服务端精准逆变还原真实名——存储/提示/UI
        // 与用户认知一致。仅解码 %22 一种序列：其它 %XX 一律不解析（客户端本就不
        // 转义它们，原样即保真；且防 %2F 路径注入）
        assertEquals("report\"final\".txt", FileController.sanitizeFileName("report%22final%22.txt"));
        assertEquals("it's-a-test.txt", FileController.sanitizeFileName("it's-a-test.txt"));
        assertEquals("a%2Fb.txt", FileController.sanitizeFileName("a%2Fb.txt"));
        assertEquals("a%2fb.txt", FileController.sanitizeFileName("a%2fb.txt"));
    }

    /**
     * 存储末段字节预算（issue #425）：落盘名形如 {uuid36}-{name}.{uuid8}.tmp，
     * ext4 单段上限 255 → name ≤ 205 字节。旧 255 上限内的合法长名（214 字节中文名）
     * 落盘即 File name too long 500。
     */
    @Test
    void sanitizeFileNameShouldCapToStorageLayoutBudget() {
        var capped = FileController.sanitizeFileName("测".repeat(70) + ".txt"); // 210+4=214 字节
        var len = capped.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        assertTrue(len <= FileNameBudget.MAX_FILE_NAME_BYTES,
            "存储末段预算 " + FileNameBudget.MAX_FILE_NAME_BYTES + " 字节内，实际 " + len);
        assertTrue(capped.endsWith(".txt"), "截断保扩展名（下游 extensionConsistentWithMime 依赖）: " + capped);
        assertFalse(capped.contains("\uFFFD"), "字符边界截断不产生替换字符: " + capped);
    }

    /** 预算边界落在多字节字符中间：整字符回退，残缺序列不得经 new String 变 U+FFFD 反超预算 */
    @Test
    void sanitizeFileNameShouldTruncateAtUtf8CharBoundary() {
        // stem 预算 201 字节落在"测"（3 字节）的第 2 字节上：须回退到字符起点
        var capped = FileController.sanitizeFileName("a".repeat(200) + "测".repeat(10) + ".png");
        var bytes = capped.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(bytes.length <= FileNameBudget.MAX_FILE_NAME_BYTES, "预算内: " + bytes.length);
        assertTrue(capped.endsWith(".png"), "扩展名保留: " + capped);
        assertEquals(capped, new String(bytes, java.nio.charset.StandardCharsets.UTF_8), "可无损往返解码");
    }

    @Test
    void mimeAllowedShouldMatchWildcard() {
        assertTrue(FileController.mimeAllowed("image/png", "image/*,text/plain"));
        assertTrue(FileController.mimeAllowed("text/plain", "image/*,text/plain"));
        assertTrue(!FileController.mimeAllowed("application/pdf", "image/*,text/plain"));
        assertTrue(FileController.mimeAllowed("application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "application/vnd.openxmlformats-officedocument.*"));
        // 白名单为空 → 全部拒绝
        assertTrue(!FileController.mimeAllowed("image/png", ""));
    }

    @Test
    void extensionConsistentWithMimeShouldAcceptMatching() {
        assertTrue(FileController.extensionConsistentWithMime("photo.png", "image/png"));
        assertTrue(FileController.extensionConsistentWithMime("data.csv", "text/csv"));
        assertTrue(FileController.extensionConsistentWithMime("report.docx",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document"));
    }

    @Test
    void extensionConsistentWithMimeShouldRejectMismatch() {
        // .exe 声明为 image/png → 拒绝
        assertTrue(!FileController.extensionConsistentWithMime("evil.exe", "image/png"));
        // .png 声明为 text/plain → 拒绝
        assertTrue(!FileController.extensionConsistentWithMime("image.png", "text/plain"));
        // .exe 本身是危险扩展名 → 始终拒绝
        assertTrue(!FileController.extensionConsistentWithMime("malware.exe", "application/octet-stream"));
    }

    @Test
    void extensionConsistentWithMimeShouldRejectNoExtension() {
        // 无扩展名：仅允许 octet-stream
        assertTrue(FileController.extensionConsistentWithMime("data", "application/octet-stream"));
        assertTrue(!FileController.extensionConsistentWithMime("data", "image/png"));
    }

    @Test
    void uploadShouldRejectExtensionMimeMismatch() {
        var file = new MockMultipartFile("file", "evil.exe", "image/png", new byte[]{1});
        var resp = controller.upload(file, "alice", null, null);
        assertEquals(HttpStatus.BAD_REQUEST, resp.getStatusCode());
        assertEquals("extension_mime_mismatch", resp.getBody().get("error"));
    }

    @Test
    void defaultUploadMimeShouldAllowOafZip() {
        // OAF 配置包为 zip：默认白名单须放行（含 Windows 浏览器的 x-zip-compressed 变体）
        var def = AgentManagerProperties.FileConfig.DEFAULT_UPLOAD_ALLOWED_MIME;
        assertTrue(FileController.mimeAllowed("application/zip", def));
        assertTrue(FileController.mimeAllowed("application/x-zip-compressed", def));
    }

    /** 旧版 Word（.doc）标准 MIME 为 application/msword：默认白名单与扩展名交叉校验都须放行 */
    @Test
    void defaultUploadMimeShouldAllowLegacyDoc() {
        var def = AgentManagerProperties.FileConfig.DEFAULT_UPLOAD_ALLOWED_MIME;
        assertTrue(FileController.mimeAllowed("application/msword", def),
            "application/msword 应在默认白名单内");
        assertTrue(FileController.extensionConsistentWithMime("report.doc", "application/msword"),
            ".doc 扩展名应与 application/msword 一致");
        // 非标准别名保持兼容
        assertTrue(FileController.mimeAllowed("application/vnd.ms-word", def));
        assertTrue(FileController.extensionConsistentWithMime("report.doc", "application/vnd.ms-word"));
    }

    /** html/mhtml 单文件网页：默认白名单与扩展名交叉校验都须放行 */
    @Test
    void defaultUploadMimeShouldAllowHtmlAndMhtml() {
        var def = AgentManagerProperties.FileConfig.DEFAULT_UPLOAD_ALLOWED_MIME;
        assertTrue(FileController.mimeAllowed("text/html", def), "text/html 应在默认白名单内");
        assertTrue(FileController.extensionConsistentWithMime("page.html", "text/html"));
        assertTrue(FileController.extensionConsistentWithMime("page.htm", "text/html"));
        // MHTML 两个 MIME 变体（RFC 2557 注册类型 + 浏览器别名）
        assertTrue(FileController.mimeAllowed("multipart/related", def),
            "multipart/related 应在默认白名单内");
        assertTrue(FileController.mimeAllowed("application/x-mimearchive", def),
            "application/x-mimearchive 应在默认白名单内");
        assertTrue(FileController.extensionConsistentWithMime("page.mhtml", "multipart/related"));
        assertTrue(FileController.extensionConsistentWithMime("page.mht", "application/x-mimearchive"));
    }

    @Test
    void uploadShouldAcceptLegacyDoc() throws Exception {
        var file = new MockMultipartFile("file", "report.doc", "application/msword",
            new byte[] {(byte) 0xD0, (byte) 0xCF, 0x11, (byte) 0xE0});
        var resp = controller.upload(file, "alice", null, null);
        assertEquals(HttpStatus.OK, resp.getStatusCode());
        assertEquals("report.doc", resp.getBody().get("file_name"));
        assertEquals("application/msword", resp.getBody().get("mime_type"));
    }

    // ===== 外部交付物代理下载（storage_type=external，present_url 登记行）=====

    private AgentManagerProperties propsWithExternalPrefix(String prefixes) {
        var f = props.file();
        return new AgentManagerProperties(props.llm(), props.server(), props.checkpoint(),
            "/config", "", props.cleanup(), new AgentManagerProperties.FileConfig(f.uploadEnabled(),
                f.uploadMaxMb(), f.uploadMaxPending(), f.uploadAllowedMime(), f.imageMaxMb(),
                f.imageInlineTotalMb(), f.presentMaxMb(), f.downloadEnabled(), f.retentionDays(),
                f.storageType(), f.storageLocalDir(), f.storageS3Endpoint(), f.storageS3AccessKey(),
                f.storageS3SecretKey(), f.storageS3Bucket(), prefixes),
            props.sse(), props.harness());
    }

    private FileAssetStore.FileAsset externalAsset(String id, String url, String fileName) {
        return new FileAssetStore.FileAsset(id, "alice", null, null, fileName, fileName,
            "application/zip", 19, "external", url, "generated", "injected", java.time.LocalDateTime.now());
    }

    @Test
    void downloadExternalShouldProxyAllowlistedUrl() throws Exception {
        var bytes = "ZIP-BYTES-SENTINEL".getBytes(StandardCharsets.UTF_8);
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/pkg/1/download", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "application/zip");
            exchange.sendResponseHeaders(200, bytes.length);
            try (var os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
        try {
            var port = server.getAddress().getPort();
            var url = "http://127.0.0.1:" + port + "/pkg/1/download";
            var id = "550e8400-e29b-41d4-a716-446655440010";
            var c = new FileController(fileStorage, fileAssetStore, sessionUserStore,
                propsWithExternalPrefix("http://127.0.0.1:" + port));
            when(fileAssetStore.get(id)).thenReturn(java.util.Optional.of(externalAsset(id, url, "weather-agent.zip")));

            var resp = c.download(id, 0);
            assertEquals(HttpStatus.OK, resp.getStatusCode());
            assertEquals("application/zip", resp.getHeaders().getContentType().toString());
            var cd = resp.getHeaders().getFirst("Content-Disposition");
            assertTrue(cd != null && cd.contains("weather-agent.zip"), "attachment 含文件名: " + cd);
            var out = new java.io.ByteArrayOutputStream();
            resp.getBody().writeTo(out);
            org.junit.jupiter.api.Assertions.assertArrayEquals(bytes, out.toByteArray(), "代理转发上游字节");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void downloadExternalShouldRejectNonAllowlistedUrl() {
        var id = "550e8400-e29b-41d4-a716-446655440011";
        // 白名单为空（未配置 FILE_EXTERNAL_URL_PREFIXES）→ 已登记的 external 行也拒绝代理
        when(fileAssetStore.get(id)).thenReturn(java.util.Optional.of(
            externalAsset(id, "http://evil.example/pkg.zip", "a.zip")));
        assertEquals(HttpStatus.FORBIDDEN, controller.download(id, 0).getStatusCode());
    }

    @Test
    void downloadExternalShouldRejectPathTraversalUrl() throws Exception {
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        var hits = new java.util.concurrent.atomic.AtomicInteger();
        server.createContext("/", exchange -> {
            hits.incrementAndGet();
            var body = ("SECRET_BACKEND_DATA:" + exchange.getRequestURI().getRawPath()).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/zip");
            exchange.sendResponseHeaders(200, body.length);
            try (var os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.start();
        try {
            var port = server.getAddress().getPort();
            var c = new FileController(fileStorage, fileAssetStore, sessionUserStore,
                propsWithExternalPrefix("http://127.0.0.1:" + port + "/pkg"));
            for (var url : new String[]{
                    "http://127.0.0.1:" + port + "/pkg/../secret",
                    "http://127.0.0.1:" + port + "/pkg/%2e%2e/secret",
                    "http://127.0.0.1:" + port + "/pkg/1/..%2fsecret",
                    "http://127.0.0.1:" + port + "/pkg/x/a%2f../../secret"}) {
                var id = "550e8400-e29b-41d4-a716-446655440021";
                when(fileAssetStore.get(id)).thenReturn(java.util.Optional.of(externalAsset(id, url, "a.zip")));
                assertEquals(HttpStatus.FORBIDDEN, c.download(id, 0).getStatusCode(), "穿越应拒绝: " + url);
            }
            assertEquals(0, hits.get(), "白名单外目标不得发起任何上游请求");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void downloadExternalShouldRejectRedirectEscape() throws Exception {
        var escaped = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        var escapedHits = new java.util.concurrent.atomic.AtomicInteger();
        escaped.createContext("/secret", exchange -> {
            escapedHits.incrementAndGet();
            var body = "SECRET_OUTSIDE_ALLOWLIST".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (var os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        escaped.start();
        var allowlisted = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        var escapePort = escaped.getAddress().getPort();
        allowlisted.createContext("/pkg/redirect", exchange -> {
            exchange.getResponseHeaders().add("Location", "http://127.0.0.1:" + escapePort + "/secret");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        allowlisted.start();
        try {
            var port = allowlisted.getAddress().getPort();
            var id = "550e8400-e29b-41d4-a716-446655440022";
            var c = new FileController(fileStorage, fileAssetStore, sessionUserStore,
                propsWithExternalPrefix("http://127.0.0.1:" + port));
            when(fileAssetStore.get(id)).thenReturn(java.util.Optional.of(externalAsset(id,
                "http://127.0.0.1:" + port + "/pkg/redirect", "a.zip")));
            assertEquals(HttpStatus.FORBIDDEN, c.download(id, 0).getStatusCode(), "3xx 跳白名单外应拒绝");
            assertEquals(0, escapedHits.get(), "白名单外主机不得被访问");
        } finally {
            allowlisted.stop(0);
            escaped.stop(0);
        }
    }

    @Test
    void downloadExternalShouldFollowAllowlistedRedirect() throws Exception {
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/pkg/redirect", exchange -> {
            exchange.getResponseHeaders().add("Location", "/pkg/secret");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        var bytes = "ALLOWLISTED-REDIRECT-OK".getBytes(StandardCharsets.UTF_8);
        server.createContext("/pkg/secret", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "application/zip");
            exchange.sendResponseHeaders(200, bytes.length);
            try (var os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
        try {
            var port = server.getAddress().getPort();
            var id = "550e8400-e29b-41d4-a716-446655440023";
            var c = new FileController(fileStorage, fileAssetStore, sessionUserStore,
                propsWithExternalPrefix("http://127.0.0.1:" + port));
            when(fileAssetStore.get(id)).thenReturn(java.util.Optional.of(externalAsset(id,
                "http://127.0.0.1:" + port + "/pkg/redirect", "a.zip")));
            var resp = c.download(id, 0);
            assertEquals(HttpStatus.OK, resp.getStatusCode(), "白名单内相对跳转应放行");
            var out = new java.io.ByteArrayOutputStream();
            resp.getBody().writeTo(out);
            assertTrue(out.toString(StandardCharsets.UTF_8).contains("ALLOWLISTED-REDIRECT-OK"),
                "代理转发跳转目标字节");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void downloadExternalShouldReturn502OnRedirectLoop() throws Exception {
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/pkg/loop", exchange -> {
            exchange.getResponseHeaders().add("Location", "/pkg/loop");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.start();
        try {
            var port = server.getAddress().getPort();
            var id = "550e8400-e29b-41d4-a716-446655440024";
            var c = new FileController(fileStorage, fileAssetStore, sessionUserStore,
                propsWithExternalPrefix("http://127.0.0.1:" + port));
            when(fileAssetStore.get(id)).thenReturn(java.util.Optional.of(externalAsset(id,
                "http://127.0.0.1:" + port + "/pkg/loop", "a.zip")));
            assertEquals(HttpStatus.BAD_GATEWAY, c.download(id, 0).getStatusCode(), "跳转循环应收敛 502");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void downloadExternalShouldReturn502OnUpstreamError() throws Exception {
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/pkg/2/download", exchange -> {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        server.start();
        try {
            var port = server.getAddress().getPort();
            var id = "550e8400-e29b-41d4-a716-446655440012";
            var c = new FileController(fileStorage, fileAssetStore, sessionUserStore,
                propsWithExternalPrefix("http://127.0.0.1:" + port));
            when(fileAssetStore.get(id)).thenReturn(java.util.Optional.of(externalAsset(id,
                "http://127.0.0.1:" + port + "/pkg/2/download", "a.zip")));
            assertEquals(HttpStatus.BAD_GATEWAY, c.download(id, 0).getStatusCode());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void downloadShouldSupportPdfInlineWithoutCspSandboxAndByteRanges() throws Exception {
        var pdfId = "11111111-1111-1111-1111-111111111111";
        var content = "0123456789".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var asset = new FileAssetStore.FileAsset(
            pdfId, "alice", "s1", "r1", "report.pdf", "outputs/report.pdf",
            "application/pdf", content.length, "local", "generated/202612/report.pdf",
            "generated", "injected", java.time.LocalDateTime.now());
        when(fileAssetStore.get(pdfId)).thenReturn(java.util.Optional.of(asset));
        when(fileStorage.exists(asset.storageKey())).thenReturn(true);
        when(fileStorage.read(asset.storageKey()))
            .thenAnswer(inv -> new java.io.ByteArrayInputStream(content));

        var inlineResp = controller.download(pdfId, 1, null);
        assertEquals(org.springframework.http.HttpStatus.OK, inlineResp.getStatusCode());
        assertTrue(inlineResp.getHeaders().getFirst("Content-Disposition").contains("inline"));
        assertNull(inlineResp.getHeaders().getFirst("Content-Security-Policy"));
        assertEquals("bytes", inlineResp.getHeaders().getFirst("Accept-Ranges"));

        var rangeResp = controller.download(pdfId, 1, "bytes=2-5");
        assertEquals(org.springframework.http.HttpStatus.PARTIAL_CONTENT, rangeResp.getStatusCode());
        assertEquals("bytes 2-5/10", rangeResp.getHeaders().getFirst("Content-Range"));
        assertEquals(4L, rangeResp.getHeaders().getContentLength());
        var out = new java.io.ByteArrayOutputStream();
        rangeResp.getBody().writeTo(out);
        assertEquals("2345", out.toString(java.nio.charset.StandardCharsets.UTF_8));

        var badRange = controller.download(pdfId, 1, "bytes=99-120");
        assertEquals(org.springframework.http.HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE, badRange.getStatusCode());
    }

    @Test
    void downloadShouldSandboxInlineXmlAndHandleSuffixOpenAndInvalidRanges() throws Exception {
        var xmlId = "22222222-2222-2222-2222-222222222222";
        var content = "<root>hello</root>".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var asset = new FileAssetStore.FileAsset(
            xmlId, "alice", "s1", "r1", "doc.xml", "outputs/doc.xml",
            "application/xml", content.length, "local", "generated/202612/doc.xml",
            "generated", "injected", java.time.LocalDateTime.now());
        when(fileAssetStore.get(xmlId)).thenReturn(java.util.Optional.of(asset));
        when(fileStorage.exists(asset.storageKey())).thenReturn(true);
        when(fileStorage.read(asset.storageKey()))
            .thenAnswer(inv -> new java.io.ByteArrayInputStream(content));

        var xmlInline = controller.download(xmlId, 1, null);
        assertEquals(org.springframework.http.HttpStatus.OK, xmlInline.getStatusCode());
        assertEquals("sandbox", xmlInline.getHeaders().getFirst("Content-Security-Policy"));

        var suffix = controller.download(xmlId, 1, "BYTES=-7");
        assertEquals(org.springframework.http.HttpStatus.PARTIAL_CONTENT, suffix.getStatusCode());
        var out = new java.io.ByteArrayOutputStream();
        suffix.getBody().writeTo(out);
        assertEquals("</root>", out.toString(java.nio.charset.StandardCharsets.UTF_8));

        var openEnd = controller.download(xmlId, 1, "bytes=11-");
        assertEquals(org.springframework.http.HttpStatus.PARTIAL_CONTENT, openEnd.getStatusCode());
        var out2 = new java.io.ByteArrayOutputStream();
        openEnd.getBody().writeTo(out2);
        assertEquals("</root>", out2.toString(java.nio.charset.StandardCharsets.UTF_8));

        assertEquals(org.springframework.http.HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE,
            controller.download(xmlId, 1, "bytes=0-1,2-3").getStatusCode());
        assertEquals(org.springframework.http.HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE,
            controller.download(xmlId, 1, "bytes=-0").getStatusCode());
    }
}
