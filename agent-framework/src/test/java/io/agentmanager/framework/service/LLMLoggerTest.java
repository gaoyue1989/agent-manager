package io.agentmanager.framework.service;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class LLMLoggerTest {

    @Test
    void logCallShouldStoreAndReturnCallId() {
        var logger = new LLMLogger(50);

        var callId = logger.logCall("t1", Map.of("prompt", "hi"), Map.of("text", "hello"));

        assertTrue(callId.startsWith("call-"));
        var calls = logger.getCalls("t1");
        assertEquals(1, calls.size());
        assertEquals("hi", calls.get(0).request().get("prompt"));
        assertEquals("hello", calls.get(0).response().get("text"));
    }

    @Test
    void logCallShouldTrimToMaxWhenExceeded() {
        var logger = new LLMLogger(2);
        logger.logCall("t1", Map.of(), Map.of());
        logger.logCall("t1", Map.of(), Map.of());
        logger.logCall("t1", Map.of(), Map.of());

        var calls = logger.getCalls("t1");
        assertEquals(2, calls.size());
        // 最旧一条被移除, 保留最新两条
        assertNotEquals(calls.get(0).callId(), calls.get(1).callId());
    }

    @Test
    void getCallsShouldReturnEmptyForUnknownThread() {
        var logger = new LLMLogger();
        assertTrue(logger.getCalls("nope").isEmpty());
    }

    @Test
    void clearThreadShouldRemoveRecords() {
        var logger = new LLMLogger();
        logger.logCall("t1", Map.of(), Map.of());
        logger.clearThread("t1");

        assertTrue(logger.getCalls("t1").isEmpty());
    }

    @Test
    void logCallShouldKeepSeparateStoragePerThread() {
        var logger = new LLMLogger();
        logger.logCall("t1", Map.of("n", 1), Map.of());
        logger.logCall("t2", Map.of("n", 2), Map.of());

        assertEquals(1, logger.getCalls("t1").size());
        assertEquals(1, logger.getCalls("t2").size());
    }

    @Test
    void getCallsShouldRequireExactMatchAndBlockPrefixSuffixForgery() {
        var logger = new LLMLogger();
        logger.logCall("webui-alice1", Map.of("n", 1), Map.of());
        logger.logCall("team_abc", Map.of("n", 2), Map.of());

        assertEquals(1, logger.getCalls("webui-alice1").size());
        assertTrue(logger.getCalls("x_webui-alice1").isEmpty());
        assertTrue(logger.getCalls("x:webui-alice1").isEmpty());
        assertTrue(logger.getCalls("x_abc").isEmpty());
        assertTrue(logger.getCalls("abc").isEmpty());
    }

    @Test
    void logCallShouldEvictLeastRecentlyUsedThreadWhenMaxThreadsExceeded() {
        var logger = new LLMLogger(10, 2);
        logger.logCall("t1", Map.of("n", 1), Map.of());
        logger.logCall("t2", Map.of("n", 2), Map.of());
        logger.getCalls("t1");
        logger.logCall("t3", Map.of("n", 3), Map.of());

        assertEquals(2, logger.threadCount());
        assertEquals(1, logger.getCalls("t1").size());
        assertTrue(logger.getCalls("t2").isEmpty());
        assertEquals(1, logger.getCalls("t3").size());
    }

}
