package io.agentmanager.framework.service;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import io.agentmanager.framework.config.DbTableNames;

@Service
public class SessionArchiveAckStore {

    private static final Logger log = LoggerFactory.getLogger(SessionArchiveAckStore.class);

    private final DataSource dataSource;
    private final DbTableNames tableNames;

    public SessionArchiveAckStore(DataSource dataSource) {
        this(dataSource, DbTableNames.unprefixed());
    }

    @Autowired
    public SessionArchiveAckStore(DataSource dataSource, DbTableNames tableNames) {
        this.dataSource = dataSource;
        this.tableNames = tableNames != null ? tableNames : DbTableNames.unprefixed();
    }

    public long getAckId(String sessionKey) {
        if (sessionKey == null || sessionKey.isBlank()) {
            return 0L;
        }
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                 "SELECT ack_id FROM " + tableNames.sessionArchiveAck() + " WHERE session_id = ?")) {
            ps.setString(1, sessionKey);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Math.max(0L, rs.getLong("ack_id"));
                }
            }
        } catch (Exception e) {
            log.warn("SessionArchiveAckStore: getAckId failed for {}: {}", sessionKey, e.getMessage());
        }
        return 0L;
    }

    public long upsert(String sessionKey, long ackedId) {
        if (sessionKey == null || sessionKey.isBlank()) {
            throw new IllegalArgumentException("sessionKey is required");
        }
        long safeAck = Math.max(0L, ackedId);
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                 "INSERT INTO " + tableNames.sessionArchiveAck() + " (session_id, ack_id, updated_at) VALUES (?, ?, NOW(3)) "
                     + "ON DUPLICATE KEY UPDATE ack_id = GREATEST(ack_id, VALUES(ack_id)), updated_at = NOW(3)")) {
            ps.setString(1, sessionKey);
            ps.setLong(2, safeAck);
            ps.executeUpdate();
            return getAckId(sessionKey);
        } catch (Exception e) {
            log.warn("SessionArchiveAckStore: upsert failed for {}: {}", sessionKey, e.getMessage());
            throw new IllegalStateException("failed to persist archive ack: " + e.getMessage(), e);
        }
    }

    public int deleteBefore(Instant cutoff) {
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(
                 "DELETE FROM " + tableNames.sessionArchiveAck() + " WHERE updated_at < ?")) {
            ps.setTimestamp(1, Timestamp.from(cutoff));
            return ps.executeUpdate();
        } catch (Exception e) {
            log.warn("SessionArchiveAckStore: deleteBefore failed: {}", e.getMessage());
            return 0;
        }
    }
}
