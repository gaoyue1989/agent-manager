package io.agentmanager.framework.service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import javax.sql.DataSource;
import io.agentmanager.framework.config.DbTableNames;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 文件资产元数据存储（file_asset 表，file-upload-download-plan §4.3）。
 *
 * <p>DB 只存元数据（storage_type + storage_key + 状态），字节在 FileStorage 后端。
 * status 状态机统一（issue #345）：两种模式 upload 一律 pending（实际交付时置 injected——
 * 沙箱=acquire 注入后，非沙箱=chat 写盘后）；origin=upload（用户上传）/ generated（Agent 产出）。
 */
@Service
public class FileAssetStore {

    private static final Logger log = LoggerFactory.getLogger(FileAssetStore.class);

    private final DataSource dataSource;
    private final DbTableNames tableNames;

    public FileAssetStore(DataSource dataSource) {
        this(dataSource, DbTableNames.unprefixed());
    }

    @org.springframework.beans.factory.annotation.Autowired
    public FileAssetStore(DataSource dataSource, DbTableNames tableNames) {
        this.tableNames = tableNames != null ? tableNames : DbTableNames.unprefixed();
        this.dataSource = dataSource;
    }

    /** 元数据行（字节不在 DB，见类注释） */
    public record FileAsset(
        String id,
        String userKey,
        String sessionId,
        String replyId,
        String fileName,
        String workspacePath,
        String mimeType,
        long size,
        String storageType,
        String storageKey,
        String origin,
        String status,
        LocalDateTime createdAt
    ) {}

    public record VersionedAsset(
        FileAsset asset,
        String contentHash,
        int version,
        String supersededBy
    ) {}

    /** 插入元数据（存储对象已写入后再调用；status 由调用方指定） */
    public void insert(FileAsset asset) {
        insert(asset, null, 1);
    }

    public void insert(FileAsset asset, String contentHash, int version) {
        try (var conn = dataSource.getConnection();
             var stmt = conn.prepareStatement("""
                 INSERT INTO __TBL_file_asset__
                   (id, user_key, session_id, reply_id, file_name, workspace_path, content_hash, version,
                    mime_type, size, storage_type, storage_key, origin, status, created_at)
                 VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NOW(3))
                 """.replace("__TBL_file_asset__", tableNames.fileAsset()))) {
            stmt.setString(1, asset.id());
            stmt.setString(2, asset.userKey());
            stmt.setString(3, asset.sessionId());
            stmt.setString(4, asset.replyId());
            stmt.setString(5, asset.fileName());
            stmt.setString(6, asset.workspacePath());
            stmt.setString(7, contentHash);
            stmt.setInt(8, Math.max(1, version));
            stmt.setString(9, asset.mimeType());
            stmt.setLong(10, asset.size());
            stmt.setString(11, asset.storageType());
            stmt.setString(12, asset.storageKey());
            stmt.setString(13, asset.origin());
            stmt.setString(14, asset.status());
            stmt.executeUpdate();
        } catch (Exception e) {
            throw new IllegalStateException("Failed to insert file_asset: " + e.getMessage(), e);
        }
    }

    public Optional<VersionedAsset> getVersioned(String id) {
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        try (var conn = dataSource.getConnection();
             var stmt = conn.prepareStatement("SELECT * FROM " + tableNames.fileAsset() + " WHERE id = ?")) {
            stmt.setString(1, id);
            try (var rs = stmt.executeQuery()) {
                return rs.next() ? Optional.of(mapVersioned(rs)) : Optional.empty();
            }
        } catch (Exception e) {
            log.warn("FileAssetStore: getVersioned {} failed: {}", id, e.getMessage());
            return Optional.empty();
        }
    }

