package io.agentmanager.framework.service;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;

import javax.sql.DataSource;
import io.agentmanager.framework.config.DbTableNames;

public class SessionContextStore {

    private static final Pattern KEY_PATTERN = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final int MAX_TITLE_CHARS = 255;
    public static final int DEFAULT_MAX_ENTRIES = 50;
    private static final int ENTRY_RENDER_OVERHEAD = 8;
    private static final String STORAGE_ERROR = "session context store unavailable";
    static final int ORPHAN_BATCH_SIZE = 1000;
    static final int ORPHAN_MAX_BATCHES = 20;

    private final String claimSessionSql;
    private final String existsAsUserIdSql;
    private final String lockOwnerSql;
    private final String findOwnerSql;
    private final String takeOwnershipSql;
    private final String lockEntriesSql;
    private final String writeSql;
    private final String findSql;
    private final String deleteByKeySql;
    private final String deleteBySessionSql;
    private final String findOrphanIdsSql;

    private final DataSource dataSource;
    private final DbTableNames tableNames;
    private final int maxTotalChars;

    public SessionContextStore(DataSource dataSource, int maxTotalChars) {
        this(dataSource, maxTotalChars, DbTableNames.unprefixed());
    }

    public SessionContextStore(DataSource dataSource, int maxTotalChars, DbTableNames tableNames) {
        this.tableNames = tableNames != null ? tableNames : DbTableNames.unprefixed();
        if (maxTotalChars <= 0) {
            throw new IllegalArgumentException("maxTotalChars must be positive");
        }
        this.dataSource = dataSource;
        this.maxTotalChars = maxTotalChars;
        var su = this.tableNames.sessionUser();
        var sc = this.tableNames.sessionContext();
        this.claimSessionSql = """
            INSERT INTO __SU__ (session_id, user_id, protocol, created_at, updated_at)
            VALUES (?, ?, ?, NOW(3), NOW(3))
            ON DUPLICATE KEY UPDATE updated_at = NOW(3)
            """.replace("__SU__", su);
        this.existsAsUserIdSql = "SELECT 1 FROM " + su + " WHERE user_id = ? LIMIT 1";
        this.lockOwnerSql = "SELECT user_id FROM " + su + " WHERE session_id = ? FOR UPDATE";
        this.findOwnerSql = "SELECT user_id FROM " + su + " WHERE session_id = ?";
        this.takeOwnershipSql = "UPDATE " + su + " SET user_id = ? WHERE session_id = ?";
        this.lockEntriesSql = "SELECT context_key, content_chars, title FROM " + sc + " WHERE session_id = ? FOR UPDATE";
        this.writeSql = """
            INSERT INTO __SC__ (session_id, context_key, title, content, content_chars, user_id)
            VALUES (?, ?, ?, ?, ?, ?)
            ON DUPLICATE KEY UPDATE title = VALUES(title), content = VALUES(content),
                content_chars = VALUES(content_chars), user_id = VALUES(user_id)
            """.replace("__SC__", sc);
        this.findSql = "SELECT context_key, title, content, content_chars, created_at, updated_at FROM " + sc + " WHERE session_id = ? ORDER BY id";
        this.deleteByKeySql = "DELETE FROM " + sc + " WHERE session_id = ? AND context_key = ?";
        this.deleteBySessionSql = "DELETE FROM " + sc + " WHERE session_id = ?";
        this.findOrphanIdsSql = """
            SELECT c.id FROM __SC__ c
            LEFT JOIN __SU__ u ON u.session_id = c.session_id
            WHERE u.session_id IS NULL
            ORDER BY c.id
            LIMIT ?
            """.replace("__SC__", sc).replace("__SU__", su);
    }

    public record Entry(String key, String title, String content, int contentChars,
                        LocalDateTime createdAt, LocalDateTime updatedAt) {
    }

    public sealed interface UpsertOutcome {

