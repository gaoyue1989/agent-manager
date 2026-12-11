package io.agentmanager.framework.controller;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import javax.sql.DataSource;
import io.agentmanager.framework.config.DbTableNames;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;

import io.agentmanager.framework.config.AgentManagerProperties;
import io.agentmanager.framework.config.SandboxConfig;
import io.agentmanager.framework.service.SandboxRuntime;
import io.agentmanager.framework.config.OafConfigHolder;
import io.agentmanager.framework.service.LogCollector;
import io.agentmanager.framework.service.SessionMessageStore;
import io.agentmanager.framework.service.SkillCatalogService;
import io.agentmanager.framework.service.StateDataParser;
import io.agentmanager.framework.service.UserSkillService;
import io.agentmanager.framework.util.TimeDisplay;

/**
 * 调试数据端点：为 /debug 调试页面提供配置、数据库、Thread、记忆、工作区、日志等信息。
 */
@RestController
@RequestMapping("/debug")
public class DebugApiController {
    private static final Logger log = LoggerFactory.getLogger(DebugApiController.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * 运营监控统计范围：空 userId / from / to = 不限（全部用户 / 全部时间）。
     * 概览与工具统计统一用它拼条件，避免两个端点范围口径漂移。
     */
    private record MonitorScope(String userId, String from, String to) {
        static MonitorScope all() {
            return new MonitorScope(null, null, null);
        }

        boolean hasUser() {
            return userId != null && !userId.isBlank();
        }

        boolean hasFrom() {
            return from != null && !from.isBlank();
        }

        boolean hasTo() {
            return to != null && !to.isBlank();
        }
    }

    /** 允许 tableStats 查询的表名白名单（防 SQL 注入） */
    private static final java.util.Set<String> STATS_TABLES = java.util.Set.of("agent_state", "agent_fs", "file_asset");
    /** 运营监控：跨用户会话列表返回上限（防大库拖垮调试页） */
    private static final int MONITOR_SESSION_MAX_LIMIT = 500;
    /** 运营监控「只看异常」时的扫描上限：异常标记需在内存判定，避免无界扫描 */
    private static final int MONITOR_PROBLEM_SCAN_LIMIT = 2000;
    /** 运营监控：对话日志返回上限（与会话列表同口径） */
    private static final int MONITOR_MESSAGE_MAX_LIMIT = 500;
    /** 运营监控：工具调用最近明细返回上限（防大库拖垮监控页） */
    private static final int MONITOR_TOOL_RECENT_MAX_LIMIT = 200;
    /**
     * 对话正文检索的扫描上限：{@code LIKE '%kw%'} 无法走索引，且 JSON 粗筛有误报，
     * 必须在精确过滤前封顶，避免大库拖垮监控页。超出时响应带 {@code scan_capped=true}。
     */
    private static final int MONITOR_MESSAGE_SCAN_LIMIT = 1000;
    /** 对话日志正文预览长度（无关键词时取前 N 字） */
    private static final int MONITOR_MESSAGE_PREVIEW_CHARS = 300;
    /** 关键词命中的上下文窗口（前后各 N 字） */
    private static final int MONITOR_MESSAGE_SNIPPET_RADIUS = 60;
    /** 问答导出：单次最多轮次（防超大文件与内存占用） */
    private static final int MONITOR_QA_EXPORT_MAX_TURNS = 5000;
    /** 问答导出：扫描行数硬上限（防无时间范围时全表扫描拖垮 DB） */
    private static final int MONITOR_QA_EXPORT_SCAN_ROWS = 200_000;
    /** 跨表 slot 比较的显式排序规则（基线表 0900_ai_ci vs 新表 unicode_ci，见 V1 基线注释） */
    private static final String MONITOR_SLOT_COLLATE = " COLLATE utf8mb4_unicode_ci";
    /** 问答导出文件名时间戳 */
    private static final DateTimeFormatter QA_EXPORT_STAMP =
        DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    /**
     * 会话 ↔ agent_state 关联条件（与 {@code ThreadController.AGENT_STATE_JOIN} 同口径）：
     * 覆盖老 Channel 形态 {@code "{peer}:{key}"} 与规范形态 {@code "{userId}:{sid}"}，
     * 取冒号前后两段等值匹配。session_id 无冒号时 SUBSTRING_INDEX 返回原值，精确匹配同被覆盖。
     */
    private static final String AGENT_STATE_JOIN_MONITOR =
        "ON SUBSTRING_INDEX(a.session_id, ':', 1) = su.session_id "
            + "OR SUBSTRING_INDEX(a.session_id, ':', -1) = su.session_id ";

    /**
     * 工具失败判据：归档消息 JSON 中 {@code tool_result} 块的终态（success/error/interrupted/denied）。
     * 唯一键（session_id, msg_id）保证同一消息不重复归档，故命中行数即失败工具结果数。
     * 属启发式（工具输出若恰好内嵌同形子串会误判），运营监控可接受。
     */
    private static final String TOOL_ERROR_PREDICATE =
        "msg_data LIKE '%\"state\":\"error\"%' OR msg_data LIKE '%\"state\":\"denied\"%' "
            + "OR msg_data LIKE '%\"state\":\"interrupted\"%'";

    /**
     * 待确认会话：confirm_context 未消费且未过期（TTL 按 confirm_key 分档：本地 30min / 远程 24h，
     * 与 {@code ConfirmContextStore.findHeadPending} 同口径）。两个 {@code ?} 依次为 local / remote 秒数。
     */
    private String pendingConfirmSql() {
        return "SELECT DISTINCT session_id FROM " + tableNames().confirmContext() + " WHERE consumed = 0 AND ("
            + "(confirm_key = 'local' AND created_at > DATE_SUB(NOW(3), INTERVAL ? SECOND)) "
            + "OR (confirm_key <> 'local' AND created_at > DATE_SUB(NOW(3), INTERVAL ? SECOND)))";
    }

    private final AgentManagerProperties props;
    private final OafConfigHolder oafConfigHolder;
    private final DataSource dataSource;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private DbTableNames tableNames;

    private DbTableNames tableNames() {
        return tableNames != null ? tableNames : DbTableNames.unprefixed();
    }

    private final LogCollector logCollector;
    private final SandboxConfig sandboxConfig;
    private final SandboxRuntime sandboxRuntime;
    private final SkillCatalogService skillCatalog;
    private final UserSkillService userSkillService;
    /** HITL 待确认上下文（运营监控判定「待确认会话」的 TTL 口径来源） */
    private final io.agentmanager.framework.service.ConfirmContextStore confirmContextStore;

    /** 备用模型 id（LLM_FALLBACK_MODEL_ID，引用 model_config 托管模型）；空 = 未启用 */
    @Value("${agent.llm.fallback-model-id:}")
    private String fallbackModelId;

    /**
     * 沙箱生命周期管理器（§4.8 配额与绑定区块；字段注入 required=false 避免改动构造调用点）。
     * null = lifecycle 未装配（端点返回 enabled=false 与启用方式提示，fail-soft）。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private io.agentmanager.framework.sandbox.opensandbox.SandboxLifecycleManager sandboxLifecycle;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private io.agentmanager.framework.config.StageProgressConfig stageProgressConfig;

    public DebugApiController(
        AgentManagerProperties props,
        OafConfigHolder oafConfigHolder,
        DataSource dataSource,
        LogCollector logCollector,
        SandboxConfig sandboxConfig,
        SandboxRuntime sandboxRuntime,
        SkillCatalogService skillCatalog,
        UserSkillService userSkillService,
        io.agentmanager.framework.service.ConfirmContextStore confirmContextStore
    ) {
        this.props = props;
        this.oafConfigHolder = oafConfigHolder;
        this.dataSource = dataSource;
        this.logCollector = logCollector;
        this.sandboxConfig = sandboxConfig;
        this.sandboxRuntime = sandboxRuntime;
        this.skillCatalog = skillCatalog;
        this.userSkillService = userSkillService;
        this.confirmContextStore = confirmContextStore;
    }

    /** 环境变量配置（敏感信息脱敏） */
    @GetMapping("/config/env")
    public Map<String, Object> envConfig() {
        var llm = props.llm();
        var server = props.server();
        var cp = props.checkpoint();
        return Map.of(
            "llm", Map.of(
                "api_key", maskSecret(llm.apiKey()),
                "model_id", llm.modelId(),
                "base_url", llm.baseUrl(),
                "provider", llm.provider(),
                "temperature", llm.temperature(),
                "max_tokens", llm.maxTokens(),
                "timeout", llm.timeout(),
                "structured_output_mode", io.agentmanager.framework.config.StructuredOutputMode.resolve(llm.structuredOutputMode()).wireValue(),
                "fallback_model_id", fallbackModelId == null ? "" : fallbackModelId
            ),
            "server", Map.of("host", server.host(), "port", server.port()),
            "checkpoint", Map.of(
                "jdbc_url", cp.jdbcUrl(),
                "username", cp.username(),
                "password", maskSecret(cp.password()),
                "table_prefix", cp.tablePrefix()
            ),
            "config_dir", props.resolvedConfigDir(),
            "storage_dir", props.file().resolvedStorageLocalDir()
        );
    }

    /** OAF 配置（AGENTS.md frontmatter） */
    @GetMapping("/config/oaf")
    public Map<String, Object> oafConfig() {
        var oafConfig = oafConfigHolder.get();
        var result = new LinkedHashMap<String, Object>();
        result.put("name", oafConfig.name());
        result.put("vendorKey", oafConfig.vendorKey());
        result.put("agentKey", oafConfig.agentKey());
        result.put("version", oafConfig.version());
        result.put("slug", oafConfig.slug());
        result.put("description", oafConfig.description());
        result.put("author", oafConfig.author());
        result.put("license", oafConfig.license());
        result.put("tags", oafConfig.tags());
        result.put("tools", oafConfig.tools());
        result.put("deniedTools", oafConfig.deniedTools());
        // 动态技能目录（frontmatter 声明 ∪ 目录实际内容，冲突以目录为准）
        result.put("skills", skillCatalog.list());
        result.put("mcpServers", oafConfig.mcpServers().stream().map(m -> Map.<String, Object>of(
            "vendor", m.vendor(), "server", m.server(), "version", m.version(),
            "required", m.required())).toList());
        result.put("subAgents", oafConfig.subAgents().stream().map(a -> Map.<String, Object>of(
            "agent", a.agent(), "role", a.role(), "required", a.required(),
            "delegations", a.delegations())).toList());
        result.put("model", oafConfig.model() == null ? null : Map.of(
            "provider", oafConfig.model().provider(), "name", oafConfig.model().name()));
        result.put("runtimeConfig", oafConfig.runtimeConfig() == null ? null : Map.of(
            "temperature", oafConfig.runtimeConfig().temperature(),
            "maxTokens", oafConfig.runtimeConfig().maxTokens(),
            "requireConfirmation", oafConfig.runtimeConfig().requireConfirmation()));
        return result;
    }

    /** 数据库连接状态 + 表统计 + 连接池 */
    @GetMapping("/database/status")
    public Map<String, Object> databaseStatus() {
        try (var conn = dataSource.getConnection()) {
            var meta = conn.getMetaData();
            return Map.of(
                "connected", true,
                "database", meta.getDatabaseProductName(),
                "url", maskUrl(meta.getURL()),
                "tables", tableStats(conn),
                "connection_pool", poolStats()
            );
        } catch (Exception e) {
            return Map.of("connected", false, "error", e.getMessage());
        }
    }

    /**
     * 运营监控：系统使用概览（跨用户汇总），供调试页 Monitor 面板顶部指标卡展示。
     *
     * <p>会话/用户维度取自 {@code session_user}（会话首次发起即 upsert，与 agent_state 解耦）；
     * 消息维度取自 {@code session_message} 归档轨——user 计为「提问」、assistant 计为「回答」，
     * 归档开关关闭（AGENT_HISTORY_ARCHIVE_ENABLED=false）时消息类指标为 0（不报错）。
     * 另含异常会话指标：{@code sessions_with_error}（工具失败）、{@code sessions_pending_confirm}
     * （HITL 待确认）与两者并集 {@code sessions_with_problem}（判据见 {@link #loadMonitorProblems}）。
     *
     * <p><b>范围口径</b>：{@code userId}/{@code from}/{@code to} 可选，未填 = 全部用户 / 全部时间。
     * 会话类指标按 {@code session_user.updated_at} 落在时间窗（与 {@code /monitor/sessions} 同口径），
     * {@code new_sessions} 按 {@code created_at}；消息/工具指标按各自 {@code created_at}。
     * {@code sessions_pending_confirm} 是实时状态，不做时间截断，仅按 {@code userId} 限定。
     */
    @GetMapping("/monitor/overview")
    public Map<String, Object> monitorOverview(
            @RequestParam(value = "userId", required = false) String userId,
            @RequestParam(value = "from", required = false) String from,
            @RequestParam(value = "to", required = false) String to) {
        var scope = new MonitorScope(userId, from, to);
        var result = new LinkedHashMap<String, Object>();
        try (var conn = dataSource.getConnection()) {
            var sessionParams = new ArrayList<String>();
            var sessionSql = new StringBuilder(
                "SELECT COUNT(*) AS total_sessions, COUNT(DISTINCT su.user_id) AS total_users "
                    + "FROM " + tableNames().sessionUser() + " su WHERE 1=1 ");
            appendUserScope(sessionSql, sessionParams, scope);
            appendTimeScope(sessionSql, sessionParams, scope, "su.updated_at");
            try (var ps = prepare(conn, sessionSql.toString(), sessionParams);
                 var rs = ps.executeQuery()) {
                if (rs.next()) {
                    result.put("total_sessions", rs.getLong("total_sessions"));
                    result.put("total_users", rs.getLong("total_users"));
                }
            }

            var newSessionParams = new ArrayList<String>();
            var newSessionSql = new StringBuilder("SELECT COUNT(*) FROM " + tableNames().sessionUser() + " su WHERE 1=1 ");
            appendUserScope(newSessionSql, newSessionParams, scope);
            appendTimeScope(newSessionSql, newSessionParams, scope, "su.created_at");
            result.put("new_sessions", scalar(conn, newSessionSql.toString(), newSessionParams));

            long turns = 0;
            long answers = 0;
            long totalMessages = 0;
            var messageParams = new ArrayList<String>();
            var messageSql = new StringBuilder(
                "SELECT sm.role, COUNT(*) AS c FROM " + tableNames().sessionMessage() + " sm WHERE 1=1 ");
            appendTimeScope(messageSql, messageParams, scope, "sm.created_at");
            appendUserSlotScope(messageSql, messageParams, scope, "sm.session_id");
            messageSql.append("GROUP BY sm.role");
            try (var ps = prepare(conn, messageSql.toString(), messageParams);
                 var rs = ps.executeQuery()) {
                while (rs.next()) {
                    var role = rs.getString("role");
                    var c = rs.getLong("c");
                    totalMessages += c;
                    // 归档 role 存 MsgRole 枚举名（大写 USER/ASSISTANT/TOOL/SYSTEM）
                    if ("USER".equalsIgnoreCase(role)) {
                        turns += c; // 一条 USER 消息 = 一轮
                    } else if ("ASSISTANT".equalsIgnoreCase(role)) {
                        answers += c;
                    }
                }
            }
            result.put("total_messages", totalMessages);
            result.put("total_turns", turns);
            result.put("total_answers", answers);
            result.put("tool_calls", toolCallsInScope(conn, scope));
            // 问题会话：工具失败（error/denied/interrupted）或 HITL 待确认
            var problems = loadMonitorProblems(conn, scope);
            result.put("sessions_with_error", (long) problems.errorCounts().size());
            result.put("sessions_pending_confirm", (long) problems.pendingSessions().size());
            result.put("sessions_with_problem", (long) problems.problemSessionCount());
            result.put("connected", true);
            return result;
        } catch (Exception e) {
            log.warn("monitor overview failed: {}", e.getMessage());
            return Map.of("connected", false, "error", e.getMessage());
        }
    }

    /** 范围内工具调用数（计数口径 = TOOL_CALL_START 行，与 /monitor/tools 同源） */
    private long toolCallsInScope(Connection conn, MonitorScope scope) throws java.sql.SQLException {
        var params = new ArrayList<String>();
        var sql = new StringBuilder(
            "SELECT COUNT(*) FROM " + tableNames().toolAuditLog() + " t WHERE t.state = 'TOOL_CALL_START' ");
        appendTimeScope(sql, params, scope, "t.created_at");
        appendUserSlotScope(sql, params, scope, "t.session_id");
        return scalar(conn, sql.toString(), params);
    }

    /**
     * 运营监控：工具调用轻量统计（每工具聚合 + 最近调用明细）。
     *
     * <p>数据源 tool_audit_log（写点 = ToolCallObservabilityMiddleware，覆盖全部协议
     * 链路）：计数口径 = TOOL_CALL_START 行；失败数 = 同工具 TOOL_RESULT_END 行
     * {@code result_state='error'}；存量行（result_state 为 NULL 的历史数据）按未失败计。
     * 最近明细取 TOOL_CALL_START 行 LEFT JOIN 结果行带回终态——部分模型供应商的
     * tool_call_id 只在单次响应内唯一（如 call_0 跨会话/跨轮复用），匹配限定同会话内
     * 自身调用序列（本 START 之后、同会话同 id 下一次 START 之前）最早的 END 行
     * （否则状态串扰且行数翻倍；仅按 created_at 限定时，同毫秒复用会吞前一轮终态、
     * 被中断调用会偷下一次调用的终态）。该端点同时是平台观测面板「最近调用」的
     * fan-out 数据源。
     *
     * @param limit 最近明细返回上限（默认 50，钳制在 [1, {@value #MONITOR_TOOL_RECENT_MAX_LIMIT}]）
     * @param userId 会话归属用户（精确；未填 = 全部用户）
     * @param from   起始时间（tool_audit_log.created_at；未填 = 不限）
     * @param to     结束时间（同上）
     */
    @GetMapping("/monitor/tools")
    public Map<String, Object> monitorTools(
            @RequestParam(value = "limit", required = false, defaultValue = "50") Integer limitParam,
            @RequestParam(value = "userId", required = false) String userId,
            @RequestParam(value = "from", required = false) String from,
            @RequestParam(value = "to", required = false) String to) {
        int limit = limitParam == null ? 50
            : Math.max(1, Math.min(limitParam, MONITOR_TOOL_RECENT_MAX_LIMIT));
        var scope = new MonitorScope(userId, from, to);
        var result = new LinkedHashMap<String, Object>();
        try (Connection conn = dataSource.getConnection()) {
            var tools = new ArrayList<Map<String, Object>>();
            var toolParams = new ArrayList<String>();
            var toolSql = new StringBuilder(
                "SELECT s.tool_name, COUNT(*) AS calls, "
                    + "SUM(CASE WHEN e.result_state = 'error' THEN 1 ELSE 0 END) AS errors, "
                    + "MAX(s.created_at) AS last_call "
                    + "FROM " + tableNames().toolAuditLog() + " s "
                    + "LEFT JOIN " + tableNames().toolAuditLog() + " e ON e.id = ("
                    + "SELECT e2.id FROM " + tableNames().toolAuditLog() + " e2 "
                    + "WHERE e2.tool_call_id = s.tool_call_id AND e2.session_id = s.session_id "
                    + "AND e2.state = 'TOOL_RESULT_END' AND e2.created_at >= s.created_at "
                    + "AND e2.id > s.id "
                    + "AND e2.id < COALESCE((SELECT MIN(s2.id) FROM " + tableNames().toolAuditLog() + " s2 "
                    + "WHERE s2.tool_call_id = s.tool_call_id AND s2.session_id = s.session_id "
                    + "AND s2.state = 'TOOL_CALL_START' AND s2.id > s.id), 9223372036854775807) "
                    + "ORDER BY e2.created_at ASC, e2.id ASC LIMIT 1) "
                    + "WHERE s.state = 'TOOL_CALL_START' ");
            appendTimeScope(toolSql, toolParams, scope, "s.created_at");
            appendUserSlotScope(toolSql, toolParams, scope, "s.session_id");
            toolSql.append("GROUP BY s.tool_name ORDER BY calls DESC");
            try (var ps = prepare(conn, toolSql.toString(), toolParams);
                 var rs = ps.executeQuery()) {
                while (rs.next()) {
                    var m = new LinkedHashMap<String, Object>();
                    m.put("tool_name", rs.getString("tool_name"));
                    m.put("calls", rs.getLong("calls"));
                    m.put("errors", rs.getLong("errors"));
                    m.put("last_call", TimeDisplay.formatOrNull(rs.getTimestamp("last_call")));
                    tools.add(m);
                }
            }
            var recent = new ArrayList<Map<String, Object>>();
            var recentParams = new ArrayList<String>();
            var recentSql = new StringBuilder(
                "SELECT s.created_at, s.tool_name, s.session_id, s.tool_call_id, e.result_state "
                    + "FROM " + tableNames().toolAuditLog() + " s "
                    + "LEFT JOIN " + tableNames().toolAuditLog() + " e ON e.id = ("
                    + "SELECT e2.id FROM " + tableNames().toolAuditLog() + " e2 "
                    + "WHERE e2.tool_call_id = s.tool_call_id AND e2.session_id = s.session_id "
                    + "AND e2.state = 'TOOL_RESULT_END' AND e2.created_at >= s.created_at "
                    + "AND e2.id > s.id "
                    + "AND e2.id < COALESCE((SELECT MIN(s2.id) FROM " + tableNames().toolAuditLog() + " s2 "
                    + "WHERE s2.tool_call_id = s.tool_call_id AND s2.session_id = s.session_id "
                    + "AND s2.state = 'TOOL_CALL_START' AND s2.id > s.id), 9223372036854775807) "
                    + "ORDER BY e2.created_at ASC, e2.id ASC LIMIT 1) "
                    + "WHERE s.state = 'TOOL_CALL_START' ");
            appendTimeScope(recentSql, recentParams, scope, "s.created_at");
            appendUserSlotScope(recentSql, recentParams, scope, "s.session_id");
            recentSql.append("ORDER BY s.created_at DESC LIMIT ?");
            try (var ps = conn.prepareStatement(recentSql.toString())) {
                int idx = 1;
                for (var p : recentParams) {
                    ps.setString(idx++, p);
                }
                ps.setInt(idx, limit);
                try (var rs = ps.executeQuery()) {
                    while (rs.next()) {
                        var m = new LinkedHashMap<String, Object>();
                        m.put("created_at", TimeDisplay.formatOrNull(rs.getTimestamp("created_at")));
                        m.put("tool_name", rs.getString("tool_name"));
                        m.put("session_id", rs.getString("session_id"));
                        m.put("tool_call_id", rs.getString("tool_call_id"));
                        m.put("result_state", rs.getString("result_state"));
                        recent.add(m);
                    }
                }
            }
            result.put("connected", true);
            result.put("tools", tools);
            result.put("recent", recent);
            return result;
        } catch (Exception e) {
            log.warn("monitor tools failed: {}", e.getMessage());
            return Map.of("connected", false, "error", e.getMessage());
        }
    }

    @GetMapping({"/monitor/guard", "/api/monitor/guard"})
    public Map<String, Object> monitorGuard(
            @RequestParam(value = "from", required = false) String from,
            @RequestParam(value = "to", required = false) String to,
            @RequestParam(value = "model", required = false) String model,
            @RequestParam(value = "mode", required = false) String mode,
            @RequestParam(value = "verdict", required = false) String verdict,
            @RequestParam(value = "sessionId", required = false) String sessionId,
            @RequestParam(value = "userId", required = false) String userId,
            @RequestParam(value = "beforeId", required = false) Long beforeId,
            @RequestParam(value = "limit", required = false, defaultValue = "50") Integer limitParam,
            @RequestParam(value = "includeSummary", required = false, defaultValue = "true") boolean includeSummary,
            @RequestParam(value = "includeRequest", required = false, defaultValue = "false") boolean includeRequest) {
        int limit = limitParam == null ? 50 : Math.max(1, Math.min(limitParam, 100));
        java.time.Instant now = java.time.Instant.now();
        java.time.Instant toInstant = TimeDisplay.parseQueryBoundToInstant(to, true);
        if (toInstant == null) {
            toInstant = now;
        }
        java.time.Instant fromInstant = TimeDisplay.parseQueryBoundToInstant(from, false);
        if (fromInstant == null) {
            fromInstant = toInstant.minus(7, java.time.temporal.ChronoUnit.DAYS);
        }
        boolean windowClamped = false;
        java.time.Instant minAllowedFrom = toInstant.minus(30, java.time.temporal.ChronoUnit.DAYS);
        if (fromInstant.isBefore(minAllowedFrom)) {
            fromInstant = minAllowedFrom;
            windowClamped = true;
        }
        var sqlFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");
        String fromUtc = sqlFmt.format(LocalDateTime.ofInstant(fromInstant, java.time.ZoneOffset.UTC));
        String toUtc = sqlFmt.format(LocalDateTime.ofInstant(toInstant, java.time.ZoneOffset.UTC));
        var scope = new MonitorScope(userId, null, null);

        var result = new LinkedHashMap<String, Object>();
        result.put("connected", true);
        result.put("from", TimeDisplay.format(fromInstant));
        result.put("to", TimeDisplay.format(toInstant));
        result.put("window_clamped", windowClamped);

        try (Connection conn = dataSource.getConnection()) {
            String tbl = tableNames().guardJudgeLog();
            if (includeSummary) {
                var sumParams = new ArrayList<String>();
                var sumSql = new StringBuilder(
                    "SELECT COUNT(*) AS total, "
                        + "SUM(CASE WHEN g.verdict = 'MISSING_TOOL_CALL' THEN 1 ELSE 0 END) AS missing_count, "
                        + "SUM(CASE WHEN g.nudge_triggered = 1 THEN 1 ELSE 0 END) AS nudge_count, "
                        + "SUM(CASE WHEN g.error_fail_open = 1 THEN 1 ELSE 0 END) AS fail_open_count, "
                        + "AVG(g.latency_ms) AS avg_latency_ms, "
                        + "MAX(g.latency_ms) AS max_latency_ms, "
                        + "SUM(CASE WHEN g.latency_ms < 500 THEN 1 ELSE 0 END) AS lt_500, "
                        + "SUM(CASE WHEN g.latency_ms >= 500 AND g.latency_ms < 1000 THEN 1 ELSE 0 END) AS b_500_1000, "
                        + "SUM(CASE WHEN g.latency_ms >= 1000 AND g.latency_ms < 2000 THEN 1 ELSE 0 END) AS b_1000_2000, "
                        + "SUM(CASE WHEN g.latency_ms >= 2000 THEN 1 ELSE 0 END) AS ge_2000 "
                        + "FROM " + tbl + " g WHERE g.created_at >= ? AND g.created_at <= ? ");
                sumParams.add(fromUtc);
                sumParams.add(toUtc);
                appendGuardFilters(sumSql, sumParams, model, mode, verdict, sessionId, scope);
                try (var ps = prepare(conn, sumSql.toString(), sumParams);
                     var rs = ps.executeQuery()) {
                    var summary = new LinkedHashMap<String, Object>();
                    if (rs.next()) {
                        long total = rs.getLong("total");
                        long missingCount = rs.getLong("missing_count");
                        long nudgeCount = rs.getLong("nudge_count");
                        long failOpenCount = rs.getLong("fail_open_count");
                        summary.put("total", total);
                        summary.put("missing_count", missingCount);
                        summary.put("missing_rate", total > 0 ? (double) missingCount / total : 0.0);
                        summary.put("nudge_count", nudgeCount);
                        summary.put("fail_open_count", failOpenCount);
                        summary.put("fail_open_rate", total > 0 ? (double) failOpenCount / total : 0.0);
                        summary.put("avg_latency_ms", Math.round(rs.getDouble("avg_latency_ms") * 10.0) / 10.0);
                        summary.put("max_latency_ms", rs.getInt("max_latency_ms"));
                        var buckets = new LinkedHashMap<String, Object>();
                        buckets.put("lt_500", rs.getLong("lt_500"));
                        buckets.put("b_500_1000", rs.getLong("b_500_1000"));
                        buckets.put("b_1000_2000", rs.getLong("b_1000_2000"));
                        buckets.put("ge_2000", rs.getLong("ge_2000"));
                        summary.put("latency_buckets", buckets);
                    }
                    result.put("summary", summary);
                }

                var byModel = new ArrayList<Map<String, Object>>();
                var modelParams = new ArrayList<String>();
                var modelSql = new StringBuilder(
                    "SELECT g.model, COUNT(*) AS total, "
                        + "SUM(CASE WHEN g.verdict = 'MISSING_TOOL_CALL' THEN 1 ELSE 0 END) AS missing_count, "
                        + "SUM(CASE WHEN g.error_fail_open = 1 THEN 1 ELSE 0 END) AS fail_open_count, "
                        + "AVG(g.latency_ms) AS avg_latency_ms "
                        + "FROM " + tbl + " g WHERE g.created_at >= ? AND g.created_at <= ? ");
                modelParams.add(fromUtc);
                modelParams.add(toUtc);
                appendGuardFilters(modelSql, modelParams, model, mode, verdict, sessionId, scope);
                modelSql.append("GROUP BY g.model");
                try (var ps = prepare(conn, modelSql.toString(), modelParams);
                     var rs = ps.executeQuery()) {
                    while (rs.next()) {
                        long total = rs.getLong("total");
                        long missingCount = rs.getLong("missing_count");
                        var row = new LinkedHashMap<String, Object>();
                        row.put("model", rs.getString("model"));
                        row.put("total", total);
                        row.put("missing_count", missingCount);
                        row.put("missing_rate", total > 0 ? (double) missingCount / total : 0.0);
                        row.put("fail_open_count", rs.getLong("fail_open_count"));
                        row.put("avg_latency_ms", Math.round(rs.getDouble("avg_latency_ms") * 10.0) / 10.0);
                        byModel.add(row);
                    }
                }
                result.put("by_model", byModel);
            }

            var itemParams = new ArrayList<String>();
            var itemSql = new StringBuilder(
                "SELECT g.id, g.session_id, g.turn_id, g.mode, g.model, g.verdict, g.confidence, "
                    + "g.suggested_tool, g.nudge_triggered, g.error_fail_open, g.latency_ms, "
                    + "g.probs_json, g.reason, g.human_label, g.created_at"
                    + (includeRequest ? ", g.request_json" : "")
                    + " FROM " + tbl + " g WHERE g.created_at >= ? AND g.created_at <= ? ");
            itemParams.add(fromUtc);
            itemParams.add(toUtc);
            appendGuardFilters(itemSql, itemParams, model, mode, verdict, sessionId, scope);
            if (beforeId != null && beforeId > 0) {
                itemSql.append("AND g.id < ? ");
            }
            itemSql.append("ORDER BY g.id DESC LIMIT ?");

            var items = new ArrayList<Map<String, Object>>();
            boolean hasMore = false;
            try (var ps = conn.prepareStatement(itemSql.toString())) {
                int idx = 1;
                for (var p : itemParams) {
                    ps.setString(idx++, p);
                }
                if (beforeId != null && beforeId > 0) {
                    ps.setLong(idx++, beforeId);
                }
                ps.setInt(idx, limit + 1);
                try (var rs = ps.executeQuery()) {
                    while (rs.next()) {
                        if (items.size() >= limit) {
                            hasMore = true;
                            break;
                        }
                        var row = new LinkedHashMap<String, Object>();
                        row.put("id", rs.getLong("id"));
                        row.put("session_id", rs.getString("session_id"));
                        row.put("turn_id", rs.getString("turn_id"));
                        row.put("mode", rs.getString("mode"));
                        row.put("model", rs.getString("model"));
                        row.put("verdict", rs.getString("verdict"));
                        row.put("confidence", rs.getDouble("confidence"));
                        row.put("suggested_tool", rs.getString("suggested_tool"));
                        row.put("nudge_triggered", rs.getBoolean("nudge_triggered"));
                        row.put("error_fail_open", rs.getBoolean("error_fail_open"));
                        row.put("latency_ms", rs.getInt("latency_ms"));
                        row.put("probs_json", rs.getString("probs_json"));
                        row.put("reason", rs.getString("reason"));
                        row.put("human_label", rs.getString("human_label"));
                        row.put("created_at", TimeDisplay.formatOrNull(rs.getTimestamp("created_at")));
                        if (includeRequest) {
                            row.put("request_json", rs.getString("request_json"));
                        }
                        items.add(row);
                    }
                }
            }
            result.put("items", items);
            result.put("has_more", hasMore);
            result.put("next_before_id", hasMore && !items.isEmpty() ? items.get(items.size() - 1).get("id") : null);
            return result;
        } catch (Exception e) {
            log.warn("monitor guard failed: {}", e.getMessage());
            return Map.of("connected", false, "error", e.getMessage());
        }
    }

    private void appendGuardFilters(
            StringBuilder sql,
            List<String> params,
            String model,
            String mode,
            String verdict,
            String sessionId,
            MonitorScope scope) {
        if (model != null && !model.isBlank()) {
            sql.append("AND g.model = ? ");
            params.add(model.trim());
        }
        if (mode != null && !mode.isBlank()) {
            sql.append("AND g.mode = ? ");
            params.add(mode.trim());
        }
        if (verdict != null && !verdict.isBlank()) {
            sql.append("AND g.verdict = ? ");
            params.add(verdict.trim());
        }
        if (sessionId != null && !sessionId.isBlank()) {
            sql.append("AND g.session_id = ? ");
            params.add(sessionId.trim());
        }
        appendUserSlotScope(sql, params, scope, "g.session_id");
    }

    /**
     * 运营监控：跨用户会话列表（可按 user / 标题关键词 / 时间范围 / 仅异常过滤）。
     *
     * <p>数据源与 {@code GET /threads} 一致——{@code session_user} 驱动，LEFT JOIN
     * {@code agent_state} 取活跃时间（双形态 slot 匹配见 {@link #AGENT_STATE_JOIN_MONITOR}）；
     * 额外按会话合并归档轮次数（{@code turn_count}，{@code role='USER'} 消息数）、消息数
     * （{@code message_count}）与问题标记（{@code error_count} / {@code has_error} /
     * {@code pending_confirm}，见 {@link #loadMonitorProblems}）。
     * 时间过滤作用于 {@code session_user.updated_at}（每次 chat/confirm 刷新），
     * 展示/排序的 {@code updated_at} 取 {@code session_user.updated_at} 与 agent_state
     * 更新时间的较大者（续聊会话即时靠前，A2A 槽位 JOIN 不命中时也不退化成创建时间）。
     *
     * <p>分页：{@code onlyProblem=true} 时先在内存按问题标记过滤（异常数通常远小于总量，
     * 扫描上限 {@value #MONITOR_PROBLEM_SCAN_LIMIT}），随后统一在内存分页，保证
     * {@code offset}/{@code limit}/{@code hasMore} 与过滤后的集合一致。
     *
     * @param onlyProblem 仅返回存在工具失败或 HITL 待确认的会话
     * @param limit       返回上限（默认 100，钳制在 [1, {@value #MONITOR_SESSION_MAX_LIMIT}]）
     * @param offset      偏移（分页）
     */
    @GetMapping("/monitor/sessions")
    public Map<String, Object> monitorSessions(
            @RequestParam(value = "userId", required = false) String userId,
            @RequestParam(value = "keyword", required = false) String keyword,
            @RequestParam(value = "from", required = false) String from,
            @RequestParam(value = "to", required = false) String to,
            @RequestParam(value = "onlyProblem", required = false, defaultValue = "false") boolean onlyProblem,
            @RequestParam(value = "limit", required = false, defaultValue = "100") int limit,
            @RequestParam(value = "offset", required = false, defaultValue = "0") int offset) {
        var cappedLimit = Math.min(Math.max(limit, 1), MONITOR_SESSION_MAX_LIMIT);
        var safeOffset = Math.max(offset, 0);
        var rows = new ArrayList<Map<String, Object>>();
        try (var conn = dataSource.getConnection()) {
            var problems = loadMonitorProblems(conn, new MonitorScope(userId, from, to));

            var sql = new StringBuilder(
                "SELECT su.session_id, su.user_id, su.remark, su.model, su.created_at, "
                    + "GREATEST(su.updated_at, COALESCE(MAX(a.updated_at), su.created_at)) AS updated_at "
                    + "FROM " + tableNames().sessionUser() + " su LEFT JOIN " + tableNames().agentState() + " a "
                    + AGENT_STATE_JOIN_MONITOR
                    + "WHERE 1=1 ");
            var params = new ArrayList<String>();
            if (userId != null && !userId.isBlank()) {
                sql.append("AND su.user_id = ? ");
                params.add(userId.trim());
            }
            if (keyword != null && !keyword.isBlank()) {
                sql.append("AND (su.remark LIKE ? ESCAPE '!' OR su.session_id LIKE ? ESCAPE '!') ");
                var kw = "%" + escapeLike(keyword.trim()) + "%";
                params.add(kw);
                params.add(kw);
            }
            String fromUtc = TimeDisplay.parseQueryBoundToUtcSql(from, false);
            if (fromUtc != null) {
                sql.append("AND su.updated_at >= ? ");
                params.add(fromUtc);
            }
            String toUtc = TimeDisplay.parseQueryBoundToUtcSql(to, true);
            if (toUtc != null) {
                sql.append("AND su.updated_at <= ? ");
                params.add(toUtc);
            }
            sql.append("GROUP BY su.session_id, su.user_id, su.remark, su.model, su.created_at, su.updated_at ");
            sql.append("ORDER BY GREATEST(su.updated_at, COALESCE(MAX(a.updated_at), su.created_at)) DESC ");
            sql.append("LIMIT ?");

            // 扫描窗口：仅异常需放宽到问题扫描上限后内存过滤；否则取到目标页 +1 即可
            int scanLimit = onlyProblem ? MONITOR_PROBLEM_SCAN_LIMIT : (safeOffset + cappedLimit + 1);

            try (var ps = conn.prepareStatement(sql.toString())) {
                int idx = 1;
                for (var p : params) {
                    ps.setString(idx++, p);
                }
                ps.setInt(idx, scanLimit);
                try (var rs = ps.executeQuery()) {
                    while (rs.next()) {
                        var sid = rs.getString("session_id");
                        var updatedAt = rs.getTimestamp("updated_at");
                        var createdAt = rs.getTimestamp("created_at");
                        var errorCount = problems.errorCounts().getOrDefault(sid, 0L);
                        var pending = problems.pendingSessions().contains(sid);
                        var m = new LinkedHashMap<String, Object>();
                        m.put("session_id", sid);
                        m.put("user_id", rs.getString("user_id"));
                        var remark = rs.getString("remark");
                        m.put("title", remark != null ? remark : "");
                        var model = rs.getString("model");
                        m.put("model", model != null ? model : "");
                        m.put("created_at", TimeDisplay.format(createdAt));
                        m.put("updated_at", updatedAt != null ? TimeDisplay.format(updatedAt)
                            : TimeDisplay.format(createdAt));
                        m.put("message_count", problems.messageCounts().getOrDefault(sid, 0L));
                        m.put("turn_count", problems.turnCounts().getOrDefault(sid, 0L));
                        m.put("error_count", errorCount);
                        m.put("has_error", errorCount > 0);
                        m.put("pending_confirm", pending);
                        rows.add(m);
                    }
                }
            }

            if (onlyProblem) {
                rows.removeIf(r -> !((Boolean) r.get("has_error") || (Boolean) r.get("pending_confirm")));
            }
            int total = rows.size();
            int fromIdx = Math.min(safeOffset, total);
            int toIdx = Math.min(fromIdx + cappedLimit, total);
            var page = new ArrayList<>(rows.subList(fromIdx, toIdx));
            boolean hasMore = toIdx < total;

            var body = new LinkedHashMap<String, Object>();
            body.put("sessions", page);
            body.put("count", page.size());
            body.put("total", total);
            body.put("hasMore", hasMore);
            body.put("limit", cappedLimit);
            body.put("offset", safeOffset);
            body.put("onlyProblem", onlyProblem);
            return body;
        } catch (Exception e) {
            log.warn("monitor sessions failed: {}", e.getMessage());
            return Map.of("sessions", rows, "count", rows.size(), "hasMore", false, "error", e.getMessage());
        }
    }

    /**
     * 运营监控：对话日志（消息粒度）+ 正文模糊检索（issue #206）。
     *
     * <p>数据源为共享存储 {@code session_message}（归档轨）JOIN {@code session_user}，
     * 只返回有正文的 USER / ASSISTANT 消息（纯工具调用消息、压缩摘要、SDK 合成提醒跳过），
     * 保证多副本下任意副本可查（架构原则二）。
     *
     * <p><b>检索策略</b>：{@code msg_data LIKE '%kw%'} 只是粗筛（无法走索引，且会命中 JSON
     * 字段名），再用 {@link StateDataParser#extractContentText} 提取正文做精确包含判定；
     * 扫描窗口封顶 {@value #MONITOR_MESSAGE_SCAN_LIMIT} 行，超出时 {@code scan_capped=true}，
     * 页面提示缩小时间范围。无关键词时直接按 id 倒序分页，不做全表扫描。
     *
     * @param keyword 对话正文关键词（可选；命中用户提问或助手回答）
     * @param userId  会话归属用户（精确）
     * @param from    起始时间（session_message.created_at）
     * @param to      结束时间
     * @param limit   返回上限（默认 100，钳制在 [1, {@value #MONITOR_MESSAGE_MAX_LIMIT}]）
     * @param offset  偏移（分页）
     */
    @GetMapping("/monitor/messages")
    public Map<String, Object> monitorMessages(
            @RequestParam(value = "keyword", required = false) String keyword,
            @RequestParam(value = "userId", required = false) String userId,
            @RequestParam(value = "from", required = false) String from,
            @RequestParam(value = "to", required = false) String to,
            @RequestParam(value = "limit", required = false, defaultValue = "100") int limit,
            @RequestParam(value = "offset", required = false, defaultValue = "0") int offset) {
        var cappedLimit = Math.min(Math.max(limit, 1), MONITOR_MESSAGE_MAX_LIMIT);
        var safeOffset = Math.max(offset, 0);
        var kw = keyword != null && !keyword.isBlank() ? keyword.trim() : null;
        var rows = new ArrayList<Map<String, Object>>();
        try (var conn = dataSource.getConnection()) {
            var sql = new StringBuilder(
                "SELECT sm.id, sm.session_id, sm.msg_id, sm.role, sm.msg_data, sm.created_at, sm.trace_id, "
                    + "su.session_id AS business_sid, su.user_id, su.remark "
                    + "FROM " + tableNames().sessionMessage() + " sm JOIN " + tableNames().sessionUser() + " su "
                    + "ON SUBSTRING_INDEX(sm.session_id, ':', 1) = su.session_id "
                    + "OR SUBSTRING_INDEX(sm.session_id, ':', -1) = su.session_id "
                    + "WHERE sm.kind = ? AND sm.role IN ('USER', 'ASSISTANT') ");
            var params = new ArrayList<String>();
            params.add(SessionMessageStore.KIND_MESSAGE);
            if (userId != null && !userId.isBlank()) {
                sql.append("AND su.user_id = ? ");
                params.add(userId.trim());
            }
            if (from != null && !from.isBlank()) {
                var fromUtc = TimeDisplay.parseQueryBoundToUtcSql(from, false);
                if (fromUtc != null) {
                    sql.append("AND sm.created_at >= ? ");
                    params.add(fromUtc);
                } else {
                    log.warn("ignoring unparseable monitor messages from={}", from);
                }
            }
            if (to != null && !to.isBlank()) {
                var toUtc = TimeDisplay.parseQueryBoundToUtcSql(to, true);
                if (toUtc != null) {
                    sql.append("AND sm.created_at <= ? ");
                    params.add(toUtc);
                } else {
                    log.warn("ignoring unparseable monitor messages to={}", to);
                }
            }
            if (kw != null) {
                // 正文在 JSON 中可能被转义（引号/反斜杠）：原样与 JSON 转义两种形态都粗筛，
                // 最终命中由下方正文精确包含判定，LIKE 只负责缩小扫描面。
                // 两种形态相同（绝大多数关键词）时只绑一个参数，避免重复扫描。
                var jsonKw = jsonEscaped(kw);
                sql.append("AND (sm.msg_data LIKE ? ESCAPE '!'");
                params.add("%" + escapeLike(kw) + "%");
                if (!jsonKw.equals(kw)) {
                    sql.append(" OR sm.msg_data LIKE ? ESCAPE '!'");
                    params.add("%" + escapeLike(jsonKw) + "%");
                }
                sql.append(") ");
            }
            sql.append("ORDER BY sm.id DESC LIMIT ?");

            // 关键词路径多取一条用于判定 scan_capped；无关键词直接取到目标页 +1
            int scanLimit = kw != null ? MONITOR_MESSAGE_SCAN_LIMIT + 1 : safeOffset + cappedLimit + 1;
            boolean scanCapped = false;
            try (var ps = conn.prepareStatement(sql.toString())) {
                int idx = 1;
                for (var p : params) {
                    ps.setString(idx++, p);
                }
                ps.setInt(idx, scanLimit);
                try (var rs = ps.executeQuery()) {
                    var seen = new HashSet<Long>();
                    int scanned = 0;
                    while (rs.next()) {
                        scanned++;
                        if (kw != null && scanned > MONITOR_MESSAGE_SCAN_LIMIT) {
                            scanCapped = true;
                            break;
                        }
                        // slot 双形态可能同时命中同一归档行（罕见）：按归档行 id 去重
                        if (!seen.add(rs.getLong("id"))) {
                            continue;
                        }
                        var node = parseMonitorMessage(rs.getString("msg_data"));
                        if (node == null || StateDataParser.isSyntheticReminder(node)
                                || SessionMessageStore.SUMMARY_MESSAGE_NAME
                                    .equals(node.path("name").asText(""))) {
                            continue; // 合成提醒 / 压缩摘要不是真实问答
                        }
                        var rawMsgRole = rs.getString("role");
                        var rawContent = StateDataParser.extractContentText(node);
                        boolean stageEnabled = stageProgressConfig == null || stageProgressConfig.enabled();
                        if ("assistant".equalsIgnoreCase(rawMsgRole)
                                && (stageEnabled || isStageProgressTurnForArchivedMessage(
                                    conn, rs.getString("session_id"), rs.getLong("id"), rawContent))) {
                            rawContent = io.agentmanager.framework.service.StageProgressParser.parse(rawContent).cleanText();
                        }
                        var content = normalizeMessageText(rawContent);
                        if (content.isEmpty()) {
                            continue; // 纯工具调用消息：对话日志只列有正文的问答
                        }
                        if (kw != null && !content.toLowerCase(Locale.ROOT)
                                .contains(kw.toLowerCase(Locale.ROOT))) {
                            continue; // JSON 结构误报（如命中字段名 "text"）
                        }
                        var snippet = messageSnippet(content, kw);
                        var m = new LinkedHashMap<String, Object>();
                        m.put("session_id", rs.getString("business_sid"));
                        m.put("user_id", rs.getString("user_id"));
                        var remark = rs.getString("remark");
                        m.put("title", remark != null ? remark : "");
                        m.put("role", rawMsgRole != null ? rawMsgRole.toLowerCase(Locale.ROOT) : "");
                        m.put("content", snippet);
                        m.put("content_truncated", !snippet.equals(content));
                        m.put("content_length", content.length());
                        var createdAt = rs.getTimestamp("created_at");
                        m.put("created_at", TimeDisplay.format(createdAt));
                        m.put("msg_id", rs.getString("msg_id"));
                        var traceId = rs.getString("trace_id");
                        m.put("trace_id", traceId != null ? traceId : "");
                        rows.add(m);
                    }
                }
            }
            int total = rows.size();
            int fromIdx = Math.min(safeOffset, total);
            int toIdx = Math.min(fromIdx + cappedLimit, total);
            var page = new ArrayList<>(rows.subList(fromIdx, toIdx));
            var body = new LinkedHashMap<String, Object>();
            body.put("messages", page);
            body.put("count", page.size());
            body.put("total", total);
            body.put("hasMore", toIdx < total);
            body.put("limit", cappedLimit);
            body.put("offset", safeOffset);
            body.put("keyword", kw != null ? kw : "");
            body.put("scan_capped", scanCapped);
            return body;
        } catch (Exception e) {
            log.warn("monitor messages failed: {}", e.getMessage());
            return Map.of("messages", rows, "count", rows.size(), "hasMore", false, "error", e.getMessage());
        }
    }

    /**
     * 运营监控：把查询范围内的用户提问与对应回答导出为 CSV（UTF-8 BOM + RFC4180，Excel 可直接打开）。
     *
     * <p>取数与 {@link #monitorMessages} 同源（{@code session_message} JOIN {@code session_user}，
     * slot 双形态归属用户）。以归档轨 USER 消息为轮次边界：提问之后的 ASSISTANT 消息（可能多条，
     * 含工具调用后的最终回答）合并为该轮回答。时间窗口只约束提问时间——提问落在 [from,to]
     * 才导出该轮，回答即使晚于 to 也一并带上；{@code keyword} 在轮级按「提问或回答包含」过滤。
     *
     * <p>上限 {@value #MONITOR_QA_EXPORT_MAX_TURNS} 轮，触顶时响应头
     * {@code X-Export-Truncated=true}，前端提示缩小范围。
     */
    @GetMapping("/monitor/qa-export")
    public ResponseEntity<byte[]> monitorQaExport(
            @RequestParam(value = "userId", required = false) String userId,
            @RequestParam(value = "from", required = false) String from,
            @RequestParam(value = "to", required = false) String to,
            @RequestParam(value = "keyword", required = false) String keyword) {
        var kw = keyword != null && !keyword.isBlank() ? keyword.trim() : null;
        var toInstant = TimeDisplay.parseQueryBoundToInstant(to, true);
        if (to != null && !to.isBlank() && toInstant == null) {
            log.warn("monitor qa export: invalid to={} — 忽略时间上界", to);
        }
        var turns = new ArrayList<QaTurn>();
        boolean truncated = false;
        try (var conn = dataSource.getConnection()) {
            var sql = new StringBuilder(
                "SELECT sm.id, sm.session_id, sm.role, sm.msg_data, sm.created_at, sm.trace_id, "
                    + "su.session_id AS business_sid, su.user_id, su.remark "
                    + "FROM " + tableNames().sessionMessage() + " sm JOIN " + tableNames().sessionUser() + " su "
                    + "ON SUBSTRING_INDEX(sm.session_id, ':', 1) = su.session_id "
                    + "OR SUBSTRING_INDEX(sm.session_id, ':', -1) = su.session_id "
                    + "WHERE sm.kind = ? AND sm.role IN ('USER', 'ASSISTANT') ");
            var params = new ArrayList<String>();
            params.add(SessionMessageStore.KIND_MESSAGE);
            if (userId != null && !userId.isBlank()) {
                sql.append("AND su.user_id = ? ");
                params.add(userId.trim());
            }
            if (from != null && !from.isBlank()) {
                var fromUtc = TimeDisplay.parseQueryBoundToUtcSql(from, false);
                if (fromUtc != null) {
                    sql.append("AND sm.created_at >= ? ");
                    params.add(fromUtc);
                } else {
                    log.warn("ignoring unparseable qa-export from={}", from);
                }
            }
            sql.append("ORDER BY su.session_id, sm.id LIMIT ?");
            try (var ps = conn.prepareStatement(sql.toString())) {
                int idx = 1;
                for (var p : params) {
                    ps.setString(idx++, p);
                }
                ps.setInt(idx, MONITOR_QA_EXPORT_SCAN_ROWS + 1);
                boolean stageEnabled = stageProgressConfig == null || stageProgressConfig.enabled();
                try (var rs = ps.executeQuery()) {
                    var seen = new HashSet<Long>();
                    int scanned = 0;
                    String groupSid = null;
                    String groupUser = "";
                    String groupTitle = "";
                    boolean sessionDone = false;
                    boolean turnStageEnabled = stageEnabled;
                    String qText = null;
                    String qTime = "";
                    String qTrace = "";
                    var answer = new StringBuilder();
                    String aTime = "";
                    String aTrace = "";
                    while (rs.next()) {
                        if (++scanned > MONITOR_QA_EXPORT_SCAN_ROWS) {
                            truncated = true;
                            break;
                        }
                        if (!seen.add(rs.getLong("id"))) {
                            continue;
                        }
                        var sid = rs.getString("business_sid");
                        if (groupSid == null || !groupSid.equals(sid)) {
                            if (!flushQaTurn(turns, kw, groupUser, groupSid, groupTitle,
                                    qText, qTime, answer, aTime, qTrace, aTrace)) {
                                truncated = true;
                                break;
                            }
                            groupSid = sid;
                            groupUser = rs.getString("user_id");
                            groupTitle = rs.getString("remark");
                            sessionDone = false;
                            turnStageEnabled = stageEnabled;
                            qText = null;
                            qTime = "";
                            qTrace = "";
                            answer.setLength(0);
                            aTime = "";
                            aTrace = "";
                        }
                        if (sessionDone) {
                            continue;
                        }
                        var role = rs.getString("role");
                        var createdAt = rs.getTimestamp("created_at");
                        var node = parseMonitorMessage(rs.getString("msg_data"));
                        if (node == null || StateDataParser.isSyntheticReminder(node)
                                || StateDataParser.isConfirmResume(node)
                                || SessionMessageStore.SUMMARY_MESSAGE_NAME
                                    .equals(node.path("name").asText(""))) {
                            continue;
                        }
                        var rawContent = StateDataParser.extractContentText(node);
                        if ("USER".equalsIgnoreCase(role)) {
                            turnStageEnabled = stageEnabled
                                || node.path("metadata")
                                    .path(io.agentmanager.framework.service.StageProgressMiddleware.METADATA_STAGE_PROGRESS_KEY)
                                    .asBoolean(false);
                        } else if ("assistant".equalsIgnoreCase(role) && turnStageEnabled) {
                            rawContent = io.agentmanager.framework.service.StageProgressParser
                                .parse(rawContent).cleanText();
                        }
                        var content = rawContent == null ? "" : rawContent.strip();
                        var time = TimeDisplay.format(createdAt);
                        var trace = rs.getString("trace_id");
                        if ("USER".equalsIgnoreCase(role)) {
                            if (!flushQaTurn(turns, kw, groupUser, groupSid, groupTitle,
                                    qText, qTime, answer, aTime, qTrace, aTrace)) {
                                truncated = true;
                                break;
                            }
                            qText = null;
                            answer.setLength(0);
                            aTime = "";
                            aTrace = "";
                            if (toInstant != null && createdAt != null
                                    && createdAt.toInstant().isAfter(toInstant)) {
                                sessionDone = true;
                                continue;
                            }
                            if (content.isEmpty()) {
                                continue;
                            }
                            qText = content;
                            qTime = time;
                            qTrace = trace;
                        } else if ("ASSISTANT".equalsIgnoreCase(role) && qText != null
                                && !content.isEmpty()) {
                            if (!answer.isEmpty()) {
                                answer.append("\n\n");
                            }
                            answer.append(content);
                            aTime = time;
                            if (aTrace.isBlank() && trace != null) {
                                aTrace = trace;
                            }
                        }
                    }
                    if (!truncated) {
                        truncated = !flushQaTurn(turns, kw, groupUser, groupSid, groupTitle,
                            qText, qTime, answer, aTime, qTrace, aTrace);
                    }
                }
            }
            var body = buildQaCsv(turns);
            var stamp = LocalDateTime.now().format(QA_EXPORT_STAMP);
            var headers = new HttpHeaders();
            headers.setContentType(new MediaType("text", "csv", StandardCharsets.UTF_8));
            headers.set(HttpHeaders.CONTENT_DISPOSITION,
                "attachment; filename=\"monitor-qa-" + stamp + ".csv\"");
            headers.set(HttpHeaders.CACHE_CONTROL, "no-store");
            headers.set("X-Export-Truncated", truncated ? "true" : "false");
            headers.set("X-Export-Turns", String.valueOf(turns.size()));
            return new ResponseEntity<>(
                ("\uFEFF" + body).getBytes(StandardCharsets.UTF_8), headers, HttpStatus.OK);
        } catch (Exception e) {
            log.warn("monitor qa export failed: {}", e.getMessage());
            byte[] err;
            try {
                err = MAPPER.writeValueAsBytes(Map.of("error",
                    e.getMessage() != null ? e.getMessage() : "export failed"));
            } catch (Exception ignore) {
                err = "{\"error\":\"export failed\"}".getBytes(StandardCharsets.UTF_8);
            }
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .contentType(MediaType.APPLICATION_JSON)
                .body(err);
        }
    }

    /** 单轮问答导出记录 */
    private record QaTurn(String userId, String sessionId, String title,
                          String questionTime, String question,
                          String answerTime, String answer, String traceId) {}

    /**
     * 落一轮问答（关键词轮级过滤 + 上限判定）。
     *
     * @return false 表示已达导出上限，调用方应停止扫描并置 {@code truncated}
     */
    private static boolean flushQaTurn(List<QaTurn> out, String keyword,
                                       String userId, String sessionId, String title,
                                       String qText, String qTime, StringBuilder answer,
                                       String aTime, String qTrace, String aTrace) {
        if (qText == null || qText.isEmpty()) {
            return true;
        }
        var answerText = answer.toString();
        if (keyword != null) {
            var low = keyword.toLowerCase(Locale.ROOT);
            var hit = qText.toLowerCase(Locale.ROOT).contains(low)
                || answerText.toLowerCase(Locale.ROOT).contains(low);
            if (!hit) {
                return true;
            }
        }
        if (out.size() >= MONITOR_QA_EXPORT_MAX_TURNS) {
            return false;
        }
        var trace = qTrace != null && !qTrace.isBlank() ? qTrace : aTrace;
        out.add(new QaTurn(userId, sessionId, title, qTime, qText, aTime, answerText,
            trace != null ? trace : ""));
        return true;
    }

    private static String buildQaCsv(List<QaTurn> turns) {
        var sb = new StringBuilder();
        sb.append(csvRow("用户", "会话ID", "会话标题", "提问时间", "用户提问",
            "回答时间", "助手回答", "trace_id"));
        for (var t : turns) {
            sb.append(csvRow(t.userId(), t.sessionId(), t.title(), t.questionTime(),
                t.question(), t.answerTime(), t.answer(), t.traceId()));
        }
        return sb.toString();
    }

    /** RFC4180 单元格：始终加引号，内部引号双写（含逗号/换行天然安全） */
    private static String csvRow(String... cells) {
        var sb = new StringBuilder();
        for (int i = 0; i < cells.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            var v = cells[i] != null ? cells[i] : "";
            if (needsCsvFormulaNeutralization(v)) {
                v = "'" + v;
            }
            sb.append('"').append(v.replace("\"", "\"\"")).append('"');
        }
        return sb.append("\r\n").toString();
    }

    private static boolean needsCsvFormulaNeutralization(String value) {
        if (value.isEmpty()) {
            return false;
        }
        char first = value.charAt(0);
        if (first == '\t' || first == '\r' || first == '\n') {
            return true;
        }
        var stripped = value.stripLeading();
        if (stripped.isEmpty()) {
            return false;
        }
        char lead = stripped.charAt(0);
        return lead == '=' || lead == '+' || lead == '-' || lead == '@'
            || lead == '＝' || lead == '＋' || lead == '－' || lead == '＠';
    }

    private boolean isStageProgressTurnForArchivedMessage(
            Connection conn, String sessionId, long msgId, String rawContent) {
        String lowerRaw = rawContent == null ? "" : rawContent.toLowerCase(Locale.ROOT);
        if (!lowerRaw.contains("<stage>") && !lowerRaw.contains("<summary>")) {
            return false;
        }
        String sql = "SELECT msg_data FROM " + tableNames().sessionMessage() + " "
            + "WHERE session_id = ? AND role = 'USER' AND id < ? ORDER BY id DESC LIMIT 5";
        try (var ps = conn.prepareStatement(sql)) {
            ps.setString(1, sessionId);
            ps.setLong(2, msgId);
            try (var rs = ps.executeQuery()) {
                while (rs.next()) {
                    var node = parseMonitorMessage(rs.getString("msg_data"));
                    if (node == null || StateDataParser.isSyntheticReminder(node)
                            || StateDataParser.isConfirmResume(node)) {
                        continue;
                    }
                    return node.path("metadata")
                        .path(io.agentmanager.framework.service.StageProgressMiddleware.METADATA_STAGE_PROGRESS_KEY)
                        .asBoolean(false);
                }
            }
        } catch (java.sql.SQLException ignored) {
        }
        return false;
    }

    /** 单条归档消息 JSON → 消息节点；解析失败返回 null（跳过，fail-soft） */
    private static com.fasterxml.jackson.databind.JsonNode parseMonitorMessage(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return MAPPER.readTree(json);
        } catch (Exception e) {
            return null;
        }
    }

