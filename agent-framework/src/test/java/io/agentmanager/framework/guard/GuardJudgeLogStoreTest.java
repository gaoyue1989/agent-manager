package io.agentmanager.framework.guard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Instant;
import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import io.agentmanager.framework.config.DbTableNames;

class GuardJudgeLogStoreTest {

    @Test
    void recordBoundsQueueAtMaxCapacity() {
        var ds = mock(DataSource.class);
        var store = new GuardJudgeLogStore(ds, 14, DbTableNames.unprefixed());
        try {
            for (int i = 0; i < GuardJudgeLogStore.MAX_QUEUE_SIZE + 50; i++) {
                store.record(new GuardJudgeLogStore.GuardJudgeRecord(
                    "s1", "t1", "shadow", "Kev-4b", "COMPLETED", 0.9, "", false, false, 120,
                    "{}", "{}", "ok", Instant.now()));
            }
            assertEquals(GuardJudgeLogStore.MAX_QUEUE_SIZE, store.queueSize());
        } finally {
            store.shutdown();
        }
    }

    @Test
    void flushWritesBatchUsingPrefixedTableName() throws Exception {
        var ds = mock(DataSource.class);
        var conn = mock(Connection.class);
        var ps = mock(PreparedStatement.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(ps);

        var store = new GuardJudgeLogStore(ds, 14, DbTableNames.of("ag_test_"));
        try {
            store.record(new GuardJudgeLogStore.GuardJudgeRecord(
                "s1", "t1", "shadow", "Kev-4b", "MISSING_TOOL_CALL", 0.88, "query_logs",
                false, false, 310, "{\"missing_tool_call\":0.88}", "{\"user_goal\":\"hi\"}",
                "promised_without_execution", Instant.now()));
            store.flushOnce();
            var sqlCaptor = ArgumentCaptor.forClass(String.class);
            verify(conn, atLeastOnce()).prepareStatement(sqlCaptor.capture());
            assertTrue(sqlCaptor.getValue().contains("ag_test_guard_judge_log"));
            verify(ps, atLeastOnce()).addBatch();
            verify(ps, atLeastOnce()).executeBatch();
        } finally {
            store.shutdown();
        }
    }

    @Test
    void deleteBeforeLoopsInBatchesUntilLessThanBatchLimit() throws Exception {
        var ds = mock(DataSource.class);
        var conn = mock(Connection.class);
        var ps = mock(PreparedStatement.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeUpdate()).thenReturn(GuardJudgeLogStore.DELETE_BATCH_SIZE, 350);

        var store = new GuardJudgeLogStore(ds, 14, DbTableNames.of("ag_p_"));
        try {
            int deleted = store.deleteBefore(Instant.now());
            assertEquals(GuardJudgeLogStore.DELETE_BATCH_SIZE + 350, deleted);
            verify(ps, times(2)).executeUpdate();
            var sqlCaptor = ArgumentCaptor.forClass(String.class);
            verify(conn).prepareStatement(sqlCaptor.capture());
            assertTrue(sqlCaptor.getValue().contains("ag_p_guard_judge_log"));
            assertTrue(sqlCaptor.getValue().contains("LIMIT " + GuardJudgeLogStore.DELETE_BATCH_SIZE));
        } finally {
            store.shutdown();
        }
    }
}
