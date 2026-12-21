package io.agentmanager.framework.service;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

import javax.sql.DataSource;
import io.agentmanager.framework.config.DbTableNames;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * 会话与租约定时清理：每天凌晨 3 点执行（无状态单次流架构，见 stateless-single-stream-plan O2）。
 *
 * <p>清理范围（三表联动）：
 * <ul>
 *   <li>turn_lease：已过期租约（崩溃兜底；正常路径由 release + TTL 覆盖）→ TurnLeaseStore.cleanupExpired</li>
 *   <li>confirm_context：TTL 过期未消费 → ConfirmContextStore.deleteExpired</li>
 *   <li>tool_audit_log：超过保留天数（默认 30 天）→ ToolAuditStore.deleteBefore（O3 审计仅保留元信息）</li>
 *   <li>agent_state / agent_fs：会话记录超期（默认 7 天）→ 既有 deleteBefore</li>
 *   <li>session_message：会话消息轨归档超期（与 agent_state 同 7 天语义）→ deleteBefore
 *       （docs/session-history-archive-design.md）</li>
 *   <li>session_user：会话-用户映射超期（默认 7 天，与 agent_state 对齐）→ SessionUserStore.deleteBefore</li>
 *   <li>Agent Protocol TaskRecord：终态记录超保留期（agent.agent-protocol.retention-days，默认 7 天）
 *       扫描 → scanExpiredProtocolTaskRecords（合成桶 agents/_agentscope_protocol/ 不在
 *       会话清理路径内，独立扫描；SDK 2.0.3 暂无删除 API，见方法注释）</li>
 * </ul>
 *
 * <p><b>session_event 不在这里清理。</b>它已迁到 Redis Streams，留存由 key TTL 承担
 * （写入时续期），本服务不再需要它——原先那条
 * {@code DELETE FROM session_event WHERE created_at < ?} 与 sessionEventStore 依赖一并下线。
 */
@Service
public class SessionCleanupService {
    private static final Logger log = LoggerFactory.getLogger(SessionCleanupService.class);

    private final DataSource dataSource;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private DbTableNames tableNames;

    private DbTableNames tableNames() {
        return tableNames != null ? tableNames : DbTableNames.unprefixed();
    }

    private final SessionManager sessionManager;
    private final TurnLeaseStore turnLeaseStore;
    private final ConfirmContextStore confirmContextStore;
    private final ToolAuditStore toolAuditStore;
    private final SessionUserStore sessionUserStore;
    private final A2aAgentRefHolder agentRefHolder;
    private final io.agentmanager.framework.config.AgentManagerProperties props;
    private final io.agentmanager.framework.service.storage.FileStorage fileStorage;
    private final RemoteTaskRegistryStore remoteTaskRegistryStore;
    private final TurnIntentStore turnIntentStore;

    /** 停止请求孤儿行清理（字段注入：避免改动既有构造调用点/测试） */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private TurnStopStore turnStopStore;