        record Accepted(String key, String title, int contentChars, int totalChars, int maxTotalChars,
                        boolean created) implements UpsertOutcome {
        }

        record NotOwned() implements UpsertOutcome {
        }

        record BudgetExceeded(int contentChars, int totalChars, int maxTotalChars) implements UpsertOutcome {
        }

        record EntryLimitExceeded(int count, int maxEntries) implements UpsertOutcome {
        }
    }

    public sealed interface RemoveOutcome {

        record Deleted(String key) implements RemoveOutcome {
        }

        record NotFound(String key) implements RemoveOutcome {
        }

        record NotOwned() implements RemoveOutcome {
        }
    }

    public static class StorageException extends RuntimeException {

        public StorageException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    @FunctionalInterface
    private interface TransactionWork<T> {

        T run(Connection conn) throws SQLException;
    }

    private record LockedEntries(int otherChars, int otherRenderedChars, int otherCount, boolean keyExists) {
    }

    public int maxTotalChars() {
        return maxTotalChars;
    }

    public UpsertOutcome upsert(String sessionId, String requester, String key, String title, String content) {
        return upsert(sessionId, requester, key, title, content, SessionUserStore.PROTOCOL_NATIVE);
    }

    public UpsertOutcome upsert(String sessionId, String requester, String key, String title, String content,
                                String protocol) {
        validate(sessionId, requester, key, title, content);
        var effectiveProtocol = (protocol == null || protocol.isBlank())
            ? SessionUserStore.PROTOCOL_NATIVE : protocol;
        if (SessionKeyNamespace.isReservedSessionId(sessionId)) {
            return new UpsertOutcome.NotOwned();
        }
        var effectiveTitle = title == null || title.isBlank() ? key : title;
        return inTransaction(conn -> {
            if (!sessionId.equals(requester) && existsAsUserId(conn, sessionId)) {
                conn.rollback();
                return new UpsertOutcome.NotOwned();
            }
            try (var claim = conn.prepareStatement(claimSessionSql)) {
                claim.setString(1, sessionId);
                claim.setString(2, requester);
                claim.setString(3, effectiveProtocol);
                claim.executeUpdate();
            }
            var owner = lockOwner(conn, sessionId);
            if (!SessionAccessGuard.isOwner(owner, requester)) {
                conn.rollback();
                return new UpsertOutcome.NotOwned();
            }
            if (SessionUserStore.PLACEHOLDER_USER.equals(owner)) {
                try (var take = conn.prepareStatement(takeOwnershipSql)) {
                    take.setString(1, requester);
                    take.setString(2, sessionId);
                    take.executeUpdate();
                }
            }
            var locked = lockEntries(conn, sessionId, key);
            var totalChars = locked.otherChars() + content.length();
            int renderedEntryChars = key.length() + effectiveTitle.length() + content.length() + ENTRY_RENDER_OVERHEAD;
            int totalRenderedChars = locked.otherRenderedChars() + renderedEntryChars;
            int nextCount = locked.otherCount() + 1;
            if (totalChars > maxTotalChars) {
                conn.rollback();
                return new UpsertOutcome.BudgetExceeded(content.length(), totalChars, maxTotalChars);
            }
            if (!locked.keyExists() && nextCount > DEFAULT_MAX_ENTRIES) {
                conn.rollback();
                return new UpsertOutcome.EntryLimitExceeded(nextCount, DEFAULT_MAX_ENTRIES);
            }
            if (totalRenderedChars > maxTotalChars) {
                conn.rollback();
                return new UpsertOutcome.BudgetExceeded(content.length(), totalRenderedChars, maxTotalChars);
            }
            try (var write = conn.prepareStatement(writeSql)) {
                write.setString(1, sessionId);
                write.setString(2, key);
                write.setString(3, effectiveTitle);
                write.setString(4, content);
                write.setInt(5, content.length());
                write.setString(6, requester);
                write.executeUpdate();
            }
            return new UpsertOutcome.Accepted(key, effectiveTitle, content.length(), totalChars, maxTotalChars,
                !locked.keyExists());
        });
    }

