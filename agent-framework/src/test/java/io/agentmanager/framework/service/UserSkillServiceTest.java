package io.agentmanager.framework.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.agentmanager.framework.config.AgentManagerProperties;
import io.agentmanager.framework.model.OafConfig;
import io.agentscope.harness.agent.filesystem.remote.store.InMemoryStore;

/**
 * UserSkillService 测试：真实 InMemoryStore + 框架 RemoteFilesystem（与生产 JdbcStore 同接口），
 * 验证命名空间/key 形态、写读回环、删除先判存在再删除、sync-from-package 复制资源文件。
 */
class UserSkillServiceTest {

    private static final String AGENT = "User Skill E2E";
    private static final String USER = "u-alice";
    private static final String PKG_SKILL_MD = "---\nname: demo-a\n---\n\npackage baseline marker\n";
    private static final String USER_SKILL_MD = "---\nname: demo-a\ndescription: user skill\n---\n\n# user body\n";

    @TempDir
    Path tempDir;

    private InMemoryStore store;
    private SkillManageService skillManageService;
    private DataSource dataSource;

    @BeforeEach
    void setUp() throws IOException {
        store = new InMemoryStore();
        Files.createDirectories(tempDir.resolve("skills"));
        skillManageService = new SkillManageService(props(tempDir));
        dataSource = mock(DataSource.class);
    }

    /** 与 SkillManageServiceTest 同款：显式构造属性（configDir = 临时目录） */
    private static AgentManagerProperties props(Path configDir) {
        return new AgentManagerProperties(
            new AgentManagerProperties.LLMConfig("sk-test", "gpt-4", "https://api.openai.com/v1", "openai", 0.7, 4096, 120, true, 0, "", null),
            new AgentManagerProperties.ServerConfig("0.0.0.0", 8100),
            new AgentManagerProperties.CheckpointConfig("jdbc:mysql://localhost:3306/test", "user", "pass", "test"),
            configDir.toString(),
            "",
            new AgentManagerProperties.CleanupConfig(30, 60, 20, 30, 7),
            new AgentManagerProperties.FileConfig(true, 20, 20, "image/*,text/plain,application/zip", 5, 15, 50, true, 7, "local", "", "", "", "", "agent-files", ""),
            new AgentManagerProperties.SseConfig(20, 5, 256, 300),
            AgentManagerProperties.HarnessConfig.defaults()
        );
    }

    private UserSkillService service(String agentName) {
        return serviceWith(store, agentName);
    }

    private UserSkillService service() {
        return service(AGENT);
    }

    /** 指定 KV store 的 service（故障注入用） */
    private UserSkillService serviceWith(
            io.agentscope.harness.agent.filesystem.remote.store.BaseStore baseStore) {
        return serviceWith(baseStore, AGENT);
    }

    private UserSkillService serviceWith(
            io.agentscope.harness.agent.filesystem.remote.store.BaseStore baseStore, String agentName) {
        var ds = mock(io.agentscope.harness.agent.DistributedStore.class);
        when(ds.baseStore()).thenReturn(baseStore);
        var oafConfig = mock(OafConfig.class);
        when(oafConfig.name()).thenReturn(agentName);
        return new UserSkillService(new WorkspaceReader(ds, agentName), skillManageService, dataSource, oafConfig);
    }

    private static List<String> skillNs(String user) {
        return List.of("agents", AGENT, "users", user, "skills");
    }

