package io.agentmanager.framework.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import io.agentmanager.framework.config.AgentManagerProperties;
import io.agentmanager.framework.config.AgentManagerProperties.CleanupConfig;
import io.agentmanager.framework.service.storage.FileStorage;

class SessionCleanupServiceRetentionTest {

    private static SessionCleanupService createService(
            DataSource dataSource,
            SessionUserStore sessionUserStore,
            RemoteTaskRegistryStore remoteTaskRegistryStore,
            CleanupConfig cleanupConfig) {
        AgentManagerProperties props = mock(AgentManagerProperties.class);
        when(props.cleanup()).thenReturn(cleanupConfig);
        return new SessionCleanupService(
            dataSource,
            mock(SessionManager.class),
            mock(TurnLeaseStore.class),
            mock(ConfirmContextStore.class),
            mock(ToolAuditStore.class),
            sessionUserStore,
            new A2aAgentRefHolder(null),
            props,
            mock(FileStorage.class),
            remoteTaskRegistryStore,
            mock(TurnIntentStore.class));
    }

    @Test
    void defaultSessionRetentionDaysIsThirty() {
        CleanupConfig bound = new Binder(new MapConfigurationPropertySource(Map.of()))
            .bindOrCreate("agent.cleanup", Bindable.of(CleanupConfig.class));
        assertEquals(30, bound.sessionRetentionDays());

        SessionCleanupService service = createService(
            mock(DataSource.class),
            mock(SessionUserStore.class),
            mock(RemoteTaskRegistryStore.class),
            null);
        assertEquals(30, service.sessionRetentionDays());
    }

    @Test
    void cleanupUsesConfiguredRetentionDaysAndEpochMillisForAgentFs() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection conn = mock(Connection.class);
        PreparedStatement statePs = mock(PreparedStatement.class);
        PreparedStatement fsPs = mock(PreparedStatement.class);
        PreparedStatement msgPs = mock(PreparedStatement.class);
        List<String> executedSqls = new ArrayList<>();

        when(dataSource.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            executedSqls.add(sql);
            if (sql.contains("DELETE FROM agent_state")) {
                return statePs;
            }
            if (sql.contains("DELETE FROM agent_fs")) {
                return fsPs;
            }
            if (sql.contains("DELETE FROM session_message")) {
                return msgPs;
            }
            return mock(PreparedStatement.class);
        });
        when(statePs.executeUpdate()).thenReturn(1000, 12);
        when(fsPs.executeUpdate()).thenReturn(1000, 5);
        when(msgPs.executeUpdate()).thenReturn(3);

        SessionUserStore sessionUserStore = mock(SessionUserStore.class);
        RemoteTaskRegistryStore remoteTaskRegistryStore = mock(RemoteTaskRegistryStore.class);
        CleanupConfig cfg = new CleanupConfig(30, 60, 20, 30, 15);

        Instant before = Instant.now().minus(15, ChronoUnit.DAYS);
        createService(dataSource, sessionUserStore, remoteTaskRegistryStore, cfg).cleanup();
        Instant after = Instant.now().minus(15, ChronoUnit.DAYS);

        assertTrue(executedSqls.stream().anyMatch(
            sql -> sql.equals("DELETE FROM agent_state WHERE updated_at < ? LIMIT 1000")));
        assertTrue(executedSqls.stream().anyMatch(
            sql -> sql.equals("DELETE FROM agent_fs WHERE namespace_path LIKE ? AND updated_at < ? LIMIT 1000")));
        assertTrue(executedSqls.stream().anyMatch(
            sql -> sql.equals("DELETE FROM session_message WHERE updated_at < ? LIMIT 1000")));

        verify(statePs, times(2)).executeUpdate();
        ArgumentCaptor<Timestamp> stateTs = ArgumentCaptor.forClass(Timestamp.class);
        verify(statePs, times(2)).setTimestamp(org.mockito.ArgumentMatchers.eq(1), stateTs.capture());
        Instant stateCutoff = stateTs.getValue().toInstant();
        assertTrue(!stateCutoff.isBefore(before.minusSeconds(2)) && !stateCutoff.isAfter(after.plusSeconds(2)));

        verify(fsPs, times(2)).executeUpdate();
        ArgumentCaptor<String> nsPattern = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Long> fsMillis = ArgumentCaptor.forClass(Long.class);
        verify(fsPs, times(2)).setString(org.mockito.ArgumentMatchers.eq(1), nsPattern.capture());
        verify(fsPs, times(2)).setLong(org.mockito.ArgumentMatchers.eq(2), fsMillis.capture());
        assertEquals("%\u001Fsessions\u001F%", nsPattern.getValue());
        long millis = fsMillis.getValue();
        assertTrue(millis >= before.minusSeconds(2).toEpochMilli()
            && millis <= after.plusSeconds(2).toEpochMilli());

        verify(sessionUserStore).deleteBefore(any(Instant.class));
        verify(remoteTaskRegistryStore).deleteTerminalBefore(any(Timestamp.class));
    }

    @Test
    void cleanupSkipsSessionTablesWhenRetentionDaysIsNonPositive() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection conn = mock(Connection.class);
        List<String> executedSqls = new ArrayList<>();
        when(dataSource.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenAnswer(inv -> {
            executedSqls.add(inv.getArgument(0));
            return mock(PreparedStatement.class);
        });

        SessionUserStore sessionUserStore = mock(SessionUserStore.class);
        RemoteTaskRegistryStore remoteTaskRegistryStore = mock(RemoteTaskRegistryStore.class);
        CleanupConfig cfg = new CleanupConfig(30, 60, 20, 30, 0);

        createService(dataSource, sessionUserStore, remoteTaskRegistryStore, cfg).cleanup();

        assertTrue(executedSqls.stream().noneMatch(sql -> sql.contains("DELETE FROM agent_state")));
        assertTrue(executedSqls.stream().noneMatch(sql -> sql.contains("DELETE FROM agent_fs")));
        assertTrue(executedSqls.stream().noneMatch(sql -> sql.contains("DELETE FROM session_message")));
        verify(sessionUserStore, never()).deleteBefore(any());
        verify(remoteTaskRegistryStore, never()).deleteTerminalBefore(any());
    }
}
