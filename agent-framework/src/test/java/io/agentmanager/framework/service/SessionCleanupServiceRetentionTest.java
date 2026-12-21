package io.agentmanager.framework.service;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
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
import java.sql.ResultSet;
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
import org.springframework.test.util.ReflectionTestUtils;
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
            FileStorage fileStorage,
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
            fileStorage,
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
            mock(FileStorage.class),
            null);
        assertEquals(30, service.sessionRetentionDays());
    }

    @Test
    void cleanupUsesConfiguredRetentionDaysAndCleansAllSessionTables() throws Exception {
        DataSource dataSource = mock(DataSource.class);
        Connection conn = mock(Connection.class);
        PreparedStatement statePs = mock(PreparedStatement.class);
        PreparedStatement fsPs = mock(PreparedStatement.class);
        PreparedStatement msgPs = mock(PreparedStatement.class);
        PreparedStatement uiCtxPs = mock(PreparedStatement.class);
        PreparedStatement fileSelectPs = mock(PreparedStatement.class);
        PreparedStatement fileDeletePs = mock(PreparedStatement.class);
        ResultSet fileRs = mock(ResultSet.class);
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
            if (sql.contains("DELETE FROM ui_context")) {
                return uiCtxPs;
            }
            if (sql.contains("origin = 'generated' OR storage_type = 'external'")) {
                return fileSelectPs;
            }
            if (sql.equals("DELETE FROM file_asset WHERE id = ?")) {
                return fileDeletePs;
            }
            return mock(PreparedStatement.class);
        });
        when(statePs.executeUpdate()).thenReturn(1000, 12);
        when(fsPs.executeUpdate()).thenReturn(1000, 5);
        when(msgPs.executeUpdate()).thenReturn(3);
        when(uiCtxPs.executeUpdate()).thenReturn(2);
        when(fileSelectPs.executeQuery()).thenReturn(fileRs);
        when(fileRs.next()).thenReturn(true, true, false);
        when(fileRs.getString("id")).thenReturn("f-gen-1", "f-ext-2");
        when(fileRs.getString("storage_type")).thenReturn("local", "external");
        when(fileRs.getString("storage_key")).thenReturn("outputs/gen-1.pdf", "owner|https://example.com/report.pdf");
        when(fileDeletePs.executeUpdate()).thenReturn(1);

        SessionUserStore sessionUserStore = mock(SessionUserStore.class);
        RemoteTaskRegistryStore remoteTaskRegistryStore = mock(RemoteTaskRegistryStore.class);
        FileStorage fileStorage = mock(FileStorage.class);
        CleanupConfig cfg = new CleanupConfig(30, 60, 20, 30, 15);
        io.agentmanager.framework.guard.GuardJudgeLogStore guardJudgeLogStore =
            mock(io.agentmanager.framework.guard.GuardJudgeLogStore.class);
        when(guardJudgeLogStore.retentionDays()).thenReturn(7);

        SessionCleanupService service = createService(dataSource, sessionUserStore, remoteTaskRegistryStore, fileStorage, cfg);
        ReflectionTestUtils.setField(service, "guardJudgeLogStore", guardJudgeLogStore);

        Instant before = Instant.now().minus(15, ChronoUnit.DAYS);
        Instant judgeBefore = Instant.now().minus(7, ChronoUnit.DAYS);
        service.cleanup();
        Instant after = Instant.now().minus(15, ChronoUnit.DAYS);
        Instant judgeAfter = Instant.now().minus(7, ChronoUnit.DAYS);

        assertTrue(executedSqls.stream().anyMatch(
            sql -> sql.equals("DELETE FROM agent_state WHERE updated_at < ? LIMIT 1000")));
        assertTrue(executedSqls.stream().anyMatch(
            sql -> sql.equals("DELETE FROM agent_fs WHERE namespace_path LIKE ? AND updated_at < ? LIMIT 1000")));
        assertTrue(executedSqls.stream().anyMatch(
            sql -> sql.equals("DELETE FROM session_message WHERE created_at < ? LIMIT 1000")));
        assertTrue(executedSqls.stream().anyMatch(
            sql -> sql.equals("DELETE FROM ui_context WHERE updated_at < ? LIMIT 1000")));
        assertTrue(executedSqls.stream().anyMatch(
            sql -> sql.equals("SELECT id, storage_type, storage_key FROM file_asset WHERE (origin = 'generated' OR storage_type = 'external') AND created_at < ? LIMIT 1000")));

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

        verify(fileDeletePs, times(2)).executeUpdate();
        verify(fileStorage, times(1)).delete("outputs/gen-1.pdf");
        verify(sessionUserStore).deleteBefore(any(Instant.class));
        verify(remoteTaskRegistryStore).deleteTerminalBefore(any(Timestamp.class));

        ArgumentCaptor<Instant> judgeCutoff = ArgumentCaptor.forClass(Instant.class);
        verify(guardJudgeLogStore).deleteBefore(judgeCutoff.capture());
        Instant judgeValue = judgeCutoff.getValue();
        assertTrue(!judgeValue.isBefore(judgeBefore.minusSeconds(2)) && !judgeValue.isAfter(judgeAfter.plusSeconds(2)),
            "guard judge log 清理必须用自身的 retentionDays（7 天）作 cutoff，实际: " + judgeValue);
    }

    @Test
    void cleanupDoesNotThrowWhenGuardJudgeLogStoreNotWired() {
        SessionUserStore sessionUserStore = mock(SessionUserStore.class);

        SessionCleanupService service = createService(
            mock(DataSource.class),
            sessionUserStore,
            mock(RemoteTaskRegistryStore.class),
            mock(FileStorage.class),
            null);

        assertDoesNotThrow(service::cleanup);
        verify(sessionUserStore).deleteBefore(any(Instant.class));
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
        FileStorage fileStorage = mock(FileStorage.class);
        CleanupConfig cfg = new CleanupConfig(30, 60, 20, 30, 0);

        createService(dataSource, sessionUserStore, remoteTaskRegistryStore, fileStorage, cfg).cleanup();

        assertTrue(executedSqls.stream().noneMatch(sql -> sql.contains("DELETE FROM agent_state")));
        assertTrue(executedSqls.stream().noneMatch(sql -> sql.contains("DELETE FROM agent_fs")));
        assertTrue(executedSqls.stream().noneMatch(sql -> sql.contains("DELETE FROM session_message")));
        assertTrue(executedSqls.stream().noneMatch(sql -> sql.contains("DELETE FROM ui_context")));
        // 会话文件扫描（retention 门禁内唯一走 file_asset 的清理项，SessionCleanupService:359）
        // 在 retention=0 时必须与门禁内其余清理一并跳过；origin='generated' 片段为该 SQL 独有
        //（upload 清扫用 origin='upload'），guard 回归（retention=0 仍扫描）时此断言即红
        assertTrue(executedSqls.stream().noneMatch(sql -> sql.contains("origin = 'generated'")));
        verify(fileStorage, never()).delete(anyString());
        verify(sessionUserStore, never()).deleteBefore(any());
        verify(remoteTaskRegistryStore, never()).deleteTerminalBefore(any());
    }
}
