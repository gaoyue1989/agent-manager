package io.agentmanager.framework.controller;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;

import io.agentmanager.framework.config.AgentManagerProperties;
import io.agentmanager.framework.config.AguiProperties;
import io.agentmanager.framework.service.AgentRuntimeService;
import io.agentmanager.framework.service.ConfirmContextStore;
import io.agentmanager.framework.service.FileAssetStore;
import io.agentmanager.framework.service.LLMLogger;
import io.agentmanager.framework.service.McpToolRegistrar;
import io.agentmanager.framework.service.ModelCatalog;
import io.agentmanager.framework.service.RemoteConfirmBridge;
import io.agentmanager.framework.service.SandboxRuntime;
import io.agentmanager.framework.service.SessionEventBus;
import io.agentmanager.framework.service.SessionEventStore;
import io.agentmanager.framework.service.SessionEventTailer;
import io.agentmanager.framework.service.SessionTitleService;
import io.agentmanager.framework.service.SessionUserStore;
import io.agentmanager.framework.service.SkillInjectionService;
import io.agentmanager.framework.service.TurnIntentStore;
import io.agentmanager.framework.service.TurnLeaseStore;
import io.agentmanager.framework.service.UploadWorkspaceInjector;
import io.agentmanager.framework.service.WorkspaceReader;
import io.agentscope.harness.agent.gateway.channel.chatui.ChatUiChannel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ProtocolBindingTest {

    @Test
    void sessionUserStoreUpsertPreservesExistingProtocolAndClaimsPlaceholder() throws Exception {
        var ds = mock(DataSource.class);
        var conn = mock(Connection.class);
        var ps = mock(PreparedStatement.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeUpdate()).thenReturn(1);

        var store = new SessionUserStore(ds);
        store.upsert("s-agui", "alice", SessionUserStore.PROTOCOL_AGUI);

        var sqlCap = ArgumentCaptor.forClass(String.class);
        verify(conn).prepareStatement(sqlCap.capture());
        var sql = sqlCap.getValue();
        assertTrue(sql.contains("protocol = IF(user_id = ?, VALUES(protocol), protocol)"));
        verify(ps).setString(1, "s-agui");
        verify(ps).setString(2, "alice");
        verify(ps).setString(3, SessionUserStore.PROTOCOL_AGUI);
        verify(ps).setString(4, SessionUserStore.PLACEHOLDER_USER);
    }

    @Test
    void sessionUserStoreFindProtocolReturnsNullForPlaceholderAndMissingRow() throws Exception {
        var ds = mock(DataSource.class);
        var conn = mock(Connection.class);
        var ps = mock(PreparedStatement.class);
        var rs = mock(ResultSet.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);

        var store = new SessionUserStore(ds);

        when(rs.next()).thenReturn(false);
        assertNull(store.findProtocolBySession("missing"));

        when(rs.next()).thenReturn(true);
        when(rs.getString("user_id")).thenReturn(SessionUserStore.PLACEHOLDER_USER);
        assertNull(store.findProtocolBySession("placeholder"));

        when(rs.getString("user_id")).thenReturn("alice");
        when(rs.getString("protocol")).thenReturn(SessionUserStore.PROTOCOL_AGUI);
        assertEquals(SessionUserStore.PROTOCOL_AGUI, store.findProtocolBySession("agui-1"));
    }

    @Test
    void chatStreamControllerRejectsAguiSessionWithProtocolMismatch() {
        var sessionUserStore = mock(SessionUserStore.class);
        when(sessionUserStore.findUserIdBySession("s-agui")).thenReturn("alice");
        when(sessionUserStore.findProtocolBySession("s-agui")).thenReturn(SessionUserStore.PROTOCOL_AGUI);

        var controller = new ChatStreamController(
            mock(ChatUiChannel.class),
            mock(AgentRuntimeService.class),
            mock(TurnLeaseStore.class),
            mock(UploadWorkspaceInjector.class),
            mock(SandboxRuntime.class),
            mock(SessionEventBus.class),
            mock(SessionEventStore.class),
            sessionUserStore,
            mock(WorkspaceReader.class),
            mock(AgentManagerProperties.class),
            mock(SkillInjectionService.class),
            mock(FileAssetStore.class),
            mock(McpToolRegistrar.class),
            mock(ModelCatalog.class),
            mock(SessionTitleService.class));

        var ex = assertThrows(ProtocolMismatchException.class, () ->
            controller.chat(
                new ChatStreamController.ChatRequest("hi", "alice", "s-agui", null, null, null, null, null),
                "alice", null, new HttpHeaders()));
        assertEquals(SessionUserStore.PROTOCOL_AGUI, ex.sessionProtocol());
        assertEquals("protocol_mismatch", ex.payload409().get("error"));
    }

    @Test
    void sessionStreamControllerRejectsAguiOnSubscribeButAllowsStatus() {
        var sessionUserStore = mock(SessionUserStore.class);
        var eventStore = mock(SessionEventStore.class);
        var tailer = mock(SessionEventTailer.class);
        var runtimeService = mock(AgentRuntimeService.class);
        when(sessionUserStore.findUserIdBySession("s-agui")).thenReturn("alice");
        when(sessionUserStore.findProtocolBySession("s-agui")).thenReturn(SessionUserStore.PROTOCOL_AGUI);
        when(eventStore.findLatestStrict("s-agui")).thenReturn(null);
        when(tailer.probe("s-agui", null, false)).thenReturn(new SessionEventTailer.TurnProbe(false, false, false));

        var controller = new SessionStreamController(
            runtimeService, mock(TurnLeaseStore.class), eventStore, tailer,
            sessionUserStore, mock(TurnIntentStore.class));

        var ex = assertThrows(ProtocolMismatchException.class, () ->
            controller.subscribe("s-agui", "alice", 0, null));
        assertEquals(SessionUserStore.PROTOCOL_AGUI, ex.sessionProtocol());

        var statusResp = controller.status("s-agui", "alice");
        assertEquals(HttpStatus.OK, statusResp.getStatusCode());
    }

    @Test
    void confirmControllerRejectsAguiOnConfirmAndConfirmStream() {
        var sessionUserStore = mock(SessionUserStore.class);
        when(sessionUserStore.findUserIdBySession("s-agui")).thenReturn("alice");
        when(sessionUserStore.findProtocolBySession("s-agui")).thenReturn(SessionUserStore.PROTOCOL_AGUI);

        var controller = new ConfirmController(
            mock(AgentRuntimeService.class),
            mock(TurnLeaseStore.class),
            mock(SessionEventBus.class),
            sessionUserStore,
            mock(McpToolRegistrar.class),
            mock(RemoteConfirmBridge.class));

        var resp = controller.confirm("s-agui", "alice", new HttpHeaders(),
            new ConfirmController.ConfirmRequest(List.of()));
        assertEquals(HttpStatus.CONFLICT, resp.getStatusCode());
        assertNotNull(resp.getBody());
        assertEquals("protocol_mismatch", resp.getBody().get("error"));
        assertEquals(SessionUserStore.PROTOCOL_AGUI, resp.getBody().get("sessionProtocol"));

        var ex = assertThrows(ProtocolMismatchException.class, () ->
            controller.confirmStream("s-agui", "alice", new HttpHeaders(),
                new ConfirmController.ConfirmRequest(List.of())));
        assertEquals(SessionUserStore.PROTOCOL_AGUI, ex.sessionProtocol());
    }

    @Test
    void aguiRunControllerRejectsNativeSessionOnRunsAndEvents() {
        var sessionUserStore = mock(SessionUserStore.class);
        when(sessionUserStore.findUserIdBySession("s-native")).thenReturn("alice");
        when(sessionUserStore.findProtocolBySession("s-native")).thenReturn(SessionUserStore.PROTOCOL_NATIVE);

        var props = new AgentManagerProperties(
            mock(AgentManagerProperties.LLMConfig.class),
            mock(AgentManagerProperties.ServerConfig.class),
            mock(AgentManagerProperties.CheckpointConfig.class),
            "/test", "",
            mock(AgentManagerProperties.CleanupConfig.class),
            mock(AgentManagerProperties.FileConfig.class),
            new AgentManagerProperties.SseConfig(20, 5, 256, 300),
            AgentManagerProperties.HarnessConfig.defaults());
        var codec = new AguiEventCodec(new AguiProperties(true, true, true, true, false));

        var controller = new AguiRunController(
            mock(AgentRuntimeService.class),
            mock(TurnLeaseStore.class),
            mock(SessionEventBus.class),
            mock(SessionEventTailer.class),
            sessionUserStore,
            mock(SkillInjectionService.class),
            mock(McpToolRegistrar.class),
            codec,
            props);

        var frames = controller.runs(
                new AguiRunController.AguiRunRequest("s-native", "r-1",
                    List.of(new AguiRunController.AguiMessageDTO("m1", "user", "hi")), null),
                "alice", null, new HttpHeaders())
            .collectList().block(Duration.ofSeconds(5));
        assertNotNull(frames);
        assertEquals(1, frames.size());
        assertNotNull(frames.get(0).data());
        assertTrue(frames.get(0).data().contains("RUN_ERROR"));
        assertTrue(frames.get(0).data().contains("PROTOCOL_MISMATCH"));
        assertTrue(frames.get(0).data().contains("protocol_mismatch"));

        var ex = assertThrows(ProtocolMismatchException.class, () ->
            controller.events("s-native", 0, null, "alice"));
        assertEquals(SessionUserStore.PROTOCOL_NATIVE, ex.sessionProtocol());
    }

    @Test
    void threadControllerListThreadsIncludesProtocolField() throws Exception {
        var ds = mock(DataSource.class);
        var conn = mock(Connection.class);
        var ps = mock(PreparedStatement.class);
        var stmt = mock(Statement.class);
        var rs = mock(ResultSet.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(conn.createStatement()).thenReturn(stmt);
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true, false);
        when(rs.getString("session_id")).thenReturn("s-agui-1");
        when(rs.getString("remark")).thenReturn("Title");
        when(rs.getString("model")).thenReturn("");
        when(rs.getString("protocol")).thenReturn(SessionUserStore.PROTOCOL_AGUI);
        when(rs.getTimestamp("updated_at")).thenReturn(Timestamp.from(Instant.now()));

        var controller = new ThreadController(
            ds,
            mock(LLMLogger.class),
            mock(ConfirmContextStore.class),
            mock(SessionUserStore.class),
            mock(SessionEventStore.class),
            mock(ModelCatalog.class));

        var list = controller.listThreads("alice", null);
        assertEquals(1, list.size());
        assertEquals(SessionUserStore.PROTOCOL_AGUI, list.get(0).get("protocol"));
    }

    @Test
    void globalExceptionHandlerMapsProtocolMismatchTo409Json() {
        var handler = new GlobalExceptionHandler();
        var resp = handler.handleProtocolMismatch(
            new ProtocolMismatchException("s-agui", SessionUserStore.PROTOCOL_AGUI));
        assertEquals(HttpStatus.CONFLICT, resp.getStatusCode());
        assertNotNull(resp.getBody());
        assertTrue(resp.getBody().contains("\"error\":\"protocol_mismatch\""));
        assertTrue(resp.getBody().contains("\"sessionProtocol\":\"agui\""));
    }
}
