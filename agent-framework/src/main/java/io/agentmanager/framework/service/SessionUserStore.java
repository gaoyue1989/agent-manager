package io.agentmanager.framework.service;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import io.agentmanager.framework.config.DbTableNames;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 会话-用户映射持久化（session_user 表）。
 *
 * <p>记录每个 session 归属的 userId，供 GET /threads?userId=xxx 按用户过滤。
 * 在会话首次发起（chat / confirm）时 upsert 写入，与 agent_state 生命周期解耦。
 *
 * <p>表结构由 Flyway 迁移管理（db/migration，V1 基线 + V3 增 model 列 + V6 存量回填），
 * 不再在构造器里手工 DDL。
 */
@Service
public class SessionUserStore {

    private static final Logger log = LoggerFactory.getLogger(SessionUserStore.class);

    /**
     * 占位身份：单列 upsert（model/remark）打向尚无映射行的会话时补建行的 user_id。
     * 该行不构成归属主张——首个真实身份的 chat 会经 upsert 认领（issue #158 守卫
     * 据此放行，见 SessionAccessGuard）。
     */
    public static final String PLACEHOLDER_USER = "unknown";
    public static final String PROTOCOL_NATIVE = "native";
    public static final String PROTOCOL_AGUI = "agui";

    /** 允许经 {@link #upsertColumn}/{@link #findColumnBySession} 读写的列白名单（防 SQL 拼接注入） */
    private static final java.util.Set<String> UPDATABLE_COLUMNS = java.util.Set.of("model", "remark");

    private final DataSource dataSource;
    private final DbTableNames tableNames;

    public SessionUserStore(DataSource dataSource) {
        this(dataSource, DbTableNames.unprefixed());
    }

    @org.springframework.beans.factory.annotation.Autowired
    public SessionUserStore(DataSource dataSource, DbTableNames tableNames) {
        this.tableNames = tableNames != null ? tableNames : DbTableNames.unprefixed();
        this.dataSource = dataSource;
    }

    /**
     * 记录或更新会话归属用户。
     *
     * @param sessionId 会话 ID（与 agent_state.session_id 一致）
     * @param userId    用户 ID
     */
    public void upsert(String sessionId, String userId) {
        upsert(sessionId, userId, PROTOCOL_NATIVE);
    }

    public void upsert(String sessionId, String userId, String protocol) {
        var effectiveProtocol = (protocol == null || protocol.isBlank()) ? PROTOCOL_NATIVE : protocol;
        try (var conn = dataSource.getConnection();
             var ps = conn.prepareStatement("""
                INSERT INTO __TBL_session_user__ (session_id, user_id, protocol, created_at, updated_at)
                VALUES (?, ?, ?, NOW(3), NOW(3))
                ON DUPLICATE KEY UPDATE
                  protocol = IF(user_id = ? OR protocol IS NULL OR protocol = '', VALUES(protocol), protocol),
                  user_id = VALUES(user_id),
                  updated_at = NOW(3)
                """.replace("__TBL_session_user__", tableNames.sessionUser()))) {
            ps.setString(1, sessionId);
            ps.setString(2, userId);
            ps.setString(3, effectiveProtocol);
            ps.setString(4, PLACEHOLDER_USER);
            ps.executeUpdate();
        } catch (Exception e) {
            log.warn("SessionUserStore: upsert failed for sid={}, uid={}, protocol={}: {}",
                sessionId, userId, effectiveProtocol, e.getMessage());
        }
    }

    /**
     * 查询指定用户的所有会话 ID。
     *
     * @param userId 用户 ID
     * @return 该用户拥有的 session_id 列表（按更新时间倒序）
     */
    public List<String> findSessionIdsByUser(String userId) {
        var result = new ArrayList<String>();
        try (var conn = dataSource.getConnection();
             var ps = conn.prepareStatement(
                 "SELECT session_id FROM " + tableNames.sessionUser() + " WHERE user_id = ? ORDER BY updated_at DESC")) {
            ps.setString(1, userId);
            var rs = ps.executeQuery();
            while (rs.next()) {
                result.add(rs.getString("session_id"));
            }
        } catch (Exception e) {
            log.warn("SessionUserStore: findSessionIdsByUser failed for uid={}: {}", userId, e.getMessage());
        }
        return result;
    }

