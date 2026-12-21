package io.agentmanager.framework.controller;

import java.sql.ResultSet;
import java.util.List;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.agentmanager.framework.service.SessionArchiveAckStore;
import io.agentmanager.framework.service.SessionMessageStore;
import io.agentmanager.framework.service.SessionUserStore;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SessionArchiveInternalControllerTest {

    private final SessionMessageStore messageStore = mock(SessionMessageStore.class);
    private final SessionArchiveAckStore ackStore = mock(SessionArchiveAckStore.class);
    private final SessionUserStore userStore = mock(SessionUserStore.class);
    private final SessionArchiveInternalController controller =
        new SessionArchiveInternalController(messageStore, ackStore, userStore, "secret-token");

    @Test
    void endpointsRequireInternalToken() {
        var ex1 = assertThrows(ResponseStatusException.class,
            () -> controller.messages("s1", 0, 200, null));
        assertEquals(HttpStatus.UNAUTHORIZED, ex1.getStatusCode());
        var ex2 = assertThrows(ResponseStatusException.class,
            () -> controller.archiveAck("s1", new SessionArchiveInternalController.ArchiveAckRequest(5L), "wrong"));
        assertEquals(HttpStatus.UNAUTHORIZED, ex2.getStatusCode());
        var ex3 = assertThrows(ResponseStatusException.class,
            () -> controller.exists("s1", ""));
        assertEquals(HttpStatus.UNAUTHORIZED, ex3.getStatusCode());
    }

    @Test
    void messagesExportsCursorRowsWithParsedJson() throws Exception {
        TimestampHolder holder = new TimestampHolder();
        when(messageStore.exportAfter("s1", 10L, 50)).thenReturn(List.of(
            new SessionMessageStore.ArchivedRow(11L, "msg-11", "message", "USER", "r1", "trace-1",
                "{\"text\":\"hi\"}", new java.sql.Timestamp(System.currentTimeMillis()))));
        var rows = controller.messages("s1", 10L, 50, "secret-token");
        assertEquals(1, rows.size());
        assertEquals(11L, rows.get(0).get("id"));
        assertEquals("msg-11", rows.get(0).get("msg_id"));
        assertTrue(rows.get(0).get("msg_data") instanceof com.fasterxml.jackson.databind.JsonNode);
        assertEquals("hi", ((com.fasterxml.jackson.databind.JsonNode) rows.get(0).get("msg_data"))
            .path("text").asText());
        verify(messageStore).exportAfter("s1", 10L, 50);
    }

    @Test
    void archiveAckValidatesBodyAndStoresMonotonicAck() {
        var bad = assertThrows(ResponseStatusException.class,
            () -> controller.archiveAck("s1", new SessionArchiveInternalController.ArchiveAckRequest(null), "secret-token"));
        assertEquals(HttpStatus.BAD_REQUEST, bad.getStatusCode());
        when(ackStore.upsert("s1", 20L)).thenReturn(25L);
        var result = controller.archiveAck("s1", new SessionArchiveInternalController.ArchiveAckRequest(20L), "secret-token");
        assertEquals(25L, result.get("ackedId"));
        verify(ackStore).upsert("s1", 20L);
    }

    @Test
    void existsChecksSessionUserAndArchiveRows() {
        when(userStore.findUserIdBySession("s-live")).thenReturn("alice");
        assertEquals(true, controller.exists("s-live", "secret-token").get("exists"));

        when(userStore.findUserIdBySession("s-placeholder")).thenReturn(SessionUserStore.PLACEHOLDER_USER);
        when(messageStore.existsForSession("s-placeholder")).thenReturn(true);
        assertEquals(true, controller.exists("s-placeholder", "secret-token").get("exists"));

        when(userStore.findUserIdBySession("s-gone")).thenReturn(null);
        when(messageStore.existsForSession("s-gone")).thenReturn(false);
        assertEquals(false, controller.exists("s-gone", "secret-token").get("exists"));
    }

    private static final class TimestampHolder {
    }
}
