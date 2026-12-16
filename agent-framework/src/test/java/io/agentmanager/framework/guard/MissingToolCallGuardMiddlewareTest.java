package io.agentmanager.framework.guard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import io.agentmanager.framework.config.GuardConfig;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.ToolCallStartEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolSchema;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

class MissingToolCallGuardMiddlewareTest {

    private static GuardConfig.MissingToolGuardConfig config(String mode) {
        return new GuardConfig.MissingToolGuardConfig(
            true, mode, "https://api.siliconflow.cn/v1/systemone", "key", "Kev-4b",
            5000L, 0.75, 0.65, 0.30, 2, false, 400, 16, 14);
    }

    private static ReasoningInput sampleInput() {
        Msg userMsg = Msg.builder()
            .role(MsgRole.USER)
            .content(TextBlock.builder().text("请帮我查看 backend 服务最近的错误日志").build())
            .build();
        ToolSchema tool = ToolSchema.builder()
            .name("query_logs")
            .description("查询服务运行日志")
            .build();
        return new ReasoningInput(List.of(userMsg), List.of(tool), GenerateOptions.builder().build());
    }

    @Test
    void enforcesNudgeAndRecordsAuditAndLlmLogWhenJudgeDetectsMissingToolCall() {
        MissingToolJudgeClient judgeClient = mock(MissingToolJudgeClient.class);
        when(judgeClient.evaluate(any())).thenReturn(Mono.just(
            new MissingToolJudgeClient.JudgeResult(
                "MISSING_TOOL_CALL", 0.92, "query_logs", "promised_without_execution", 85L, "Kev-4b", false,
                Map.of("missing_tool_call", 0.92, "needs_user_clarification", 0.05))
        ));

        GuardJudgeLogStore logStore = mock(GuardJudgeLogStore.class);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        Agent agent = mock(Agent.class);
        when(agent.getName()).thenReturn("release-agent");
        RuntimeContext ctx = RuntimeContext.builder().sessionId("sid-1").build();

        MissingToolCallGuardMiddleware mw = new MissingToolCallGuardMiddleware(
            config("enforce"), judgeClient, meterRegistry, logStore, null);
        AtomicInteger reasoningRounds = new AtomicInteger(0);

        List<AgentEvent> events = mw.onReasoning(agent, ctx, sampleInput(), in -> {
            int round = reasoningRounds.incrementAndGet();
            if (round == 1) {
                return Flux.just(new TextBlockDeltaEvent("r1", "b1", "好的，我来帮你查询一下 backend 服务的错误日志。"));
            }
            return Flux.just(new ToolCallStartEvent("r2", "tc-1", "query_logs"));
        }).collectList().block();

        assertEquals(2, reasoningRounds.get());
        assertNotNull(events);
        assertTrue(events.stream().anyMatch(e -> e instanceof ToolCallStartEvent tc && "query_logs".equals(tc.getToolCallName())));

        ArgumentCaptor<GuardJudgeLogStore.GuardJudgeRecord> cap = ArgumentCaptor.forClass(GuardJudgeLogStore.GuardJudgeRecord.class);
        verify(logStore).record(cap.capture());
        assertEquals("sid-1", cap.getValue().sessionId());
        assertEquals("enforce", cap.getValue().mode());
        assertEquals("MISSING_TOOL_CALL", cap.getValue().verdict());
        assertTrue(cap.getValue().nudgeTriggered());
        assertNotNull(meterRegistry.find("agent.guard.missing_tool.judge.latency").timer());
    }

    @Test
    void enforcesRuleNudgeOnPseudoToolCallWithoutCallingJudge() {
        MissingToolCallGuardMiddleware mw = new MissingToolCallGuardMiddleware(
            config("enforce"), null, new SimpleMeterRegistry());
        Agent agent = mock(Agent.class);
        when(agent.getName()).thenReturn("release-agent");
        RuntimeContext ctx = RuntimeContext.builder().sessionId("sid-2").build();
        AtomicInteger rounds = new AtomicInteger(0);

        List<AgentEvent> events = mw.onReasoning(agent, ctx, sampleInput(), in -> {
            int round = rounds.incrementAndGet();
            if (round == 1) {
                return Flux.just(new TextBlockDeltaEvent("r1", "b1", "<tool_call>{\"name\":\"query_logs\",\"arguments\":{}}</tool_call>"));
            }
            return Flux.just(new ToolCallStartEvent("r2", "tc-1", "query_logs"));
        }).collectList().block();

        assertEquals(2, rounds.get());
        assertNotNull(events);
        assertTrue(events.stream().anyMatch(e -> e instanceof ToolCallStartEvent));
    }

