package io.agentmanager.framework.controller;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.web.servlet.MockMvc;

import io.agentmanager.framework.config.AgentManagerProperties;
import io.agentmanager.framework.config.OafConfigHolder;
import io.agentmanager.framework.model.OafConfig;
import io.agentmanager.framework.service.LogCollector;
import io.agentmanager.framework.service.SkillCatalogService;
import io.agentmanager.framework.service.UserSkillService;
import io.agentmanager.framework.util.TimeDisplay;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(DebugApiController.class)
class DebugApiControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private DebugApiController controller;

    @MockBean
    private AgentManagerProperties props;

    @MockBean
    private OafConfigHolder oafConfigHolder;
    @MockBean
    private io.agentmanager.framework.config.SandboxConfig sandboxConfig;

    @org.mockito.Mock
    private OafConfig oafConfig;

    @BeforeEach
    void stubOafConfigHolder() {
        org.mockito.Mockito.when(oafConfigHolder.get()).thenReturn(oafConfig);
    }

    @MockBean
    private DataSource dataSource;

    @MockBean
    private LogCollector logCollector;

    @MockBean
    private io.agentmanager.framework.service.SandboxRuntime sandboxRuntime;

    @MockBean
    private SkillCatalogService skillCatalog;

    @MockBean
    private UserSkillService userSkillService;

    @MockBean
    private io.agentmanager.framework.service.ConfirmContextStore confirmContextStore;

    private void stubConfirmTtl() {
        when(confirmContextStore.ttl()).thenReturn(java.time.Duration.ofMinutes(30));
        when(confirmContextStore.remoteTtl()).thenReturn(java.time.Duration.ofHours(24));
    }

    /**
     * 运营监控端点全部走 PreparedStatement：按 SQL 特征（LinkedHashMap 顺序，先具体后笼统）
     * 把语句路由到对应 mock，避免断言与绑定语句的顺序/数量耦合。
     */
    private static void routeMonitorSql(Connection conn, Map<String, PreparedStatement> byMarker)
            throws Exception {
        when(conn.prepareStatement(anyString())).thenAnswer(inv -> {
            var sql = ((String) inv.getArgument(0)).replaceAll("\\s+", " ");
            return byMarker.entrySet().stream()
                .filter(e -> sql.contains(e.getKey()))
                .map(Map.Entry::getValue)
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("unexpected monitor SQL: " + sql));
        });
    }

    /** UTC 瞬时 → ResultSet 时间戳（库内按 UTC 存储；不依赖 JVM 默认时区） */
    private static java.sql.Timestamp utc(String instant) {
        return java.sql.Timestamp.from(java.time.Instant.parse(instant));
    }

    private AgentManagerProperties.LLMConfig llmConfig(String key) {
        return new AgentManagerProperties.LLMConfig(
            key, "gpt-4", "http://localhost/v1", "openai", 0.7, 4096, 120, true, 0, "", null);
    }

    // ---------- env config ----------

    @Test
    void envConfigShouldMaskSensitiveValues() throws Exception {
        when(props.llm()).thenReturn(llmConfig("sk-0123456789abcdefghijkl"));
        when(props.server()).thenReturn(new AgentManagerProperties.ServerConfig("0.0.0.0", 8100));
        when(props.checkpoint()).thenReturn(new AgentManagerProperties.CheckpointConfig(
            "jdbc:mysql://127.0.0.1:3307/agent_manager_test", "agent_manager", "Agent@Manager2026", "agent_manager_test"));
        when(props.resolvedConfigDir()).thenReturn("/config");
        when(props.file()).thenReturn(new AgentManagerProperties.FileConfig(
            true, 20, 20, "image/*,text/plain,text/markdown,text/csv,application/pdf,"
            + "application/vnd.openxmlformats-officedocument.*,application/vnd.ms-*",
            5, 15, 50, true, 7, "local", "/data/files", "", "", "", "agent-files", ""));

        mockMvc.perform(get("/debug/config/env"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.llm.api_key").value("sk-0****ijkl"))
            .andExpect(jsonPath("$.llm.model_id").value("gpt-4"))
            .andExpect(jsonPath("$.checkpoint.password").value("Agen****2026"))
            .andExpect(jsonPath("$.config_dir").value("/config"))
            .andExpect(jsonPath("$.storage_dir").value("/data/files"));
    }

    @Test
    void envConfigShouldMaskShortOrBlankSecret() throws Exception {
        when(props.llm()).thenReturn(llmConfig(""));
        var cp = new AgentManagerProperties.CheckpointConfig("jdbc:mysql://localhost/db", "u", "short", "db");
        when(props.server()).thenReturn(new AgentManagerProperties.ServerConfig("0.0.0.0", 8100));
        when(props.checkpoint()).thenReturn(cp);
        when(props.resolvedConfigDir()).thenReturn("/config");
        when(props.file()).thenReturn(new AgentManagerProperties.FileConfig(
            true, 20, 20, "image/*,text/plain,text/markdown,text/csv,application/pdf,"
            + "application/vnd.openxmlformats-officedocument.*,application/vnd.ms-*",
            5, 15, 50, true, 7, "local", "/data/files", "", "", "", "agent-files", ""));

        mockMvc.perform(get("/debug/config/env"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.llm.api_key").value("(未配置)"))
            .andExpect(jsonPath("$.checkpoint.password").value("****"));
    }

    // ---------- oaf config ----------

    @Test
    void oafConfigShouldReturnAllFields() throws Exception {
        var mcp = new OafConfig.McpServerConfig("weather", "weather-service", "1.0.0", "mcp-configs/weather", true);
        var sub = new OafConfig.SubAgentConfig("acme", "helper", "1.0.0", "helper role", List.of("task"), true, "");
        var model = new OafConfig.ModelConfig("openai", "gpt-4", "");
        var runtime = new OafConfig.RuntimeConfig(0.3, 2048, true, "default");

        when(oafConfig.name()).thenReturn("Test");
        when(oafConfig.vendorKey()).thenReturn("acme");
        when(oafConfig.agentKey()).thenReturn("test");
        when(oafConfig.version()).thenReturn("1.0.0");
        when(oafConfig.slug()).thenReturn("acme/test");
        when(oafConfig.description()).thenReturn("desc");
        when(oafConfig.author()).thenReturn("author");
        when(oafConfig.license()).thenReturn("MIT");
        when(oafConfig.tags()).thenReturn(List.of("a", "b"));
        when(oafConfig.tools()).thenReturn(List.of("Read"));
        when(oafConfig.deniedTools()).thenReturn(List.of("Write"));
        when(skillCatalog.list()).thenReturn(List.of(Map.<String, Object>of(
            "name", "bash", "description", "Bash skill", "version", "1.0.0",
            "source", "local", "required", true, "dynamic", true,
            "declaredButMissing", false)));
        when(oafConfig.mcpServers()).thenReturn(List.of(sub == null ? null : mcp));
        when(oafConfig.subAgents()).thenReturn(List.of(sub));
        when(oafConfig.model()).thenReturn(model);
        when(oafConfig.runtimeConfig()).thenReturn(runtime);

        mockMvc.perform(get("/debug/config/oaf"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.name").value("Test"))
            .andExpect(jsonPath("$.skills[0].name").value("bash"))
            .andExpect(jsonPath("$.skills[0].dynamic").value(true))
            .andExpect(jsonPath("$.mcpServers[0].server").value("weather-service"))
            .andExpect(jsonPath("$.subAgents[0].agent").value("helper"))
            .andExpect(jsonPath("$.model.provider").value("openai"))
            .andExpect(jsonPath("$.runtimeConfig.requireConfirmation").value(true));
    }

    @Test
    void oafConfigShouldHandleNullModelAndRuntime() throws Exception {
        when(oafConfig.name()).thenReturn("n");
        when(oafConfig.vendorKey()).thenReturn("v");
        when(oafConfig.agentKey()).thenReturn("a");
        when(oafConfig.version()).thenReturn("1");
        when(oafConfig.slug()).thenReturn("v/a");
        when(oafConfig.description()).thenReturn("");
        when(oafConfig.author()).thenReturn("");
        when(oafConfig.license()).thenReturn("");
        when(oafConfig.tags()).thenReturn(List.of());
        when(oafConfig.tools()).thenReturn(List.of());
        when(oafConfig.deniedTools()).thenReturn(List.of());
        when(skillCatalog.list()).thenReturn(List.of());
        when(oafConfig.mcpServers()).thenReturn(List.of());
        when(oafConfig.subAgents()).thenReturn(List.of());
        when(oafConfig.model()).thenReturn(null);
        when(oafConfig.runtimeConfig()).thenReturn(null);

        mockMvc.perform(get("/debug/config/oaf"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.model").isEmpty())
            .andExpect(jsonPath("$.runtimeConfig").isEmpty());
    }

    // ---------- database status ----------

    @Test
    void databaseStatusShouldShowConnectedState() throws Exception {
        var conn = mock(Connection.class);
        var meta = mock(DatabaseMetaData.class);
        when(dataSource.getConnection()).thenReturn(conn);
        when(conn.getMetaData()).thenReturn(meta);
        when(meta.getDatabaseProductName()).thenReturn("MySQL");
        when(meta.getURL()).thenReturn("jdbc:mysql://127.0.0.1:3307/db");

        var stmt = mock(Statement.class);
        var rs = mock(ResultSet.class);
        when(conn.createStatement()).thenReturn(stmt);
        when(stmt.executeQuery(anyString())).thenReturn(rs);
        when(rs.next()).thenReturn(true, false, true, false);
        when(rs.getLong(1)).thenReturn(5L);

        mockMvc.perform(get("/debug/database/status"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.connected").value(true))
            .andExpect(jsonPath("$.database").value("MySQL"))
            .andExpect(jsonPath("$.tables.agent_state.rows").value(5))
            .andExpect(jsonPath("$.tables.agent_fs.rows").value(5));
    }

    @Test
    void databaseStatusShouldReportConnectionError() throws Exception {
        when(dataSource.getConnection()).thenThrow(new RuntimeException("conn refused"));

        mockMvc.perform(get("/debug/database/status"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.connected").value(false))
            .andExpect(jsonPath("$.error").value("conn refused"));
    }

    // ---------- memory ----------

    @Test
    void memoryShouldGroupByUser() throws Exception {
        var conn = mock(Connection.class);
        var ps = mock(PreparedStatement.class);
        var rs = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true, true, false);
        when(rs.getString("item_key")).thenReturn("/MEMORY.md", "/memory/note.txt");
        when(rs.getString("namespace_path")).thenReturn("u\u001Fusers\u001Falice\u001Fagents\u001Fxxx", null);
        when(rs.getString("value_json")).thenReturn("{\"content\":\"hello memory\"}", "{\"content\":\"note\"}");
        when(rs.getLong("updated_at")).thenReturn(1000L, 2000L);

        mockMvc.perform(get("/debug/memory"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.users.alice.files[0].path").value("/MEMORY.md"))
            .andExpect(jsonPath("$.users.alice.memory_md").value("hello memory"));
    }

    @Test
    void memoryShouldHandleNullNamespace() throws Exception {
        var conn = mock(Connection.class);
        var ps = mock(PreparedStatement.class);
        var rs = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true, false);
        when(rs.getString("namespace_path")).thenReturn(null);

        mockMvc.perform(get("/debug/memory"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.users.unknown").exists());
    }

    @Test
    void memoryShouldHandleInvalidJson() throws Exception {
        var conn = mock(Connection.class);
        var ps = mock(PreparedStatement.class);
        var rs = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true, false);
        when(rs.getString("namespace_path")).thenReturn("u\u001Fusers\u001Falice\u001F0\u001F1");
        when(rs.getString("value_json")).thenReturn("not-json");

        mockMvc.perform(get("/debug/memory"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.users.alice.files[0].size").value(0));
    }

    @Test
    void memoryShouldReturnErrorOnFailure() throws Exception {
        when(dataSource.getConnection()).thenThrow(new RuntimeException("store down"));

        mockMvc.perform(get("/debug/memory"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.users").isMap())
            .andExpect(jsonPath("$.error").value("store down"));
    }

    // ---------- monitor（运营监控：跨用户会话与问答） ----------

    @Test
    void monitorOverviewShouldAggregateStats() throws Exception {
        stubConfirmTtl();
        var conn = mock(Connection.class);
        var psSessions = mock(PreparedStatement.class);
        var sessionsRs = mock(ResultSet.class);
        var psNew = mock(PreparedStatement.class);
        var newRs = mock(ResultSet.class);
        var psRole = mock(PreparedStatement.class);
        var roleRs = mock(ResultSet.class);
        var psTools = mock(PreparedStatement.class);
        var toolsRs = mock(ResultSet.class);
        var psKnown = mock(PreparedStatement.class);
        var knownRs = mock(ResultSet.class);
        var psAgg = mock(PreparedStatement.class);
        var aggRs = mock(ResultSet.class);
        var psPending = mock(PreparedStatement.class);
        var pendingRs = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(conn);
        var psBySql = new LinkedHashMap<String, PreparedStatement>();
        psBySql.put("FROM confirm_context", psPending);
        psBySql.put("SUM(CASE WHEN sm.role", psAgg);
        psBySql.put("SELECT sm.role", psRole);
        psBySql.put("FROM tool_audit_log", psTools);
        psBySql.put("SELECT su.session_id FROM session_user", psKnown);
        psBySql.put("COUNT(DISTINCT su.user_id)", psSessions);
        psBySql.put("SELECT COUNT(*) FROM session_user", psNew);
        routeMonitorSql(conn, psBySql);
        when(psSessions.executeQuery()).thenReturn(sessionsRs);
        when(sessionsRs.next()).thenReturn(true, false);
        when(sessionsRs.getLong("total_sessions")).thenReturn(12L);
        when(sessionsRs.getLong("total_users")).thenReturn(3L);
        when(psNew.executeQuery()).thenReturn(newRs);
        when(newRs.next()).thenReturn(true, false);
        when(newRs.getLong(1)).thenReturn(7L);
        when(psRole.executeQuery()).thenReturn(roleRs);
        when(roleRs.next()).thenReturn(true, true, false);
        when(roleRs.getString("role")).thenReturn("USER", "ASSISTANT");
        when(roleRs.getLong("c")).thenReturn(20L, 18L);
        when(psTools.executeQuery()).thenReturn(toolsRs);
        when(toolsRs.next()).thenReturn(true, false);
        when(toolsRs.getLong(1)).thenReturn(5L);
        // 已登记会话：s1、s2
        when(psKnown.executeQuery()).thenReturn(knownRs);
        when(knownRs.next()).thenReturn(true, true, false);
        when(knownRs.getString("session_id")).thenReturn("s1", "s2");
        // slot 双形态：规范 "u1:s1"（取尾段）与 Channel "s2:gw-abc"（取前段）
        when(psAgg.executeQuery()).thenReturn(aggRs);
        when(aggRs.next()).thenReturn(true, true, false);
        when(aggRs.getString("session_id")).thenReturn("u1:s1", "s2:gw-abc");
        when(aggRs.getLong("total")).thenReturn(10L, 5L);
        when(aggRs.getLong("errors")).thenReturn(3L, 1L);
        when(psPending.executeQuery()).thenReturn(pendingRs);
        when(pendingRs.next()).thenReturn(true, false);
        when(pendingRs.getString("session_id")).thenReturn("s1");

        mockMvc.perform(get("/debug/monitor/overview"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.connected").value(true))
            .andExpect(jsonPath("$.total_sessions").value(12))
            .andExpect(jsonPath("$.total_users").value(3))
            .andExpect(jsonPath("$.new_sessions").value(7))
            .andExpect(jsonPath("$.total_turns").value(20))
            .andExpect(jsonPath("$.total_answers").value(18))
            .andExpect(jsonPath("$.total_messages").value(38))
            .andExpect(jsonPath("$.tool_calls").value(5))
            .andExpect(jsonPath("$.sessions_with_error").value(2))
            .andExpect(jsonPath("$.sessions_pending_confirm").value(1))
            .andExpect(jsonPath("$.sessions_with_problem").value(2));
    }

    /**
     * 概览统计必须跟随查询范围：user 限定会话/消息/工具三类数据源，时间窗按各自时间列截断；
     * 时间界是展示时区本地时间，必须经 TimeDisplay 转为 UTC 再绑定（库内 UTC 存储）。
     */
    @Test
    void monitorOverviewShouldScopeByUserAndTimeRange() throws Exception {
        stubConfirmTtl();
        var conn = mock(Connection.class);
        var ps = mock(PreparedStatement.class);
        var rs = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(false);

        var from = "2026-11-01 00:00:00";
        var to = "2026-11-30 23:59:59";
        mockMvc.perform(get("/debug/monitor/overview")
                .param("userId", "u1")
                .param("from", from)
                .param("to", to))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.connected").value(true));

        var sql = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(conn, org.mockito.Mockito.atLeastOnce()).prepareStatement(sql.capture());
        var joined = String.join("\n", sql.getAllValues());
        assertTrue(joined.contains("su.user_id = ?"), "会话/新增/已登记查询必须按用户过滤");
        assertTrue(joined.contains("su.updated_at >= ?"), "会话数应按范围内活跃时间统计");
        assertTrue(joined.contains("su.created_at >= ?"), "新增会话应按范围内创建时间统计");
        assertTrue(joined.contains("sm.created_at >= ?"), "消息指标应按范围内消息时间统计");
        assertTrue(joined.contains("SUBSTRING_INDEX(sm.session_id, ':', 1)"
            + " COLLATE utf8mb4_unicode_ci = su.session_id COLLATE utf8mb4_unicode_ci"),
            "按用户过滤消息需按 slot 双形态归属");
        assertTrue(joined.contains("EXISTS (SELECT 1 FROM session_user su"), "工具指标应带用户归属条件");
        var toolSql = sql.getAllValues().stream()
            .filter(s -> s.contains("FROM tool_audit_log t"))
            .map(s -> s.replaceAll("\\s+", " "))
            .findFirst().orElseThrow();
        assertTrue(toolSql.contains("AND EXISTS (SELECT 1 FROM session_user su"),
            "工具计数应按已登记会话归属用户");
        assertTrue(toolSql.contains("COLLATE utf8mb4_unicode_ci"),
            "跨表 slot 比较必须显式排序规则：tool_audit_log 为基线 0900_ai_ci，直接比较会报 Illegal mix of collations");

        var bound = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(ps, org.mockito.Mockito.atLeastOnce()).setString(anyInt(), bound.capture());
        assertTrue(bound.getAllValues().containsAll(List.of(
                TimeDisplay.parseQueryBoundToUtcSql(from, false),
                TimeDisplay.parseQueryBoundToUtcSql(to, true))),
            "时间窗必须转为 UTC 后绑定: " + bound.getAllValues());
        assertTrue(!bound.getAllValues().contains(from), "不得原样绑定展示时区时间");
    }

    @Test
    void monitorEndpointsShouldDefaultToLastOneDayWhenTimeRangeOmitted() throws Exception {
        stubConfirmTtl();
        var conn = mock(Connection.class);
        var ps = mock(PreparedStatement.class);
        var rs = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(false);

        mockMvc.perform(get("/debug/monitor/overview"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.connected").value(true));
        mockMvc.perform(get("/debug/monitor/tools"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.connected").value(true));
        mockMvc.perform(get("/debug/monitor/sessions"))
            .andExpect(status().isOk());
        mockMvc.perform(get("/debug/monitor/messages"))
            .andExpect(status().isOk());
        mockMvc.perform(get("/debug/monitor/qa-export"))
            .andExpect(status().isOk());

        var sqlCap = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(conn, org.mockito.Mockito.atLeastOnce()).prepareStatement(sqlCap.capture());
        var allSql = sqlCap.getAllValues();
        assertTrue(allSql.stream().anyMatch(s -> s.contains("su.updated_at >= ?") && s.contains("su.updated_at <= ?")));
        assertTrue(allSql.stream().anyMatch(s -> s.contains("su.created_at >= ?") && s.contains("su.created_at <= ?")));
        assertTrue(allSql.stream().anyMatch(s -> s.contains("sm.created_at >= ?") && s.contains("sm.created_at <= ?")));
        assertTrue(allSql.stream().anyMatch(s -> s.contains("t.created_at >= ?") && s.contains("t.created_at <= ?")));
        assertTrue(allSql.stream().anyMatch(s -> s.contains("s.created_at >= ?") && s.contains("s.created_at <= ?")));
        assertTrue(allSql.stream().anyMatch(s -> s.contains("ORDER BY su.session_id, sm.id LIMIT ?") && s.contains("sm.created_at >= ?")));
    }

    /** 幽灵 slot（前缀/后缀都不在 session_user 中，如已清理会话的网关键）必须被忽略，不得计数 */
    @Test
    void monitorOverviewShouldIgnoreUnknownSlot() throws Exception {
        stubConfirmTtl();
        var conn = mock(Connection.class);
        var psSessions = mock(PreparedStatement.class);
        var sessionsRs = mock(ResultSet.class);
        var psNew = mock(PreparedStatement.class);
        var newRs = mock(ResultSet.class);
        var psRole = mock(PreparedStatement.class);
        var roleRs = mock(ResultSet.class);
        var psTools = mock(PreparedStatement.class);
        var toolsRs = mock(ResultSet.class);
        var psKnown = mock(PreparedStatement.class);
        var knownRs = mock(ResultSet.class);
        var psAgg = mock(PreparedStatement.class);
        var aggRs = mock(ResultSet.class);
        var psPending = mock(PreparedStatement.class);
        var pendingRs = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(conn);
        var psBySql = new LinkedHashMap<String, PreparedStatement>();
        psBySql.put("FROM confirm_context", psPending);
        psBySql.put("SUM(CASE WHEN sm.role", psAgg);
        psBySql.put("SELECT sm.role", psRole);
        psBySql.put("FROM tool_audit_log", psTools);
        psBySql.put("SELECT su.session_id FROM session_user", psKnown);
        psBySql.put("COUNT(DISTINCT su.user_id)", psSessions);
        psBySql.put("SELECT COUNT(*) FROM session_user", psNew);
        routeMonitorSql(conn, psBySql);
        when(psSessions.executeQuery()).thenReturn(sessionsRs);
        when(sessionsRs.next()).thenReturn(true, false);
        when(psNew.executeQuery()).thenReturn(newRs);
        when(newRs.next()).thenReturn(false);
        when(psRole.executeQuery()).thenReturn(roleRs);
        when(roleRs.next()).thenReturn(false);
        when(psTools.executeQuery()).thenReturn(toolsRs);
        when(toolsRs.next()).thenReturn(false);
        when(psKnown.executeQuery()).thenReturn(knownRs);
        when(knownRs.next()).thenReturn(false);              // 无已登记会话
        when(psAgg.executeQuery()).thenReturn(aggRs);
        when(aggRs.next()).thenReturn(true, false);
        when(aggRs.getString("session_id")).thenReturn("peer:gw-abc"); // 两段都不命中 → 跳过
        when(aggRs.getLong("total")).thenReturn(9L);
        when(aggRs.getLong("errors")).thenReturn(5L);
        when(psPending.executeQuery()).thenReturn(pendingRs);
        when(pendingRs.next()).thenReturn(false);

        mockMvc.perform(get("/debug/monitor/overview"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.sessions_with_error").value(0))
            .andExpect(jsonPath("$.sessions_with_problem").value(0));
    }

    @Test
    void monitorToolsShouldAggregatePerToolAndReturnRecent() throws Exception {
        stubConfirmTtl();
        var conn = mock(Connection.class);
        var psErrors = mock(PreparedStatement.class);
        var errRs = mock(ResultSet.class);
        var psTools = mock(PreparedStatement.class);
        var aggRs = mock(ResultSet.class);
        var psRecent = mock(PreparedStatement.class);
        var recentRs = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(conn);
        var psBySql = new LinkedHashMap<String, PreparedStatement>();
        psBySql.put("GROUP BY s.tool_name", psTools);
        psBySql.put("LEFT JOIN tool_audit_log e", psRecent);
        routeMonitorSql(conn, psBySql);
        when(psErrors.executeQuery()).thenReturn(errRs);
        when(psTools.executeQuery()).thenReturn(aggRs);
        when(psRecent.executeQuery()).thenReturn(recentRs);

        // 失败聚合：get_weather 1 次失败；聚合：get_weather 12 次（最近 10:00 +08:00）
        when(errRs.next()).thenReturn(true, false);
        when(errRs.getString("tool_name")).thenReturn("get_weather");
        when(errRs.getLong("errors")).thenReturn(1L);
        when(aggRs.next()).thenReturn(true, false);
        when(aggRs.getString("tool_name")).thenReturn("get_weather");
        when(aggRs.getLong("calls")).thenReturn(12L);
        when(aggRs.getLong("errors")).thenReturn(1L);
        var lastCall = utc("2026-11-21T02:00:00Z");
        when(aggRs.getTimestamp("last_call")).thenReturn(lastCall);
        // 最近明细：1 成功 1 失败
        when(recentRs.next()).thenReturn(true, true, false);
        when(recentRs.getTimestamp("created_at"))
            .thenReturn(lastCall, utc("2026-11-21T01:00:00Z"));
        when(recentRs.getString("tool_name")).thenReturn("get_weather", "web_fetch");
        when(recentRs.getString("session_id")).thenReturn("s1", "s2");
        when(recentRs.getString("tool_call_id")).thenReturn("c-1", "c-2");
        when(recentRs.getString("result_state")).thenReturn("success", "error");

        mockMvc.perform(get("/debug/monitor/tools"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.connected").value(true))
            .andExpect(jsonPath("$.tools[0].tool_name").value("get_weather"))
            .andExpect(jsonPath("$.tools[0].calls").value(12))
            .andExpect(jsonPath("$.tools[0].errors").value(1))
            .andExpect(jsonPath("$.tools[0].last_call").value(TimeDisplay.format(lastCall)))
            .andExpect(jsonPath("$.tools[0].today").doesNotExist())
            .andExpect(jsonPath("$.recent[0].tool_name").value("get_weather"))
            .andExpect(jsonPath("$.recent[0].created_at").value(TimeDisplay.format(lastCall)))
            .andExpect(jsonPath("$.recent[0].result_state").value("success"))
            .andExpect(jsonPath("$.recent[1].result_state").value("error"));

        // limit 钳制透传
        mockMvc.perform(get("/debug/monitor/tools").param("limit", "10"))
            .andExpect(status().isOk());
    }

    /**
     * issue #428 SQL 回归：最近明细的 END 行匹配必须限定同会话 + START 之后最早
     * （供应商短 id 如 call_0 跨会话/跨轮复用，否则状态串扰且行数翻倍）。
     */
    @Test
    void monitorToolsRecentSqlShouldScopeJoinBySession() throws Exception {
        stubConfirmTtl();
        var conn = mock(Connection.class);
        var psErrors = mock(PreparedStatement.class);
        var errRs = mock(ResultSet.class);
        var psTools = mock(PreparedStatement.class);
        var aggRs = mock(ResultSet.class);
        var psRecent = mock(PreparedStatement.class);
        var recentRs = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(conn);
        var psBySql = new LinkedHashMap<String, PreparedStatement>();
        psBySql.put("FROM tool_audit_log t WHERE t.state = 'TOOL_RESULT_END'", psErrors);
        psBySql.put("LEFT JOIN tool_audit_log e", psRecent);
        psBySql.put("GROUP BY s.tool_name", psTools);
        routeMonitorSql(conn, psBySql);
        when(psErrors.executeQuery()).thenReturn(errRs);
        when(psTools.executeQuery()).thenReturn(aggRs);
        when(psRecent.executeQuery()).thenReturn(recentRs);
        when(errRs.next()).thenReturn(false);
        when(aggRs.next()).thenReturn(false);
        when(recentRs.next()).thenReturn(false);

        mockMvc.perform(get("/debug/monitor/tools"))
            .andExpect(status().isOk());

        org.mockito.ArgumentCaptor<String> sql =
            org.mockito.ArgumentCaptor.forClass(String.class);
        verify(conn, org.mockito.Mockito.atLeastOnce()).prepareStatement(sql.capture());
        var recentSql = sql.getAllValues().stream()
            .filter(s -> s.contains("LEFT JOIN tool_audit_log e"))
            .findFirst()
            .orElseThrow();
        assertTrue(recentSql.contains("e2.session_id = s.session_id"),
            "END 行匹配必须限定同会话: " + recentSql);
        assertTrue(recentSql.contains("e2.created_at >= s.created_at"),
            "END 行匹配必须限定 START 之后（同会话短 id 跨轮复用取最早 END）: " + recentSql);
    }

    @Test
    void monitorOverviewShouldReportConnectionError() throws Exception {
        when(dataSource.getConnection()).thenThrow(new RuntimeException("db down"));

        mockMvc.perform(get("/debug/monitor/overview"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.connected").value(false))
            .andExpect(jsonPath("$.error").value("db down"));
    }

    @Test
    void monitorSessionsShouldReturnFilteredList() throws Exception {
        stubConfirmTtl();
        var conn = mock(Connection.class);
        var psKnown = mock(PreparedStatement.class);
        var knownRs = mock(ResultSet.class);
        var psAgg = mock(PreparedStatement.class);
        var aggRs = mock(ResultSet.class);
        var psPending = mock(PreparedStatement.class);
        var pendingRs = mock(ResultSet.class);
        var ps = mock(PreparedStatement.class);
        var rs = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(conn);
        var psBySql = new LinkedHashMap<String, PreparedStatement>();
        psBySql.put("FROM confirm_context", psPending);
        psBySql.put("SUM(CASE WHEN sm.role", psAgg);
        psBySql.put("FROM session_message", psAgg);
        psBySql.put("SELECT su.session_id FROM session_user", psKnown);
        psBySql.put("LEFT JOIN agent_state a", ps);
        routeMonitorSql(conn, psBySql);
        when(psPending.executeQuery()).thenReturn(pendingRs);
        when(ps.executeQuery()).thenReturn(rs);
        when(knownRs.next()).thenReturn(true, false);
        when(knownRs.getString("session_id")).thenReturn("s1");
        when(aggRs.next()).thenReturn(false);
        when(pendingRs.next()).thenReturn(false);
        when(rs.next()).thenReturn(true, false);
        when(psKnown.executeQuery()).thenReturn(knownRs);
        when(psAgg.executeQuery()).thenReturn(aggRs);
        when(rs.getString("session_id")).thenReturn("s1");
        when(rs.getString("user_id")).thenReturn("alice");
        when(rs.getString("remark")).thenReturn("hello title");
        when(rs.getString("model")).thenReturn("gpt-4");
        when(rs.getTimestamp("updated_at")).thenReturn(java.sql.Timestamp.valueOf("2026-10-10 10:00:00"));
        when(rs.getTimestamp("created_at")).thenReturn(java.sql.Timestamp.valueOf("2026-10-09 09:00:00"));

        mockMvc.perform(get("/debug/monitor/sessions").param("userId", "alice"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.count").value(1))
            .andExpect(jsonPath("$.hasMore").value(false))
            .andExpect(jsonPath("$.sessions[0].session_id").value("s1"))
            .andExpect(jsonPath("$.sessions[0].user_id").value("alice"))
            .andExpect(jsonPath("$.sessions[0].title").value("hello title"))
            .andExpect(jsonPath("$.sessions[0].message_count").value(0))
            .andExpect(jsonPath("$.sessions[0].turn_count").value(0))
            .andExpect(jsonPath("$.sessions[0].has_error").value(false))
            .andExpect(jsonPath("$.sessions[0].error_count").value(0))
            .andExpect(jsonPath("$.sessions[0].pending_confirm").value(false));
    }

    @Test
    void monitorSessionsOnlyProblemShouldFilterToFailedSessions() throws Exception {
        stubConfirmTtl();
        var conn = mock(Connection.class);
        var psKnown = mock(PreparedStatement.class);
        var knownRs = mock(ResultSet.class);
        var psAgg = mock(PreparedStatement.class);
        var aggRs = mock(ResultSet.class);
        var psPending = mock(PreparedStatement.class);
        var pendingRs = mock(ResultSet.class);
        var ps = mock(PreparedStatement.class);
        var rs = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(conn);
        var psBySql = new LinkedHashMap<String, PreparedStatement>();
        psBySql.put("FROM confirm_context", psPending);
        psBySql.put("SUM(CASE WHEN sm.role", psAgg);
        psBySql.put("SELECT su.session_id FROM session_user", psKnown);
        psBySql.put("LEFT JOIN agent_state a", ps);
        routeMonitorSql(conn, psBySql);
        when(psPending.executeQuery()).thenReturn(pendingRs);
        when(psKnown.executeQuery()).thenReturn(knownRs);
        when(psAgg.executeQuery()).thenReturn(aggRs);
        when(ps.executeQuery()).thenReturn(rs);
        when(knownRs.next()).thenReturn(true, true, false);
        when(knownRs.getString("session_id")).thenReturn("s1", "s2");
        // 归档 slot 为 Channel 形态 "{会话}:{网关键}"：应按前段归属到 s1（修复前按尾段会成幽灵）
        when(aggRs.next()).thenReturn(true, false);
        when(aggRs.getString("session_id")).thenReturn("s1:gw-abcdef123456");
        when(aggRs.getLong("total")).thenReturn(4L);
        when(aggRs.getLong("turns")).thenReturn(2L);
        when(aggRs.getLong("errors")).thenReturn(2L);
        when(pendingRs.next()).thenReturn(false);
        // 两行会话：s1 有工具失败、s2 正常 → 仅异常过滤后只剩 s1
        when(rs.next()).thenReturn(true, true, false);
        when(rs.getString("session_id")).thenReturn("s1", "s2");
        when(rs.getString("user_id")).thenReturn("alice", "bob");
        when(rs.getString("remark")).thenReturn("failed one", "ok one");
        when(rs.getString("model")).thenReturn("", "");
        when(rs.getTimestamp("updated_at")).thenReturn(java.sql.Timestamp.valueOf("2026-10-10 10:00:00"));
        when(rs.getTimestamp("created_at")).thenReturn(java.sql.Timestamp.valueOf("2026-10-09 09:00:00"));

        mockMvc.perform(get("/debug/monitor/sessions").param("onlyProblem", "true"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.count").value(1))
            .andExpect(jsonPath("$.sessions[0].session_id").value("s1"))
            .andExpect(jsonPath("$.sessions[0].message_count").value(4))
            .andExpect(jsonPath("$.sessions[0].turn_count").value(2))
            .andExpect(jsonPath("$.sessions[0].has_error").value(true))
            .andExpect(jsonPath("$.sessions[0].error_count").value(2));
    }

    @Test
    void monitorSessionsShouldReportError() throws Exception {
        when(dataSource.getConnection()).thenThrow(new RuntimeException("db down"));

        mockMvc.perform(get("/debug/monitor/sessions"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.sessions").isEmpty())
            .andExpect(jsonPath("$.error").value("db down"));
    }

    // ---------- monitor messages（对话日志 + 正文检索，issue #206） ----------

    @Test
    void monitorMessagesShouldFilterByConversationText() throws Exception {
        var conn = mock(Connection.class);
        var ps = mock(PreparedStatement.class);
        var rs = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);
        // 两行都命中 SQL 粗筛（msg_data LIKE），但第二行正文不含关键词（命中 JSON 字段名）→ 精确过滤丢弃
        when(rs.next()).thenReturn(true, true, false);
        when(rs.getLong("id")).thenReturn(11L, 12L);
        when(rs.getString("session_id")).thenReturn("u1:s1", "u1:s1");
        when(rs.getString("business_sid")).thenReturn("s1", "s1");
        when(rs.getString("user_id")).thenReturn("alice", "alice");
        when(rs.getString("remark")).thenReturn("退款咨询", "退款咨询");
        when(rs.getString("role")).thenReturn("USER", "ASSISTANT");
        when(rs.getString("msg_id")).thenReturn("m1", "m2");
        when(rs.getString("trace_id")).thenReturn("4bf92f3577b34da6a3ce929d0e0e4736", null);
        when(rs.getString("msg_data")).thenReturn(
            "{\"id\":\"m1\",\"role\":\"USER\",\"content\":[{\"type\":\"text\",\"text\":\"我要退款\"}]}",
            "{\"id\":\"m2\",\"role\":\"ASSISTANT\",\"content\":[{\"type\":\"text\",\"text\":\"无关回答\"}]}");
        when(rs.getTimestamp("created_at")).thenReturn(
            java.sql.Timestamp.valueOf("2026-10-29 10:00:00"));

        mockMvc.perform(get("/debug/monitor/messages").param("keyword", "退款"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.count").value(1))
            .andExpect(jsonPath("$.messages[0].session_id").value("s1"))
            .andExpect(jsonPath("$.messages[0].user_id").value("alice"))
            .andExpect(jsonPath("$.messages[0].title").value("退款咨询"))
            .andExpect(jsonPath("$.messages[0].role").value("user"))
            .andExpect(jsonPath("$.messages[0].content").value("我要退款"))
            .andExpect(jsonPath("$.messages[0].msg_id").value("m1"))
            .andExpect(jsonPath("$.messages[0].trace_id").value("4bf92f3577b34da6a3ce929d0e0e4736"))
            .andExpect(jsonPath("$.messages[0].content_truncated").value(false))
            .andExpect(jsonPath("$.scan_capped").value(false));

        var sqlCap = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(conn).prepareStatement(sqlCap.capture());
        var sql = sqlCap.getValue();
        assertTrue(sql.contains("JOIN session_user su"), "slot 归属经 session_user 解析");
        assertTrue(sql.contains("sm.role IN ('USER', 'ASSISTANT')"), "只出真实问答消息");
        assertTrue(sql.endsWith("ORDER BY sm.id DESC LIMIT ?"));
    }

    @Test
    void monitorMessagesShouldPreserveStageTagsWhenStageProgressDisabled() throws Exception {
        var conn = mock(Connection.class);
        var ps = mock(PreparedStatement.class);
        var rs = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true, false);
        when(rs.getLong("id")).thenReturn(21L);
        when(rs.getString("session_id")).thenReturn("u1:s2");
        when(rs.getString("business_sid")).thenReturn("s2");
        when(rs.getString("user_id")).thenReturn("alice");
        when(rs.getString("remark")).thenReturn("测试");
        when(rs.getString("role")).thenReturn("ASSISTANT");
        when(rs.getString("msg_id")).thenReturn("m21");
        when(rs.getString("trace_id")).thenReturn(null);
        when(rs.getString("msg_data")).thenReturn(
            "{\"id\":\"m21\",\"role\":\"ASSISTANT\",\"content\":[{\"type\":\"text\",\"text\":\"<stage>部署阶段</stage>正文结果885\"}]}");
        when(rs.getTimestamp("created_at")).thenReturn(
            java.sql.Timestamp.valueOf("2026-11-29 10:00:00"));

        var prev = org.springframework.test.util.ReflectionTestUtils.getField(controller, "stageProgressConfig");
        org.springframework.test.util.ReflectionTestUtils.setField(
            controller, "stageProgressConfig", new io.agentmanager.framework.config.StageProgressConfig(false));
        try {
            mockMvc.perform(get("/debug/monitor/messages"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.count").value(1))
                .andExpect(jsonPath("$.messages[0].content").value("<stage>部署阶段</stage>正文结果885"));
        } finally {
            org.springframework.test.util.ReflectionTestUtils.setField(controller, "stageProgressConfig", prev);
        }
    }

    @Test
    void monitorMessagesShouldPaginateInMemory() throws Exception {
        var conn = mock(Connection.class);
        var ps = mock(PreparedStatement.class);
        var rs = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true, true, false);
        when(rs.getLong("id")).thenReturn(1L, 2L);
        when(rs.getString("session_id")).thenReturn("u1:s1", "u1:s1");
        when(rs.getString("business_sid")).thenReturn("s1", "s1");
        when(rs.getString("user_id")).thenReturn("alice", "alice");
        when(rs.getString("remark")).thenReturn("", "");
        when(rs.getString("role")).thenReturn("USER", "ASSISTANT");
        when(rs.getString("msg_id")).thenReturn("m1", "m2");
        when(rs.getString("msg_data")).thenReturn(
            "{\"id\":\"m1\",\"role\":\"USER\",\"content\":[{\"type\":\"text\",\"text\":\"first\"}]}",
            "{\"id\":\"m2\",\"role\":\"ASSISTANT\",\"content\":[{\"type\":\"text\",\"text\":\"second\"}]}");

        mockMvc.perform(get("/debug/monitor/messages")
                .param("limit", "1").param("offset", "0"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.count").value(1))
            .andExpect(jsonPath("$.total").value(2))
            .andExpect(jsonPath("$.hasMore").value(true))
            .andExpect(jsonPath("$.messages[0].content").value("first"));
    }

    @Test
    void monitorMessagesShouldReportError() throws Exception {
        when(dataSource.getConnection()).thenThrow(new RuntimeException("db down"));

        mockMvc.perform(get("/debug/monitor/messages").param("keyword", "退款"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.messages").isEmpty())
            .andExpect(jsonPath("$.error").value("db down"));
    }

    @Test
    void monitorMessagesShouldSetScanCappedWhenScanWindowExceeded() throws Exception {
        // 关键词检索扫描窗口封顶（issue #206）：SQL 粗筛恰好吐出 SCAN_LIMIT+1 行，
        // 第 1001 次扫描置位 scan_capped 并停止——护栏静默失效时监控页在大库下退化为无界扫描
        var conn = mock(Connection.class);
        var ps = mock(PreparedStatement.class);
        var rs = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);
        // rs.next() 恰好 1001 次返回 true（第 1001 次 → scanned=1001 > SCAN_LIMIT → 置位 break）
        var nextCalls = new java.util.concurrent.atomic.AtomicInteger();
        when(rs.next()).thenAnswer(inv -> nextCalls.incrementAndGet() <= 1001);
        // id 必须递增：默认 0 会被 seen 去重全部跳过（rows=0，count/total 断言必失败）
        var idSeq = new java.util.concurrent.atomic.AtomicInteger();
        when(rs.getLong("id")).thenAnswer(inv -> (long) idSeq.incrementAndGet());
        when(rs.getString("business_sid")).thenReturn("s1");
        when(rs.getString("user_id")).thenReturn("alice");
        when(rs.getString("remark")).thenReturn("退款咨询");
        when(rs.getString("role")).thenReturn("USER");
        when(rs.getString("msg_id")).thenReturn("m1");
        when(rs.getString("trace_id")).thenReturn(null);
        when(rs.getString("msg_data")).thenReturn(
            "{\"id\":\"m1\",\"role\":\"USER\",\"content\":[{\"type\":\"text\",\"text\":\"我要退款\"}]}");
        when(rs.getTimestamp("created_at")).thenReturn(java.sql.Timestamp.valueOf("2026-10-29 10:00:00"));

        mockMvc.perform(get("/debug/monitor/messages").param("keyword", "退款"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.scan_capped").value(true))
            .andExpect(jsonPath("$.count").value(100))
            .andExpect(jsonPath("$.total").value(1000));

        // 扫描窗口 = SCAN_LIMIT+1（1000 封顶 + 1 行判定截断），与钳制后的 limit 无关
        verify(ps).setInt(anyInt(), org.mockito.ArgumentMatchers.eq(1001));
    }

    @Test
    void monitorMessagesShouldClampLimitBounds() throws Exception {
        // limit 钳制 [1,500]（对照 logsShouldClampLimitWithinBounds 的下游钳制值写法）：
        // 0 → 1、9999 → 500；ps.setInt 绑定的是 scanLimit = offset + cappedLimit + 1（2 / 501）
        var conn = mock(Connection.class);
        var ps = mock(PreparedStatement.class);
        var rs = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(false);

        mockMvc.perform(get("/debug/monitor/messages").param("limit", "0"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.limit").value(1))
            .andExpect(jsonPath("$.messages").isEmpty());
        mockMvc.perform(get("/debug/monitor/messages").param("limit", "9999"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.limit").value(500));

        verify(ps).setInt(anyInt(), org.mockito.ArgumentMatchers.eq(2));    // limit=0 → cappedLimit=1 → scanLimit=0+1+1
        verify(ps).setInt(anyInt(), org.mockito.ArgumentMatchers.eq(501));  // limit=9999 → cappedLimit=500 → scanLimit=0+500+1
    }

    // ---------- monitor qa export（范围内提问/回答导出 CSV） ----------

    @Test
    void qaExportShouldPairTurnsAndScopeTimeToQuestions() throws Exception {
        var conn = mock(Connection.class);
        var ps = mock(PreparedStatement.class);
        var rs = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true, true, true, true, true, false);
        when(rs.getLong("id")).thenReturn(1L, 2L, 3L, 4L, 5L);
        when(rs.getString("business_sid")).thenReturn("s1");
        when(rs.getString("user_id")).thenReturn("u1");
        when(rs.getString("remark")).thenReturn("退款咨询");
        when(rs.getString("session_id")).thenReturn("u1:s1");
        when(rs.getString("role")).thenReturn("USER", "ASSISTANT", "ASSISTANT", "USER", "ASSISTANT");
        when(rs.getString("msg_data")).thenReturn(
            "{\"id\":\"q1\",\"role\":\"USER\",\"content\":[{\"type\":\"text\",\"text\":\"退款怎么处理\"}]}",
            "{\"id\":\"a1\",\"role\":\"ASSISTANT\",\"content\":[{\"type\":\"text\",\"text\":\"先提交申请\"}]}",
            "{\"id\":\"a2\",\"role\":\"ASSISTANT\",\"content\":[{\"type\":\"text\",\"text\":\"然后等待审核\"}]}",
            "{\"id\":\"q2\",\"role\":\"USER\",\"content\":[{\"type\":\"text\",\"text\":\"范围外的问题\"}]}",
            "{\"id\":\"a3\",\"role\":\"ASSISTANT\",\"content\":[{\"type\":\"text\",\"text\":\"范围外的回答\"}]}");
        when(rs.getString("trace_id")).thenReturn("t-q", "t-a", null, "t-q2", "t-a2");
        // 提问/回答时间 = 10:00 +08:00（库内 UTC）
        var askedAt = utc("2026-11-01T02:00:00Z");
        when(rs.getTimestamp("created_at")).thenReturn(
            askedAt,
            utc("2026-11-01T02:00:05Z"),
            utc("2026-11-01T02:00:10Z"),
            utc("2026-11-02T02:00:00Z"),
            utc("2026-11-02T02:00:05Z"));

        var result = mockMvc.perform(get("/debug/monitor/qa-export")
                .param("userId", "u1")
                .param("from", "2026-11-01 00:00:00")
                .param("to", "2026-11-01 23:59:59"))
            .andExpect(status().isOk())
            .andExpect(content().contentTypeCompatibleWith("text/csv"))
            .andExpect(header().string("X-Export-Truncated", "false"))
            .andExpect(header().string("X-Export-Turns", "1"))
            .andReturn();
        var csv = result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(csv.startsWith("\uFEFF"), "CSV 必须带 UTF-8 BOM（Excel 中文兼容）");
        assertTrue(csv.contains("\"u1\",\"s1\",\"退款咨询\""), "首列应含用户/会话/标题");
        assertTrue(csv.contains(TimeDisplay.format(askedAt)), "提问时间必须按展示时区（TimeDisplay）输出");
        assertTrue(csv.contains("退款怎么处理"), "提问必须导出");
        assertTrue(csv.contains("先提交申请"), "回答必须导出");
        assertTrue(csv.contains("然后等待审核"), "同轮多条助手消息应合并");
        assertTrue(csv.contains("\"t-q\""), "优先使用提问侧的 trace_id");
        assertTrue(!csv.contains("范围外的问题"), "提问时间晚于 to 的轮次不得导出");

        var sqlCap = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(conn).prepareStatement(sqlCap.capture());
        var sql = sqlCap.getValue().replaceAll("\\s+", " ");
        assertTrue(sql.contains("su.user_id = ?"), "用户过滤必须下推 SQL");
        assertTrue(sql.contains("sm.created_at >= ?"), "时间下界必须下推 SQL");
        assertTrue(sql.contains("ORDER BY su.session_id, sm.id"), "按会话 + 归档序扫描以配对轮次");
        verify(ps).setString(1, "message");
        verify(ps).setString(2, "u1");
        verify(ps).setString(3, TimeDisplay.parseQueryBoundToUtcSql("2026-11-01 00:00:00", false));
    }

    /** to 与 /monitor/messages 同口径——展示时区本地时间（仅日期 = 当日末），不得按 JVM/UTC 时区解释 */
    @ParameterizedTest
    @ValueSource(strings = {"2026-11-01 23:59:59", "2026-11-01"})
    void qaExportShouldInterpretToUpperBoundInDisplayZone(String to) throws Exception {
        var conn = mock(Connection.class);
        var ps = mock(PreparedStatement.class);
        var rs = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true, true, true, true, false);
        when(rs.getLong("id")).thenReturn(1L, 2L, 3L, 4L);
        when(rs.getString("business_sid")).thenReturn("s1");
        when(rs.getString("user_id")).thenReturn("u1");
        when(rs.getString("remark")).thenReturn("跨日");
        when(rs.getString("role")).thenReturn("USER", "ASSISTANT", "USER", "ASSISTANT");
        when(rs.getString("msg_data")).thenReturn(
            "{\"id\":\"q1\",\"role\":\"USER\",\"content\":[{\"type\":\"text\",\"text\":\"当日末提问\"}]}",
            "{\"id\":\"a1\",\"role\":\"ASSISTANT\",\"content\":[{\"type\":\"text\",\"text\":\"当日末回答\"}]}",
            "{\"id\":\"q2\",\"role\":\"USER\",\"content\":[{\"type\":\"text\",\"text\":\"次日零点提问\"}]}",
            "{\"id\":\"a2\",\"role\":\"ASSISTANT\",\"content\":[{\"type\":\"text\",\"text\":\"次日零点回答\"}]}");
        // 23:59 / 次日 00:00（+08:00 展示时区）= 15:59 / 16:00 UTC：按 UTC 解释 to 会把次日提问算进范围
        when(rs.getTimestamp("created_at")).thenReturn(
            utc("2026-11-01T15:59:00Z"),
            utc("2026-11-01T15:59:05Z"),
            utc("2026-11-01T16:00:00Z"),
            utc("2026-11-01T16:00:05Z"));

        var result = mockMvc.perform(get("/debug/monitor/qa-export").param("to", to))
            .andExpect(status().isOk())
            .andExpect(header().string("X-Export-Turns", "1"))
            .andReturn();
        var csv = result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(csv.contains("当日末提问"), "to 之前的提问必须导出（to=" + to + "）");
        assertTrue(!csv.contains("次日零点提问"), "展示时区次日的提问不得导出（to=" + to + "）");
    }

    /** 无法解析的 to：忽略时间上界（告警），不让导出整体失败 */
    @Test
    void qaExportShouldIgnoreUnparsableToUpperBound() throws Exception {
        var conn = mock(Connection.class);
        var ps = mock(PreparedStatement.class);
        var rs = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true, false);
        when(rs.getLong("id")).thenReturn(1L);
        when(rs.getString("business_sid")).thenReturn("s1");
        when(rs.getString("user_id")).thenReturn("u1");
        when(rs.getString("remark")).thenReturn("标题");
        when(rs.getString("role")).thenReturn("USER");
        when(rs.getString("msg_data")).thenReturn(
            "{\"id\":\"q1\",\"role\":\"USER\",\"content\":[{\"type\":\"text\",\"text\":\"问题\"}]}");
        when(rs.getTimestamp("created_at")).thenReturn(utc("2026-11-01T02:00:00Z"));

        var result = mockMvc.perform(get("/debug/monitor/qa-export").param("to", "not-a-time"))
            .andExpect(status().isOk())
            .andExpect(header().string("X-Export-Turns", "1"))
            .andReturn();
        var csv = result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(csv.contains("问题"), "to 无法解析时不得因时间上界丢弃轮次");
    }

    /** 关键词在轮级匹配提问或回答：回答命中也要导出整轮，不破坏提问-回答配对 */
    @Test
    void qaExportShouldFilterTurnsByKeyword() throws Exception {
        var conn = mock(Connection.class);
        var ps = mock(PreparedStatement.class);
        var rs = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true, true, true, true, false);
        when(rs.getLong("id")).thenReturn(1L, 2L, 3L, 4L);
        when(rs.getString("business_sid")).thenReturn("s1");
        when(rs.getString("user_id")).thenReturn("u1");
        when(rs.getString("remark")).thenReturn("天气");
        when(rs.getString("role")).thenReturn("USER", "ASSISTANT", "USER", "ASSISTANT");
        when(rs.getString("msg_data")).thenReturn(
            "{\"id\":\"q1\",\"role\":\"USER\",\"content\":[{\"type\":\"text\",\"text\":\"今天天气\"}]}",
            "{\"id\":\"a1\",\"role\":\"ASSISTANT\",\"content\":[{\"type\":\"text\",\"text\":\"晴朗\"}]}",
            "{\"id\":\"q2\",\"role\":\"USER\",\"content\":[{\"type\":\"text\",\"text\":\"明天安排\"}]}",
            "{\"id\":\"a2\",\"role\":\"ASSISTANT\",\"content\":[{\"type\":\"text\",\"text\":\"开会\"}]}");
        when(rs.getTimestamp("created_at")).thenReturn(
            java.sql.Timestamp.valueOf("2026-11-01 10:00:00"));

        var result = mockMvc.perform(get("/debug/monitor/qa-export").param("keyword", "晴朗"))
            .andExpect(status().isOk())
            .andExpect(header().string("X-Export-Turns", "1"))
            .andReturn();
        var csv = result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(csv.contains("今天天气") && csv.contains("晴朗"), "回答命中的轮次必须整体导出");
        assertTrue(!csv.contains("明天安排"), "未命中的轮次必须过滤");
    }

    /** CSV 转义：引号双写、含逗号/换行仍保持单元格完整（RFC4180） */
    @Test
    void qaExportShouldEscapeCsvCells() throws Exception {
        var conn = mock(Connection.class);
        var ps = mock(PreparedStatement.class);
        var rs = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true, true, false);
        when(rs.getLong("id")).thenReturn(1L, 2L);
        when(rs.getString("business_sid")).thenReturn("s1");
        when(rs.getString("user_id")).thenReturn("u1");
        when(rs.getString("remark")).thenReturn("标题,带逗号");
        when(rs.getString("role")).thenReturn("USER", "ASSISTANT");
        when(rs.getString("msg_data")).thenReturn(
            "{\"id\":\"q1\",\"role\":\"USER\",\"content\":[{\"type\":\"text\",\"text\":\"你好,\\\"世界\\\"\\n第二行\"}]}",
            "{\"id\":\"a1\",\"role\":\"ASSISTANT\",\"content\":[{\"type\":\"text\",\"text\":\"回答\"}]}");
        when(rs.getTimestamp("created_at")).thenReturn(
            java.sql.Timestamp.valueOf("2026-11-01 10:00:00"));

        var result = mockMvc.perform(get("/debug/monitor/qa-export"))
            .andExpect(status().isOk())
            .andReturn();
        var csv = result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(csv.contains("\"标题,带逗号\""), "逗号必须在引号内");
        assertTrue(csv.contains("\"\"世界\"\""), "内部引号必须双写");
        assertTrue(csv.contains("第二行"), "单元格内换行必须保留");
    }

    @Test
    void qaExportShouldNeutralizeCsvFormulaPrefixes905() throws Exception {
        var conn = mock(Connection.class);
        var ps = mock(PreparedStatement.class);
        var rs = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true, true, true, true, false);
        when(rs.getLong("id")).thenReturn(1L, 2L, 3L, 4L);
        when(rs.getString("business_sid")).thenReturn("s1", "s1", "s2", "s2");
        when(rs.getString("user_id")).thenReturn("u1");
        when(rs.getString("remark")).thenReturn("=HYPERLINK(\"https://evil\")", "\t@SUM(A1)");
        when(rs.getString("role")).thenReturn("USER", "ASSISTANT", "USER", "ASSISTANT");
        when(rs.getString("msg_data")).thenReturn(
            "{\"id\":\"q1\",\"role\":\"USER\",\"content\":[{\"type\":\"text\",\"text\":\"+1+cmd|' /C calc'!A0\"}]}",
            "{\"id\":\"a1\",\"role\":\"ASSISTANT\",\"content\":[{\"type\":\"text\",\"text\":\"-2+3\"}]}",
            "{\"id\":\"q2\",\"role\":\"USER\",\"content\":[{\"type\":\"text\",\"text\":\"@evil\"}]}",
            "{\"id\":\"a2\",\"role\":\"ASSISTANT\",\"content\":[{\"type\":\"text\",\"text\":\"＝1+1\"}]}");
        when(rs.getTimestamp("created_at")).thenReturn(
            java.sql.Timestamp.valueOf("2026-11-01 10:00:00"));

        var result = mockMvc.perform(get("/debug/monitor/qa-export"))
            .andExpect(status().isOk())
            .andReturn();
        var csv = result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(csv.contains("\"'=HYPERLINK(\"\"https://evil\"\")\""));
        assertTrue(csv.contains("\"'+1+cmd|' /C calc'!A0\""));
        assertTrue(csv.contains("\"'-2+3\""));
        assertTrue(csv.contains("\"'\t@SUM(A1)\""));
        assertTrue(csv.contains("\"'@evil\""));
        assertTrue(csv.contains("\"'＝1+1\""));
    }

    /** 导出轮次上限：达到上限立即停止并置 truncated，前端据此提示缩小范围 */
    @Test
    void qaExportShouldCapTurnsAndReportTruncated() throws Exception {
        var conn = mock(Connection.class);
        var ps = mock(PreparedStatement.class);
        var rs = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);
        var nextCalls = new java.util.concurrent.atomic.AtomicInteger();
        when(rs.next()).thenAnswer(inv -> nextCalls.incrementAndGet() <= 5001);
        var idSeq = new java.util.concurrent.atomic.AtomicInteger();
        when(rs.getLong("id")).thenAnswer(inv -> (long) idSeq.incrementAndGet());
        when(rs.getString("business_sid")).thenReturn("s1");
        when(rs.getString("user_id")).thenReturn("u1");
        when(rs.getString("remark")).thenReturn("批量");
        when(rs.getString("role")).thenReturn("USER");
        when(rs.getString("msg_data")).thenReturn(
            "{\"id\":\"q\",\"role\":\"USER\",\"content\":[{\"type\":\"text\",\"text\":\"问题\"}]}");
        when(rs.getTimestamp("created_at")).thenReturn(
            java.sql.Timestamp.valueOf("2026-11-01 10:00:00"));

        mockMvc.perform(get("/debug/monitor/qa-export"))
            .andExpect(status().isOk())
            .andExpect(header().string("X-Export-Truncated", "true"))
            .andExpect(header().string("X-Export-Turns", "5000"));
    }

    @Test
    void qaExportShouldReportErrorWhenDbFails() throws Exception {
        when(dataSource.getConnection()).thenThrow(new RuntimeException("db down"));

        mockMvc.perform(get("/debug/monitor/qa-export"))
            .andExpect(status().isInternalServerError())
            .andExpect(jsonPath("$.error").value("db down"));
    }

    // ---------- user skills（L4 个人覆盖索引） ----------
    @Test
    void userSkillsShouldReturnUserIndex() throws Exception {
        when(userSkillService.listUsers()).thenReturn(new UserSkillService.UserSkillIndex(
            List.of(new UserSkillService.UserSkillUser("alice", 2, "2026-09-23 10:00:00")), false));

        mockMvc.perform(get("/debug/user-skills"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.count").value(1))
            .andExpect(jsonPath("$.users[0].userId").value("alice"))
            .andExpect(jsonPath("$.users[0].skillCount").value(2))
            .andExpect(jsonPath("$.truncated").doesNotExist());
    }

    /** 空索引（无用户）也必须返回 200 + count=0，避免前端拿 null 崩掉 */
    @Test
    void userSkillsShouldReturnEmptyIndex() throws Exception {
        when(userSkillService.listUsers()).thenReturn(new UserSkillService.UserSkillIndex(List.of(), false));

        mockMvc.perform(get("/debug/user-skills"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.count").value(0))
            .andExpect(jsonPath("$.users").isEmpty());
    }

    /** 索引触顶截断必须显式暴露 truncated */
    @Test
    void userSkillsShouldExposeTruncatedFlag() throws Exception {
        when(userSkillService.listUsers()).thenReturn(new UserSkillService.UserSkillIndex(List.of(), true));

        mockMvc.perform(get("/debug/user-skills"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.truncated").value(true));
    }

    /**
     * 索引查询失败 → 500：不得返回 200 + 空列表——DB 抖动时调试页会把「查不到」静默显示成 0 user(s)，
     * 看起来像「没有任何用户有个人技能」。
     */
    @Test
    void userSkillsShouldReturn500WhenIndexQueryFails() throws Exception {
        when(userSkillService.listUsers())
            .thenThrow(new IllegalStateException("用户技能索引查询失败: db down"));

        mockMvc.perform(get("/debug/user-skills"))
            .andExpect(status().isInternalServerError())
            .andExpect(jsonPath("$.error").value("index_failed"));
    }

    // ---------- workspace ----------

    @Test
    void workspaceShouldReportMissing() throws Exception {
        when(props.resolvedWorkspaceBaseDir()).thenReturn("/nonexistent/workspace");

        mockMvc.perform(get("/debug/workspace"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.exists").value(false))
            .andExpect(jsonPath("$.path").value("/nonexistent/workspace/.agentscope/workspace"));
    }

    @Test
    void workspaceShouldListFiles(@TempDir Path workspaceDir) throws Exception {
        when(props.resolvedWorkspaceBaseDir()).thenReturn(workspaceDir.toAbsolutePath().toString());
        var ws = workspaceDir.resolve(".agentscope/workspace");
        java.nio.file.Files.createDirectories(ws);
        java.nio.file.Files.writeString(ws.resolve("AGENTS.md"), "hi");

        mockMvc.perform(get("/debug/workspace"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.exists").value(true))
            .andExpect(jsonPath("$.path").value(ws.toString()))
            .andExpect(jsonPath("$.files[0].path").value("AGENTS.md"));
    }

    // ---------- logs ----------

    @Test
    void logsShouldDelegateAndDefaultLimits() throws Exception {
        when(logCollector.getLogs("all", 100)).thenReturn(List.of("line1"));

        mockMvc.perform(get("/debug/logs"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.logs[0]").value("line1"))
            .andExpect(jsonPath("$.level").value("all"));
    }

    @Test
    void logsShouldClampLimitWithinBounds() throws Exception {
        // limit 过滤: min(limit,1)=1, max=500
        when(logCollector.getLogs(argThat(l -> l == null || "all".equals(l)), anyInt())).thenReturn(List.of());
        mockMvc.perform(get("/debug/logs").param("limit", "1000"))
            .andExpect(status().isOk());

        org.mockito.Mockito.verify(logCollector).getLogs(anyString(), org.mockito.ArgumentMatchers.eq(500));
    }

    @Test
    void logsShouldFilterByLevel() throws Exception {
        when(logCollector.getLogs("error", 100)).thenReturn(List.of("err1"));
        mockMvc.perform(get("/debug/logs").param("level", "error"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.logs[0]").value("err1"));
    }

    // ---------- sandbox-bindings（PR-D §4.8 可观测面；写钩子 /debug/sandbox-cleanup 已改
    // SandboxCleanupHookController 条件注册（issue #293），契约由其专项测试覆盖 ----------

    @Autowired
    private DebugApiController debugApiController;

    @org.junit.jupiter.api.AfterEach
    void resetSandboxLifecycleField() {
        // lifecycle 经反射注入单例 controller，用后必须复位，避免泄漏进其它用例的上下文
        org.springframework.test.util.ReflectionTestUtils.setField(
            debugApiController, "sandboxLifecycle", null);
    }

    @Test
    void sandboxBindingsShouldReportDisabledWhenLifecycleMissing() throws Exception {
        // lifecycle 未装配（SANDBOX_LIFECYCLE_ENABLED=false/沙箱未启用）→ fail-soft：
        // enabled=false + reason 说明，端点不得 5xx
        mockMvc.perform(get("/debug/sandbox-bindings"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.enabled").value(false))
            .andExpect(jsonPath("$.reason").isNotEmpty());
    }

    @Test
    void sandboxBindingsShouldMaskUserKeyAndStayFailSoftOnStoreError() throws Exception {
        var lifecycle = mock(io.agentmanager.framework.sandbox.opensandbox.SandboxLifecycleManager.class);
        org.springframework.test.util.ReflectionTestUtils.setField(debugApiController, "sandboxLifecycle", lifecycle);
        when(lifecycle.config()).thenReturn(new io.agentmanager.framework.config.SandboxLifecycleConfig(
            true, "pool-x", 5, 60, 20, 2, 1000, false));
        when(lifecycle.graceSeconds()).thenReturn(180);
        when(lifecycle.registrySize()).thenReturn(2);
        when(lifecycle.registryActiveTurnCount()).thenReturn(1);
        when(lifecycle.registryOldestEntryAgeMs()).thenReturn(123L);
        when(lifecycle.registryLoopLagMs()).thenReturn(4L);
        when(lifecycle.registryLastSweepAt()).thenReturn(java.time.Instant.now());
        when(lifecycle.registryDebugEntries()).thenReturn(List.of());
        when(lifecycle.recentEvents()).thenReturn(List.of(Map.of("type", "acquire")));
        var store = mock(io.agentmanager.framework.sandbox.opensandbox.SandboxBindingStore.class);
        when(lifecycle.bindingStore()).thenReturn(store);
        when(store.listAll(anyInt(), anyInt())).thenReturn(List.of(
            new io.agentmanager.framework.sandbox.opensandbox.SandboxBindingStore.BindingRow(
                1, "abcdefgh1234", "sid-1", "sbx-1", "2026-11-10 10:00:00.000", "2026-11-10 09:00:00.000", true),
            new io.agentmanager.framework.sandbox.opensandbox.SandboxBindingStore.BindingRow(
                2, "u2", "sid-2", "sbx-2", null, null, false)));

        var res = mockMvc.perform(get("/debug/sandbox-bindings"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.enabled").value(true))
            .andExpect(jsonPath("$.bindings[0].user_key").value("abcd***"))
            .andExpect(jsonPath("$.bindings[1].user_key").value("***"))
            .andExpect(jsonPath("$.bindings[0].turn_running").value(true))    // fresh 双事实源透传
            .andExpect(jsonPath("$.bindings[1].turn_running").value(false))
            .andExpect(jsonPath("$.binding_count").value(2))
            .andExpect(jsonPath("$.config.pool_ref").value("pool-x"))
            .andExpect(jsonPath("$.config.user_quota").value(5))
            .andExpect(jsonPath("$.config.renew_interval_seconds").value(60))
            .andExpect(jsonPath("$.config.confirm_hold_minutes").value(20))
            .andExpect(jsonPath("$.config.ttl_minutes").exists())
            .andExpect(jsonPath("$.config.grace_seconds").value(180))
            .andExpect(jsonPath("$.registry.size").value(2))
            .andExpect(jsonPath("$.registry.active_turns").value(1))
            .andExpect(jsonPath("$.registry.entries").exists())
            .andExpect(jsonPath("$.events[0].type").value("acquire"))
            .andReturn();
        // 脱敏回归钉子：user_key 原值全量透出会在 debug 页静默暴露
        var body = res.getResponse().getContentAsString();
        assertTrue(!body.contains("abcdefgh1234"), "user_key 原值不得透出: " + body);

        // 簿记不可读 → bindings_error fail-soft，config/registry/events 区块不阻塞
        when(store.listAll(anyInt(), anyInt())).thenThrow(new RuntimeException("db down"));
        mockMvc.perform(get("/debug/sandbox-bindings"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.bindings_error").value("db down"))
            .andExpect(jsonPath("$.config.pool_ref").value("pool-x"))
            .andExpect(jsonPath("$.registry.size").value(2))
            .andExpect(jsonPath("$.events[0].type").value("acquire"));
    }

    // POST /debug/sandbox-cleanup 用例已随 issue #293 端点迁移删除：
    // 404 默认不注册钉在 SandboxCleanupHookControllerNotRegisteredTest，越界 400/enabled=false
    // 契约钉在 SandboxCleanupHookControllerTest
}