package io.agentmanager.framework.guard;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.agentmanager.framework.config.DbTableNames;
import jakarta.annotation.PreDestroy;

public class GuardJudgeLogStore {

    private static final Logger log = LoggerFactory.getLogger(GuardJudgeLogStore.class);
    static final int MAX_QUEUE_SIZE = 10_000;
    static final int BATCH_SIZE = 50;
    static final long FLUSH_INTERVAL_MS = 100L;
    static final int DELETE_BATCH_SIZE = 2000;
    static final int MAX_DELETE_BATCHES = 50;

    public record GuardJudgeRecord(
        String sessionId,
        String turnId,
        String mode,
        String model,
        String verdict,
        double confidence,
        String suggestedTool,
        boolean nudgeTriggered,
        boolean errorFailOpen,
        int latencyMs,
        String probsJson,
        String requestJson,
        String reason,
        Instant createdAt
    ) {}

    private final DataSource dataSource;
    private final int retentionDays;
    private final DbTableNames tableNames;
    private final Deque<GuardJudgeRecord> queue = new ArrayDeque<>();
    private final Object queueLock = new Object();
    private final ScheduledExecutorService flusher;

    public GuardJudgeLogStore(DataSource dataSource, int retentionDays, DbTableNames tableNames) {
        this.dataSource = dataSource;
        this.retentionDays = Math.max(1, retentionDays);
        this.tableNames = tableNames != null ? tableNames : DbTableNames.unprefixed();
        this.flusher = Executors.newSingleThreadScheduledExecutor(r -> {
            var t = new Thread(r, "guard-judge-log-flusher");
            t.setDaemon(true);
            return t;
        });
        this.flusher.scheduleWithFixedDelay(this::flushOnce, FLUSH_INTERVAL_MS, FLUSH_INTERVAL_MS, TimeUnit.MILLISECONDS);
    }

    public int retentionDays() {
        return retentionDays;
    }

    public void record(GuardJudgeRecord rec) {
        if (rec == null) {
            return;
        }
        synchronized (queueLock) {
            if (queue.size() >= MAX_QUEUE_SIZE) {
                queue.pollFirst();
                log.warn("GuardJudgeLogStore queue reached cap {}, dropping oldest record", MAX_QUEUE_SIZE);
            }
            queue.addLast(rec);
        }
    }

    int queueSize() {
        synchronized (queueLock) {
            return queue.size();
        }
    }

    void flushOnce() {
        List<GuardJudgeRecord> batch = new ArrayList<>(BATCH_SIZE);
        synchronized (queueLock) {
            while (batch.size() < BATCH_SIZE && !queue.isEmpty()) {
                batch.add(queue.pollFirst());
            }
        }
        if (batch.isEmpty()) {
            return;
        }
        String sql = "INSERT INTO " + tableNames.guardJudgeLog()
            + " (session_id, turn_id, mode, model, verdict, confidence, suggested_tool,"
            + " nudge_triggered, error_fail_open, latency_ms, probs_json, request_json, reason, created_at)"
            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (var conn = dataSource.getConnection();
             var ps = conn.prepareStatement(sql)) {
            for (var r : batch) {
                ps.setString(1, truncate(r.sessionId(), 255));
                ps.setString(2, truncate(r.turnId(), 64));
                ps.setString(3, truncate(r.mode(), 16));
                ps.setString(4, truncate(r.model(), 64));
                ps.setString(5, truncate(r.verdict(), 32));
                ps.setDouble(6, r.confidence());
                ps.setString(7, truncate(r.suggestedTool(), 128));
                ps.setInt(8, r.nudgeTriggered() ? 1 : 0);
                ps.setInt(9, r.errorFailOpen() ? 1 : 0);
                ps.setInt(10, Math.max(0, r.latencyMs()));
                ps.setString(11, r.probsJson());
                ps.setString(12, r.requestJson());
                ps.setString(13, truncate(r.reason(), 255));
                ps.setTimestamp(14, Timestamp.from(r.createdAt() != null ? r.createdAt() : Instant.now()));
                ps.addBatch();
            }
            ps.executeBatch();
        } catch (Exception e) {
            log.warn("GuardJudgeLogStore flush batch failed (discarded {}): {}", batch.size(), e.getMessage());
        }
    }

    public int deleteBefore(Instant cutoff) {
        if (cutoff == null) {
            return 0;
        }
        String sql = "DELETE FROM " + tableNames.guardJudgeLog()
            + " WHERE created_at < ? ORDER BY id ASC LIMIT " + DELETE_BATCH_SIZE;
        int totalDeleted = 0;
        try (var conn = dataSource.getConnection();
             var ps = conn.prepareStatement(sql)) {
            Timestamp ts = Timestamp.from(cutoff);
            for (int i = 0; i < MAX_DELETE_BATCHES; i++) {
                ps.setTimestamp(1, ts);
                int n = ps.executeUpdate();
                totalDeleted += n;
                if (n < DELETE_BATCH_SIZE) {
                    break;
                }
            }
            if (totalDeleted > 0) {
                log.info("GuardJudgeLogStore cleaned {} record(s) before {}", totalDeleted, cutoff);
            }
        } catch (Exception e) {
            log.warn("GuardJudgeLogStore deleteBefore failed: {}", e.getMessage());
        }
        return totalDeleted;
    }

    @PreDestroy
    public void shutdown() {
        flusher.shutdown();
        try {
            flusher.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        while (queueSize() > 0) {
            flushOnce();
        }
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) {
            return "";
        }
        return s.length() <= maxLen ? s : s.substring(0, maxLen);
    }
}