    /**
     * 沙箱绑定簿记（sandbox-pool-opensandbox-design §4.1.2，字段注入 required=false）：
     * 绑定行/锚表定时清理 + 计数锚行锁内重算。null = lifecycle 未装配（旁路，跳过）。
     * 与懒剔除分工：懒剔除保正确性（配额判定前清死绑定），定时清理保容量
     * （再也不来的用户留下的行）。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private io.agentmanager.framework.sandbox.opensandbox.SandboxBindingStore sandboxBindingStore;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private SessionContextStore sessionContextStore;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private io.agentmanager.framework.guard.GuardJudgeLogStore guardJudgeLogStore;

    @org.springframework.beans.factory.annotation.Value("${agent.buddy.archive-enabled:${BUDDY_ARCHIVE_ENABLED:false}}")
    private boolean archiveEnabled = false;

    public SessionCleanupService(DataSource dataSource,
                                 SessionManager sessionManager,
                                 TurnLeaseStore turnLeaseStore,
                                 ConfirmContextStore confirmContextStore,
                                 ToolAuditStore toolAuditStore,
                                 SessionUserStore sessionUserStore,
                                 A2aAgentRefHolder agentRefHolder,
                                 io.agentmanager.framework.config.AgentManagerProperties props,
                                 io.agentmanager.framework.service.storage.FileStorage fileStorage,
                                 RemoteTaskRegistryStore remoteTaskRegistryStore,
                                 TurnIntentStore turnIntentStore) {
        this.dataSource = dataSource;
        this.sessionManager = sessionManager;
        this.turnLeaseStore = turnLeaseStore;
        this.confirmContextStore = confirmContextStore;
        this.toolAuditStore = toolAuditStore;
        this.sessionUserStore = sessionUserStore;
        this.agentRefHolder = agentRefHolder;
        this.props = props;
        this.fileStorage = fileStorage;
        this.remoteTaskRegistryStore = remoteTaskRegistryStore;
        this.turnIntentStore = turnIntentStore;
    }

    /**
     * 每天凌晨 3 点执行清理。
     */
    @Scheduled(cron = "0 0 3 * * ?")
    public void cleanup() {
        log.info("Starting session cleanup...");

        // 1. 清理内存中的过期会话
        int memCleaned = sessionManager.cleanupExpired();

        // 2. 清理数据库层：turn_lease / confirm_context / tool_audit_log / remote_task_registry
        //    （session_event 已迁 Redis，留存由 key TTL 承担，不在这里清）
        turnLeaseStore.cleanupExpired();
        confirmContextStore.deleteExpired();
        turnIntentStore.deleteExpired();
        // 停止请求孤儿行（属主崩溃未收尾）：正常路径 turn 收尾即删，这里只兜底
        if (turnStopStore != null) {
            turnStopStore.deleteBefore(Instant.now().minus(1, ChronoUnit.DAYS));
        }
        toolAuditStore.deleteBefore(Instant.now().minus(toolAuditStore.retentionDays(), ChronoUnit.DAYS));
        if (guardJudgeLogStore != null) {
            guardJudgeLogStore.deleteBefore(Instant.now().minus(guardJudgeLogStore.retentionDays(), ChronoUnit.DAYS));
        }
        int retentionDays = sessionRetentionDays();
        int stateCleaned = 0;
        int fsCleaned = 0;
        int messageCleaned = 0;
        int uiContextCleaned = 0;
        int sessionFilesCleaned = 0;
        int userMappingCleaned = 0;
        if (retentionDays > 0) {
            Instant cutoff = Instant.now().minus(retentionDays, ChronoUnit.DAYS);
            remoteTaskRegistryStore.deleteTerminalBefore(java.sql.Timestamp.from(cutoff));
            stateCleaned = deleteBefore("agent_state", cutoff);
            fsCleaned = deleteExpiredAgentFs(cutoff);
            messageCleaned = archiveEnabled ? cleanupAckedMessages(cutoff) : deleteBefore("session_message", cutoff);
            uiContextCleaned = deleteBefore("ui_context", cutoff);
            sessionFilesCleaned = cleanupExpiredSessionFiles(cutoff);
            userMappingCleaned = sessionUserStore.deleteBefore(cutoff);
        } else {
            log.info("Session retention cleanup disabled (retentionDays={})", retentionDays);
        }
        cleanupOrphanSessionContext();

        // 4. 清理过期上传文件（file-upload-download-plan §15-7）：
        //    超保留期（默认 7 天）的 upload 行（含 pending——上传后从未发送的文件也占额，
        //    issue #345）→ 删行 + 删存储对象
        cleanupExpiredUploads();

        // 5. Agent Protocol 终态 TaskRecord 保留期扫描（协议关闭时为 no-op）
        scanExpiredProtocolTaskRecords();

        // 6. 沙箱绑定簿记清理（sandbox-pool-opensandbox-design §4.1.2，lifecycle 未装配时跳过）：
        //    删 expires_at 过期超保留窗的绑定行（服务端必已 GC，无需 probe）+ 受影响用户
        //    binding_count 锚行锁内重算 + 空锚行删除。重跑幂等（第二次删 0 行）。
        cleanupSandboxBindings();

        log.info("Session cleanup done: memory={}, agent_state={}, agent_fs={}, session_message={}, ui_context={}, session_files={}, session_user={}",
            memCleaned, stateCleaned, fsCleaned, messageCleaned, uiContextCleaned, sessionFilesCleaned, userMappingCleaned);
    }

    private void cleanupOrphanSessionContext() {
        if (sessionContextStore == null) {
            return;
        }
        try {
            int orphans = sessionContextStore.deleteOrphans();
            if (orphans > 0) {
                log.info("cleanup: session_context orphans={}", orphans);
            }
        } catch (Exception e) {
            log.warn("cleanup: session context orphan cleanup failed: {}", e.getMessage());
        }
    }

