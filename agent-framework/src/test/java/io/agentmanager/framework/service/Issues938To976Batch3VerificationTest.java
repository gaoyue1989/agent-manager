package io.agentmanager.framework.service;

import io.agentmanager.framework.controller.AguiEventCodec;
import io.agentmanager.framework.controller.DebugAguiController;
import io.agentmanager.framework.sandbox.opensandbox.RedisSandboxExecutionGuard;
import io.agentmanager.framework.util.TimeDisplay;
import io.agentscope.core.event.AgentEndEvent;
import io.agentscope.core.event.AgentStartEvent;
import io.agentscope.core.event.RequireUserConfirmEvent;
import io.agentscope.core.message.ToolUseBlock;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import reactor.core.publisher.Flux;

import java.sql.SQLException;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class Issues938To976Batch3VerificationTest {

    @Test
    void aguiInterruptNeverSerializesNullExpiresAt938() {
        var codec = new AguiEventCodec(new io.agentmanager.framework.config.AguiProperties(true, true, true, true, false));
        var ctx = codec.newContext("t1", "r1");
        codec.encode(new AgentStartEvent("r1", "s1", "agent"), ctx);
        codec.encode(new RequireUserConfirmEvent("r1",
            List.of(ToolUseBlock.builder().id("tc1").name("shell").input(Map.of("cmd", "ls")).build())), ctx);
        String endJson = codec.encode(new AgentEndEvent("r1"), ctx);
        assertNotNull(endJson);
        assertFalse(endJson.contains("\"expiresAt\":null"), "must not emit expiresAt:null: " + endJson);
        assertTrue(endJson.contains("\"expiresAt\":\""), "expected ISO-8601 expiresAt string: " + endJson);
    }

    @Test
    void aguiEncodeRunErrorProducesStandardRunError939() {
        var codec = new AguiEventCodec(new io.agentmanager.framework.config.AguiProperties(true, true, true, true, false));
        String json = codec.encodeRunError("t1", "r1", "quota exhausted", "USER_QUOTA_EXHAUSTED");
        assertNotNull(json);
        assertTrue(json.contains("\"RUN_ERROR\""));
        assertTrue(json.contains("USER_QUOTA_EXHAUSTED"));
    }

    @Test
    void guardDegradedFlagPersistsAcrossNegativeCacheAndStrictExceptions947() throws Exception {
        var store = mock(SessionUserStore.class);
        when(store.existsAsUserIdStrict("sid-err")).thenThrow(new SQLException("db down"));
        when(store.findUserIdBySessionStrict("sid-err")).thenThrow(new SQLException("db down"));
        var guard = new RedisSandboxExecutionGuard(null, 5000, store, false);
        var m = RedisSandboxExecutionGuard.class.getDeclaredMethod("resolveUserIdentity", String.class);
        m.setAccessible(true);
        Object r1 = m.invoke(guard, "sid-err");
        Object r2 = m.invoke(guard, "sid-err");
        var degradedMethod = r1.getClass().getDeclaredMethod("degraded");
        degradedMethod.setAccessible(true);
        assertTrue((boolean) degradedMethod.invoke(r1), "first call must be degraded");
        assertTrue((boolean) degradedMethod.invoke(r2), "second call hitting negative cache must stay degraded");
    }

    @Test
    void timeDisplayParsesMinutePrecisionAndEndOfSecond949() {
        ZoneId shanghai = ZoneId.of("Asia/Shanghai");
        assertEquals("2026-12-02 02:00:00.000",
            TimeDisplay.parseQueryBoundToUtcSql("2026-12-02T10:00", false, shanghai));
        assertEquals("2026-12-02 02:30:59.999",
            TimeDisplay.parseQueryBoundToUtcSql("2026-12-02 10:30", true, shanghai));
        assertEquals("2026-12-02 02:30:59.999",
            TimeDisplay.parseQueryBoundToUtcSql("2026-12-02 10:30:59", true, shanghai));
        assertNull(TimeDisplay.parseQueryBoundToUtcSql("not-a-date", false, shanghai));
    }

    @Test
    void tailerSurvivesTransientRedisErrorAfterConnected956() {
        var store = mock(SessionEventStore.class);
        AtomicInteger calls = new AtomicInteger();
        when(store.queryAfter(eq("s1"), eq("r1"), anyInt())).thenAnswer(inv -> {
            int n = calls.incrementAndGet();
            if (n == 1) {
                return Flux.empty();
            }
            if (n == 2) {
                return Flux.error(new RuntimeException("transient redis disconnect"));
            }
            return Flux.just(new SessionEventStore.EnvelopedEvent(1, "done", "{\"type\":\"done\"}", "r1", null));
        });
        var leaseStore = mock(TurnLeaseStore.class);
        when(leaseStore.isHeld("s1")).thenReturn(true);
        var tailer = new SessionEventTailer(store, leaseStore, null, java.time.Duration.ofMillis(20));
        var events = tailer.tail("s1", "r1", 0).take(4).collectList().block();
        assertNotNull(events);
        assertTrue(events.stream().anyMatch(e -> e.data() != null && e.data().contains("\"done\"")),
            "tailer must recover from transient queryAfter failure and emit done");
    }

    @Test
    void debugAguiControllerHasConditionalOnProperty974() {
        var ann = DebugAguiController.class.getAnnotation(ConditionalOnProperty.class);
        assertNotNull(ann);
        assertArrayEquals(new String[]{"agent.agui.enabled"}, ann.name());
        assertEquals("true", ann.havingValue());
    }
}
