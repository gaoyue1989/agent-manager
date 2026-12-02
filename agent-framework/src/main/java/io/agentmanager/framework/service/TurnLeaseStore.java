package io.agentmanager.framework.service;

import java.time.Duration;
import java.util.UUID;
import javax.sql.DataSource;
import io.agentmanager.framework.config.DbTableNames;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import io.agentscope.harness.agent.gateway.SessionTurnGate;
import io.agentscope.harness.agent.gateway.TurnBusyException;
import io.agentscope.harness.agent.gateway.TurnLease;

/**
 * Turn 租约存储（turn_lease 表，无状态单次流架构 4.1.3）。
 *
 * <p>租约解决的是产品语义：同一 session 的活跃执行段并发会产生重复 turn，
 * 故以租约将执行段串行化。锁只覆盖活跃执行段（消息进入 → AGENT_END/error 收尾），
 * 不覆盖人工决策挂起期——HITL 挂起后随 turn 收尾放锁；挂起期间新消息由 chat 入口
 * 预检拒绝（#47/#48），confirm 恢复需重新 acquire（带超时排队，桥接收尾窗口）。
 *
 * <p>两个恢复路径的放锁时序<b>不同</b>（TurnFinalizer javadoc 明示两侧不强行模板化）：
 * confirm-stream 常规恢复段再挂起时经 handleEventAndEmit 仍是「storeConfirmContext 后
 * 立即 release 并 closeSession」的旧语义（ConfirmController.java 恢复分支）；仅恢复段
 * 正常收尾（未再挂起）才走 turn 收尾放锁。维护时勿以本类注释推断两侧一致。
 *
 * <p>实现：租约 token + 短 TTL + 续租（不用 GET_LOCK，避免长 turn 耗尽连接池）。
 * 轮询为独立短连接，不占用连接池；崩溃由 TTL 过期兜底接管。
 */
@Service
public class TurnLeaseStore implements SessionTurnGate {
    private static final Logger log = LoggerFactory.getLogger(TurnLeaseStore.class);

    /** 轮询间隔：每 500ms 重试获取 */
    private static final long POLL_INTERVAL_MS = 500;

    private final DataSource dataSource;
    private final DbTableNames tableNames;
    private final Duration ttl;
    private final Duration renewInterval;

    public TurnLeaseStore(DataSource dataSource) {
        this(dataSource, Duration.ofSeconds(60));
    }

    public TurnLeaseStore(DataSource dataSource, Duration ttl) {
        this(dataSource, ttl, ttl.dividedBy(3));
    }

    public TurnLeaseStore(DataSource dataSource, Duration ttl, Duration renewInterval) {
        this(dataSource, ttl, renewInterval, DbTableNames.unprefixed());
    }

    public TurnLeaseStore(DataSource dataSource, Duration ttl, Duration renewInterval, DbTableNames tableNames) {
        this.tableNames = tableNames != null ? tableNames : DbTableNames.unprefixed();
        this.dataSource = dataSource;
        this.ttl = ttl;
        this.renewInterval = renewInterval;
    }

    /** 续租间隔（TurnLeaseGuard 使用；应小于 ttl，默认 ttl/3） */
    public Duration renewInterval() {
        return renewInterval;
    }

    /** 租约 TTL（TurnLeaseGuard 用于判断「续租故障已持续超过一个租约周期」） */
    public Duration ttl() {
        return ttl;
    }

