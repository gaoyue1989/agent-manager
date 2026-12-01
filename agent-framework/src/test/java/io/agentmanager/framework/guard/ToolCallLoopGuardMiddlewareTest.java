package io.agentmanager.framework.guard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import io.agentmanager.framework.config.GuardConfig;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.state.AgentState;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import reactor.core.publisher.Flux;

class ToolCallLoopGuardMiddlewareTest {

    @Test
    void interceptsThirdConsecutiveIdenticalToolCall() {
        ToolCallLoopGuardMiddleware mw = new ToolCallLoopGuardMiddleware(
            GuardConfig.LoopGuardConfig.defaults(), new SimpleMeterRegistry());
        Agent agent = mock(Agent.class);
        when(agent.getName()).thenReturn("test-agent");

        AgentState state = AgentState.builder().sessionId("s1").build();
        RuntimeContext ctx = RuntimeContext.builder().sessionId("s1").agentState(state).build();

        AtomicInteger realExecutions = new AtomicInteger(0);
        ToolUseBlock call = ToolUseBlock.builder()
            .id("call-1")
            .name("query_logs")
            .input(Map.of("service", "backend", "lines", 50))
            .build();

        for (int i = 0; i < 3; i++) {
            List<AgentEvent> events = mw.onActing(agent, ctx, new ActingInput(List.of(call)), in -> {
                realExecutions.incrementAndGet();
                return Flux.just(new ToolResultEndEvent("r", "call-1", "query_logs", ToolResultState.SUCCESS));
            }).collectList().block();
            assertNotNull(events);
            if (i == 2) {
                assertTrue(events.stream().anyMatch(e -> e instanceof ToolResultTextDeltaEvent td
                    && td.getDelta().contains("tool_same_args_consecutive")));
            }
        }

        assertEquals(2, realExecutions.get());
        assertFalse(state.getContext().isEmpty());
    }

    @Test
    void detectsPingPongToolCallCycle() {
        ToolCallLoopGuardMiddleware.TurnToolLoopState turnState = new ToolCallLoopGuardMiddleware.TurnToolLoopState();
        GuardConfig.LoopGuardConfig cfg = GuardConfig.LoopGuardConfig.defaults();

        ToolUseBlock callA = ToolUseBlock.builder().id("a").name("tool_a").input(Map.of("k", "1")).build();
        ToolUseBlock callB = ToolUseBlock.builder().id("b").name("tool_b").input(Map.of("k", "2")).build();
        String fpA = ToolCallLoopGuardMiddleware.computeFingerprint("tool_a", callA);
        String fpB = ToolCallLoopGuardMiddleware.computeFingerprint("tool_b", callB);

        String hit = null;
        for (int i = 0; i < 3; i++) {
            hit = turnState.evaluateAndRecord("tool_a", fpA, cfg);
            if (hit != null) {
                break;
            }
            hit = turnState.evaluateAndRecord("tool_b", fpB, cfg);
            if (hit != null) {
                break;
            }
        }
        assertEquals("tool_ping_pong", hit);
    }

    @Test
    void detectsConsecutiveErrorLoop() {
        ToolCallLoopGuardMiddleware.TurnToolLoopState turnState = new ToolCallLoopGuardMiddleware.TurnToolLoopState();
        GuardConfig.LoopGuardConfig cfg = GuardConfig.LoopGuardConfig.defaults();

        turnState.recordOutcome("deploy", true);
        turnState.recordOutcome("deploy", true);
        turnState.recordOutcome("deploy", true);

        String hit = turnState.evaluateAndRecord("deploy", "fp-new", cfg);
        assertEquals("tool_error_loop", hit);
    }
}