    /**
     * 查询指定会话的标题（session_user.remark）。别名：与 updateRemark 对偶，供标题服务调用。
     *
     * @param sessionId 会话 ID
     * @return 标题，不存在或为空时返回空串
     */
    public String findRemark(String sessionId) {
        return findRemarkBySession(sessionId);
    }

    /**
     * 更新会话标题（session_user.remark）；行不存在时补建（统一走 {@link #upsertColumn}，
     * 规避 MySQL 1093 —— INSERT ... VALUES (子查询引用同表) 的旧写法）。
     *
     * @param sessionId 会话 ID
     * @param remark    标题
     * @return 是否写入成功
     */
    public boolean updateRemark(String sessionId, String remark) {
        upsertColumn(sessionId, "remark", remark != null ? remark : "");
        return true;
    }

    /**
     * 查询指定会话的用户 ID。
     *
     * @param sessionId 会话 ID
     * @return 用户 ID，不存在时返回 null
     */
    public String findUserIdBySession(String sessionId) {
        try {
            return findUserIdBySessionStrict(sessionId);
        } catch (Exception e) {
            log.warn("SessionUserStore: findUserIdBySession failed for sid={}: {}", sessionId, e.getMessage());
            return null;
        }
    }

    public String findUserIdBySessionStrict(String sessionId) throws java.sql.SQLException {
        try (var conn = dataSource.getConnection();
             var ps = conn.prepareStatement(
                 "SELECT user_id FROM " + tableNames.sessionUser() + " WHERE session_id = ?")) {
            ps.setString(1, sessionId);
            try (var rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getString("user_id");
                }
            }
        }
        return null;
    }

    public String findProtocolBySession(String sessionId) {
        try {
            return findProtocolBySessionStrict(sessionId);
        } catch (Exception e) {
            log.warn("SessionUserStore: findProtocolBySession failed for sid={}: {}", sessionId, e.getMessage());
            return null;
        }
    }

    public String findProtocolBySessionStrict(String sessionId) throws java.sql.SQLException {
        try (var conn = dataSource.getConnection();
             var ps = conn.prepareStatement(
                 "SELECT user_id, protocol FROM " + tableNames.sessionUser() + " WHERE session_id = ?")) {
            ps.setString(1, sessionId);
            try (var rs = ps.executeQuery()) {
                if (rs.next()) {
                    var uid = rs.getString("user_id");
                    if (uid == null || PLACEHOLDER_USER.equals(uid)) {
                        return null;
                    }
                    var p = rs.getString("protocol");
                    return (p == null || p.isBlank()) ? null : p;
                }
            }
        }
        return null;
    }

    /**
     * 设置会话绑定的模型（会话级模型切换，见 docs/session-model-switch-design.md）。
     * 空串 = 清除覆盖，回到默认（系统）模型。
     *
     * <p>实现说明（不可退回旧写法）：UPDATE 优先、0 行时回落 INSERT。
     * 原实现（含 ThreadController 早期版本）用 {@code INSERT ... VALUES (?, COALESCE((SELECT user_id
     * FROM session_user WHERE session_id = ?), 'unknown'), ...)} 取用户列——MySQL 8 对
     * "VALUES 子查询引用目标表" 直接报 ERROR 1093（You can't specify target table for update
     * in FROM clause），导致模型绑定/标题写入**静默失败**（异常被 catch 成 warn）。
     *
     * @param sessionId 会话 ID
     * @param modelId   托管模型 id（model_config.id）或空串
     */
    public void upsertModel(String sessionId, String modelId) {
        upsertColumn(sessionId, "model", modelId != null ? modelId : "");
    }

    /**
     * 查询会话绑定的模型（SessionModelMiddleware 每次模型调用实时读取，多副本强一致）。
     *
     * @return 托管模型 id；未设置/查询失败返回空串（调用方回落默认模型）
     */
    public String findModelBySession(String sessionId) {
        return findColumnBySession(sessionId, "model");
    }

    /** 写入会话标题（session_user.remark）；不存在时补建行（实现说明见 {@link #upsertModel}） */
    public void upsertRemark(String sessionId, String title) {
        upsertColumn(sessionId, "remark", title);
    }

    /**
     * 查询会话标题（remark）。
     *
     * @return 标题；不存在/未设置/查询失败返回空串
     */
    public String findRemarkBySession(String sessionId) {
        return findColumnBySession(sessionId, "remark");
    }

    /**
     * 单列 upsert（model / remark 共用；列名仅接受本类白名单常量，非用户输入）。
     * UPDATE 命中即返回；0 行（会话行不存在，如 PATCH 打向未知会话）补建行。
     */
    private void upsertColumn(String sessionId, String column, String value) {
        if (!UPDATABLE_COLUMNS.contains(column)) {
            throw new IllegalArgumentException("column not updatable: " + column);
        }
        try (var conn = dataSource.getConnection()) {
            try (var ps = conn.prepareStatement(
                    "UPDATE " + tableNames.sessionUser() + " SET " + column + " = ?, updated_at = NOW(3) WHERE session_id = ?")) {
                ps.setString(1, value);
                ps.setString(2, sessionId);
                if (ps.executeUpdate() > 0) {
                    return;
                }
            }
            // 补建行：ON DUPLICATE KEY 兜住并发插入竞态（此时以已存在行为准，仅补列值）
            try (var ps = conn.prepareStatement(
                    "INSERT INTO " + tableNames.sessionUser() + " (session_id, user_id, " + column + ", created_at, updated_at) "
                        + "VALUES (?, '" + PLACEHOLDER_USER + "', ?, NOW(3), NOW(3)) "
                        + "ON DUPLICATE KEY UPDATE " + column + " = VALUES(" + column + "), updated_at = NOW(3)")) {
                ps.setString(1, sessionId);
                ps.setString(2, value);
                ps.executeUpdate();
            }
        } catch (Exception e) {
            log.warn("SessionUserStore: upsert {} failed for sid={}: {}", column, sessionId, e.getMessage());
        }
    }

    /** 单列读取（model / remark 共用；列名白名单同上） */
    private String findColumnBySession(String sessionId, String column) {
        if (!UPDATABLE_COLUMNS.contains(column)) {
            throw new IllegalArgumentException("column not queryable: " + column);
        }
        try (var conn = dataSource.getConnection();
             var ps = conn.prepareStatement(
                 "SELECT " + column + " FROM " + tableNames.sessionUser() + " WHERE session_id = ?")) {
            ps.setString(1, sessionId);
            var rs = ps.executeQuery();
            if (rs.next()) {
                var v = rs.getString(column);
                return v != null ? v : "";
            }
        } catch (Exception e) {
            log.warn("SessionUserStore: find {} failed for sid={}: {}", column, sessionId, e.getMessage());
        }
        return "";
    }

    /**
     * 清理指定时间之前的记录（SessionCleanupService 调用）。
     *
     * @param cutoff 截止时间
     * @return 删除行数
     */
    public int deleteBefore(Instant cutoff) {        try (var conn = dataSource.getConnection();
             var ps = conn.prepareStatement(
                 "DELETE FROM " + tableNames.sessionUser() + " WHERE updated_at < ?")) {
            ps.setTimestamp(1, Timestamp.from(cutoff));
            var n = ps.executeUpdate();
            if (n > 0) {
                log.info("SessionUserStore: cleaned {} record(s) before {}", n, cutoff);
            }
            return n;
        } catch (Exception e) {
            log.warn("SessionUserStore: deleteBefore failed: {}", e.getMessage());
            return 0;
        }
    }

    public boolean existsAsUserId(String userId) {
        try {
            return existsAsUserIdStrict(userId);
        } catch (Exception e) {
            return false;
        }
    }

    public boolean existsAsUserIdStrict(String userId) throws java.sql.SQLException {
        if (userId == null || userId.isBlank() || PLACEHOLDER_USER.equals(userId)) {
            return false;
        }
        try (var conn = dataSource.getConnection();
             var ps = conn.prepareStatement("SELECT 1 FROM " + tableNames.sessionUser() + " WHERE user_id = ? LIMIT 1")) {
            ps.setString(1, userId);
            try (var rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }
}