    /** 沙箱绑定/锚表定时清理（§4.1.2；lifecycle 未装配为 no-op；失败不阻断主流程） */
    private void cleanupSandboxBindings() {
        if (sandboxBindingStore == null) {
            return;
        }
        try {
            int retentionDays = props.cleanup() != null
                ? props.cleanup().sandboxBindingRetentionDays() : 7;
            Instant cutoff = Instant.now().minus(retentionDays, ChronoUnit.DAYS);
            int bindingDeleted = sandboxBindingStore.cleanupExpired(cutoff);
            int anchorDeleted = sandboxBindingStore.cleanupEmptyAnchors(
                Instant.now().minus(retentionDays, ChronoUnit.DAYS));
            if (bindingDeleted > 0 || anchorDeleted > 0) {
                log.info("cleanup: sandbox bindings={} anchors={} (retentionDays={})",
                    bindingDeleted, anchorDeleted, retentionDays);
            }
        } catch (Exception e) {
            log.warn("cleanup: sandbox binding cleanup failed: {}", e.getMessage());
        }
    }

    /** 过期上传文件清理：删 DB 行 + 删存储对象（先删行后删对象，对象删除失败仅告警可重试） */
    private void cleanupExpiredUploads() {
        try {
            var cutoff = java.time.LocalDateTime.now().minusDays(props.file().retentionDays());
            List<String> keys = new java.util.ArrayList<>();
            // 不再豁免 pending（issue #345）：上传后从未被 chat 引用的行此前永不清、占满
            // user 配额；session 化后未绑定行也不注入——统一按保留期回收（与 injected 同口径）
            try (var conn = dataSource.getConnection();
                 var ps = conn.prepareStatement(
                     "SELECT id, storage_key FROM " + tableNames().fileAsset() + " WHERE origin = 'upload' "
                         + "AND created_at < ?")) {
                ps.setTimestamp(1, java.sql.Timestamp.valueOf(cutoff));
                try (var rs = ps.executeQuery()) {
                    while (rs.next()) {
                        keys.add(rs.getString("id") + "|" + rs.getString("storage_key"));
                    }
                }
            }
            for (var entry : keys) {
                var parts = entry.split("\\|", 2);
                var id = parts[0];
                var storageKey = parts.length > 1 ? parts[1] : null;
                // 先删行
                try (var conn = dataSource.getConnection();
                     var ps = conn.prepareStatement("DELETE FROM " + tableNames().fileAsset() + " WHERE id = ?")) {
                    ps.setString(1, id);
                    ps.executeUpdate();
                }
                // 后删对象（失败仅告警，下次清扫重试；孤儿清扫任务 P2 兜底）
                if (storageKey != null && !storageKey.isBlank()) {
                    try {
                        fileStorage.delete(storageKey);
                    } catch (Exception e) {
                        log.warn("cleanup: storage object delete failed ({}): {}", storageKey, e.getMessage());
                    }
                }
            }
            if (!keys.isEmpty()) {
                log.info("cleanup: removed {} expired upload file(s)", keys.size());
            }
        } catch (Exception e) {
            log.warn("cleanup: expired upload cleanup failed: {}", e.getMessage());
        }
    }

    private static final int DEFAULT_SESSION_RETENTION_DAYS = 30;
    private static final int DELETE_BATCH_SIZE = 1000;
    private static final int MAX_BATCHES_PER_RUN = 200;
    private static final String AGENT_FS_SESSION_SEGMENT = "%\u001Fsessions\u001F%";

    int sessionRetentionDays() {
        return props.cleanup() != null
            ? props.cleanup().sessionRetentionDays()
            : DEFAULT_SESSION_RETENTION_DAYS;
    }

