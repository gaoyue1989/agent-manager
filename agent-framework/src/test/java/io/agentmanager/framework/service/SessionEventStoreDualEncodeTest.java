package io.agentmanager.framework.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import io.agentmanager.framework.controller.AgentEventSseSerializer;
import io.agentmanager.framework.service.SessionEventStore.EnvelopedEvent;

class SessionEventStoreDualEncodeTest {

    @SuppressWarnings("unchecked")
    private static RedisEventLog recordingLog(AtomicReference<List<RedisEventLog.Entry>> captured) {
        var log = mock(RedisEventLog.class);
        when(log.appendBatch(anyString(), anyList(), anyInt())).thenAnswer(inv -> {
            captured.set((List<RedisEventLog.Entry>) inv.getArgument(1));
            return ((List<RedisEventLog.Entry>) inv.getArgument(1)).size();
        });
        when(log.tailSeq(anyString())).thenReturn(0);
        return log;
    }

    @Test
    void singlePayloadStoresAguiJsonArrayDirectly() {
        var captured = new AtomicReference<List<RedisEventLog.Entry>>();
        var store = new SessionEventStore(recordingLog(captured));
        int seq = store.append("s1", "rid", "AGENT_START", "[{\"type\":\"RUN_STARTED\"}]");
        assertEquals(1, seq);
        assertNotNull(captured.get());
        assertEquals(1, captured.get().size());
        assertEquals("[{\"type\":\"RUN_STARTED\"}]", captured.get().get(0).payload());
        assertEquals("AGENT_START", captured.get().get(0).type());
    }

    @Test
    void batchingStillKeyedByNativeTypeNameForAguiPayload() {
        var captured = new AtomicReference<List<RedisEventLog.Entry>>();
        var store = new SessionEventStore(recordingLog(captured), 7, 200, 60_000);
        store.append("s1", "rid", "TEXT_BLOCK_DELTA", "[{\"type\":\"TEXT_MESSAGE_CONTENT\"}]");
        store.append("s1", "rid", "TEXT_BLOCK_DELTA", "[{\"type\":\"TEXT_MESSAGE_CONTENT\"}]");
        assertNull(captured.get());
        store.append("s1", "rid", "AGENT_END", "[{\"type\":\"RUN_FINISHED\"}]");
        assertEquals(3, captured.get().size());
        assertEquals("AGENT_END", captured.get().get(2).type());
        assertEquals("[{\"type\":\"RUN_FINISHED\"}]", captured.get().get(2).payload());
    }

    @Test
    void envelopedEventUsesSinglePayload() {
        var e = new EnvelopedEvent(3, "AGENT_END", "[{\"type\":\"RUN_FINISHED\"}]", "rid");
        assertEquals("[{\"type\":\"RUN_FINISHED\"}]", e.payload());
    }

    @Test
    void withSessionContextSkipsJsonArrayPayload() {
        var aguiArray = "[{\"type\":\"RUN_STARTED\",\"threadId\":\"s1\"}]";
        assertEquals(aguiArray, AgentEventSseSerializer.withSessionContext(aguiArray, "s1", "r1", true));
    }
}