    public Optional<VersionedAsset> findLatestGeneratedByPath(String sessionId, String workspacePath) {
        if (sessionId == null || sessionId.isBlank() || workspacePath == null || workspacePath.isBlank()) {
            return Optional.empty();
        }
        String sql = "SELECT * FROM " + tableNames.fileAsset()
            + " WHERE session_id = ? AND workspace_path = ? AND origin = 'generated' AND superseded_by IS NULL"
            + " ORDER BY created_at DESC, version DESC LIMIT 1";
        try (var conn = dataSource.getConnection();
             var stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, sessionId);
            stmt.setString(2, workspacePath);
            try (var rs = stmt.executeQuery()) {
                return rs.next() ? Optional.of(mapVersioned(rs)) : Optional.empty();
            }
        } catch (Exception e) {
            log.warn("FileAssetStore: findLatestGeneratedByPath ({}, {}) failed: {}",
                sessionId, workspacePath, e.getMessage());
            return Optional.empty();
        }
    }

    public void supersede(String oldId, String newId) {
        if (oldId == null || oldId.isBlank() || newId == null || newId.isBlank() || oldId.equals(newId)) {
            return;
        }
        String sql = "UPDATE " + tableNames.fileAsset()
            + " SET superseded_by = ? WHERE id = ? AND superseded_by IS NULL";
        try (var conn = dataSource.getConnection();
             var stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, newId);
            stmt.setString(2, oldId);
            stmt.executeUpdate();
        } catch (Exception e) {
            log.warn("FileAssetStore: supersede {} -> {} failed: {}", oldId, newId, e.getMessage());
        }
    }

    public void updateVersion(String id, int version) {
        if (id == null || id.isBlank()) {
            return;
        }
        String sql = "UPDATE " + tableNames.fileAsset() + " SET version = ? WHERE id = ?";
        try (var conn = dataSource.getConnection();
             var stmt = conn.prepareStatement(sql)) {
            stmt.setInt(1, Math.max(1, version));
            stmt.setString(2, id);
            stmt.executeUpdate();
        } catch (Exception e) {
            log.warn("FileAssetStore: updateVersion {} failed: {}", id, e.getMessage());
        }
    }

    public void delete(String id) {
        if (id == null || id.isBlank()) {
            return;
        }
        try (var conn = dataSource.getConnection();
             var stmt = conn.prepareStatement("DELETE FROM " + tableNames.fileAsset() + " WHERE id = ?")) {
            stmt.setString(1, id);
            stmt.executeUpdate();
        } catch (Exception e) {
            log.warn("FileAssetStore: delete {} failed: {}", id, e.getMessage());
        }
    }

    /** 主键查询（下载/消息构造入口） */
    public Optional<FileAsset> get(String id) {
        try (var conn = dataSource.getConnection();
             var stmt = conn.prepareStatement("SELECT * FROM " + tableNames.fileAsset() + " WHERE id = ?")) {
            stmt.setString(1, id);
            try (var rs = stmt.executeQuery()) {
                return rs.next() ? Optional.of(map(rs)) : Optional.empty();
            }
        } catch (Exception e) {
            log.warn("FileAssetStore: get {} failed: {}", id, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 该 session + user 下 status=pending 的文件（沙箱注入批次）。
     *
     * <p>session + user 双条件过滤：session 维度是上传作用域 session 化（issue #345，
     * 消 user 维度 OR 命中的跨 session 重放）；user 维度补齐归属（issue #411）——他人行
     * 即使绑定同 session 也不得进入注入批次。未绑定会话的行（session_id IS NULL，上传后
     * 从未被 chat 引用）永不注入，bind-at-use 在 chat 首次引用时绑定
     * （UploadWorkspaceInjector#assignWorkspacePaths）。
     */
    public List<FileAsset> listPending(String sessionId, String userKey) {
        var result = new ArrayList<FileAsset>();
        try (var conn = dataSource.getConnection();
             var stmt = conn.prepareStatement("""
                 SELECT * FROM __TBL_file_asset__
                 WHERE status = 'pending' AND session_id = ? AND user_key = ?
                 ORDER BY created_at
                 """.replace("__TBL_file_asset__", tableNames.fileAsset()))) {
            stmt.setString(1, sessionId != null ? sessionId : "");
            stmt.setString(2, userKey != null ? userKey : "");
            try (var rs = stmt.executeQuery()) {
                while (rs.next()) {
                    result.add(map(rs));
                }
            }
        } catch (Exception e) {
            log.warn("FileAssetStore: listPending {}/{} failed: {}", sessionId, userKey, e.getMessage());
        }
        return result;
    }

    /**
     * 该 session 下已占用的工作区路径（同名唯一化的占用集合，DB 单一真相源）。
     *
     * <p>沙箱容器可能在远端主机，无法像非沙箱路径那样 ls 本地 uploads/ 目录——
     * 冲突判定以 file_asset 行集（workspace_path 已回写）为准。
     */
    public List<String> listWorkspacePaths(String sessionId) {
        var result = new ArrayList<String>();
        try (var conn = dataSource.getConnection();
             var stmt = conn.prepareStatement("""
                 SELECT DISTINCT workspace_path FROM __TBL_file_asset__
                 WHERE workspace_path IS NOT NULL AND session_id = ?
                 """.replace("__TBL_file_asset__", tableNames.fileAsset()))) {
            stmt.setString(1, sessionId != null ? sessionId : "");
            try (var rs = stmt.executeQuery()) {
                while (rs.next()) {
                    result.add(rs.getString(1));
                }
            }
        } catch (Exception e) {
            log.warn("FileAssetStore: listWorkspacePaths {} failed: {}", sessionId, e.getMessage());
        }
        return result;
    }

    /**
     * bind-at-use 首次引用绑定（issue #345）：仅当行尚未绑定会话时写入，返回是否绑定成功。
     *
     * <p>条件写（WHERE session_id IS NULL）防跨 session 并发抢绑：两个 session 同时首引用
     * 同一文件时仅一个成功，失败方按「已绑定异 session」跳过注入（所有权=首引用会话）。
     */
    public boolean bindSession(String id, String sessionId) {
        try (var conn = dataSource.getConnection();
             var stmt = conn.prepareStatement(
                 "UPDATE " + tableNames.fileAsset() + " SET session_id = ? WHERE id = ? AND session_id IS NULL")) {
            stmt.setString(1, sessionId);
            stmt.setString(2, id);
            return stmt.executeUpdate() > 0;
        } catch (Exception e) {
            log.warn("FileAssetStore: bindSession {} failed: {}", id, e.getMessage());
            return false;
        }
    }

    /** 该 user_key 下 pending 文件数（上传限流软校验） */
    public int countPending(String userKey) {
        try (var conn = dataSource.getConnection();
             var stmt = conn.prepareStatement(
                 "SELECT COUNT(*) FROM " + tableNames.fileAsset() + " WHERE user_key = ? AND status = 'pending'")) {
            stmt.setString(1, userKey);
            try (var rs = stmt.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        } catch (Exception e) {
            log.warn("FileAssetStore: countPending {} failed: {}", userKey, e.getMessage());
            return 0;
        }
    }

    /** 注入成功后批量置 injected（仅影响 pending → injected 转移，幂等） */
    public void markInjected(List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return;
        }
        try (var conn = dataSource.getConnection();
             var stmt = conn.prepareStatement(
                 "UPDATE " + tableNames.fileAsset() + " SET status = 'injected' WHERE id = ? AND status = 'pending'")) {
            for (var id : ids) {
                stmt.setString(1, id);
                stmt.addBatch();
            }
            stmt.executeBatch();
        } catch (Exception e) {
            log.warn("FileAssetStore: markInjected failed: {}", e.getMessage());
        }
    }

    /** 注入成功后回写实际工作区路径（含唯一化后缀） */
    public void updateWorkspacePath(String id, String workspacePath) {
        try (var conn = dataSource.getConnection();
             var stmt = conn.prepareStatement(
                 "UPDATE " + tableNames.fileAsset() + " SET workspace_path = ? WHERE id = ?")) {
            stmt.setString(1, workspacePath);
            stmt.setString(2, id);
            stmt.executeUpdate();
        } catch (Exception e) {
            log.warn("FileAssetStore: updateWorkspacePath {} failed: {}", id, e.getMessage());
        }
    }

    /**
     * 沙箱容器销毁/新建时回滚注入状态（§6.2.4 双保险）：该 session 下 origin=upload 且
     * status=injected 的行 → pending，新容器重新注入。
     *
     * <p>session 单条件（与 {@link #listPending} 同口径）：容器按会话绑定，回滚也只回滚
     * 本会话的行；session 未知时调用方必须跳过（user 维度回滚会波及他 session 行）。
     *
     * <p>返回实际回滚行数（issue #413）：n&gt;0 = 确有 injected 行回到 pending，调用方据此
     * 失效沙箱实例的注入备忘（否则备忘短路吞掉重注入批次）；异常路径返回 -1（issue #497）：
     * DB 更新未确证成功，与「成功且 0 行」区分——调用方不得凭 -1 写换代记账（ResetMark），
     * 留待下一 turn 重试。
     */
    public int resetInjectedToPending(String sessionId) {
        try (var conn = dataSource.getConnection();
             var stmt = conn.prepareStatement("""
                 UPDATE __TBL_file_asset__ SET status = 'pending'
                 WHERE origin = 'upload' AND status = 'injected' AND session_id = ?
                 """.replace("__TBL_file_asset__", tableNames.fileAsset()))) {
            stmt.setString(1, sessionId != null ? sessionId : "");
            var n = stmt.executeUpdate();
            if (n > 0) {
                log.info("FileAssetStore: reset {} file(s) injected→pending for session {}", n, sessionId);
            }
            return n;
        } catch (Exception e) {
            log.warn("FileAssetStore: resetInjectedToPending {} failed: {}", sessionId, e.getMessage());
            return -1;
        }
    }

    /** 控制器层合成 file_ready 后回写 reply_id（按主键更新，幂等） */
    public void updateReplyId(String id, String replyId) {
        try (var conn = dataSource.getConnection();
             var stmt = conn.prepareStatement(
                 "UPDATE " + tableNames.fileAsset() + " SET reply_id = ? WHERE id = ?")) {
            stmt.setString(1, replyId);
            stmt.setString(2, id);
            stmt.executeUpdate();
        } catch (Exception e) {
            log.warn("FileAssetStore: updateReplyId {} failed: {}", id, e.getMessage());
        }
    }

    /** 控制器层合成 file_ready 后回写业务 sessionId（peer），与 replyId 回写时机一致 */
    public void updateSessionId(String id, String sessionId) {
        try (var conn = dataSource.getConnection();
             var stmt = conn.prepareStatement(
                 "UPDATE " + tableNames.fileAsset() + " SET session_id = ? WHERE id = ?")) {
            stmt.setString(1, sessionId);
            stmt.setString(2, id);
            stmt.executeUpdate();
        } catch (Exception e) {
            log.warn("FileAssetStore: updateSessionId {} failed: {}", id, e.getMessage());
        }
    }

    /** 按存储对象查询（uk_storage 唯一键；present_url 同 URL 重复交付时幂等复用 file_id） */
    public Optional<FileAsset> findByStorage(String storageType, String storageKey) {
        try (var conn = dataSource.getConnection();
             var stmt = conn.prepareStatement(
                 "SELECT * FROM " + tableNames.fileAsset() + " WHERE storage_type = ? AND storage_key = ? LIMIT 1")) {
            stmt.setString(1, storageType);
            stmt.setString(2, storageKey);
            try (var rs = stmt.executeQuery()) {
                return rs.next() ? Optional.of(map(rs)) : Optional.empty();
            }
        } catch (Exception e) {
            log.warn("FileAssetStore: findByStorage {}:{} failed: {}", storageType, storageKey, e.getMessage());
            return Optional.empty();
        }
    }

    public List<FileAsset> listGeneratedBySession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return List.of();
        }
        return queryGenerated(sessionId, null);
    }

    public List<FileAsset> listGeneratedByReply(String sessionId, String replyId) {
        if (sessionId == null || sessionId.isBlank() || replyId == null || replyId.isBlank()) {
            return List.of();
        }
        return queryGenerated(sessionId, replyId);
    }

    private List<FileAsset> queryGenerated(String sessionId, String replyId) {
        var result = new ArrayList<FileAsset>();
        var sql = replyId == null
            ? "SELECT * FROM " + tableNames.fileAsset() + " WHERE session_id = ? AND origin = 'generated' AND superseded_by IS NULL ORDER BY created_at ASC"
            : "SELECT * FROM " + tableNames.fileAsset() + " WHERE session_id = ? AND reply_id = ? AND origin = 'generated' AND superseded_by IS NULL ORDER BY created_at ASC";
        try (var conn = dataSource.getConnection();
             var stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, sessionId);
            if (replyId != null) {
                stmt.setString(2, replyId);
            }
            try (var rs = stmt.executeQuery()) {
                while (rs.next()) {
                    result.add(map(rs));
                }
            }
            return result;
        } catch (Exception e) {
            log.warn("FileAssetStore: queryGenerated failed (sid={}, rid={}): {}", sessionId, replyId, e.getMessage());
            throw new IllegalStateException("failed to query generated file assets", e);
        }
    }

    private static FileAsset map(ResultSet rs) throws SQLException {
        return new FileAsset(
            rs.getString("id"),
            rs.getString("user_key"),
            rs.getString("session_id"),
            rs.getString("reply_id"),
            rs.getString("file_name"),
            rs.getString("workspace_path"),
            rs.getString("mime_type"),
            rs.getLong("size"),
            rs.getString("storage_type"),
            rs.getString("storage_key"),
            rs.getString("origin"),
            rs.getString("status"),
            rs.getTimestamp("created_at").toLocalDateTime());
    }

    private static VersionedAsset mapVersioned(ResultSet rs) throws SQLException {
        var asset = map(rs);
        String contentHash = null;
        int version = 1;
        String supersededBy = null;
        try {
            contentHash = rs.getString("content_hash");
        } catch (SQLException ignored) {
        }
        try {
            int v = rs.getInt("version");
            if (v > 0) {
                version = v;
            }
        } catch (SQLException ignored) {
        }
        try {
            supersededBy = rs.getString("superseded_by");
        } catch (SQLException ignored) {
        }
        return new VersionedAsset(asset, contentHash, version, supersededBy);
    }
}