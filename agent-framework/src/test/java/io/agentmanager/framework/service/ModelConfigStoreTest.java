package io.agentmanager.framework.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import io.agentmanager.framework.config.DbTableNames;

class ModelConfigStoreTest {

    @Test
    void insertWritesStructuredOutputModeAndDefaultsBlankToWithoutTools() throws Exception {
        var ds = mock(DataSource.class);
        var conn = mock(Connection.class);
        var ps = mock(PreparedStatement.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(ps);

        var store = new ModelConfigStore(ds, DbTableNames.of("ag_test_"));
        store.insert(new ModelConfigStore.ModelConfig(
            "m1", "M1", "openai", "gpt-4o", "https://api.example.com/v1", "sk-1",
            0.3, 16384, 120, false, null, null, 0, "without_tools", true,
            Instant.now(), Instant.now()));

        var sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(conn).prepareStatement(sqlCaptor.capture());
        assertTrue(sqlCaptor.getValue().contains("ag_test_model_config"));
        assertTrue(sqlCaptor.getValue().contains("structured_output_mode"));
        verify(ps).setString(14, "without_tools");
        verify(ps).setBoolean(15, true);
        verify(ps).executeUpdate();
    }

    @Test
    void updateWritesStructuredOutputMode() throws Exception {
        var ds = mock(DataSource.class);
        var conn = mock(Connection.class);
        var ps = mock(PreparedStatement.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeUpdate()).thenReturn(1);

        var store = new ModelConfigStore(ds, DbTableNames.unprefixed());
        assertTrue(store.update(new ModelConfigStore.ModelConfig(
            "m1", "M1", "openai", "gpt-4o", "https://api.example.com/v1", "sk-1",
            0.3, 16384, 120, false, null, null, 0, "off", true,
            Instant.now(), Instant.now())));

        var sqlCaptor = ArgumentCaptor.forClass(String.class);
        verify(conn).prepareStatement(sqlCaptor.capture());
        assertTrue(sqlCaptor.getValue().contains("structured_output_mode = ?"));
        verify(ps).setString(13, "off");
        verify(ps).setBoolean(14, true);
        verify(ps).setBoolean(15, true);
        verify(ps).setBoolean(16, true);
        verify(ps).setString(17, "m1");
    }

    @Test
    void findByIdMapsStructuredOutputModeAndNormalizesBlankToWithoutTools() throws Exception {
        var ds = mock(DataSource.class);
        var conn = mock(Connection.class);
        var ps = mock(PreparedStatement.class);
        var rs = mock(ResultSet.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true, true, false);
        when(rs.getString("id")).thenReturn("m1", "m2");
        when(rs.getString("name")).thenReturn("M1", "M2");
        when(rs.getString("provider")).thenReturn("openai", "openai");
        when(rs.getString("model_id")).thenReturn("gpt-4o", "gpt-4o-mini");
        when(rs.getString("base_url")).thenReturn("https://api.example.com/v1", "https://api.example.com/v1");
        when(rs.getString("api_key")).thenReturn(null, null);
        when(rs.getDouble("temperature")).thenReturn(0.3, 0.3);
        when(rs.getInt("max_tokens")).thenReturn(16384, 16384);
        when(rs.getInt("timeout_seconds")).thenReturn(120, 120);
        when(rs.getBoolean("enable_thinking")).thenReturn(false, false);
        when(rs.getString("reasoning_effort")).thenReturn(null, null);
        when(rs.getDouble("frequency_penalty")).thenReturn(0.0, 0.0);
        when(rs.wasNull()).thenReturn(true, true);
        when(rs.getInt("context_length")).thenReturn(0, 0);
        when(rs.getString("structured_output_mode")).thenReturn("off", "");
        when(rs.getBoolean("enabled")).thenReturn(true, true);
        var now = Timestamp.from(Instant.parse("2026-12-11T00:00:00Z"));
        when(rs.getTimestamp("created_at")).thenReturn(now, now);
        when(rs.getTimestamp("updated_at")).thenReturn(now, now);

        var store = new ModelConfigStore(ds, DbTableNames.unprefixed());
        var first = store.findById("m1").orElseThrow();
        var second = store.findById("m2").orElseThrow();

        assertEquals("off", first.structuredOutputMode());
        assertEquals("without_tools", second.structuredOutputMode());
    }
}