    /**
     * 等待式获取租约（排队语义）：尝试获取，未拿到则轮询等待直至超时。
     *
     * @return 租约 token；等待超时返回 null（上层返回 409 / error 帧兜底）
     */
    public String acquire(String sessionId, Duration waitTimeout) {
        long deadline = System.currentTimeMillis() + Math.max(0, waitTimeout.toMillis());
        do {
            var token = tryAcquire(sessionId);
            if (token != null) {
                return token;
            }
            try {
                Thread.sleep(POLL_INTERVAL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        } while (System.currentTimeMillis() < deadline);
        return null;
    }

    /**
     * 单次尝试获取租约（立即返回，不等待）。
     *
     * @return 租约 token；当前被其他执行段持有（未过期）时返回 null
     */
    public String tryAcquire(String sessionId) {
        var token = UUID.randomUUID().toString();
        try (var conn = dataSource.getConnection();
             var insert = conn.prepareStatement("""
                 INSERT INTO __TBL_turn_lease__ (session_id, token, expires_at, created_at)
                 VALUES (?, ?, DATE_ADD(NOW(3), INTERVAL ? SECOND), NOW(3))
                 """.replace("__TBL_turn_lease__", tableNames.turnLease()))) {
            insert.setString(1, sessionId);
            insert.setString(2, token);
            insert.setInt(3, (int) ttl.toSeconds());
            insert.executeUpdate();
            return token;
        } catch (java.sql.SQLIntegrityConstraintViolationException pk) {
            // PK 冲突：该 session 已有租约行，检查是否已过期（前持有者崩溃）
            return takeoverIfExpired(sessionId);
        } catch (Exception e) {
            log.warn("TurnLeaseStore: tryAcquire failed for {}: {}", sessionId, e.getMessage());
            return null;
        }
    }

    /** PK 冲突后的过期接管逻辑：过期 → 条件删除 → 重试插入；未过期返回 null（排队等待） */
    private String takeoverIfExpired(String sessionId) {
        try (var conn = dataSource.getConnection();
             var delete = conn.prepareStatement(
                 "DELETE FROM " + tableNames.turnLease() + " WHERE session_id = ? AND expires_at < NOW(3)")) {
            delete.setString(1, sessionId);
            if (delete.executeUpdate() != 1) {
                // 未过期（其他执行段活跃）或被其他副本抢先接管 → 排队等待
                return null;
            }
            // 接管成功（DELETE 只影响 1 行，原子性由 PK 唯一约束保证）→ 重试插入
            return retryOnce(sessionId);
        } catch (Exception e) {
            log.warn("TurnLeaseStore: takeover failed for {}: {}", sessionId, e.getMessage());
            return null;
        }
    }

    /** 接管成功后的单次重试插入 */
    private String retryOnce(String sessionId) {
        var token = UUID.randomUUID().toString();
        try (var conn = dataSource.getConnection();
             var insert = conn.prepareStatement("""
                 INSERT INTO __TBL_turn_lease__ (session_id, token, expires_at, created_at)
                 VALUES (?, ?, DATE_ADD(NOW(3), INTERVAL ? SECOND), NOW(3))
                 """.replace("__TBL_turn_lease__", tableNames.turnLease()))) {
            insert.setString(1, sessionId);
            insert.setString(2, token);
            insert.setInt(3, (int) ttl.toSeconds());
            insert.executeUpdate();
            return token;
        } catch (Exception e) {
            // 重试插入失败（被其他副本抢先）：等待下一轮
            return null;
        }
    }

    /**
     * 续租结果。
     *
     * <p>三态而非 boolean 的原因：调用方对这两种「没续上」的处置**必须不同**——
     * 「真丢锁」要立刻停手，而「瞬时故障」应当重试。合并成一个 false 会退化成
     * 「一次连接池抖动 = 永久停掉本 turn 的续租」，TTL 过后被别的副本接管，
     * 而本副本仍在执行、仍在写，两侧 seq 区间重叠（静默写重复行）。
     */
    public enum RenewOutcome {
        /** 续租成功，租约仍是自己的 */
        HELD,
        /** UPDATE 影响 0 行：租约已被接管或已释放——真的失去了执行权 */
        LOST,
        /** DB 瞬时故障（连接池耗尽、连接重置等）：租约状态未知，应当重试 */
        ERROR
    }

    /**
     * 续租：延长租约 TTL。
     *
     * @return {@link RenewOutcome#HELD} 续租成功；{@link RenewOutcome#LOST} 已被接管/释放；
     *         {@link RenewOutcome#ERROR} 瞬时故障，调用方应重试
     */
    public RenewOutcome renew(String sessionId, String token) {
        try (var conn = dataSource.getConnection();
             var stmt = conn.prepareStatement("""
                 UPDATE __TBL_turn_lease__ SET expires_at = DATE_ADD(NOW(3), INTERVAL ? SECOND)
                 WHERE session_id = ? AND token = ?
                 """.replace("__TBL_turn_lease__", tableNames.turnLease()))) {
            stmt.setInt(1, (int) ttl.toSeconds());
            stmt.setString(2, sessionId);
            stmt.setString(3, token);
            return stmt.executeUpdate() == 1 ? RenewOutcome.HELD : RenewOutcome.LOST;
        } catch (Exception e) {
            log.warn("TurnLeaseStore: renew errored for {}: {}", sessionId, e.getMessage());
            return RenewOutcome.ERROR;
        }
    }

    /** 释放租约（token 校验防误删他人锁） */
    public void release(String sessionId, String token) {
        try (var conn = dataSource.getConnection();
             var stmt = conn.prepareStatement(
                 "DELETE FROM " + tableNames.turnLease() + " WHERE session_id = ? AND token = ?")) {
            stmt.setString(1, sessionId);
            stmt.setString(2, token);
            stmt.executeUpdate();
        } catch (Exception e) {
            log.warn("TurnLeaseStore: release failed for {}: {}", sessionId, e.getMessage());
        }
    }

    /**
     * 严格版活跃租约探测：存储失败**抛出**而非回落 false。
     *
     * <p>停止请求裁决用：把 DB 抖动判成「无活跃 turn」会让端点返回 404（谎称没有可停的
     * 任务），应按「暂时不可判定」返回 503（见存储层错误分型纪律）。
     */
    public boolean isHeldStrict(String sessionId) {
        try (var conn = dataSource.getConnection();
             var stmt = conn.prepareStatement(
                 "SELECT 1 FROM " + tableNames.turnLease() + " WHERE session_id = ? AND expires_at > NOW(3)")) {
            stmt.setString(1, sessionId);
            var rs = stmt.executeQuery();
            return rs.next();
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException("turn lease probe failed: " + e.getMessage(), e);
        }
    }

    /** 检查 session 当前是否有活跃租约（status 端点使用） */
    public boolean isHeld(String sessionId) {
        try (var conn = dataSource.getConnection();
             var stmt = conn.prepareStatement(
                 "SELECT 1 FROM " + tableNames.turnLease() + " WHERE session_id = ? AND expires_at > NOW(3)")) {
            stmt.setString(1, sessionId);
            var rs = stmt.executeQuery();
            return rs.next();
        } catch (Exception e) {
            log.warn("TurnLeaseStore: isHeld check failed for {}: {}", sessionId, e.getMessage());
            return false;
        }
    }

    /** 清理已过期租约（崩溃兜底；正常路径由 TTL + release 覆盖） */
    public void cleanupExpired() {
        try (var conn = dataSource.getConnection();
             var stmt = conn.prepareStatement("DELETE FROM " + tableNames.turnLease() + " WHERE expires_at < NOW(3)")) {
            var n = stmt.executeUpdate();
            if (n > 0) {
                log.info("TurnLeaseStore: cleaned {} expired lease(s)", n);
            }
        } catch (Exception e) {
            log.warn("TurnLeaseStore: cleanupExpired failed: {}", e.getMessage());
        }
    }

    @Override
    public TurnLease acquire(String key) throws TurnBusyException {
        var token = tryAcquire(key);
        if (token == null) {
            throw new TurnBusyException(key);
        }
        return new TurnLeaseGuard(this, key, token);
    }

    @Override
    public boolean isRunning(String key) {
        return isHeld(key);
    }
}