    public RemoveOutcome remove(String sessionId, String requester, String key) {
        if (sessionId == null || sessionId.isBlank() || requester == null || requester.isBlank()
                || key == null || key.isBlank()) {
            throw new IllegalArgumentException("sessionId, requester and key are required");
        }
        if (SessionKeyNamespace.isReservedSessionId(sessionId)) {
            return new RemoveOutcome.NotOwned();
        }
        return inTransaction(conn -> {
            if (!sessionId.equals(requester) && existsAsUserId(conn, sessionId)) {
                conn.rollback();
                return new RemoveOutcome.NotOwned();
            }
            var owner = lockOwner(conn, sessionId);
            if (!SessionAccessGuard.isOwner(owner, requester)) {
                conn.rollback();
                return new RemoveOutcome.NotOwned();
            }
            int rows;
            try (var del = conn.prepareStatement(deleteByKeySql)) {
                del.setString(1, sessionId);
                del.setString(2, key);
                rows = del.executeUpdate();
            }
            return rows == 0 ? new RemoveOutcome.NotFound(key) : new RemoveOutcome.Deleted(key);
        });
    }

    public boolean existsAsUserId(String userId) {
        if (userId == null || userId.isBlank() || SessionUserStore.PLACEHOLDER_USER.equals(userId)) {
            return false;
        }
        try (var conn = dataSource.getConnection()) {
            return existsAsUserId(conn, userId);
        } catch (SQLException e) {
            throw new StorageException(STORAGE_ERROR, e);
        }
    }

    public String ownerOf(String sessionId) {
        try (var conn = dataSource.getConnection();
             var query = conn.prepareStatement(findOwnerSql)) {
            query.setString(1, sessionId);
            try (var rows = query.executeQuery()) {
                return rows.next() ? rows.getString(1) : null;
            }
        } catch (SQLException e) {
            throw new StorageException(STORAGE_ERROR, e);
        }
    }

    public List<Entry> findBySession(String sessionId) {
        try (var conn = dataSource.getConnection();
             var query = conn.prepareStatement(findSql)) {
            query.setString(1, sessionId);
            try (var rows = query.executeQuery()) {
                var entries = new ArrayList<Entry>();
                while (rows.next()) {
                    entries.add(new Entry(rows.getString(1), rows.getString(2), rows.getString(3),
                        rows.getInt(4), rows.getTimestamp(5).toLocalDateTime(),
                        rows.getTimestamp(6).toLocalDateTime()));
                }
                return entries;
            }
        } catch (SQLException e) {
            throw new StorageException(STORAGE_ERROR, e);
        }
    }

    public int deleteBySession(String sessionId) {
        try (var conn = dataSource.getConnection();
             var del = conn.prepareStatement(deleteBySessionSql)) {
            del.setString(1, sessionId);
            return del.executeUpdate();
        } catch (SQLException e) {
            throw new StorageException(STORAGE_ERROR, e);
        }
    }

    public int deleteOrphans() {
        int removed = 0;
        try (var conn = dataSource.getConnection()) {
            for (int batch = 0; batch < ORPHAN_MAX_BATCHES; batch++) {
                var ids = new ArrayList<Long>();
                try (var query = conn.prepareStatement(findOrphanIdsSql)) {
                    query.setInt(1, ORPHAN_BATCH_SIZE);
                    try (var rows = query.executeQuery()) {
                        while (rows.next()) {
                            ids.add(rows.getLong(1));
                        }
                    }
                }
                if (ids.isEmpty()) {
                    return removed;
                }
                var placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
                try (var del = conn.prepareStatement("DELETE FROM " + tableNames.sessionContext() + " WHERE id IN (" + placeholders + ")")) {
                    for (int i = 0; i < ids.size(); i++) {
                        del.setLong(i + 1, ids.get(i));
                    }
                    removed += del.executeUpdate();
                }
                if (ids.size() < ORPHAN_BATCH_SIZE) {
                    return removed;
                }
            }
            return removed;
        } catch (SQLException e) {
            throw new StorageException(STORAGE_ERROR, e);
        }
    }

