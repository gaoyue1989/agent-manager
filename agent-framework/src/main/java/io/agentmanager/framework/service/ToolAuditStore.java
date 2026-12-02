package io.agentmanager.framework.service;

import java.sql.Connection;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import io.agentmanager.framework.config.DbTableNames;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 工具调用轻量审计存储（tool_audit_log 表，无状态单次流架构 4.1.2）。
 *
 * <p>写入范围：每次工具调用 2 行——TOOL_CALL_START + TOOL_RESULT_END（含
 * result_state success/error），不含文本 delta 与参数累积 delta。写点唯一：
 * ToolCallObservabilityMiddleware（onActing 事件流侧，覆盖全部协议链路）。
 * 审计粒度（O3 定稿）：仅元信息——何时、何工具、何状态，不落参数。
 *
 * <p>写入方式：异步批量（队列 + 定时合并），失败静默降级，不阻塞 SSE 直吐。
 * 保留期：默认 30 天，日级定时清理（SessionCleanupService + 本类兜底）。
 */
@Service
public class ToolAuditStore {
    private static final Logger log = LoggerFactory.getLogger(ToolAuditStore.class);

    /** 批量写间隔：每 100ms 合并一次 */
    private static final long FLUSH_INTERVAL_MS = 100;
    /** 单批最大条数 */
    private static final int BATCH_SIZE = 50;
    static final int MAX_QUEUE_SIZE = 10_000;
    private static final long OVERFLOW_WARN_INTERVAL_MS = 60_000L;

    private final DataSource dataSource;
    private final DbTableNames tableNames;
    private final int retentionDays;
    private final Deque<AuditEntry> queue = new ArrayDeque<>();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final java.util.concurrent.atomic.AtomicLong lastOverflowWarnAt =
        new java.util.concurrent.atomic.AtomicLong(0L);
    private final ScheduledExecutorService flusher = Executors.newSingleThreadScheduledExecutor(r -> {
        var t = new Thread(r, "tool-audit-flusher");
        t.setDaemon(true);
        return t;
    });

    public ToolAuditStore(DataSource dataSource) {
        this(dataSource, 30);
    }

    public ToolAuditStore(DataSource dataSource, int retentionDays) {
        this(dataSource, retentionDays, DbTableNames.unprefixed());
    }

    public ToolAuditStore(DataSource dataSource, int retentionDays, DbTableNames tableNames) {
        this.tableNames = tableNames != null ? tableNames : DbTableNames.unprefixed();
        this.dataSource = dataSource;
        this.retentionDays = retentionDays;
        flushScheduled();
    }

    private void flushScheduled() {
        flusher.scheduleWithFixedDelay(this::flushQueue, FLUSH_INTERVAL_MS, FLUSH_INTERVAL_MS, TimeUnit.MILLISECONDS);
    }

    /** 异步入队（不阻塞事件流）；幂等。resultState 仅 TOOL_RESULT_END 行携带（success/error），其余行传 null */
    public void record(String sessionId, String toolName, String toolCallId, String state,
                       String resultState, String payloadJson) {
        boolean dropped = false;
        synchronized (queue) {
            while (queue.size() >= MAX_QUEUE_SIZE) {
                queue.removeFirst();
                dropped = true;
            }
            queue.addLast(new AuditEntry(sessionId, toolName, toolCallId, state, resultState,
                payloadJson, Instant.now()));
        }
        if (dropped) {
            long now = System.currentTimeMillis();
            long prev = lastOverflowWarnAt.get();
            if (now - prev >= OVERFLOW_WARN_INTERVAL_MS && lastOverflowWarnAt.compareAndSet(prev, now)) {
                log.warn("ToolAuditStore: queue reached cap {}, dropping oldest entries", MAX_QUEUE_SIZE);
            }
        }
    }

    int queueSize() {
        synchronized (queue) {
            return queue.size();
        }
    }

    @jakarta.annotation.PreDestroy
    void shutdown() {
        flusher.shutdownNow();
    }

    /** 批量落库（定时触发；错误静默降级，避免影响主链路） */
    private void flushQueue() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        try {
            Deque<AuditEntry> batch = new ArrayDeque<>();
            synchronized (queue) {
                while (!queue.isEmpty() && batch.size() < BATCH_SIZE) {
                    batch.addLast(queue.removeFirst());
                }
            }
            if (batch.isEmpty()) {
                return;
            }
            try (var conn = dataSource.getConnection();
                 var stmt = conn.prepareStatement("""
                     INSERT INTO __TBL_tool_audit_log__
                       (session_id, tool_name, tool_call_id, state, result_state, payload_json, created_at)
                     VALUES (?, ?, ?, ?, ?, ?, ?)
                     """.replace("__TBL_tool_audit_log__", tableNames.toolAuditLog()))) {
                for (var e : batch) {
                    stmt.setString(1, e.sessionId());
                    stmt.setString(2, e.toolName());
                    stmt.setString(3, e.toolCallId());
                    stmt.setString(4, e.state());
                    stmt.setString(5, e.resultState());
                    stmt.setString(6, e.payloadJson());
                    stmt.setTimestamp(7, java.sql.Timestamp.from(e.createdAt()));
                    stmt.addBatch();
                }
                stmt.executeBatch();
            } catch (Exception e) {
                log.warn("ToolAuditStore: flush batch failed (discarded {}): {}", batch.size(), e.getMessage());
            }
        } finally {
            running.set(false);
        }
    }

    /** 清理保留期之外的审计记录（默认 30 天） */
    public void deleteBefore(Instant cutoff) {
        try (var conn = dataSource.getConnection();
             var stmt = conn.prepareStatement("DELETE FROM " + tableNames.toolAuditLog() + " WHERE created_at < ?")) {
            stmt.setTimestamp(1, java.sql.Timestamp.from(cutoff));
            var n = stmt.executeUpdate();
            if (n > 0) {
                log.info("ToolAuditStore: cleaned {} audit record(s) before {}", n, cutoff);
            }
        } catch (Exception e) {
            log.warn("ToolAuditStore: deleteBefore failed: {}", e.getMessage());
        }
    }

    public int retentionDays() {
        return retentionDays;
    }

    private record AuditEntry(
        String sessionId,
        String toolName,
        String toolCallId,
        String state,
        String resultState,
        String payloadJson,
        Instant createdAt
    ) {
    }
}