    /**
     * Agent Protocol 终态 TaskRecord 保留期扫描（travel-fulfillment agent-protocol 设计 §7）。
     *
     * <p>合成桶 {@code agents/_agentscope_protocol/}（SDK 常量 PROTOCOL_AGENT_ID/PROTOCOL_SESSION_ID）
     * 不在任何会话清理路径内，需独立按 retention-days 扫描终态（COMPLETED/FAILED/CANCELLED，
     * {@code TaskStatus.isTerminal()}）且 last_updated 早于截止线的记录。
     *
     * <p><b>当前只扫描计数并留痕，不做物理删除</b>：SDK 2.0.3 对 TaskRecord 只提供
     * write/read/list（WorkspaceManager 无 deleteTaskRecord，ProtocolTaskRepository 仅
     * save/find，javap 实证），底层为整份任务映射文件的读改写（内部 ReentrantLock 串行），
     * 绕开 SDK 手改存储会与运行中任务的写入竞态。物理清理待 SDK 提供删除 API 后接入，
     * 届时本方法即挂接点。
     */
    void scanExpiredProtocolTaskRecords() {
        var protocol = props.agentProtocol();
        if (protocol == null || !protocol.enabled()) {
            return; // 协议未启用：无 TaskRecord 产生，直接跳过
        }
        try {
            var agent = agentRefHolder.get();
            if (agent == null) {
                log.warn("Agent Protocol TaskRecord 扫描跳过：当前无可用 HarnessAgent");
                return;
            }
            var records = agent.getWorkspaceManager().listTaskRecords(
                io.agentscope.core.agent.RuntimeContext.empty(),
                io.agentscope.extensions.agentprotocol.AgentProtocolConstants.PROTOCOL_AGENT_ID,
                io.agentscope.extensions.agentprotocol.AgentProtocolConstants.PROTOCOL_SESSION_ID);
            var cutoff = Instant.now().minus(protocol.retentionDays(), ChronoUnit.DAYS);
            var expired = records.stream()
                .filter(r -> r.getStatus() != null && r.getStatus().isTerminal())
                .filter(r -> lastUpdatedOf(r) != null && lastUpdatedOf(r).isBefore(cutoff))
                .map(io.agentscope.harness.agent.subagent.task.TaskRecord::getTaskId)
                .toList();
            if (!expired.isEmpty()) {
                log.info("Agent Protocol TaskRecord 扫描：{} 条终态记录超过保留期（{} 天），待 SDK 提供删除 API 后清理: {}",
                    expired.size(), protocol.retentionDays(), expired);
            }
        } catch (Exception e) {
            // 清理属兜底职责，失败不阻断主流程，次日重试
            log.warn("Agent Protocol TaskRecord 扫描失败: {}", e.getMessage());
        }
    }

    /** 记录时间基准：lastUpdatedAt 优先（终态转换时刷新），缺失回落 createdAt */
    private Instant lastUpdatedOf(io.agentscope.harness.agent.subagent.task.TaskRecord record) {
        return record.getLastUpdatedAt() != null ? record.getLastUpdatedAt() : record.getCreatedAt();
    }

    private static final java.util.Map<String, String> CLEANUP_TABLE_TIME_COLUMNS = java.util.Map.of(
        "agent_state", "updated_at",
        "session_message", "created_at",
        "ui_context", "updated_at"
    );