    private <T> T inTransaction(TransactionWork<T> work) {
        try (var conn = dataSource.getConnection()) {
            var originalAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            Throwable failure = null;
            try {
                var outcome = work.run(conn);
                conn.commit();
                return outcome;
            } catch (SQLException | RuntimeException e) {
                failure = e;
                try {
                    conn.rollback();
                } catch (SQLException rollbackError) {
                    e.addSuppressed(rollbackError);
                }
                throw e;
            } finally {
                try {
                    conn.setAutoCommit(originalAutoCommit);
                } catch (SQLException restoreError) {
                    if (failure == null) {
                        throw new StorageException(STORAGE_ERROR, restoreError);
                    }
                    failure.addSuppressed(restoreError);
                }
            }
        } catch (SQLException e) {
            throw new StorageException(STORAGE_ERROR, e);
        }
    }

    private boolean existsAsUserId(Connection conn, String userId) throws SQLException {
        if (userId == null || userId.isBlank() || SessionUserStore.PLACEHOLDER_USER.equals(userId)) {
            return false;
        }
        try (var query = conn.prepareStatement(existsAsUserIdSql)) {
            query.setString(1, userId);
            try (var rows = query.executeQuery()) {
                return rows.next();
            }
        }
    }

    private String lockOwner(Connection conn, String sessionId) throws SQLException {
        try (var lock = conn.prepareStatement(lockOwnerSql)) {
            lock.setString(1, sessionId);
            try (var rows = lock.executeQuery()) {
                return rows.next() ? rows.getString(1) : null;
            }
        }
    }

    private LockedEntries lockEntries(Connection conn, String sessionId, String key) throws SQLException {
        int otherChars = 0;
        int otherRenderedChars = 0;
        int otherCount = 0;
        boolean keyExists = false;
        try (var lock = conn.prepareStatement(lockEntriesSql)) {
            lock.setString(1, sessionId);
            try (var rows = lock.executeQuery()) {
                while (rows.next()) {
                    var rowKey = rows.getString(1);
                    if (key.equals(rowKey)) {
                        keyExists = true;
                    } else {
                        int c = rows.getInt(2);
                        var rowTitle = rows.getString(3);
                        otherChars += c;
                        otherRenderedChars += (rowKey != null ? rowKey.length() : 0)
                            + (rowTitle != null ? rowTitle.length() : 0)
                            + c + ENTRY_RENDER_OVERHEAD;
                        otherCount++;
                    }
                }
            }
        }
        return new LockedEntries(otherChars, otherRenderedChars, otherCount, keyExists);
    }

    private static void validate(String sessionId, String requester, String key, String title, String content) {
        if (sessionId == null || sessionId.isBlank()) {
            throw new IllegalArgumentException("sessionId is required");
        }
        if (requester == null || requester.isBlank()) {
            throw new IllegalArgumentException("requester is required");
        }
        if (key == null || !KEY_PATTERN.matcher(key).matches()) {
            throw new IllegalArgumentException("key must match [A-Za-z0-9._-]{1,64}");
        }
        if (title != null && title.length() > MAX_TITLE_CHARS) {
            throw new IllegalArgumentException("title must not exceed " + MAX_TITLE_CHARS + " characters");
        }
        if (title != null && (title.indexOf('\n') >= 0 || title.indexOf('\r') >= 0)) {
            throw new IllegalArgumentException("title must be a single line");
        }
        if (content == null || content.isBlank()) {
            throw new IllegalArgumentException("content is required");
        }
    }
}
