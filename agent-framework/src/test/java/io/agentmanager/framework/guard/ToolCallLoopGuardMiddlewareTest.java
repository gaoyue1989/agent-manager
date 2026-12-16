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
import java.util.concurrent.atomic.AtomicReference;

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
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolChoice;
import io.agentscope.core.model.ToolSchema;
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

    @Test
    void isExemptToolGlobSemantics() {
        // 免拦截清单是手写双指针 glob（'*' 回溯 + '?' 单字符）+ 双侧小写归一：
        // 这里把默认清单涉及的三种形态与边界语义全部钉住，防止实现回归导致
        // 轮询类工具被 enforce 误打断或真循环被放开
        java.util.function.BiPredicate<String, String> f =
            ToolCallLoopGuardMiddleware.TurnToolLoopState::isExemptTool;

        assertTrue(f.test("run_status", "*_status"), "前缀 '*' 匹配");
        assertFalse(f.test("status_run", "*_status"), "'*' 不得跨过尾部锚点");
        assertTrue(f.test("get_job_status", "get_*_status"), "中置单 '*' 匹配");
        assertTrue(f.test("Browser_Snapshot", "browser_snapshot"), "双侧 toLowerCase 归一");
        assertTrue(f.test("browser_snapshot", "browser_snapsho?"), "'?' 匹配恰好一个字符");
        assertFalse(f.test("browser_snapsho", "browser_snapsho?"), "'?' 必须消耗一个字符");
        assertFalse(f.test("run_status", " "), "空白清单不豁免任何工具");
        assertFalse(f.test("", "*_status"), "空工具名不豁免");
        assertFalse(f.test("run_status", null), "null 清单不豁免");
    }

    @Test
    void exemptGlobToolNotIntercepted() {
        ToolCallLoopGuardMiddleware mw = new ToolCallLoopGuardMiddleware(
            GuardConfig.LoopGuardConfig.defaults(), new SimpleMeterRegistry());
        Agent agent = mock(Agent.class);
        when(agent.getName()).thenReturn("test-agent");

        AgentState state = AgentState.builder().sessionId("s1").build();
        RuntimeContext ctx = RuntimeContext.builder().sessionId("s1").agentState(state).build();

        AtomicInteger realExecutions = new AtomicInteger(0);
        ToolUseBlock call = ToolUseBlock.builder()
            .id("call-status")
            .name("run_status")
            .input(Map.of("job", "ci"))
            .build();

        // 默认清单含 *_status：同参连续 4 次（> limit=3）也必须全部放行
        for (int i = 0; i < 4; i++) {
            List<AgentEvent> events = mw.onActing(agent, ctx, new ActingInput(List.of(call)), in -> {
                realExecutions.incrementAndGet();
                return Flux.just(new ToolResultEndEvent("r", "call-status", "run_status", ToolResultState.SUCCESS));
            }).collectList().block();
            assertNotNull(events);
            assertTrue(events.stream().noneMatch(e -> e instanceof ToolResultTextDeltaEvent),
                "豁免工具不得产生任何拦截合成帧");
        }

        assertEquals(4, realExecutions.get());
    }

    @Test
    void nonExemptStatusRunStillIntercepted() {
        ToolCallLoopGuardMiddleware mw = new ToolCallLoopGuardMiddleware(
            GuardConfig.LoopGuardConfig.defaults(), new SimpleMeterRegistry());
        Agent agent = mock(Agent.class);
        when(agent.getName()).thenReturn("test-agent");

        AgentState state = AgentState.builder().sessionId("s2").build();
        RuntimeContext ctx = RuntimeContext.builder().sessionId("s2").agentState(state).build();

        AtomicInteger realExecutions = new AtomicInteger(0);
        // status_run 不匹配 *_status（'*' 不得跨过尾部锚点）：仍按普通工具拦截
        ToolUseBlock call = ToolUseBlock.builder()
            .id("call-neg")
            .name("status_run")
            .input(Map.of("job", "ci"))
            .build();

        for (int i = 0; i < 3; i++) {
            List<AgentEvent> events = mw.onActing(agent, ctx, new ActingInput(List.of(call)), in -> {
                realExecutions.incrementAndGet();
                return Flux.just(new ToolResultEndEvent("r", "call-neg", "status_run", ToolResultState.SUCCESS));
            }).collectList().block();
            assertNotNull(events);
            if (i == 2) {
                assertTrue(events.stream().anyMatch(e -> e instanceof ToolResultTextDeltaEvent td
                    && td.getDelta().contains("tool_same_args_consecutive")));
            }
        }

        assertEquals(2, realExecutions.get());
    }

    @Test
    void stripsBlockedToolOnHardStopAndStripsAllToolsOnBlockedRetry() {
        ToolCallLoopGuardMiddleware mw = new ToolCallLoopGuardMiddleware(
            GuardConfig.LoopGuardConfig.defaults(), new SimpleMeterRegistry());
        Agent agent = mock(Agent.class);
        when(agent.getName()).thenReturn("test-agent");

        AgentState state = AgentState.builder().sessionId("s-strip").build();
        RuntimeContext ctx = RuntimeContext.builder().sessionId("s-strip").agentState(state).build();

        ToolUseBlock webSearchCall = ToolUseBlock.builder()
            .id("call-ws")
            .name("web_search")
            .input(Map.of("query", "test"))
            .build();

        for (int i = 0; i < 5; i++) {
            mw.onActing(agent, ctx, new ActingInput(List.of(webSearchCall)),
                in -> Flux.just(new ToolResultEndEvent("r", "call-ws", "web_search", ToolResultState.ERROR)))
                .collectList().block();
        }

        assertTrue(ToolCallLoopGuardMiddleware.isHardStopped(ctx));

        ToolSchema wsSchema = ToolSchema.builder().name("web_search").description("search").build();
        ToolSchema rfSchema = ToolSchema.builder().name("read_file").description("read").build();
        ReasoningInput reasoningIn = new ReasoningInput(List.of(), List.of(wsSchema, rfSchema), null);

        AtomicReference<ReasoningInput> capturedLayer1 = new AtomicReference<>();
        mw.onReasoning(agent, ctx, reasoningIn, in -> {
            capturedLayer1.set(in);
            return Flux.empty();
        }).collectList().block();

        assertNotNull(capturedLayer1.get());
        assertEquals(List.of("read_file"),
            capturedLayer1.get().tools().stream().map(ToolSchema::getName).toList());

        AtomicInteger realExecs = new AtomicInteger(0);
        List<AgentEvent> retryEvents = mw.onActing(agent, ctx, new ActingInput(List.of(webSearchCall)), in -> {
            realExecs.incrementAndGet();
            return Flux.empty();
        }).collectList().block();
        assertEquals(0, realExecs.get());
        assertNotNull(retryEvents);
        assertTrue(retryEvents.stream().anyMatch(e -> e instanceof ToolResultTextDeltaEvent td
            && td.getDelta().contains("tool_blocked_retry")));

        AtomicReference<ReasoningInput> capturedLayer2 = new AtomicReference<>();
        mw.onReasoning(agent, ctx, reasoningIn, in -> {
            capturedLayer2.set(in);
            return Flux.empty();
        }).collectList().block();

        assertNotNull(capturedLayer2.get());
        assertEquals(2, capturedLayer2.get().tools().size());
        assertNotNull(capturedLayer2.get().options());
        assertTrue(capturedLayer2.get().options().getToolChoice() instanceof ToolChoice.None);
        assertTrue(ToolCallLoopGuardMiddleware.isAllToolsDisabled(ctx));
    }

    @Test
    void stripsAllToolsAfterTwoDistinctToolsHitHardStop() {
        GuardConfig.LoopGuardConfig cfg = new GuardConfig.LoopGuardConfig(
            true, "enforce", 2048, 24, 128, 16, 128, 3, 5, 1, 2, 4, 2, 0, "");
        ToolCallLoopGuardMiddleware mw = new ToolCallLoopGuardMiddleware(cfg, new SimpleMeterRegistry());
        Agent agent = mock(Agent.class);
        when(agent.getName()).thenReturn("test-agent");

        AgentState state = AgentState.builder().sessionId("s-multi").build();
        RuntimeContext ctx = RuntimeContext.builder().sessionId("s-multi").agentState(state).build();

        ToolUseBlock callA = ToolUseBlock.builder().id("a").name("tool_a").input(Map.of("q", "1")).build();
        ToolUseBlock callB = ToolUseBlock.builder().id("b").name("tool_b").input(Map.of("q", "2")).build();

        for (int i = 0; i < 2; i++) {
            mw.onActing(agent, ctx, new ActingInput(List.of(callA)),
                in -> Flux.just(new ToolResultEndEvent("r", "a", "tool_a", ToolResultState.ERROR)))
                .collectList().block();
        }
        for (int i = 0; i < 2; i++) {
            mw.onActing(agent, ctx, new ActingInput(List.of(callB)),
                in -> Flux.just(new ToolResultEndEvent("r", "b", "tool_b", ToolResultState.ERROR)))
                .collectList().block();
        }

        ToolSchema sA = ToolSchema.builder().name("tool_a").description("a").build();
        ToolSchema sB = ToolSchema.builder().name("tool_b").description("b").build();
        ToolSchema sC = ToolSchema.builder().name("tool_c").description("c").build();

        AtomicReference<ReasoningInput> captured = new AtomicReference<>();
        mw.onReasoning(agent, ctx, new ReasoningInput(List.of(), List.of(sA, sB, sC), null), in -> {
            captured.set(in);
            return Flux.empty();
        }).collectList().block();

        assertNotNull(captured.get());
        assertEquals(3, captured.get().tools().size());
        assertNotNull(captured.get().options());
        assertTrue(captured.get().options().getToolChoice() instanceof ToolChoice.None);
    }

    @Test
    void shadowModeNeverStripsToolsOnReasoning() {
        GuardConfig.LoopGuardConfig cfg = new GuardConfig.LoopGuardConfig(
            true, "shadow", 2048, 24, 128, 16, 128, 3, 5, 1, 2, 4, 2, 0, "");
        ToolCallLoopGuardMiddleware mw = new ToolCallLoopGuardMiddleware(cfg, new SimpleMeterRegistry());
        Agent agent = mock(Agent.class);
        when(agent.getName()).thenReturn("test-agent");

        AgentState state = AgentState.builder().sessionId("s-shadow").build();
        RuntimeContext ctx = RuntimeContext.builder().sessionId("s-shadow").agentState(state).build();

        ToolUseBlock call = ToolUseBlock.builder().id("a").name("web_search").input(Map.of("q", "1")).build();
        for (int i = 0; i < 4; i++) {
            mw.onActing(agent, ctx, new ActingInput(List.of(call)),
                in -> Flux.just(new ToolResultEndEvent("r", "a", "web_search", ToolResultState.ERROR)))
                .collectList().block();
        }

        assertFalse(ToolCallLoopGuardMiddleware.isHardStopped(ctx));

        ToolSchema wsSchema = ToolSchema.builder().name("web_search").description("search").build();
        AtomicReference<ReasoningInput> captured = new AtomicReference<>();
        mw.onReasoning(agent, ctx, new ReasoningInput(List.of(), List.of(wsSchema), null), in -> {
            captured.set(in);
            return Flux.empty();
        }).collectList().block();

        assertNotNull(captured.get());
        assertEquals(1, captured.get().tools().size());
    }

    @Test
    void usesToolChoiceNoneWhenLayer1WouldEmptyTools() {
        GuardConfig.LoopGuardConfig cfg = new GuardConfig.LoopGuardConfig(
            true, "enforce", 2048, 24, 128, 16, 128, 3, 5, 1, 2, 4, 2, 0, "");
        ToolCallLoopGuardMiddleware mw = new ToolCallLoopGuardMiddleware(cfg, new SimpleMeterRegistry());
        Agent agent = mock(Agent.class);
        when(agent.getName()).thenReturn("test-agent");

        AgentState state = AgentState.builder().sessionId("s-single").build();
        RuntimeContext ctx = RuntimeContext.builder().sessionId("s-single").agentState(state).build();

        ToolUseBlock call = ToolUseBlock.builder().id("c1").name("only_tool").input(Map.of("q", "1")).build();
        for (int i = 0; i < 2; i++) {
            mw.onActing(agent, ctx, new ActingInput(List.of(call)),
                in -> Flux.just(new ToolResultEndEvent("r", "c1", "only_tool", ToolResultState.ERROR)))
                .collectList().block();
        }

        ToolSchema onlySchema = ToolSchema.builder().name("only_tool").description("only").build();
        GenerateOptions baseOpts = GenerateOptions.builder().temperature(0.3).build();
        AtomicReference<ReasoningInput> captured = new AtomicReference<>();
        mw.onReasoning(agent, ctx, new ReasoningInput(List.of(), List.of(onlySchema), baseOpts), in -> {
            captured.set(in);
            return Flux.empty();
        }).collectList().block();

        assertNotNull(captured.get());
        assertEquals(1, captured.get().tools().size());
        assertNotNull(captured.get().options());
        assertTrue(captured.get().options().getToolChoice() instanceof ToolChoice.None);
        assertEquals(0.3, captured.get().options().getTemperature());
    }

    @Test
    void parallelBatchDoesNotSelfEscalateToStripAllToolsInSingleActing() {
        ToolCallLoopGuardMiddleware mw = new ToolCallLoopGuardMiddleware(
            GuardConfig.LoopGuardConfig.defaults(), new SimpleMeterRegistry());
        Agent agent = mock(Agent.class);
        when(agent.getName()).thenReturn("test-agent");

        AgentState state = AgentState.builder().sessionId("s-batch").build();
        RuntimeContext ctx = RuntimeContext.builder().sessionId("s-batch").agentState(state).build();

        List<ToolUseBlock> batch = List.of(
            ToolUseBlock.builder().id("b1").name("search_api").input(Map.of("q", "x")).build(),
            ToolUseBlock.builder().id("b2").name("search_api").input(Map.of("q", "x")).build(),
            ToolUseBlock.builder().id("b3").name("search_api").input(Map.of("q", "x")).build(),
            ToolUseBlock.builder().id("b4").name("search_api").input(Map.of("q", "x")).build(),
            ToolUseBlock.builder().id("b5").name("search_api").input(Map.of("q", "x")).build(),
            ToolUseBlock.builder().id("b6").name("search_api").input(Map.of("q", "x")).build()
        );

        mw.onActing(agent, ctx, new ActingInput(batch), in -> Flux.empty()).collectList().block();

        assertFalse(ToolCallLoopGuardMiddleware.isHardStopped(ctx));
        assertFalse(ToolCallLoopGuardMiddleware.isAllToolsDisabled(ctx));
    }

    @Test
    void interventionCountIsIsolatedPerTool() {
        ToolCallLoopGuardMiddleware mw = new ToolCallLoopGuardMiddleware(
            GuardConfig.LoopGuardConfig.defaults(), new SimpleMeterRegistry());
        Agent agent = mock(Agent.class);
        when(agent.getName()).thenReturn("test-agent");

        AgentState state = AgentState.builder().sessionId("s-iso").build();
        RuntimeContext ctx = RuntimeContext.builder().sessionId("s-iso").agentState(state).build();

        ToolUseBlock callA = ToolUseBlock.builder().id("a").name("tool_a").input(Map.of("q", "1")).build();
        for (int i = 0; i < 4; i++) {
            mw.onActing(agent, ctx, new ActingInput(List.of(callA)), in -> Flux.empty()).collectList().block();
        }
        assertFalse(ToolCallLoopGuardMiddleware.isHardStopped(ctx));

        ToolUseBlock callB = ToolUseBlock.builder().id("b").name("tool_b").input(Map.of("q", "1")).build();
        for (int i = 0; i < 3; i++) {
            mw.onActing(agent, ctx, new ActingInput(List.of(callB)), in -> Flux.empty()).collectList().block();
        }
        assertFalse(ToolCallLoopGuardMiddleware.isHardStopped(ctx));
    }
}