    /** 在包内（L2）放置一个技能目录 */
    private void seedPackageSkill(String name, String skillMd, String scriptRel, String scriptContent)
            throws IOException {
        var dir = skillManageService.getSkillsDir().resolve(name);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("SKILL.md"), skillMd, StandardCharsets.UTF_8);
        if (scriptRel != null) {
            var script = dir.resolve(scriptRel);
            Files.createDirectories(script.getParent());
            Files.writeString(script, scriptContent, StandardCharsets.UTF_8);
        }
    }

    // ========== 命名空间 / key 形态（硬约束） ==========

    @Test
    void writeSkillShouldUseAgentScopedSkillsNamespaceAndLeadingSlashKey() {
        var outcome = service().writeSkill(USER, "demo-a", "# user override");

        assertEquals("created", outcome.action());
        assertTrue(outcome.version() > 0, "写入后应返回 KV 版本号");
        assertNotNull(store.get(skillNs(USER), "/demo-a/SKILL.md"), "must be agents/{agent}/users/{uid}/skills + /{name}/SKILL.md");
        assertNull(store.get(skillNs(USER), "demo-a/SKILL.md"), "key 不带前导斜杠即 SDK 读不到");
        assertNull(store.get(List.of(USER), "/demo-a/SKILL.md"), "不得写进裸 userId 命名空间");
    }

    // ========== 写读回环 ==========

    @Test
    void writeThenReadShouldReturnUserOverrideAndBumpVersion() {
        var svc = service();

        var created = svc.writeSkill(USER, "demo-a", "v1-content");
        var read1 = svc.readSkill(USER, "demo-a", null).orElseThrow();
        assertEquals("v1-content", read1.content());
        assertEquals("user", read1.source());
        assertTrue(read1.hasUserOverride());
        assertEquals(created.version(), read1.version());
        assertEquals(List.of("SKILL.md"), read1.files());
        assertTrue(read1.userOverrideExists());

        var updated = svc.writeSkill(USER, "demo-a", "v2-content");
        assertEquals("updated", updated.action());
        assertTrue(updated.version() > created.version(), "覆盖写入版本号应自增");
        assertEquals("v2-content", svc.readSkill(USER, "demo-a", null).orElseThrow().content());
    }

    /**
     * L4 优先于包内基线：同一技能同时有 L4 覆盖与包内基线时必须返回 L4
     * （判定写反会让所有既有用例照过，故需要“两层同时存在”的输入）。
     */
    @Test
    void readSkillShouldPreferUserOverrideOverPackageBaseline() throws IOException {
        seedPackageSkill("demo-a", PKG_SKILL_MD, "scripts/hello.sh", "echo hi");
        var svc = service();
        svc.writeSkill(USER, "demo-a", "# user override wins");

        var view = svc.readSkill(USER, "demo-a", null).orElseThrow();

        assertEquals("# user override wins", view.content(), "L4 必须覆盖包内基线");
        assertEquals("user", view.source());
        assertTrue(view.hasUserOverride());
        // 个人覆盖只有 SKILL.md：请求包内才有的资源文件 → 回落包内层，但 files 与 source 同源
        var resource = svc.readSkill(USER, "demo-a", "scripts/hello.sh").orElseThrow();
        assertEquals("echo hi", resource.content());
        assertEquals("package", resource.source());
        assertFalse(resource.hasUserOverride(), "内容来自包内层 → hasUserOverride=false");
        assertEquals(0L, resource.version(), "包内层无 KV 版本号");
        assertEquals(List.of("SKILL.md", "scripts/hello.sh"), resource.files(),
            "files 必须与 source 同源（包内清单），不能给 L4 文件表");
        assertTrue(resource.userOverrideExists(), "该用户仍有个人覆盖，仅此文件来自包内");
    }

    @Test
    void writeSkillShouldRejectEmptyAndOversizedContent() {
        var svc = service();

        assertThrows(IllegalArgumentException.class, () -> svc.writeSkill(USER, "demo-a", "   "));
        assertThrows(IllegalArgumentException.class, () -> svc.writeSkill(USER, "demo-a", null));
        var oversized = "x".repeat(UserSkillService.MAX_CONTENT_BYTES + 1);
        assertThrows(UserSkillService.ContentTooLargeException.class,
            () -> svc.writeSkill(USER, "demo-a", oversized));
        // 恰好达到上限允许
        assertEquals("created",
            svc.writeSkill(USER, "demo-a", "y".repeat(UserSkillService.MAX_CONTENT_BYTES)).action());
    }

    @Test
    void writeSkillShouldFailExplicitlyWhenStoreUnavailable() {
        // 注意：不能 mock DistributedStore.baseStore() 抛异常——WorkspaceReader 构造期就取
        // baseStore，异常会落在构造器而不是被测方法上；此处让 store 本身不可用。
        var ds = mock(io.agentscope.harness.agent.DistributedStore.class);
        when(ds.baseStore()).thenReturn(new UnavailableBaseStore());
        var svc = new UserSkillService(new WorkspaceReader(ds, AGENT), skillManageService, dataSource,
            oafConfig(AGENT));

        // 写失败必须显式抛错（不能静默返回成功）
        assertThrows(IllegalStateException.class, () -> svc.writeSkill(USER, "demo-a", "content"));
    }

    // ========== 列表 / 包内基线 ==========

    @Test
    void listSkillsShouldReportFilesBytesAndPackageBaseline() throws IOException {
        seedPackageSkill("demo-a", PKG_SKILL_MD, "scripts/hello.sh", "echo hi");
        var svc = service();
        svc.writeSkill(USER, "demo-a", "override-a");
        svc.writeSkill(USER, "demo-b", "override-b");

        var skills = svc.listSkills(USER);

        assertEquals(List.of("demo-a", "demo-b"), skills.stream().map(UserSkillService.UserSkillSummary::name).toList());
        var demoA = skills.get(0);
        assertEquals(List.of("SKILL.md"), demoA.files());
        assertTrue(demoA.bytes() > 0, "bytes 应为内容字节数");
        assertTrue(demoA.hasPackageBaseline(), "包内同名技能存在 → 删除后回落基线");
        assertFalse(skills.get(1).hasPackageBaseline(), "包内无 demo-b → 无基线");
        // 管理面写入过 → 带写侧栅栏（沙箱回写会跳过同名技能），列表必须暴露该状态
        assertTrue(demoA.adminOverride());
    }

    @Test
    void listSkillsShouldReturnEmptyForNewUser() {
        assertTrue(service().listSkills("brand-new-user").isEmpty(), "空命名空间不得抛错");
    }

    @Test
    void listSkillsShouldExposeDescriptionAndEnabledState() {
        var svc = service();
        svc.writeSkill(USER, "demo-a", USER_SKILL_MD);

        var s = svc.listSkills(USER).get(0);
        assertEquals("user skill", s.description(), "应解析 SKILL.md frontmatter description");
        assertTrue(s.enabled(), "新建默认启用");
    }

    @Test
    void toggleSkillShouldFlipAndPersistEnabledState() {
        var svc = service();
        svc.writeSkill(USER, "demo-a", USER_SKILL_MD);
        assertTrue(svc.listSkills(USER).get(0).enabled());

        assertFalse(svc.toggleSkill(USER, "demo-a"), "首次切换 → 禁用");
        assertFalse(svc.listSkills(USER).get(0).enabled());
        // KV 持久化：新实例（新 WorkspaceReader）读到禁用态
        assertFalse(service().listSkills(USER).get(0).enabled());
        assertTrue(service().isSkillDisabled(USER, "demo-a"));

        assertTrue(svc.toggleSkill(USER, "demo-a"), "再次切换 → 启用");
        assertTrue(svc.listSkills(USER).get(0).enabled());
    }

    @Test
    void toggleSkillShouldRejectSkillWithoutUserOverride() {
        var e = assertThrows(IllegalArgumentException.class,
            () -> service().toggleSkill(USER, "ghost"));
        assertTrue(e.getMessage().contains("ghost"), e.getMessage());
    }

    @Test
    void listSkillsShouldExposeUpdatedAtFromKvTimestamps() throws Exception {
        var svc = service();
        svc.writeSkill(USER, "demo-a", USER_SKILL_MD);

        var conn = mock(Connection.class);
        var ps = mock(PreparedStatement.class);
        var rs = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);
        var seq = new java.util.concurrent.atomic.AtomicInteger(0);
        when(rs.next()).thenAnswer(inv -> seq.getAndIncrement() < 2);
        when(rs.getString("item_key"))
            .thenReturn("/demo-a/scripts/a.sh", "/demo-a/SKILL.md");
        when(rs.getLong("updated_at"))
            .thenReturn(1_700_000_000_000L, 1_730_000_000_000L); // 2023-11-14, 2024-10-27

        var s = svc.listSkills(USER).get(0);
        assertTrue(s.updatedAt().startsWith("2024"), "更新时间取最晚 updated_at: " + s.updatedAt());
    }

    @Test
    void markerKeysMustNotCountIntoSkillUpdatedAt() throws Exception {
        // oa-1110-repro-fixes-design §2.5：启停/删除/加栅栏等纯标记写入
        // （/{name}/.disabled、.deleted、.admin-override）不得计入内容 updatedAt——
        // 否则 toggle 会"刷新"更新时间（复现报告 #25 口径缺陷）
        var svc = service();
        svc.writeSkill(USER, "demo-a", USER_SKILL_MD);

        var conn = mock(Connection.class);
        var ps = mock(PreparedStatement.class);
        var rs = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);
        var seq = new java.util.concurrent.atomic.AtomicInteger(0);
        when(rs.next()).thenAnswer(inv -> seq.getAndIncrement() < 4);
        when(rs.getString("item_key")).thenReturn(
            "/demo-a/SKILL.md",              // 内容写入：2024-10-27（应作为 updatedAt）
            "/demo-a/.disabled",             // 启停标记：更晚，但不得计入
            "/demo-a/.deleted",              // 删除标记
            "/demo-a/scripts/.admin-override"); // 资源目录内标记
        when(rs.getLong("updated_at"))
            .thenReturn(1_730_000_000_000L, 1_800_000_000_000L, 1_810_000_000_000L, 1_820_000_000_000L);

        var s = svc.listSkills(USER).get(0);
        assertEquals(new java.sql.Timestamp(1_730_000_000_000L).toString(), s.updatedAt(),
            "标记键不得计入 updatedAt，内容键时间应胜出：" + s.updatedAt());
    }

    @Test
    void readSkillShouldFallBackToPackageBaseline() throws IOException {
        seedPackageSkill("demo-a", PKG_SKILL_MD, null, null);

        var view = service().readSkill(USER, "demo-a", null).orElseThrow();

        assertEquals("package", view.source());
        assertFalse(view.hasUserOverride());
        assertEquals(PKG_SKILL_MD, view.content());
        assertEquals(0L, view.version(), "基线无 KV 版本号");
        assertEquals(List.of("SKILL.md"), view.files());
        assertFalse(view.userOverrideExists(), "无个人覆盖 → false");
    }

    @Test
    void readSkillShouldReturnEmptyWhenNeitherSideExists() {
        assertTrue(service().readSkill(USER, "ghost", null).isEmpty());
    }

    @Test
    void readSkillShouldReadResourceFileFromPackageBaseline() throws IOException {
        seedPackageSkill("demo-a", PKG_SKILL_MD, "scripts/hello.sh", "echo from-package");

        var view = service().readSkill(USER, "demo-a", "scripts/hello.sh").orElseThrow();

        assertEquals("echo from-package", view.content());
        assertEquals("package", view.source());
    }

    // ========== 删除（回落语义） ==========

    @Test
    void deleteSkillShouldRemoveAllFilesThenFallBackToBaseline() throws IOException {
        seedPackageSkill("demo-a", PKG_SKILL_MD, "scripts/hello.sh", "echo hi");
        var svc = service();
        svc.syncFromPackage(USER, "demo-a"); // 个人版本 = 包内副本 + 资源文件

        // 改写成有区分度的个人版本
        svc.writeSkill(USER, "demo-a", "user override marker");

        var deleted = svc.deleteSkill(USER, "demo-a").orElseThrow();

        assertEquals(2, deleted, "SKILL.md + scripts/hello.sh 两行都删");
        assertNull(store.get(skillNs(USER), "/demo-a/SKILL.md"));
        assertNull(store.get(skillNs(USER), "/demo-a/scripts/hello.sh"));
        assertTrue(svc.listSkills(USER).isEmpty());
        // 回落包内基线
        var view = svc.readSkill(USER, "demo-a", null).orElseThrow();
        assertEquals("package", view.source());
        assertEquals(PKG_SKILL_MD, view.content());
        // 该用户已无个人覆盖 → 二次删除 404 语义
        assertTrue(svc.deleteSkill(USER, "demo-a").isEmpty());
    }

    /**
     * 删除写删除标记（tombstone）：沙箱回写（syncBack）据此跳过同名技能，
     * 否则同代容器内副本会在下次 call 结束时把覆盖写回（删除被静默还原）；
     * 重新写入/下发则清除标记。
     */
    @Test
    void deleteSkillShouldLeaveTombstoneUntilRecreated() {
        var svc = service();
        svc.writeSkill(USER, "demo-a", "# a");

        assertEquals(1, svc.deleteSkill(USER, "demo-a").orElseThrow());
        assertNotNull(store.get(skillNs(USER), "/demo-a/.deleted"), "删除后必须留删除标记");
        assertTrue(svc.listSkills(USER).isEmpty(), "只剩标记的目录不算技能");

        svc.writeSkill(USER, "demo-a", "# recreated");
        assertNull(store.get(skillNs(USER), "/demo-a/.deleted"), "重新创建必须清除删除标记");
    }

    /**
     * 写入写管理面栅栏（admin-override）：沙箱回写据此跳过同名技能——否则同代容器内旧副本
     * 会在下一次 call 结束时把管理面写入改回容器版本（DELETE 有 tombstone 防护，PUT 此前没有
     * 对称防护）。删除该技能时栅栏一并清除（此后由删除标记接管）。
     */
    @Test
    void writeSkillShouldMarkAdminOverrideAndDeleteShouldClearIt() {
        var svc = service();

        svc.writeSkill(USER, "demo-a", "# admin content");
        assertNotNull(store.get(skillNs(USER), "/demo-a/.admin-override"),
            "管理面写入后必须留写侧栅栏（回写侧据此跳过该技能）");
        assertTrue(svc.listSkills(USER).get(0).adminOverride(), "列表必须暴露栅栏状态");
        // 栅栏值是写入时间戳（供现场核对，不参与判定）
        var fence = store.get(skillNs(USER), "/demo-a/.admin-override").value().get("content");
        assertTrue(Long.parseLong(String.valueOf(fence)) > 0, "栅栏值应为毫秒时间戳: " + fence);

        assertEquals(1, svc.deleteSkill(USER, "demo-a").orElseThrow());
        assertNull(store.get(skillNs(USER), "/demo-a/.admin-override"), "删除必须清除写侧栅栏");
    }

    /** 从包内下发同样要置写侧栅栏（下发是管理面写入的另一种形态） */
    @Test
    void syncFromPackageShouldMarkAdminOverride() throws IOException {
        seedPackageSkill("demo-a", PKG_SKILL_MD, null, null);

        service().syncFromPackage(USER, "demo-a").orElseThrow();

        assertNotNull(store.get(skillNs(USER), "/demo-a/.admin-override"), "下发后必须留写侧栅栏");
    }

    /**
     * 删除标记可见性：删除后技能已不在 L4 列表（只剩元数据键），必须由 listTombstones 单独暴露，
     * 否则运维看不到「已删除但标记仍在」——该用户在同代容器内重建同名技能会被回写侧一直跳过。
     */
    @Test
    void listTombstonesShouldExposeDeletedSkillUntilRecreated() {
        var svc = service();
        svc.writeSkill(USER, "demo-a", "# a");
        svc.writeSkill(USER, "demo-b", "# b");
        assertTrue(svc.listTombstones(USER).isEmpty(), "未删除时无标记");

        svc.deleteSkill(USER, "demo-a").orElseThrow();

        var tombstones = svc.listTombstones(USER);
        assertEquals(1, tombstones.size());
        assertEquals("demo-a", tombstones.get(0).name());
        assertFalse(tombstones.get(0).deletedAt().isBlank(), "标记时间应可读（现场核对用）");
        assertEquals(1, svc.listSkills(USER).size(), "只有 demo-b 仍在 L4 列表里");

        // 管理面重新写入 → 清除标记，恢复落库
        svc.writeSkill(USER, "demo-a", "# recreated");
        assertTrue(svc.listTombstones(USER).isEmpty(), "重新写入必须清除删除标记");
    }

    // ========== sync-from-package ==========

    @Test
    void syncFromPackageShouldCopySkillMdAndResourcesVerbatim() throws IOException {
        seedPackageSkill("demo-a", PKG_SKILL_MD, "scripts/hello.sh", "echo hi");

        var outcome = service().syncFromPackage(USER, "demo-a").orElseThrow();

        assertEquals(List.of("SKILL.md", "scripts/hello.sh"), outcome.files());
        assertTrue(outcome.skipped().isEmpty());
        // SKILL.md 原样落库（不重新序列化 frontmatter）
        assertEquals(PKG_SKILL_MD, store.get(skillNs(USER), "/demo-a/SKILL.md")
            .value().get("content"));
        assertEquals("echo hi", store.get(skillNs(USER), "/demo-a/scripts/hello.sh")
            .value().get("content"));
    }

    /**
     * 以包内清单为准的全量替换：包内已不存在的旧文件必须差集清理，
     * 否则换版后个人版本 ≠ 包内目录（旧 scripts 仍被 L4 覆盖、对该用户会话可见），接口却报成功。
     */
    @Test
    void syncFromPackageShouldRemoveFilesNoLongerInPackage() throws IOException {
        seedPackageSkill("demo-a", PKG_SKILL_MD, "scripts/hello.sh", "echo hi");
        var svc = service();
        svc.syncFromPackage(USER, "demo-a");
        assertNotNull(store.get(skillNs(USER), "/demo-a/scripts/hello.sh"));

        // 包内换版：删掉 scripts/hello.sh，改为 scripts/bye.sh
        Files.delete(skillManageService.getSkillsDir().resolve("demo-a/scripts/hello.sh"));
        Files.writeString(skillManageService.getSkillsDir().resolve("demo-a/scripts/bye.sh"),
            "echo bye", StandardCharsets.UTF_8);

        var outcome = svc.syncFromPackage(USER, "demo-a").orElseThrow();

        assertEquals(List.of("SKILL.md", "scripts/bye.sh"), outcome.files());
        assertNull(store.get(skillNs(USER), "/demo-a/scripts/hello.sh"), "包内已删除的旧文件必须清理");
        assertNotNull(store.get(skillNs(USER), "/demo-a/scripts/bye.sh"));
        assertEquals(List.of("SKILL.md", "scripts/bye.sh"),
            svc.listSkills(USER).get(0).files(), "个人目录与包内目录严格一致");
    }

    /**
     * 二进制显式跳过（不静默替换成 U+FFFD），GBK 文本自动转码：KV 只存字符串，
     * 静默替换等于下发即损坏数据，但 GBK 文本（用户分不清编码）应当转码而非丢弃。
     */
    @Test
    void syncFromPackageShouldSkipBinaryFilesAndTranscodeGbkText() throws IOException {
        seedPackageSkill("demo-a", PKG_SKILL_MD, "scripts/hello.sh", "echo hi");
        var dir = skillManageService.getSkillsDir().resolve("demo-a");
        // PNG 头（含 0x89 等非 UTF-8 字节）与 GBK 编码的中文脚本文本
        Files.write(dir.resolve("logo.png"), new byte[] {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A,
            (byte) 0xFF, (byte) 0xFE, 0x00});
        Files.write(dir.resolve("gbk.sh"), "echo 中文\n".getBytes(java.nio.charset.Charset.forName("GBK")));

        var outcome = service().syncFromPackage(USER, "demo-a").orElseThrow();

        // files() 顺序 = 相对路径字典序（Files.walk 显式排序；readdir 原始序跨文件系统不可依赖）
        assertEquals(List.of("SKILL.md", "gbk.sh", "scripts/hello.sh"), outcome.files());
        assertEquals(List.of("logo.png"), outcome.skipped(), "二进制必须显式列入跳过清单");
        assertNull(store.get(skillNs(USER), "/demo-a/logo.png"), "二进制不得静默损坏后落库");
        assertEquals("echo 中文\n", store.get(skillNs(USER), "/demo-a/gbk.sh").value().get("content"),
            "GBK 文本应转码为 UTF-8 落库，而不是丢弃");

        // 主文件本身非 UTF-8 → 明确报错（不能留半份个人版本）
        var broken = skillManageService.getSkillsDir().resolve("broken-md");
        Files.createDirectories(broken);
        Files.write(broken.resolve("SKILL.md"), new byte[] {(byte) 0xFF, (byte) 0xFE, (byte) 0xFD});
        var e = assertThrows(IllegalArgumentException.class, () -> service().syncFromPackage(USER, "broken-md"));
        assertTrue(e.getMessage().contains("SKILL.md"), "应说明缺主文件: " + e.getMessage());
        assertNull(store.get(skillNs(USER), "/broken-md/SKILL.md"));
    }

    /**
     * 下发中途写失败必须回滚：不能留“有 SKILL.md 缺资源”的半份覆盖（改前是半份覆盖 + 500 无补偿）。
     * 已有旧覆盖时回滚要恢复旧内容，本次新建的键则删掉。
     */
    @Test
    void syncFromPackageShouldRollBackWhenResourceWriteFails() throws IOException {
        seedPackageSkill("demo-a", PKG_SKILL_MD, "scripts/hello.sh", "echo hi");
        // 资源文件写入一律失败（SKILL.md 正常），做出“主文件写成、资源文件写失败”的失败形态
        var failing = new KeyFailingStore("/scripts/");
        var svc = serviceWith(failing);

        assertThrows(IllegalStateException.class, () -> svc.syncFromPackage(USER, "demo-a"));

        assertNull(failing.get(skillNs(USER), "/demo-a/SKILL.md"), "本次新建的键必须回滚删掉");
        assertNull(failing.get(skillNs(USER), "/demo-a/scripts/hello.sh"));
    }

    /** 已有旧覆盖：回滚必须恢复旧内容（而不是删掉或留下半份新内容） */
    @Test
    void syncFromPackageShouldRestorePreviousOverrideWhenResourceWriteFails() throws IOException {
        seedPackageSkill("demo-a", PKG_SKILL_MD, "scripts/hello.sh", "echo hi");
        var failing = new KeyFailingStore("/scripts/");
        var svc = serviceWith(failing);
        svc.writeSkill(USER, "demo-a", "old override"); // 预置旧覆盖（SKILL.md 写入不由故障键拦截）

        assertThrows(IllegalStateException.class, () -> svc.syncFromPackage(USER, "demo-a"));

        assertEquals("old override", svc.readSkill(USER, "demo-a", null).orElseThrow().content(),
            "回滚必须恢复旧覆盖内容");
        assertNull(failing.get(skillNs(USER), "/demo-a/scripts/hello.sh"), "失败的资源文件不得残留");
    }

    /** 技能名 + 相对路径的组合长度超 KV key 上限（VARCHAR(255)）必须在入口 400，而不是落到 KV 写入 500 */
    @Test
    void syncFromPackageShouldRejectOverlongCombinedKey() throws IOException {
        var longName = "n".repeat(120);
        var longRel = "scripts/" + "x".repeat(200) + ".sh"; // 120 + 208 > 253
        var dir = skillManageService.getSkillsDir().resolve(longName);
        Files.createDirectories(dir.resolve("scripts"));
        Files.writeString(dir.resolve("SKILL.md"), PKG_SKILL_MD, StandardCharsets.UTF_8);
        Files.writeString(dir.resolve(longRel), "echo hi", StandardCharsets.UTF_8);

        var e = assertThrows(IllegalArgumentException.class,
            () -> service().syncFromPackage(USER, longName));
        assertTrue(e.getMessage().contains(String.valueOf(UserSkillService.MAX_SKILL_KEY_LENGTH)),
            "应说明组合长度超限: " + e.getMessage());
        assertFalse(UserSkillService.isValidSkillIdentity(longName, longRel));
        assertTrue(UserSkillService.isValidSkillIdentity("demo-a", "scripts/hello.sh"));
    }

    @Test
    void syncFromPackageShouldReturnEmptyWhenSourceMissing() {
        assertTrue(service().syncFromPackage(USER, "ghost").isEmpty(), "包内无此技能 → 404 语义");
    }

    @Test
    void syncFromPackageShouldRejectSkillWithoutSkillMd() throws IOException {
        var dir = skillManageService.getSkillsDir().resolve("broken");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("notes.txt"), "no skill md", StandardCharsets.UTF_8);

        assertThrows(IllegalArgumentException.class, () -> service().syncFromPackage(USER, "broken"));
    }

    @Test
    void syncFromPackageShouldSkipMetadataFilesAndRejectOversizedFile() throws IOException {
        seedPackageSkill("demo-a", PKG_SKILL_MD, "scripts/hello.sh", "echo hi");
        // 元数据（.skill-states.json / _drafts）不参与下发
        Files.writeString(skillManageService.getSkillsDir().resolve("demo-a/.skill-states.json"),
            "{\"demo-a\":{\"enabled\":true}}", StandardCharsets.UTF_8);
        var drafts = skillManageService.getSkillsDir().resolve("demo-a/_drafts");
        Files.createDirectories(drafts);
        Files.writeString(drafts.resolve("draft.md"), "draft", StandardCharsets.UTF_8);

        var outcome = service().syncFromPackage(USER, "demo-a").orElseThrow();

        assertEquals(List.of("SKILL.md", "scripts/hello.sh"), outcome.files());
        assertNull(store.get(skillNs(USER), "/demo-a/.skill-states.json"), "元数据文件不得落 KV");

        // 单文件超限 → 413 语义（不允许半份写入）
        var big = skillManageService.getSkillsDir().resolve("demo-b");
        Files.createDirectories(big);
        Files.writeString(big.resolve("SKILL.md"), PKG_SKILL_MD, StandardCharsets.UTF_8);
        Files.writeString(big.resolve("big.txt"), "x".repeat(UserSkillService.MAX_CONTENT_BYTES + 1),
            StandardCharsets.UTF_8);
        assertThrows(UserSkillService.ContentTooLargeException.class,
            () -> service().syncFromPackage("u-big", "demo-b"));
        assertNull(store.get(skillNs("u-big"), "/demo-b/SKILL.md"), "超限必须整体失败，不留半份覆盖");
    }

    @Test
    void syncFromPackageShouldRejectTooManyFiles() throws IOException {
        var dir = skillManageService.getSkillsDir().resolve("many");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("SKILL.md"), PKG_SKILL_MD, StandardCharsets.UTF_8);
        for (var i = 0; i <= UserSkillService.MAX_SYNC_FILES; i++) {
            Files.writeString(dir.resolve("f" + i + ".txt"), "x", StandardCharsets.UTF_8);
        }

        var e = assertThrows(IllegalArgumentException.class,
            () -> service().syncFromPackage(USER, "many"));
        assertTrue(e.getMessage().contains("文件数"), "文件数超限应给出明确原因: " + e.getMessage());
    }

    @Test
    void syncFromPackageShouldRejectSkillExceedingTotalBytes() throws IOException {
        // 单文件均合法（恰好上限），但累计超过单技能总字节上限 → 413 语义、不留半份
        var dir = skillManageService.getSkillsDir().resolve("huge");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("SKILL.md"), PKG_SKILL_MD, StandardCharsets.UTF_8);
        var chunk = "x".repeat(UserSkillService.MAX_CONTENT_BYTES);
        var filesNeeded = (int) (UserSkillService.MAX_SKILL_TOTAL_BYTES
            / UserSkillService.MAX_CONTENT_BYTES) + 1;
        for (var i = 0; i < filesNeeded; i++) {
            Files.writeString(dir.resolve("f" + i + ".txt"), chunk, StandardCharsets.UTF_8);
        }

        var e = assertThrows(UserSkillService.ContentTooLargeException.class,
            () -> service().syncFromPackage(USER, "huge"));
        assertTrue(e.getMessage().contains("总大小"), "总大小超限应给出明确原因: " + e.getMessage());
        assertNull(store.get(skillNs(USER), "/huge/SKILL.md"), "超限必须整体失败，不留半份覆盖");
    }

    /**
     * 资源文件（图片等二进制）不参与单文件大小校验：超大图片跳过并列入 skipped，不再让整个技能
     * 413；技能总大小仍受 {@link UserSkillService#MAX_SKILL_TOTAL_BYTES} 约束。
     */
    @Test
    void syncFromPackageShouldSkipOversizedBinaryInsteadOfRejecting() throws IOException {
        seedPackageSkill("demo-big-asset", PKG_SKILL_MD, null, null);
        var dir = skillManageService.getSkillsDir().resolve("demo-big-asset");
        Files.createDirectories(dir.resolve("assets"));
        var binary = new byte[UserSkillService.MAX_CONTENT_BYTES + 1024];
        binary[0] = (byte) 0x89;
        binary[1] = 'P';
        binary[2] = 'N';
        binary[3] = 'G';
        Files.write(dir.resolve("assets/logo.png"), binary);

        var outcome = service().syncFromPackage(USER, "demo-big-asset").orElseThrow();

        assertEquals(List.of("SKILL.md"), outcome.files());
        assertEquals(List.of("assets/logo.png"), outcome.skipped(), "超大二进制只跳过，不做单文件 413");
        assertEquals(PKG_SKILL_MD,
            store.get(skillNs(USER), "/demo-big-asset/SKILL.md").value().get("content"));
    }

    // ========== zip 上传（个人技能 L4） ==========

    /** 扁平 zip（根目录含 SKILL.md）：解析 frontmatter name、落库 SKILL.md + 资源文件 */
    @Test
    void uploadZipShouldMaterializeAllFiles() throws IOException {
        var zip = zipText(WorkspaceReader.SKILL_FILE, USER_SKILL_MD, "scripts/hello.sh", "echo hi");

        var outcome = service().uploadSkillZip(USER, bais(zip), "demo-a.zip");

        assertEquals("demo-a", outcome.name());
        assertEquals("created", outcome.action());
        assertEquals(List.of("SKILL.md", "scripts/hello.sh"), outcome.files());
        assertTrue(outcome.version() > 0, "上传后应返回 KV 版本号");
        assertEquals(USER_SKILL_MD, store.get(skillNs(USER), "/demo-a/SKILL.md").value().get("content"));
        assertEquals("echo hi", store.get(skillNs(USER), "/demo-a/scripts/hello.sh").value().get("content"));
    }

    /** 包裹 zip（一层子目录含 SKILL.md）取 frontmatter name；无 name 时回落 zip 文件名（去扩展名） */
    @Test
    void uploadZipShouldSupportWrappedLayoutAndFallbackToZipFileName() throws IOException {
        var wrapped = zipText("wrap/" + WorkspaceReader.SKILL_FILE, "---\nname: demo-b\n---\n",
            "wrap/scripts/x.sh", "echo x");
        assertEquals("demo-b", service().uploadSkillZip(USER, bais(wrapped), "ignored.zip").name());

        var flatNoName = zipText(WorkspaceReader.SKILL_FILE, "---\ntitle: no name field\n---\n");
        assertEquals("my-skill",
            service().uploadSkillZip(USER, bais(flatNoName), "my-skill.zip").name());
    }

    /** 多层包裹（用户对整个文件夹压缩，zip 内含多级父目录）：仍能定位 SKILL.md 并物化资源 */
    @Test
    void uploadZipShouldSupportMultiLevelWrappedLayout() throws IOException {
        var wrapped = zipText("outer/inner/" + WorkspaceReader.SKILL_FILE, USER_SKILL_MD,
            "outer/inner/scripts/run.sh", "echo run");

        var outcome = service().uploadSkillZip(USER, bais(wrapped), "ignored.zip");

        assertEquals("demo-a", outcome.name());
        assertEquals(List.of("SKILL.md", "scripts/run.sh"), outcome.files());
        assertEquals(USER_SKILL_MD, store.get(skillNs(USER), "/demo-a/SKILL.md").value().get("content"));
        assertEquals("echo run", store.get(skillNs(USER), "/demo-a/scripts/run.sh").value().get("content"));
        // 相对路径以技能根（inner）为基准，不含包裹层前缀
        assertNull(store.get(skillNs(USER), "/demo-a/outer/inner/SKILL.md"));
    }

    /** 定位取最浅：技能根含 SKILL.md、其子目录也有示例 SKILL.md 时，取技能根而非深层示例 */
    @Test
    void uploadZipShouldPreferShallowestSkillRoot() throws IOException {
        var zip = zipText(WorkspaceReader.SKILL_FILE, USER_SKILL_MD,
            "examples/demo/SKILL.md", "---\nname: demo-a\n---\nexample");

        var outcome = service().uploadSkillZip(USER, bais(zip), "demo-a.zip");

        assertEquals("demo-a", outcome.name());
        assertEquals(USER_SKILL_MD, store.get(skillNs(USER), "/demo-a/SKILL.md").value().get("content"),
            "应取技能根的 SKILL.md，而非 examples 下的示例");
    }

    /**
     * GBK 条目名（Windows 自带压缩/旧版 WinRAR 的中文文件名，无 UTF-8 标志）：
     * 首轮 UTF-8 解码失败后整包回退 GBK，文件名/目录名按 GBK 正确落库。
     */
    @Test
    void uploadZipShouldSupportGbkEntryNames() throws IOException {
        var baos = new java.io.ByteArrayOutputStream();
        try (var zos = new java.util.zip.ZipOutputStream(baos, java.nio.charset.Charset.forName("GBK"))) {
            zos.putNextEntry(new java.util.zip.ZipEntry("技能/SKILL.md"));
            zos.write(USER_SKILL_MD.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            zos.putNextEntry(new java.util.zip.ZipEntry("技能/scripts/说明.txt"));
            zos.write("GBK 内容".getBytes(java.nio.charset.Charset.forName("GBK")));
            zos.closeEntry();
        }

        var outcome = service().uploadSkillZip(USER, bais(baos.toByteArray()), "demo-a.zip");

        assertEquals("demo-a", outcome.name());
        assertEquals(List.of("SKILL.md", "scripts/说明.txt"), outcome.files());
        assertEquals("GBK 内容", store.get(skillNs(USER), "/demo-a/scripts/说明.txt").value().get("content"),
            "GBK 文本资源应自动转码为 UTF-8 落库");
    }

    /**
     * 条目名既非 UTF-8 也非 GBK（0xFF 在两种编码下都是非法字节）：仍须转成
     * 用户看得懂的中文提示，透传 JDK 原文（malformed input off ...）没有可操作性。
     */
    @Test
    void uploadZipShouldReportFriendlyMessageForUndecodableEntryName() {
        var badName = new byte[] {(byte) 0xFF, '/', 'S', 'K', 'I', 'L', 'L', '.', 'm', 'd'};
        var zip = zipWithRawEntryName(badName, USER_SKILL_MD.getBytes(StandardCharsets.UTF_8));

        var e = assertThrows(IllegalArgumentException.class,
            () -> service().uploadSkillZip(USER, bais(zip), "demo-a.zip"));

        assertTrue(e.getMessage().contains("UTF-8") && e.getMessage().contains("GBK"),
            "应说明两种编码均不支持: " + e.getMessage());
        assertFalse(e.getMessage().contains("malformed input"),
            "不应把 JDK 原始消息透给用户: " + e.getMessage());
    }

    /** 同名覆盖 = 全量替换：旧版本多余的资源文件必须差集清理，action=updated */
    @Test
    void uploadZipShouldOverwriteAndRemoveStaleFiles() throws IOException {
        var svc = service();
        svc.uploadSkillZip(USER, bais(zipText(WorkspaceReader.SKILL_FILE, USER_SKILL_MD,
            "scripts/hello.sh", "echo hi")), "demo-a.zip");
        assertNotNull(store.get(skillNs(USER), "/demo-a/scripts/hello.sh"));

        var outcome = svc.uploadSkillZip(USER, bais(zipText(WorkspaceReader.SKILL_FILE, USER_SKILL_MD,
            "scripts/bye.sh", "echo bye")), "demo-a.zip");

        assertEquals("updated", outcome.action());
        assertEquals(List.of("SKILL.md", "scripts/bye.sh"), outcome.files());
        assertNull(store.get(skillNs(USER), "/demo-a/scripts/hello.sh"), "旧版本多余文件必须清理");
        assertNotNull(store.get(skillNs(USER), "/demo-a/scripts/bye.sh"));
    }

    /**
     * 含图片/二进制文件 → 不再拒绝整个包：非文本文件跳过并列入 skipped，
     * SKILL.md 与文本资源照常落库（KV 只存字符串，图片无法入 KV 但也不该拖垮整包）。
     */
    @Test
    void uploadZipShouldSkipBinaryFileAndKeepTextFiles() throws IOException {
        var entries = new java.util.LinkedHashMap<String, byte[]>();
        entries.put(WorkspaceReader.SKILL_FILE, USER_SKILL_MD.getBytes(StandardCharsets.UTF_8));
        entries.put("scripts/run.sh", "echo hi".getBytes(StandardCharsets.UTF_8));
        entries.put("assets/logo.png",
            new byte[] {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, (byte) 0xFF});
        var zip = zipBytes(entries);

        var outcome = service().uploadSkillZip(USER, bais(zip), "demo-a.zip");

        assertEquals(2, outcome.files().size());
        assertTrue(outcome.files().containsAll(List.of("SKILL.md", "scripts/run.sh")), outcome.files().toString());
        assertEquals(List.of("assets/logo.png"), outcome.skipped(), "图片必须显式列入 skipped");
        assertEquals(USER_SKILL_MD, store.get(skillNs(USER), "/demo-a/SKILL.md").value().get("content"));
        assertEquals("echo hi", store.get(skillNs(USER), "/demo-a/scripts/run.sh").value().get("content"));
        assertNull(store.get(skillNs(USER), "/demo-a/assets/logo.png"), "二进制不得以损坏文本形式落库");
    }

    /** 资源文件不参与单文件大小校验：zip 内超大图片跳过，SKILL.md 照常落库（不再整包 413） */
    @Test
    void uploadZipShouldSkipOversizedBinaryInsteadOfRejecting() throws IOException {
        var entries = new java.util.LinkedHashMap<String, byte[]>();
        entries.put(WorkspaceReader.SKILL_FILE, USER_SKILL_MD.getBytes(StandardCharsets.UTF_8));
        var binary = new byte[UserSkillService.MAX_CONTENT_BYTES + 1024];
        binary[0] = (byte) 0x89;
        binary[1] = 'P';
        binary[2] = 'N';
        binary[3] = 'G';
        entries.put("assets/logo.png", binary);

        var outcome = service().uploadSkillZip(USER, bais(zipBytes(entries)), "demo-a.zip");

        assertEquals(List.of("SKILL.md"), outcome.files());
        assertEquals(List.of("assets/logo.png"), outcome.skipped(), "超大二进制只跳过，不做单文件 413");
        assertEquals(USER_SKILL_MD, store.get(skillNs(USER), "/demo-a/SKILL.md").value().get("content"));
        assertNull(store.get(skillNs(USER), "/demo-a/assets/logo.png"));
    }

    /**
     * SKILL.md 本身为 GBK（Windows 记事本 ANSI）→ 自动转码为 UTF-8 落库，
     * 技能名照常从 GBK frontmatter 解析（用户分不清 UTF-8/GBK，不能要求他们自己转）。
     */
    @Test
    void uploadZipShouldTranscodeGbkSkillMd() throws IOException {
        var gbk = java.nio.charset.Charset.forName("GBK");
        var original = "---\nname: demo-a\ndescription: 中文编码测试\n---\n正文";
        var entries = new java.util.LinkedHashMap<String, byte[]>();
        entries.put(WorkspaceReader.SKILL_FILE, original.getBytes(gbk));
        var zip = zipBytes(entries);

        var outcome = service().uploadSkillZip(USER, bais(zip), "demo-a.zip");

        assertEquals("demo-a", outcome.name(), "GBK frontmatter 的技能名应正常解析");
        assertEquals(original, store.get(skillNs(USER), "/demo-a/SKILL.md").value().get("content"),
            "GBK SKILL.md 必须转成 UTF-8 落库");
    }

    /**
     * 新建上传与包内（L2）公共技能重名 → 拒绝（409 语义），不写入任何文件。
     * 同名 L4 会整体覆盖 L2，用户意图是“新增”而非“改公共技能”，必须挡在入口。
     */
    @Test
    void uploadZipShouldRejectNameConflictingWithPackageBaseline() throws IOException {
        seedPackageSkill("demo-a", PKG_SKILL_MD, null, null);
        var zip = zipText(WorkspaceReader.SKILL_FILE, USER_SKILL_MD, "scripts/hello.sh", "echo hi");

        var e = assertThrows(UserSkillService.SkillNameConflictException.class,
            () -> service().uploadSkillZip(USER, bais(zip), "demo-a.zip"));

        assertEquals("demo-a", e.skillName());
        assertTrue(e.getMessage().contains("重名"), "应说明与包内公共技能重名: " + e.getMessage());
        assertNull(store.get(skillNs(USER), "/demo-a/SKILL.md"), "拒绝时不得写入 L4（公共技能必须保持原样）");
        assertNull(store.get(skillNs(USER), "/demo-a/scripts/hello.sh"));
    }

    /** 该用户已有同名 L4 个人覆盖时放行（属“更新自己的副本”，历史数据与重复上传都不能被卡死） */
    @Test
    void uploadZipShouldAllowSameNameWhenUserOverrideAlreadyExists() throws IOException {
        seedPackageSkill("demo-a", PKG_SKILL_MD, null, null);
        var svc = service();
        svc.writeSkill(USER, "demo-a", "# user override");

        var outcome = svc.uploadSkillZip(USER,
            bais(zipText(WorkspaceReader.SKILL_FILE, USER_SKILL_MD)), "demo-a.zip");

        assertEquals("demo-a", outcome.name());
        assertEquals("updated", outcome.action(), "已有个人覆盖的同名上传按更新处理");
        assertEquals(USER_SKILL_MD, store.get(skillNs(USER), "/demo-a/SKILL.md").value().get("content"));
    }

    /** 包内同名目录但无 SKILL.md（不算技能）→ 不视为冲突，上传放行 */
    @Test
    void uploadZipShouldAllowNameMatchingPackageDirWithoutSkillMd() throws IOException {
        Files.createDirectories(skillManageService.getSkillsDir().resolve("demo-a"));

        var outcome = service().uploadSkillZip(USER,
            bais(zipText(WorkspaceReader.SKILL_FILE, USER_SKILL_MD)), "demo-a.zip");

        assertEquals("demo-a", outcome.name());
        assertNotNull(store.get(skillNs(USER), "/demo-a/SKILL.md"));
    }

    /** 缺 SKILL.md → 400；非法 userId → 400 */
    @Test
    void uploadZipShouldRejectMissingSkillMdAndInvalidUser() throws IOException {
        var zip = zipText("README.md", "no skill here");
        assertThrows(IllegalArgumentException.class,
            () -> service().uploadSkillZip(USER, bais(zip), "demo-a.zip"));
        assertThrows(IllegalArgumentException.class,
            () -> service().uploadSkillZip("u:v", bais(zip), "demo-a.zip"));
    }

    /** 预校验：合法包返回 valid、技能名与文件清单，且绝不写 KV */
    @Test
    void validateZipShouldReportValidPackageWithoutWriting() throws IOException {
        var zip = zipText(WorkspaceReader.SKILL_FILE, USER_SKILL_MD,
            "scripts/run.sh", "echo run", "assets/logo.png", "not-binary");

        var report = service().validateSkillZip(USER, bais(zip), "demo-a.zip");

        assertTrue(report.valid());
        assertEquals("demo-a", report.name());
        assertEquals("created", report.action());
        assertEquals(".", report.skillRoot());
        assertTrue(report.errors().isEmpty());
        assertEquals(3, report.files().size());
        assertEquals("ok", report.files().get(0).status());
        assertNull(store.get(skillNs(USER), "/demo-a/SKILL.md"), "预校验不得写入 L4");
        assertNull(store.get(skillNs(USER), "/demo-a/scripts/run.sh"));
    }

    /** 预校验：包裹目录 + 未声明 name + 二进制文件 → 仍 valid，并给出可执行提示 */
    @Test
    void validateZipShouldReportWarningsForWrappedLayoutAndBinaryFiles() throws IOException {
        var entries = new java.util.LinkedHashMap<String, byte[]>();
        entries.put("my-skill/SKILL.md", "---\ndescription: no name\n---\n".getBytes(StandardCharsets.UTF_8));
        entries.put("my-skill/scripts/run.sh", "echo run".getBytes(StandardCharsets.UTF_8));
        entries.put("my-skill/assets/logo.png",
            new byte[] {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, (byte) 0xFF});

        var report = service().validateSkillZip(USER, bais(zipBytes(entries)), "ignored.zip");

        assertTrue(report.valid(), report.errors().toString());
        assertEquals("my-skill", report.name(), "frontmatter 无 name 时回落到包裹目录名");
        assertEquals("my-skill", report.skillRoot());
        assertEquals(List.of("assets/logo.png"), report.skipped());
        assertTrue(report.warnings().stream().anyMatch(w -> w.code().equals("wrapped_layout")));
        assertTrue(report.warnings().stream().anyMatch(w -> w.code().equals("name_fallback")));
        assertTrue(report.warnings().stream().anyMatch(w -> w.code().equals("binary_file_skipped")));
        assertEquals("skipped", report.files().stream()
            .filter(f -> f.path().equals("assets/logo.png")).findFirst().orElseThrow().status());
    }

    /** 预校验：SKILL.md 为二进制 → skill_md_encoding（不误报 missing_skill_md） */
    @Test
    void validateZipShouldReportSkillMdEncoding() throws IOException {
        var entries = new java.util.LinkedHashMap<String, byte[]>();
        entries.put(WorkspaceReader.SKILL_FILE,
            new byte[] {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, (byte) 0xFF});

        var report = service().validateSkillZip(USER, bais(zipBytes(entries)), "demo-a.zip");

        assertFalse(report.valid());
        assertEquals(1, report.errors().size(), report.errors().toString());
        assertEquals("skill_md_encoding", report.errors().get(0).code());
        assertEquals(WorkspaceReader.SKILL_FILE, report.errors().get(0).path());
        assertNull(report.name());
    }

    /** 预校验：zip 路径穿越 → zip_path_traversal，带可行修改建议 */
    @Test
    void validateZipShouldReportPathTraversal() throws IOException {
        var report = service().validateSkillZip(USER,
            bais(zipText("../evil.sh", "echo")), "demo-a.zip");

        assertFalse(report.valid());
        assertEquals("zip_path_traversal", report.errors().get(0).code());
        assertFalse(report.errors().get(0).fix().isBlank());
        assertNull(report.name());
    }

    /** 预校验：非 zip 文件 / 损坏 zip → invalid_zip（不是 500，也不是笼统的缺少 SKILL.md） */
    @Test
    void validateZipShouldReportInvalidZipFiles() throws IOException {
        var notZip = service().validateSkillZip(USER, bais("not a zip".getBytes(StandardCharsets.UTF_8)), "demo.zip");
        assertFalse(notZip.valid());
        assertEquals("invalid_zip", notZip.errors().get(0).code());
        assertFalse(notZip.errors().get(0).fix().isBlank());

        var full = zipText(WorkspaceReader.SKILL_FILE, USER_SKILL_MD,
            "scripts/run.sh", "echo run".repeat(64));
        var truncated = java.util.Arrays.copyOf(full, 40);
        var broken = service().validateSkillZip(USER, bais(truncated), "demo-a.zip");
        assertFalse(broken.valid());
        assertEquals("invalid_zip", broken.errors().get(0).code());
        assertFalse(broken.errors().get(0).fix().isBlank());
    }

    @Test
    void validateZipShouldReportPackageNameConflict() throws IOException {
        seedPackageSkill("demo-a", PKG_SKILL_MD, null, null);
        var zip = zipText(WorkspaceReader.SKILL_FILE, USER_SKILL_MD);

        var report = service().validateSkillZip(USER, bais(zip), "demo-a.zip");

        assertFalse(report.valid());
        assertEquals("name_conflicts_with_package", report.errors().get(0).code());
        assertTrue(report.errors().get(0).fix().contains("改名"));
        assertNull(store.get(skillNs(USER), "/demo-a/SKILL.md"));
    }

    /** 预校验：已有同名 L4 覆盖时 action=updated，不报重名 */
    @Test
    void validateZipShouldPredictUpdatedForExistingOverride() throws IOException {
        var svc = service();
        svc.writeSkill(USER, "demo-a", "# override");

        var report = svc.validateSkillZip(USER,
            bais(zipText(WorkspaceReader.SKILL_FILE, USER_SKILL_MD)), "demo-a.zip");

        assertTrue(report.valid());
        assertEquals("updated", report.action());
    }

    /** 预校验：结构/命名/体积问题都带 code 与 fix，供市场侧直接展示 */
    @Test
    void validateZipShouldReportActionableErrors() throws IOException {
        var noSkillMd = service().validateSkillZip(USER,
            bais(zipText("README.md", "no skill here")), "demo-a.zip");
        assertFalse(noSkillMd.valid());
        assertEquals("missing_skill_md", noSkillMd.errors().get(0).code());
        assertFalse(noSkillMd.errors().get(0).fix().isBlank());

        var unsafe = service().validateSkillZip(USER,
            bais(zipText(WorkspaceReader.SKILL_FILE, "---\nname: a&b\n---\n")), "demo-a.zip");
        assertFalse(unsafe.valid());
        assertEquals("skill_name_unsafe", unsafe.errors().get(0).code());
        assertFalse(unsafe.errors().get(0).fix().isBlank());

        var tooLargeZip = service().validateSkillZip(USER,
            bais(new byte[(int) UserSkillService.MAX_ZIP_BYTES + 1]), "big.zip");
        assertFalse(tooLargeZip.valid());
        assertEquals("zip_too_large", tooLargeZip.errors().get(0).code());
        assertFalse(tooLargeZip.errors().get(0).fix().isBlank());
    }



    /** 有 L4 覆盖：导出 L4 全部文件 */
    @Test
    void exportZipShouldPackL4Override() throws IOException {
        var svc = service();
        svc.uploadSkillZip(USER, bais(zipText(WorkspaceReader.SKILL_FILE, USER_SKILL_MD,
            "scripts/run.sh", "echo run")), "demo-a.zip");

        var entries = unzip(svc.exportSkillZip(USER, "demo-a").orElseThrow());

        assertEquals(java.util.Set.of("SKILL.md", "scripts/run.sh"), entries.keySet());
        assertEquals(USER_SKILL_MD, entries.get("SKILL.md"));
        assertEquals("echo run", entries.get("scripts/run.sh"));
    }

    /** 无 L4 覆盖：回落包内（L2）基线打包 */
    @Test
    void exportZipShouldFallBackToPackageBaseline() throws IOException {
        seedPackageSkill("demo-a", PKG_SKILL_MD, "scripts/hello.sh", "echo hi");

        var entries = unzip(service().exportSkillZip(USER, "demo-a").orElseThrow());

        assertEquals(java.util.Set.of("SKILL.md", "scripts/hello.sh"), entries.keySet());
        assertEquals(PKG_SKILL_MD, entries.get("SKILL.md"));
        assertEquals("echo hi", entries.get("scripts/hello.sh"));
    }

    @Test
    void exportZipShouldReturnEmptyWhenMissing() {
        assertTrue(service().exportSkillZip(USER, "nope").isEmpty());
    }

    private static java.util.Map<String, String> unzip(byte[] zip) throws IOException {
        var map = new java.util.LinkedHashMap<String, String>();
        try (var zis = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(zip))) {
            java.util.zip.ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                map.put(e.getName(), new String(zis.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        return map;
    }

    private static java.io.ByteArrayInputStream bais(byte[] bytes) {
        return new java.io.ByteArrayInputStream(bytes);
    }

    /** 便捷构造 zip：可变参数为 (相对路径, 文本内容) 交替 */
    private static byte[] zipText(String... relContentPairs) throws IOException {
        var map = new java.util.LinkedHashMap<String, byte[]>();
        for (int i = 0; i < relContentPairs.length; i += 2) {
            map.put(relContentPairs[i], relContentPairs[i + 1].getBytes(StandardCharsets.UTF_8));
        }
        return zipBytes(map);
    }

    private static byte[] zipBytes(java.util.Map<String, byte[]> entries) throws IOException {
        var baos = new java.io.ByteArrayOutputStream();
        try (var zos = new java.util.zip.ZipOutputStream(baos)) {
            for (var e : entries.entrySet()) {
                zos.putNextEntry(new java.util.zip.ZipEntry(e.getKey()));
                zos.write(e.getValue());
                zos.closeEntry();
            }
        }
        return baos.toByteArray();
    }

    /**
     * 构造单条目 stored zip，条目名按原始字节写入（不带 UTF-8 标志），
     * 用于模拟 Windows GBK 中文文件名的压缩包。
     */
    private static byte[] zipWithRawEntryName(byte[] rawName, byte[] content) {
        var crc = new java.util.zip.CRC32();
        crc.update(content);
        int crcValue = (int) crc.getValue();
        int nameLen = rawName.length;

        var local = java.nio.ByteBuffer.allocate(30 + nameLen + content.length)
            .order(java.nio.ByteOrder.LITTLE_ENDIAN);
        local.putInt(0x04034b50).putShort((short) 20).putShort((short) 0)
            .putShort((short) 0).putShort((short) 0).putShort((short) 0)
            .putInt(crcValue).putInt(content.length).putInt(content.length)
            .putShort((short) nameLen).putShort((short) 0)
            .put(rawName).put(content);

        var central = java.nio.ByteBuffer.allocate(46 + nameLen)
            .order(java.nio.ByteOrder.LITTLE_ENDIAN);
        central.putInt(0x02014b50).putShort((short) 20).putShort((short) 20)
            .putShort((short) 0).putShort((short) 0).putShort((short) 0)
            .putShort((short) 0).putInt(crcValue).putInt(content.length)
            .putInt(content.length).putShort((short) nameLen).putShort((short) 0)
            .putShort((short) 0).putShort((short) 0).putShort((short) 0)
            .putInt(0).putInt(0).put(rawName);

        var eocd = java.nio.ByteBuffer.allocate(22).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        eocd.putInt(0x06054b50).putShort((short) 0).putShort((short) 0)
            .putShort((short) 1).putShort((short) 1)
            .putInt(central.position()).putInt(local.position()).putShort((short) 0);

        var out = new java.io.ByteArrayOutputStream();
        out.writeBytes(local.array());
        out.writeBytes(central.array());
        out.writeBytes(eocd.array());
        return out.toByteArray();
    }

    // ========== 用户索引（agent_fs 聚合） ==========

    @Test
    void listUsersShouldAggregateSkillsAndFilterByAgent() throws Exception {
        var conn = mock(Connection.class);
        var ps = mock(PreparedStatement.class);
        var rs = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true, true, true, false);
        when(rs.getString("namespace_path")).thenReturn(
            "agents\u001F" + AGENT + "\u001Fusers\u001F" + USER + "\u001Fskills\u001F",
            "agents\u001F" + AGENT + "\u001Fusers\u001F" + USER + "\u001Fskills\u001F",
            "agents\u001FOther Agent\u001Fusers\u001Fbob\u001Fskills\u001F");
        when(rs.getString("item_key")).thenReturn("/demo-a/SKILL.md", "/demo-b/SKILL.md", "/demo-x/SKILL.md");
        when(rs.getLong("updated_at")).thenReturn(1000L, 2000L, 3000L);

        var index = service().listUsers();
        var users = index.users();

        assertFalse(index.truncated(), "未触顶不应标截断");
        assertEquals(1, users.size(), "其他 agent 的命名空间必须被过滤");
        assertEquals(USER, users.get(0).userId());
        assertEquals(2, users.get(0).skillCount());
        // updatedAt 取最近一次写入时间：断言 epoch 毫秒数值（不依赖 JVM 默认时区，
        // 负数 UTC 偏移下 Timestamp.toString() 会渲染成前一天，按文本断言必挂）
        assertEquals(new java.sql.Timestamp(2000L).toString(), users.get(0).updatedAt());
        assertEquals(2000L, java.sql.Timestamp.valueOf(users.get(0).updatedAt()).getTime(),
            "updatedAt 必须是最近一次写入的时间戳");
        // LIKE 参数必须转义（agent 名中的 _ / % 不当通配符）
        var captor = org.mockito.ArgumentCaptor.forClass(String.class);
        org.mockito.Mockito.verify(ps).setString(org.mockito.ArgumentMatchers.eq(1), captor.capture());
        assertEquals("agents\u001F" + AGENT + "\u001Fusers\u001F%", captor.getValue());
    }

    /** 索引触顶（多取 1 个用户用于判定）必须显式标 truncated，并丢弃只取到一半的最后一个用户 */
    @Test
    void listUsersShouldMarkTruncatedAndDropPartialUserWhenLimitHit() throws Exception {
        var conn = mock(Connection.class);
        var ps = mock(PreparedStatement.class);
        var rs = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);
        // USER_INDEX_SCAN_LIMIT+1 = 5001 个用户 → 判定触顶
        var rows = 5001;
        var nexts = new Boolean[rows + 1];
        java.util.Arrays.fill(nexts, 0, rows, Boolean.TRUE);
        nexts[rows] = Boolean.FALSE;
        when(rs.next()).thenReturn(nexts[0], java.util.Arrays.copyOfRange(nexts, 1, nexts.length));
        var namespaces = new String[rows];
        var keys = new String[rows];
        for (var i = 0; i < rows; i++) {
            namespaces[i] = "agents\u001F" + AGENT + "\u001Fusers\u001Fu-" + i + "\u001Fskills\u001F";
            keys[i] = "/demo-a/SKILL.md";
        }
        when(rs.getString("namespace_path")).thenReturn(namespaces[0],
            java.util.Arrays.copyOfRange(namespaces, 1, namespaces.length));
        when(rs.getString("item_key")).thenReturn(keys[0], java.util.Arrays.copyOfRange(keys, 1, keys.length));

        var index = service().listUsers();

        assertTrue(index.truncated(), "触顶必须标 truncated（不静默返回子集）");
        assertEquals(5000, index.users().size(), "多取的那 1 个用户必须丢弃");
    }

    /**
     * 索引聚合下推到 SQL：按 namespace_path 分组取用户（上限按“用户”计，而不是把文件行数当上限），
     * 外层再按（namespace_path, item_key）稳定排序——否则文件多的用户会把后面的用户挤出索引。
     */
    @Test
    void listUsersShouldPushNamespaceLimitAndOrderingIntoSql() throws Exception {
        var conn = mock(Connection.class);
        var ps = mock(PreparedStatement.class);
        var rs = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(false);

        service().listUsers();

        var sqlCaptor = org.mockito.ArgumentCaptor.forClass(String.class);
        org.mockito.Mockito.verify(conn).prepareStatement(sqlCaptor.capture());
        var sql = sqlCaptor.getValue();
        assertTrue(sql.contains("GROUP BY namespace_path"), "上限必须按用户（namespace_path）聚合: " + sql);
        assertTrue(sql.contains("ORDER BY namespace_path"), "取子集必须稳定（ORDER BY）: " + sql);
        assertTrue(sql.contains("ORDER BY f.namespace_path, f.item_key"), "外层需稳定排序: " + sql);
        var intCaptor = org.mockito.ArgumentCaptor.forClass(Integer.class);
        org.mockito.Mockito.verify(ps, org.mockito.Mockito.atLeastOnce())
            .setInt(org.mockito.ArgumentMatchers.anyInt(), intCaptor.capture());
        assertTrue(intCaptor.getAllValues().contains(5001), "用户数上限多取 1 个用于判定触顶");
    }

    @Test
    void listUsersShouldEscapeLikeWildcardsInAgentName() throws Exception {
        var conn = mock(Connection.class);
        var ps = mock(PreparedStatement.class);
        var rs = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(false);

        service("agent_1%2").listUsers();

        var captor = org.mockito.ArgumentCaptor.forClass(String.class);
        org.mockito.Mockito.verify(ps).setString(org.mockito.ArgumentMatchers.eq(1), captor.capture());
        assertEquals("agents\u001Fagent\\_1\\%2\u001Fusers\u001F%", captor.getValue(),
            "LIKE 通配符必须转义（ESCAPE '\\\\'）");
    }

    @Test
    void listUsersShouldReturnEmptyWhenAgentNameMissing() {
        assertTrue(service("  ").listUsers().users().isEmpty(), "无 agent 名时命名空间不成立");
    }

    @Test
    void listUsersShouldThrowOnQueryFailure() throws Exception {
        when(dataSource.getConnection()).thenThrow(new RuntimeException("db down"));

        // 不降级成「200 + 空列表」：那会让 DB 抖动看起来像「没有任何用户有个人技能」
        var e = assertThrows(IllegalStateException.class, () -> service().listUsers());
        assertTrue(e.getMessage().contains("db down"), "异常应带上原始原因: " + e.getMessage());
    }

    // ========== 输入校验 ==========

    @Test
    void validationShouldRejectPathTraversal() {
        assertTrue(UserSkillService.isValidSkillName("demo-a"));
        assertFalse(UserSkillService.isValidSkillName("../etc"));
        assertFalse(UserSkillService.isValidSkillName("a/b"));
        assertFalse(UserSkillService.isValidSkillName("a\\b"));
        assertFalse(UserSkillService.isValidSkillName(".hidden"));
        assertFalse(UserSkillService.isValidSkillName("_drafts"), "元数据目录约定：_ 开头不算技能");
        assertFalse(UserSkillService.isValidSkillName("  "));

        assertTrue(UserSkillService.isValidUserId("e2e-s5-1788759354"));
        assertTrue(UserSkillService.isValidUserId("_default"), "框架匿名用户标识必须可用");
        assertFalse(UserSkillService.isValidUserId("../u"));
        assertFalse(UserSkillService.isValidUserId("u/../x"));
        assertFalse(UserSkillService.isValidUserId(".hidden"));
        assertFalse(UserSkillService.isValidUserId("x".repeat(129)));

        assertTrue(UserSkillService.isValidSkillFilePath("scripts/hello.sh"));
        assertFalse(UserSkillService.isValidSkillFilePath("../escape.sh"));
        assertFalse(UserSkillService.isValidSkillFilePath("/abs/path"));
        assertFalse(UserSkillService.isValidSkillFilePath("scripts/../../etc/passwd"));
        assertFalse(UserSkillService.isValidSkillFilePath("_drafts/x.md"),
            "元数据路径写进去也会被列表过滤，必须拒绝");
    }

    /**
     * 控制字符与“清洗漂移”的标识必须 400：前者会把 0x1F 带进 KV 命名空间段（JdbcStore 抛异常 →
     * 500），后者让 API 写入的命名空间与框架实际使用的 userId 不一致（写成功但 SDK 读不到）。
     */
    @Test
    void validationShouldRejectNamesThatWouldDriftFromKvNamespace() {
        assertFalse(UserSkillService.isValidUserId("u\u001Fx"), "0x1F 是 KV 命名空间分隔符");
        assertFalse(UserSkillService.isValidUserId("u\n1"));
        assertFalse(UserSkillService.isValidUserId("u:v"), "sanitize 会把 : 清洗成 _ → 命名空间漂移");
        assertFalse(UserSkillService.isValidUserId("u  v"), "连续空格会被 sanitize 折叠 → 命名空间漂移");
        assertFalse(UserSkillService.isValidSkillName("demo\u001Fa"));

        assertThrows(IllegalArgumentException.class,
            () -> service().writeSkill("u:v", "demo-a", "content"), "非法 userId 必须在服务层拦下");
        assertThrows(IllegalArgumentException.class,
            () -> service().writeSkill(USER, "../escape", "content"));
        assertThrows(IllegalArgumentException.class, () -> service().deleteSkill("u:v", "demo-a"));
        assertThrows(IllegalArgumentException.class, () -> service().syncFromPackage("u:v", "demo-a"));
    }

    private static OafConfig oafConfig(String name) {
        var cfg = mock(OafConfig.class);
        when(cfg.name()).thenReturn(name);
        return cfg;
    }

    /**
     * KV 后端整体不可用（DB 宕机）：读/写/搜/删一律抛异常，用于验证失败必须显式上报。
     *
     * <p>语义要求：readSkill/deleteSkill 在存储不可用时抛 IllegalStateException（控制器映射 500，
     * 不能把“读/删失败”静默报成“无此技能”404）；listUsers（SQL 聚合）同样抛 IllegalStateException
     * （不能把“索引不可用”报成“没有任何用户有个人技能”）；listSkills 在 KV 列举失败时降级为空列表
     * （与既有 /skills 视图一致：命名空间建不起来等价于该用户无 L4）。
     */
    @Test
    void readAndDeleteShouldFailExplicitlyWhenStoreUnavailable() {
        var ds = mock(io.agentscope.harness.agent.DistributedStore.class);
        when(ds.baseStore()).thenReturn(new UnavailableBaseStore());
        var svc = new UserSkillService(new WorkspaceReader(ds, AGENT), skillManageService, dataSource,
            oafConfig(AGENT));

        // 写：已由 writeSkillShouldFailExplicitlyWhenStoreUnavailable 覆盖
        assertThrows(IllegalStateException.class,
            () -> svc.readSkill(USER, "demo-a", null), "读失败不得当成“不存在”返回 404");
        assertThrows(IllegalStateException.class,
            () -> svc.deleteSkill(USER, "demo-a"), "删除失败不得当成“无覆盖”返回 404");
        // 用户索引（SQL）失败同样必须显式上报（索引查询不可用 ≠ 没有用户有覆盖）
        assertThrows(IllegalStateException.class, svc::listUsers, "索引失败不得降级成空列表");
        // 技能列表保持降级（命名空间不可用即无 L4），语义用测试固定下来
        assertTrue(svc.listSkills(USER).isEmpty(), "列表降级为空（与既有 /skills 视图一致）");
    }

    /**
     * 包内基线判定必须与同类其它判定同口径（目录内要有 SKILL.md）：
     * 只判目录存在会把“无 SKILL.md 的目录”标成有基线，删除后回落不到任何技能。
     */
    @Test
    void hasPackageBaselineShouldRequireSkillMd() throws IOException {
        var svc = service();
        var dir = skillManageService.getSkillsDir().resolve("no-md");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("notes.txt"), "no skill md", StandardCharsets.UTF_8);

        assertFalse(svc.hasPackageBaseline("no-md"), "无 SKILL.md 的目录不算基线");
        seedPackageSkill("demo-a", PKG_SKILL_MD, null, null);
        assertTrue(svc.hasPackageBaseline("demo-a"));
        assertFalse(svc.hasPackageBaseline("never-existed"));
        assertFalse(svc.hasPackageBaseline("../escape"), "非法技能名一律 false");
    }

    /** 指定 KV key 片段上的写入一律失败：用来制造“主文件写成、资源文件写失败”的失败形态 */
    private static final class KeyFailingStore
            implements io.agentscope.harness.agent.filesystem.remote.store.BaseStore {
        private final InMemoryStore delegate = new InMemoryStore();
        private final String forbiddenKeyPart;

        KeyFailingStore(String forbiddenKeyPart) {
            this.forbiddenKeyPart = forbiddenKeyPart;
        }

        private void check(String key) {
            if (key != null && key.contains(forbiddenKeyPart)) {
                throw new IllegalStateException("store put down for " + key);
            }
        }

        @Override
        public io.agentscope.harness.agent.filesystem.remote.store.StoreItem get(
                List<String> namespace, String key) {
            return delegate.get(namespace, key);
        }

        @Override
        public void put(List<String> namespace, String key, java.util.Map<String, Object> value) {
            check(key);
            delegate.put(namespace, key, value);
        }

        @Override
        public boolean putIfVersion(List<String> namespace, String key,
                                    java.util.Map<String, Object> value, long version) {
            check(key);
            return delegate.putIfVersion(namespace, key, value, version);
        }

        @Override
        public List<io.agentscope.harness.agent.filesystem.remote.store.StoreItem> search(
                List<String> namespace, int limit, int offset) {
            return delegate.search(namespace, limit, offset);
        }

        @Override
        public void delete(List<String> namespace, String key) {
            delegate.delete(namespace, key);
        }
    }

    @Test
    void validateZipHandlesPkPrefixedNonZipTruncatedZipAndCollisions() throws Exception {
        byte[] pkText = "PKU_README_NOT_A_ZIP".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var r1 = service().validateSkillZip(USER, bais(pkText), "readme.zip");
        assertFalse(r1.valid());
        assertEquals("invalid_zip", r1.errors().get(0).code());

        byte[] goodZip = zipText(
            "demo/SKILL.md", "---\nname: demo\ndescription: ok\n---\n# Demo",
            "demo/extra.txt", "hello world");
        byte[] truncated = java.util.Arrays.copyOf(goodZip, goodZip.length - 22);
        var r2 = service().validateSkillZip(USER, bais(truncated), "trunc.zip");
        assertFalse(r2.valid());
        assertEquals("invalid_zip", r2.errors().get(0).code());

        byte[] collision = zipText(
            "foo", "plain file",
            "foo/SKILL.md", "---\nname: foo\n---\n# Foo");
        var r3 = service().validateSkillZip(USER, bais(collision), "collide.zip");
        assertFalse(r3.valid());
        assertEquals("invalid_zip", r3.errors().get(0).code());
        assertFalse(r3.errors().get(0).message().contains("/tmp/"));
    }

    @Test
    void extractSkillNameRespectsYamlIndentationAndBlocksUnsafeTopLevelName() throws Exception {
        String validNested = "---\nauthor:\n  name: Alice Smith\nname: valid-skill\ndescription: ok\n---\n# Body";
        assertEquals("valid-skill", SkillZipSupport.extractSkillNameFromContent(validNested));

        byte[] validZip = zipText("valid-skill/SKILL.md", validNested);
        var okReport = service().validateSkillZip(USER, bais(validZip), "valid.zip");
        assertTrue(okReport.valid());
        assertEquals("valid-skill", okReport.name());

        String unsafeTop = "---\nauthor:\n  name: alice\nname: \"bad;evil\"\ndescription: x\n---\n# Body";
        assertEquals("bad;evil", SkillZipSupport.extractSkillNameFromContent(unsafeTop));
        byte[] unsafeZip = zipText("alice/SKILL.md", unsafeTop);
        var badReport = service().validateSkillZip(USER, bais(unsafeZip), "unsafe.zip");
        assertFalse(badReport.valid());
        assertEquals("skill_name_unsafe", badReport.errors().get(0).code());
    }

    @Test
    void extractSkillNameMatchesSdkOnWhitespaceNumericAndBom() throws Exception {
        String paddedName = "---\nname: \" valid-skill\\n\"\ndescription: ok\n---\n# Body";
        assertEquals(" valid-skill\n", SkillZipSupport.extractSkillNameFromContent(paddedName));
        var badWs = service().validateSkillZip(USER, bais(zipText("s/SKILL.md", paddedName)), "s.zip");
        assertFalse(badWs.valid());
        assertEquals("skill_name_unsafe", badWs.errors().get(0).code());

        String numName = "---\nname: 12345\ndescription: ok\n---\n# Body";
        assertNull(SkillZipSupport.extractSkillNameFromContent(numName));

        byte[] bomBytes = "\uFEFF---\nname: bom-skill\ndescription: ok\n---\n# Body"
            .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String decoded = SkillZipSupport.decodeText(bomBytes);
        assertFalse(decoded.startsWith("\uFEFF"));
        assertEquals("bom-skill", SkillZipSupport.extractSkillNameFromContent(decoded));
    }

    /** KV 后端整体不可用（DB 宕机）：读/写/搜/删一律抛异常，用于验证失败必须显式上报 */
    private static final class UnavailableBaseStore
            implements io.agentscope.harness.agent.filesystem.remote.store.BaseStore {

        @Override
        public io.agentscope.harness.agent.filesystem.remote.store.StoreItem get(
                List<String> namespace, String key) {
            throw new IllegalStateException("store down");
        }

        @Override
        public void put(List<String> namespace, String key, java.util.Map<String, Object> value) {
            throw new IllegalStateException("store down");
        }

        @Override
        public List<io.agentscope.harness.agent.filesystem.remote.store.StoreItem> search(
                List<String> namespace, int limit, int offset) {
            throw new IllegalStateException("store down");
        }

        @Override
        public void delete(List<String> namespace, String key) {
            throw new IllegalStateException("store down");
        }
    }
}