    private int deleteBefore(String table, Instant cutoff) {
        String timeColumn = CLEANUP_TABLE_TIME_COLUMNS.get(table);
        if (timeColumn == null) {
            throw new IllegalArgumentException("Table not in cleanup whitelist: " + table);
        }
        String sql = "DELETE FROM " + tableNames().resolve(table) + " WHERE " + timeColumn + " < ? LIMIT " + DELETE_BATCH_SIZE;
        java.sql.Timestamp ts = java.sql.Timestamp.from(cutoff);
        int total = 0;
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int batch = 0; batch < MAX_BATCHES_PER_RUN; batch++) {
                ps.setTimestamp(1, ts);
                int deleted = ps.executeUpdate();
                total += deleted;
                if (deleted < DELETE_BATCH_SIZE) {
                    break;
                }
            }
        } catch (Exception e) {
            log.warn("Failed to cleanup table {}: {}", table, e.getMessage());
        }
        return total;
    }

    int cleanupAckedMessages(Instant cutoff) {
        String messageTable = tableNames().sessionMessage();
        String ackTable = tableNames().sessionArchiveAck();
        String join = "(sm.session_id = a.session_id "
            + "OR sm.session_id LIKE CONCAT(a.session_id, ':%') "
            + "OR sm.session_id LIKE CONCAT('%:', a.session_id) "
            + "OR sm.session_id LIKE CONCAT('%:', a.session_id, ':%'))";
        String sql = "DELETE FROM " + messageTable + " WHERE id IN ("
            + "SELECT id FROM ("
            + "SELECT sm.id FROM " + messageTable + " sm JOIN " + ackTable + " a ON " + join
            + " WHERE sm.id <= a.ack_id AND sm.updated_at < ? LIMIT " + DELETE_BATCH_SIZE
            + ") t)";
        Timestamp ts = Timestamp.from(cutoff);
        int total = 0;
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int batch = 0; batch < MAX_BATCHES_PER_RUN; batch++) {
                ps.setTimestamp(1, ts);
                int deleted = ps.executeUpdate();
                total += deleted;
                if (deleted < DELETE_BATCH_SIZE) {
                    break;
                }
            }
            String warnSql = "SELECT COUNT(*) FROM " + messageTable + " sm WHERE sm.updated_at < ? "
                + "AND NOT EXISTS (SELECT 1 FROM " + ackTable + " a WHERE " + join + ")";
            try (PreparedStatement warn = conn.prepareStatement(warnSql)) {
                warn.setTimestamp(1, ts);
                try (ResultSet rs = warn.executeQuery()) {
                    if (rs.next()) {
                        long retained = rs.getLong(1);
                        if (retained > 0) {
                            log.warn("cleanup: {} expired session_message row(s) retained without archive ack (capacity warning)",
                                retained);
                        }
                    }
                }
            } catch (Exception e) {
                log.warn("cleanup: archive ack capacity check failed: {}", e.getMessage());
            }
        } catch (Exception e) {
            log.warn("cleanup: acked session_message cleanup failed: {}", e.getMessage());
        }
        return total;
    }

    private int deleteExpiredAgentFs(Instant cutoff) {
        String sql = "DELETE FROM " + tableNames().resolve("agent_fs")
            + " WHERE namespace_path LIKE ? AND updated_at < ? LIMIT " + DELETE_BATCH_SIZE;
        long cutoffMillis = cutoff.toEpochMilli();
        int total = 0;
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int batch = 0; batch < MAX_BATCHES_PER_RUN; batch++) {
                ps.setString(1, AGENT_FS_SESSION_SEGMENT);
                ps.setLong(2, cutoffMillis);
                int deleted = ps.executeUpdate();
                total += deleted;
                if (deleted < DELETE_BATCH_SIZE) {
                    break;
                }
            }
        } catch (Exception e) {
            log.warn("Failed to cleanup table agent_fs: {}", e.getMessage());
        }
        return total;
    }

    private int cleanupExpiredSessionFiles(Instant cutoff) {
        String selectSql = "SELECT id, storage_type, storage_key FROM " + tableNames().fileAsset()
            + " WHERE (origin = 'generated' OR storage_type = 'external') AND created_at < ? LIMIT " + DELETE_BATCH_SIZE;
        String deleteSql = "DELETE FROM " + tableNames().fileAsset() + " WHERE id = ?";
        java.sql.Timestamp ts = java.sql.Timestamp.from(cutoff);
        int total = 0;
        try {
            for (int batch = 0; batch < MAX_BATCHES_PER_RUN; batch++) {
                List<String[]> rows = new java.util.ArrayList<>();
                try (var conn = dataSource.getConnection();
                     var ps = conn.prepareStatement(selectSql)) {
                    ps.setTimestamp(1, ts);
                    try (var rs = ps.executeQuery()) {
                        while (rs.next()) {
                            rows.add(new String[] { rs.getString("id"), rs.getString("storage_type"), rs.getString("storage_key") });
                        }
                    }
                }
                if (rows.isEmpty()) {
                    break;
                }
                for (var row : rows) {
                    try (var conn = dataSource.getConnection();
                         var ps = conn.prepareStatement(deleteSql)) {
                        ps.setString(1, row[0]);
                        total += ps.executeUpdate();
                    }
                    if (!"external".equalsIgnoreCase(row[1]) && row[2] != null && !row[2].isBlank()) {
                        try {
                            fileStorage.delete(row[2]);
                        } catch (Exception e) {
                            log.warn("cleanup: session file storage object delete failed ({}): {}", row[2], e.getMessage());
                        }
                    }
                }
                if (rows.size() < DELETE_BATCH_SIZE) {
                    break;
                }
            }
            if (total > 0) {
                log.info("cleanup: removed {} expired generated/external file(s)", total);
            }
        } catch (Exception e) {
            log.warn("cleanup: expired session file cleanup failed: {}", e.getMessage());
        }
        return total;
    }
}