    /** 正文归一：折叠空白（日志列表单行展示），保留语义 */
    private static String normalizeMessageText(String text) {
        return text == null ? "" : text.replaceAll("\\s+", " ").trim();
    }

    /** JSON 字符串转义形态（仅用于 SQL 粗筛，精确判定在 Java 侧） */
    static String escapeLike(String raw) {
        return raw.replace("!", "!!").replace("%", "!%").replace("_", "!_");
    }

    private static String jsonEscaped(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    /** 正文片段：有关键词取命中窗口，否则取前 N 字；超长加省略号 */
    private static String messageSnippet(String content, String keyword) {
        if (keyword != null) {
            int hit = content.toLowerCase(Locale.ROOT).indexOf(keyword.toLowerCase(Locale.ROOT));
            if (hit >= 0) {
                int start = Math.max(0, hit - MONITOR_MESSAGE_SNIPPET_RADIUS);
                int end = Math.min(content.length(),
                    hit + keyword.length() + MONITOR_MESSAGE_SNIPPET_RADIUS * 2);
                return (start > 0 ? "…" : "") + content.substring(start, end)
                    + (end < content.length() ? "…" : "");
            }
        }
        return content.length() > MONITOR_MESSAGE_PREVIEW_CHARS
            ? content.substring(0, MONITOR_MESSAGE_PREVIEW_CHARS) + "…"
            : content;
    }

    /** 运营监控问题标记：每会话消息/轮次/工具失败计数 + 待确认会话集合 */
    private record MonitorProblems(java.util.Map<String, Long> messageCounts,
                                   java.util.Map<String, Long> turnCounts,
                                   java.util.Map<String, Long> errorCounts,
                                   java.util.Set<String> pendingSessions) {
        /** 并集会话数：出现工具失败或有 HITL 待确认的会话总数 */
        int problemSessionCount() {
            var union = new java.util.HashSet<>(errorCounts.keySet());
            union.addAll(pendingSessions);
            return union.size();
        }
    }

    /**
     * 加载问题标记（三次查询，均为单遍扫描，避免逐行子查询）：
     * <ul>
     *   <li>已登记会话 id（{@code session_user}）：作为 slot 复合键归属的权威判据</li>
     *   <li>会话消息聚合：按完整 slot 键 {@code GROUP BY session_id}（走 idx_session_id 索引序），
     *       同时得出每 slot 的归档消息总数、轮次数（{@code role='USER'} 条数）与工具失败数
     *       （判据见 {@link #TOOL_ERROR_PREDICATE}），再经 {@link #resolveBusinessSid} 归属到真实业务会话</li>
     *   <li>HITL 待确认：{@code confirm_context} 未消费且未过期（{@link #pendingConfirmSql()}），
     *       TTL 口径取自 {@link io.agentmanager.framework.service.ConfirmContextStore}</li>
     * </ul>
     *
     * <p><b>为何不能直接按 {@code SUBSTRING_INDEX(..., -1)} 取尾段分组</b>：session_message 的
     * session_id 是 slot 复合键 {@code "{A}:{B}"}——规范形态（A2A/直接调用）A=用户、B=业务会话；
     * 但 Channel 形态（{@code ChatUiChannel} 网关，issue #87 PER_PEER）A=业务会话、B=网关键
     * （{@code gw-<hash>}）。只取一段会把 Channel 会话全归到网关键（不在 session_user 中），
     * 产生「概览有、列表无」的幽灵计数。故按完整 slot 分组后用前缀/后缀双形态与已登记集合匹配。
     */
    private MonitorProblems loadMonitorProblems(Connection conn, MonitorScope scope)
            throws java.sql.SQLException {
        // 已登记业务会话 id（session_user 为权威来源；按 userId 限定，时间窗只作用于消息聚合）
        var known = new java.util.HashSet<String>();
        var knownParams = new ArrayList<String>();
        var knownSql = new StringBuilder("SELECT su.session_id FROM " + tableNames().sessionUser() + " su WHERE 1=1 ");
        appendUserScope(knownSql, knownParams, scope);
        try (var ps = prepare(conn, knownSql.toString(), knownParams);
             var rs = ps.executeQuery()) {
            while (rs.next()) {
                var sid = rs.getString("session_id");
                if (sid != null && !sid.isBlank()) {
                    known.add(sid);
                }
            }
        }

        var messageCounts = new java.util.HashMap<String, Long>();
        var turnCounts = new java.util.HashMap<String, Long>();
        var errorCounts = new java.util.HashMap<String, Long>();
        var aggParams = new ArrayList<String>();
        var aggSql = new StringBuilder(
            "SELECT sm.session_id, COUNT(*) AS total, "
                + "SUM(CASE WHEN sm.role = 'USER' THEN 1 ELSE 0 END) AS turns, "
                + "SUM(CASE WHEN (" + TOOL_ERROR_PREDICATE + ") THEN 1 ELSE 0 END) AS errors "
                + "FROM " + tableNames().sessionMessage() + " sm WHERE 1=1 ");
        appendTimeScope(aggSql, aggParams, scope, "sm.created_at");
        aggSql.append("GROUP BY sm.session_id");
        try (var ps = prepare(conn, aggSql.toString(), aggParams);
             var rs = ps.executeQuery()) {
            while (rs.next()) {
                var businessSid = resolveBusinessSid(rs.getString("session_id"), known);
                if (businessSid == null) {
                    continue; // 不属于任何已登记会话（已清理 / 网关键）：跳过，避免幽灵计数
                }
                messageCounts.merge(businessSid, rs.getLong("total"), Long::sum);
                turnCounts.merge(businessSid, rs.getLong("turns"), Long::sum);
                var errors = rs.getLong("errors");
                if (errors > 0) {
                    errorCounts.merge(businessSid, errors, Long::sum);
                }
            }
        }
        var pending = new java.util.HashSet<String>();
        try (var ps = conn.prepareStatement(pendingConfirmSql())) {
            ps.setLong(1, confirmContextStore.ttl().toSeconds());
            ps.setLong(2, confirmContextStore.remoteTtl().toSeconds());
            try (var rs = ps.executeQuery()) {
                while (rs.next()) {
                    var sid = rs.getString("session_id");
                    if (sid != null && known.contains(sid)) {
                        pending.add(sid);
                    }
                }
            }
        }
        return new MonitorProblems(messageCounts, turnCounts, errorCounts, pending);
    }

    /** 绑定字符串参数（仅运营监控的只读查询使用，参数一律来自请求过滤条件） */
    private static java.sql.PreparedStatement prepare(Connection conn, String sql, List<String> params)
            throws java.sql.SQLException {
        var ps = conn.prepareStatement(sql);
        for (int i = 0; i < params.size(); i++) {
            ps.setString(i + 1, params.get(i));
        }
        return ps;
    }

    /** 单值计数查询（无结果返回 0） */
    private static long scalar(Connection conn, String sql, List<String> params)
            throws java.sql.SQLException {
        try (var ps = prepare(conn, sql, params);
             var rs = ps.executeQuery()) {
            return rs.next() ? rs.getLong(1) : 0L;
        }
    }

    /** 追加 session_user 用户条件（别名固定 su） */
    private static void appendUserScope(StringBuilder sql, List<String> params, MonitorScope scope) {
        if (scope.hasUser()) {
            sql.append("AND su.user_id = ? ");
            params.add(scope.userId().trim());
        }
    }

    /** 追加时间窗条件（{@code column} 为完整列名，可带表别名）；时间界为展示时区本地时间，绑定前转 UTC */
    private static void appendTimeScope(StringBuilder sql, List<String> params,
            MonitorScope scope, String column) {
        if (scope.hasFrom()) {
            var fromUtc = TimeDisplay.parseQueryBoundToUtcSql(scope.from(), false);
            if (fromUtc != null) {
                sql.append("AND ").append(column).append(" >= ? ");
                params.add(fromUtc);
            } else {
                log.warn("ignoring unparseable monitor from={}", scope.from());
            }
        }
        if (scope.hasTo()) {
            var toUtc = TimeDisplay.parseQueryBoundToUtcSql(scope.to(), true);
            if (toUtc != null) {
                sql.append("AND ").append(column).append(" <= ? ");
                params.add(toUtc);
            } else {
                log.warn("ignoring unparseable monitor to={}", scope.to());
            }
        }
    }

    /**
     * 追加「会话归属用户」条件：{@code session_id} 是 slot 复合键，按前缀（Channel 形态 =
     * 业务会话）/ 后缀（规范形态 = 业务会话）双形态匹配已登记会话，与
     * {@link #resolveBusinessSid} 同口径。用 EXISTS 避免 JOIN 双命中导致重复计数。
     *
     * <p>两侧显式 {@code COLLATE utf8mb4_unicode_ci}：基线表（如 {@code tool_audit_log}）落成
     * server 默认的 {@code 0900_ai_ci}，与 {@code session_user}（unicode_ci）直接比较会报
     * Illegal mix of collations（见 V1 基线注释）。
     */
    private void appendUserSlotScope(StringBuilder sql, List<String> params,
            MonitorScope scope, String sessionIdExpr) {
        if (!scope.hasUser()) {
            return;
        }
        var prefix = "SUBSTRING_INDEX(" + sessionIdExpr + ", ':', 1)" + MONITOR_SLOT_COLLATE;
        var suffix = "SUBSTRING_INDEX(" + sessionIdExpr + ", ':', -1)" + MONITOR_SLOT_COLLATE;
        sql.append("AND EXISTS (SELECT 1 FROM " + tableNames().sessionUser() + " su WHERE su.user_id = ? AND (")
            .append(prefix).append(" = su.session_id").append(MONITOR_SLOT_COLLATE)
            .append(" OR ")
            .append(suffix).append(" = su.session_id").append(MONITOR_SLOT_COLLATE)
            .append(")) ");
        params.add(scope.userId().trim());
    }

    /**
     * 将 slot 复合键 {@code "{A}:{B}"} 归属到已登记业务会话 id（与
     * {@code ThreadController.AGENT_STATE_JOIN} 同口径）：冒号前/后两段分别与已登记集合匹配。
     * 优先前缀（Channel 形态 A=业务会话），否则后缀（规范形态 B=业务会话）；两段都不命中返回 null。
     * slot 无冒号时按整串匹配。
     */
    private static String resolveBusinessSid(String slot, java.util.Set<String> known) {
        if (slot == null || slot.isBlank()) {
            return null;
        }
        int firstColon = slot.indexOf(':');
        if (firstColon < 0) {
            return known.contains(slot) ? slot : null;
        }
        var prefix = slot.substring(0, firstColon);
        var suffix = slot.substring(slot.lastIndexOf(':') + 1);
        if (known.contains(prefix)) {
            return prefix;
        }
        return known.contains(suffix) ? suffix : null;
    }

    /** 记忆内容：从 agent_fs 读取 MEMORY.md + memory/ 文件，按用户分组 */
    @GetMapping("/memory")
    public Map<String, Object> memory() {
        var users = new LinkedHashMap<String, Map<String, Object>>();
        try (var conn = dataSource.getConnection()) {
            // agent_fs 结构: namespace_path(0x1F 分段) + item_key(文件路径) + value_json({content,...})
            // 兼容两种 key 格式：
            //   框架 RemoteFilesystem 写入：item_key 带前导 "/"（如 /MEMORY.md），namespace 含 memory 段
            //   沙箱回写（WorkspaceSyncService）：item_key 无前导 "/"（如 MEMORY.md），namespace 为顶层 userId
            try (var stmt = conn.prepareStatement(
                "SELECT namespace_path, item_key, value_json, updated_at FROM " + tableNames().agentFs() + " "
                    + "WHERE item_key = '/MEMORY.md' OR item_key = 'MEMORY.md' "
                    + "OR item_key LIKE 'memory/%' OR item_key LIKE '/memory/%' "
                    + "ORDER BY namespace_path, item_key")) {
                var rs = stmt.executeQuery();
                while (rs.next()) {
                    var ns = rs.getString("namespace_path");
                    var itemKey = rs.getString("item_key");
                    var valueJson = rs.getString("value_json");
                    var updated = rs.getLong("updated_at");
                    var userKey = extractUserFromNamespace(ns);
                    var user = users.computeIfAbsent(userKey, k -> {
                        var m = new LinkedHashMap<String, Object>();
                        m.put("namespace", ns);
                        m.put("files", new ArrayList<Map<String, Object>>());
                        return m;
                    });
                    // 提取文件内容（value_json 中的 content 字段）
                    var content = extractJsonContent(valueJson);
                    var file = new LinkedHashMap<String, Object>();
                    file.put("path", itemKey);
                    file.put("size", content != null ? content.length() : 0);
                    file.put("content", content != null ? content : "");
                    file.put("updated_at", updated > 0
                        ? new java.sql.Timestamp(updated).toString() : "");
                    @SuppressWarnings("unchecked")
                    var files = (List<Map<String, Object>>) user.get("files");
                    files.add(file);
                    if ("/MEMORY.md".equals(itemKey)) {
                        user.put("memory_md", content != null ? content : "");
                    }
                }
            }
            return Map.of("users", users);
        } catch (Exception e) {
            log.warn("Read memory failed: {}", e.getMessage());
            return Map.of("users", users, "error", e.getMessage());
        }
    }

    /**
     * 存在个人技能覆盖（L4，{@code agents/{agent}/users/{uid}/skills}）的用户索引，
     * 供调试页“用户技能”面板下拉/清单使用。明细读写见 {@code /skills/users/{userId}}。
     *
     * <p>索引触顶截断时带 {@code truncated=true}（不静默返回子集）；
     * 查询失败（DB/SQL 不可用）→ 500：不把「索引查不到」降级成 200 + 空列表，
     * 否则调试页会在 DB 抖动时静默显示「0 user(s)」（与 {@code /debug/memory} 的
     * {@code error} 字段口径不同：那里返回的是单次读取结果，这里是“有没有用户”的存在性判定）。
     */
    @GetMapping("/user-skills")
    public ResponseEntity<Map<String, Object>> userSkills() {
        UserSkillService.UserSkillIndex index;
        try {
            index = userSkillService.listUsers();
        } catch (Exception e) {
            log.warn("Debug user skill index failed: {}", e.getMessage());
            var error = new LinkedHashMap<String, Object>();
            error.put("error", "index_failed");
            error.put("message", "用户技能索引读取失败: " + e.getMessage());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(error);
        }
        var body = new LinkedHashMap<String, Object>();
        body.put("count", index.users().size());
        body.put("users", index.users());
        if (index.truncated()) {
            body.put("truncated", true);
        }
        return ResponseEntity.ok(body);
    }

    /**
     * 从 namespace_path 提取用户标识：
     * - 框架格式：segments 中 "users" 后的第一段（如 agents/Debug Test Agent/users/debug-user/root）
     * - 沙箱回写格式：顶层 userId（namespace = List.of(userId)，JdbcStore 编码为 join + 尾随 0x1F，
     *   如 "debug-user\u001F"）→ 取第一个非空段，避免 0x1F 控制字符泄漏到页面
     */
    private String extractUserFromNamespace(String ns) {
        if (ns == null) return "unknown";
        var segments = ns.split("\u001F");
        for (var i = 0; i < segments.length - 1; i++) {
            if ("users".equals(segments[i])) {
                return segments[i + 1];
            }
        }
        for (var seg : segments) {
            if (seg != null && !seg.isBlank()) {
                return seg;
            }
        }
        return "unknown";
    }

    /** 解析 value_json 中的 content 字段（可能为 null） */
    private String extractJsonContent(String valueJson) {
        if (valueJson == null || valueJson.isBlank()) return null;
        try {
            return MAPPER.readTree(valueJson).path("content").asText(null);
        } catch (Exception e) {
            return null;
        }
    }

    /** 沙箱配置（沙箱模式时展示，便于排查） */
    @GetMapping("/sandbox")
    public Map<String, Object> sandbox() {
        var m = new LinkedHashMap<String, Object>();
        m.put("enabled", sandboxRuntime.enabled());
        m.put("image", sandboxConfig.image());
        m.put("timeout_minutes", sandboxConfig.timeoutMinutes());
        m.put("memory_mb", sandboxConfig.memoryMb());
        m.put("cpu_count", sandboxConfig.cpuCount());
        m.put("server_url", sandboxConfig.opensandbox().serverUrl());
        m.put("api_key_configured", sandboxConfig.opensandbox().apiKey() != null
            && !sandboxConfig.opensandbox().apiKey().isBlank());
        return m;
    }

    /**
     * 沙箱配额与绑定（sandbox-pool-opensandbox-design §4.8，PR-D 调试页「配额与绑定」区块数据源）：
     * 配置回显 + 绑定表（跨副本聚合，读共享库 sandbox_binding；turn_running 由 turn_lease JOIN +
     * updated_at 新鲜度双事实源派生）+ 本副本续期注册表健康 + 事件环形缓冲（含续期失败/fail-open，
     * 排障盲区必须可观测）。端点不可用时 fail-soft（lifecycle 未装配返回 enabled=false）。
     */
    @GetMapping("/sandbox-bindings")
    public Map<String, Object> sandboxBindings() {
        var m = new LinkedHashMap<String, Object>();
        var lifecycle = sandboxLifecycle;
        if (lifecycle == null) {
            m.put("enabled", false);
            m.put("reason", "SANDBOX_LIFECYCLE_ENABLED=false 或沙箱未启用（SANDBOX_ENABLED）");
            return m;
        }
        var cfg = lifecycle.config();
        m.put("enabled", true);
        m.put("config", Map.of(
            "lifecycle_enabled", cfg.enabled(),
            "pool_ref", cfg.poolRef() == null ? "" : cfg.poolRef(),
            "user_quota", cfg.userQuota(),
            "ttl_minutes", sandboxConfig.timeoutMinutes(),
            "renew_interval_seconds", cfg.renewIntervalSeconds(),
            "confirm_hold_minutes", cfg.confirmHoldMinutes(),
            "grace_seconds", lifecycle.graceSeconds()));
        try {
            var store = lifecycle.bindingStore();
            var rows = store.listAll(lifecycle.graceSeconds(), 200);
            m.put("bindings", rows.stream().<Map<String, Object>>map(r -> Map.of(
                "user_key", maskUserKey(r.userKey()),
                "session_id", r.sessionId() == null ? "" : r.sessionId(),
                "sandbox_id", r.sandboxId() == null ? "" : r.sandboxId(),
                "expires_at", r.expiresAt() == null ? "" : r.expiresAt(),
                "updated_at", r.updatedAt() == null ? "" : r.updatedAt(),
                "turn_running", r.fresh()))        // fresh = 双事实源派生（lease JOIN OR updated_at 新鲜）
                .toList());
            m.put("binding_count", rows.size());
        } catch (Exception e) {
            m.put("bindings_error", e.getMessage());   // fail-soft：簿记不可读不阻塞配置/注册表区块
        }
        // 续期注册表健康（本副本）：注册数/最老条目年龄/循环滞后——「沙箱到期重建类」问题第一排障入口
        m.put("registry", Map.of(
            "size", lifecycle.registrySize(),
            "active_turns", lifecycle.registryActiveTurnCount(),
            "oldest_entry_age_ms", lifecycle.registryOldestEntryAgeMs(),
            "loop_lag_ms", lifecycle.registryLoopLagMs(),
            "last_sweep_at", lifecycle.registryLastSweepAt() == null ? "" : lifecycle.registryLastSweepAt().toString(),
            "entries", lifecycle.registryDebugEntries()));
        m.put("events", sandboxLifecycle.recentEvents());
        return m;
    }

    /** user_key 脱敏（debug 页展示：保留前 4 位 + ***） */
    private static String maskUserKey(String key) {
        if (key == null || key.isBlank()) {
            return "";
        }
        return key.length() <= 4 ? "***" : key.substring(0, 4) + "***";
    }

    /**
     * 工作区文件列表（本地 .agentscope/workspace 目录）。
     * 沙箱模式下该目录为静态模板层（投影源），运行时文件（MEMORY.md/memory/）在 KV 中。
     */
    @GetMapping("/workspace")
    public Map<String, Object> workspace() {
        var base = Path.of(props.resolvedWorkspaceBaseDir()).resolve(".agentscope").resolve("workspace");
        if (!Files.exists(base)) {
            return Map.of("exists", false, "path", base.toString(), "files", List.of(),
                "truncated", false, "sandbox_mode", sandboxRuntime.enabled());
        }
        var scan = listWorkspaceFilesBounded(base);
        return Map.of("exists", true, "path", base.toString(), "files", scan.files(),
            "truncated", scan.truncated(), "sandbox_mode", sandboxRuntime.enabled());
    }

    /** 系统日志（内存 Appender，最近 500 条） */
    @GetMapping("/logs")
    public Map<String, Object> logs(
        @RequestParam(defaultValue = "all") String level,
        @RequestParam(defaultValue = "100") int limit
    ) {
        var max = Math.min(Math.max(limit, 1), 500);
        var logs = logCollector.getLogs(level, max);
        return Map.of("logs", logs, "level", level, "total", logs.size());
    }

    // ---------- 内部工具方法 ----------

    private Map<String, Object> tableStats(Connection conn) {
        var result = new LinkedHashMap<String, Object>();
        for (var table : List.of("agent_state", "agent_fs", "file_asset")) {
            if (!STATS_TABLES.contains(table)) {
                throw new IllegalArgumentException("Table not in stats whitelist: " + table);
            }
            try (var stmt = conn.createStatement();
                 var rs = stmt.executeQuery("SELECT COUNT(*) FROM " + tableNames().resolve(table))) {
                rs.next();
                result.put(table, Map.of("rows", rs.getLong(1)));
            } catch (Exception e) {
                result.put(table, Map.of("error", e.getMessage()));
            }
        }
        return result;
    }

    private Map<String, Object> poolStats() {
        if (!(dataSource instanceof HikariDataSource hikari)) {
            return Map.of("type", dataSource.getClass().getSimpleName());
        }
        try {
            var mx = hikari.getHikariPoolMXBean();
            return Map.of(
                "active", mx == null ? -1 : mx.getActiveConnections(),
                "idle", mx == null ? -1 : mx.getIdleConnections(),
                "total", mx == null ? -1 : mx.getTotalConnections(),
                "max", hikari.getMaximumPoolSize()
            );
        } catch (Exception e) {
            return Map.of("error", e.getMessage());
        }
    }

    private record WorkspaceScanResult(List<Map<String, Object>> files, boolean truncated) {
    }

    private WorkspaceScanResult listWorkspaceFilesBounded(Path root) {
        final int maxFiles = 500;
        final int maxDepth = 6;
        var files = new ArrayList<Map<String, Object>>();
        var truncated = new java.util.concurrent.atomic.AtomicBoolean(false);
        try {
            Files.walkFileTree(root, java.util.EnumSet.noneOf(java.nio.file.FileVisitOption.class), maxDepth,
                new java.nio.file.SimpleFileVisitor<>() {
                    @Override
                    public java.nio.file.FileVisitResult preVisitDirectory(
                            Path dir, java.nio.file.attribute.BasicFileAttributes attrs) {
                        if (attrs.isSymbolicLink()) {
                            return java.nio.file.FileVisitResult.SKIP_SUBTREE;
                        }
                        if (!dir.equals(root) && ".skills-cache".equals(dir.getFileName().toString())) {
                            return java.nio.file.FileVisitResult.SKIP_SUBTREE;
                        }
                        return java.nio.file.FileVisitResult.CONTINUE;
                    }

                    @Override
                    public java.nio.file.FileVisitResult visitFile(
                            Path file, java.nio.file.attribute.BasicFileAttributes attrs) {
                        if (attrs.isSymbolicLink() || !attrs.isRegularFile()) {
                            return java.nio.file.FileVisitResult.CONTINUE;
                        }
                        if (files.size() >= maxFiles) {
                            truncated.set(true);
                            return java.nio.file.FileVisitResult.TERMINATE;
                        }
                        files.add(Map.of(
                            "path", root.relativize(file).toString(),
                            "size", attrs.size(),
                            "modified", attrs.lastModifiedTime().toString()
                        ));
                        return java.nio.file.FileVisitResult.CONTINUE;
                    }

                    @Override
                    public java.nio.file.FileVisitResult visitFileFailed(Path file, IOException exc) {
                        return java.nio.file.FileVisitResult.CONTINUE;
                    }
                });
        } catch (IOException e) {
            log.warn("Workspace scan failed: {}", e.getMessage());
        }
        return new WorkspaceScanResult(files, truncated.get());
    }

    private String maskSecret(String secret) {
        if (secret == null || secret.isBlank()) {
            return "(未配置)";
        }
        if (secret.length() <= 8) {
            return "****";
        }
        return secret.substring(0, 4) + "****" + secret.substring(secret.length() - 4);
    }

    /** JDBC URL 脱敏：隐藏 URL 中可能携带的密码参数 */
    private String maskUrl(String url) {
        if (url == null) {
            return "";
        }
        return url.replaceAll("(?i)(password=)[^&;]*", "$1***");
    }
}
