package io.agentmanager.framework.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;

class ToolAuditStoreTest {

    @Test
    void recordShouldBoundQueueSizeAtMaxCapacity() {
        var ds = mock(DataSource.class);
        var store = new ToolAuditStore(ds, 30);
        try {
            for (int i = 0; i < ToolAuditStore.MAX_QUEUE_SIZE + 50; i++) {
                store.record("s1", "tool", "call-" + i, "TOOL_CALL_START", null, "{}");
            }
            assertEquals(ToolAuditStore.MAX_QUEUE_SIZE, store.queueSize());
        } finally {
            store.shutdown();
        }
    }
}
