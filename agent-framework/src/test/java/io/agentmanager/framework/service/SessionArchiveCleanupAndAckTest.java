package io.agentmanager.framework.service;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import io.agentmanager.framework.config.DbTableNames;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SessionArchiveCleanupAndAckTest {

    @Test
    void ackStoreIsMonotonicAndPrefixAware() throws Exception {
        var ds = mock(DataSource.class);
        var conn = mock(Connection.class);
        var insert = mock(PreparedStatement.class);
        var select = mock(PreparedStatement.class);
        var rs = mock(ResultSet.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(insert, select);
        when(rs.next()).thenReturn(true);
        when(rs.getLong("ack_id")).thenReturn(42L);
        when(select.executeQuery()).thenReturn(rs);

        var store = new SessionArchiveAckStore(ds, DbTableNames.of("ag_"));
        assertEquals(42L, store.upsert("bs-1", 40L));

        var sqlCap = ArgumentCaptor.forClass(String.class);
        verify(conn, times(2)).prepareStatement(sqlCap.capture());
        assertTrue(sqlCap.getAllValues().get(0).contains("ag_session_archive_ack"));
        assertTrue(sqlCap.getAllValues().get(0).contains("GREATEST(ack_id, VALUES(ack_id))"));
        assertTrue(sqlCap.getAllValues().get(1).contains("ag_session_archive_ack"));
        verify(insert).setString(1, "bs-1");
        verify(insert).setLong(2, 40L);
    }

    @Test
    void ackProtectedCleanupOnlyDeletesRowsAtOrBelowAckAndWarnsRetainedCapacity() throws Exception {
        var ds = mock(DataSource.class);
        var conn = mock(Connection.class);
        var deletePs = mock(PreparedStatement.class);
        var warnPs = mock(PreparedStatement.class);
        var warnRs = mock(ResultSet.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(deletePs, warnPs);
        when(deletePs.executeUpdate()).thenReturn(2);
        when(warnPs.executeQuery()).thenReturn(warnRs);
        when(warnRs.next()).thenReturn(true);
        when(warnRs.getLong(1)).thenReturn(5L);

        var cleanup = new SessionCleanupService(ds, null, null, null, null, null,
            null, null, null, null, null);
        org.springframework.test.util.ReflectionTestUtils.setField(cleanup, "archiveEnabled", true);
        Instant cutoff = Instant.parse("2026-12-18T00:00:00Z");
        int deleted = cleanup.cleanupAckedMessages(cutoff);

        assertEquals(2, deleted);
        var sqlCap = ArgumentCaptor.forClass(String.class);
        verify(conn, times(2)).prepareStatement(sqlCap.capture());
        String deleteSql = sqlCap.getAllValues().get(0);
        assertTrue(deleteSql.contains("DELETE FROM session_message WHERE id IN"));
        assertTrue(deleteSql.contains("session_archive_ack"));
        assertTrue(deleteSql.contains("sm.id <= a.ack_id"));
        assertTrue(deleteSql.contains("sm.updated_at < ?"));
        String warnSql = sqlCap.getAllValues().get(1);
        assertTrue(warnSql.contains("NOT EXISTS"));
        verify(deletePs).setTimestamp(1, Timestamp.from(cutoff));
        verify(warnPs).setTimestamp(1, Timestamp.from(cutoff));
    }

    @Test
    void exportAfterShouldPaginateAscendingAndMatchSessionPrefixVariants() throws Exception {
        var ds = mock(DataSource.class);
        var conn = mock(Connection.class);
        var ps = mock(PreparedStatement.class);
        var rs = mock(ResultSet.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true, false);
        when(rs.getLong("id")).thenReturn(15L);
        when(rs.getString("msg_id")).thenReturn("msg-15");
        when(rs.getString("kind")).thenReturn("message");
        when(rs.getString("role")).thenReturn("ASSISTANT");
        when(rs.getString("msg_data")).thenReturn("{\"text\":\"ok\"}");

        var store = new SessionMessageStore(ds, DbTableNames.of("ag_"));
        var rows = store.exportAfter("bs-1", 10L, 200);
        assertEquals(1, rows.size());
        assertEquals(15L, rows.get(0).id());
        var sqlCap = ArgumentCaptor.forClass(String.class);
        verify(conn).prepareStatement(sqlCap.capture());
        String sql = sqlCap.getValue();
        assertTrue(sql.contains("ag_session_message"));
        assertTrue(sql.contains("id > ?"));
        assertTrue(sql.contains("ORDER BY id ASC LIMIT ?"));
        verify(ps).setLong(6, 10L);
        verify(ps).setInt(7, 200);
    }
}