    @Test
    void shadowModeDoesNotBlockStreamAndRecordsLogAsynchronously() throws Exception {
        CountDownLatch recorded = new CountDownLatch(1);
        MissingToolJudgeClient judgeClient = mock(MissingToolJudgeClient.class);
        when(judgeClient.evaluate(any())).thenReturn(
            Mono.delay(Duration.ofMillis(150))
                .map(t -> new MissingToolJudgeClient.JudgeResult(
                    "MISSING_TOOL_CALL", 0.9, "query_logs", "slow", 150L, "Kev-4b", false,
                    Map.of("missing_tool_call", 0.9)))
        );
        GuardJudgeLogStore logStore = mock(GuardJudgeLogStore.class);
        org.mockito.Mockito.doAnswer(inv -> {
            recorded.countDown();
            return null;
        }).when(logStore).record(any());

        MissingToolCallGuardMiddleware mw = new MissingToolCallGuardMiddleware(
            config("shadow"), judgeClient, new SimpleMeterRegistry(), logStore, null);
        long startMs = System.currentTimeMillis();
        List<AgentEvent> events = mw.onReasoning(null, RuntimeContext.builder().sessionId("sid-3").build(), sampleInput(), in ->
            Flux.just(new TextBlockDeltaEvent("r1", "b1", "好的，我来帮你查一下。"))
        ).collectList().block();
        long elapsedMs = System.currentTimeMillis() - startMs;

        assertNotNull(events);
        assertEquals(1, events.size());
        assertTrue(elapsedMs < 120L, "Shadow mode must not block stream; elapsed=" + elapsedMs + "ms");
        assertTrue(recorded.await(2, TimeUnit.SECONDS));
    }

    @Test
    void skipsWhenToolCallLoopGuardDisablesAllTools() {
        MissingToolJudgeClient judgeClient = mock(MissingToolJudgeClient.class);
        RuntimeContext ctx = RuntimeContext.builder().sessionId("sid-hardstop").build();
        ToolCallLoopGuardMiddleware.TurnToolLoopState loopState = new ToolCallLoopGuardMiddleware.TurnToolLoopState();
        loopState.recordHardStop("web_search");
        loopState.recordHardStop("web_search");
        ctx.put(ToolCallLoopGuardMiddleware.TurnToolLoopState.class, loopState);

        MissingToolCallGuardMiddleware mw = new MissingToolCallGuardMiddleware(
            config("enforce"), judgeClient, new SimpleMeterRegistry());
        List<AgentEvent> events = mw.onReasoning(null, ctx, sampleInput(), in ->
            Flux.just(new TextBlockDeltaEvent("r1", "b1", "无法调用搜索工具，已为您直接回答。"))
        ).collectList().block();

        assertNotNull(events);
        assertEquals(1, events.size());
        org.mockito.Mockito.verifyNoInteractions(judgeClient);
    }

    @Test
    void doesNotSkipWhenOnlySingleToolIsHardStopped() {
        MissingToolJudgeClient judgeClient = mock(MissingToolJudgeClient.class);
        when(judgeClient.evaluate(any())).thenReturn(Mono.just(
            new MissingToolJudgeClient.JudgeResult(
                "MISSING_TOOL_CALL", 0.95, "query_logs", "pseudo_tool_tag", 40L, "Kev-4b", false,
                Map.of("missing_tool_call", 0.95))
        ));
        RuntimeContext ctx = RuntimeContext.builder().sessionId("sid-single-hardstop").build();
        ToolCallLoopGuardMiddleware.TurnToolLoopState loopState = new ToolCallLoopGuardMiddleware.TurnToolLoopState();
        loopState.recordHardStop("web_search");
        ctx.put(ToolCallLoopGuardMiddleware.TurnToolLoopState.class, loopState);

        MissingToolCallGuardMiddleware mw = new MissingToolCallGuardMiddleware(
            config("enforce"), judgeClient, new SimpleMeterRegistry());
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger(0);
        mw.onReasoning(null, ctx, sampleInput(), in -> {
            if (calls.incrementAndGet() == 1) {
                return Flux.just(new TextBlockDeltaEvent("r1", "b1", "<tool_call><function=glob></tool_call>"));
            }
            return Flux.just(new TextBlockDeltaEvent("r2", "b2", "已改用其他方式回答。"));
        }).collectList().block();

        assertTrue(calls.get() >= 2);
        org.mockito.Mockito.verify(judgeClient, org.mockito.Mockito.atLeastOnce()).evaluate(any());
    }
}
