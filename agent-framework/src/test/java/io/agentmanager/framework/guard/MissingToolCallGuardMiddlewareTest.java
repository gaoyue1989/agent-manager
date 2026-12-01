package io.agentmanager.framework.guard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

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
    void enforcesNudgeWhenJudgeDetectsMissingToolCall() {
        GuardConfig.MissingToolGuardConfig cfg = new GuardConfig.MissingToolGuardConfig(
            true, "enforce", "mimo-v2.6-flash", 2000L, 64, 0.75, 2, false, 400, 16);
        MissingToolJudgeClient judgeClient = mock(MissingToolJudgeClient.class);
        when(judgeClient.evaluate(any())).thenReturn(Mono.just(
            new MissingToolJudgeClient.JudgeResult("MISSING_TOOL_CALL", 0.92, "query_logs", "承诺查日志但未调工具", 85L, "mimo-v2.6-flash", false)
        ));

        Agent agent = mock(Agent.class);
        when(agent.getName()).thenReturn("release-agent");
        RuntimeContext ctx = RuntimeContext.builder().sessionId("sid-1").build();

        MissingToolCallGuardMiddleware mw = new MissingToolCallGuardMiddleware(cfg, judgeClient, new SimpleMeterRegistry());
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
    }

    @Test
    void enforcesRuleNudgeOnPseudoToolCallWithoutCallingJudge() {
        GuardConfig.MissingToolGuardConfig cfg = new GuardConfig.MissingToolGuardConfig(
            true, "enforce", "mimo-v2.6-flash", 2000L, 64, 0.75, 2, false, 400, 16);
        MissingToolCallGuardMiddleware mw = new MissingToolCallGuardMiddleware(cfg, null, new SimpleMeterRegistry());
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
    void shadowModeDoesNotBlockStreamEvenWhenJudgeIsSlow() {
        GuardConfig.MissingToolGuardConfig cfg = new GuardConfig.MissingToolGuardConfig(true, "shadow", "mimo-v2.6-flash", 5000L, 128, 0.75, 2, false, 400, 16);
        MissingToolJudgeClient judgeClient = mock(MissingToolJudgeClient.class);
        when(judgeClient.evaluate(any())).thenReturn(
            Mono.delay(Duration.ofMillis(800))
                .map(t -> new MissingToolJudgeClient.JudgeResult("MISSING_TOOL_CALL", 0.9, "query_logs", "slow", 800L, "mimo-v2.6-flash", false))
        );

        MissingToolCallGuardMiddleware mw = new MissingToolCallGuardMiddleware(cfg, judgeClient, new SimpleMeterRegistry());
        long startMs = System.currentTimeMillis();
        List<AgentEvent> events = mw.onReasoning(null, RuntimeContext.builder().sessionId("sid-3").build(), sampleInput(), in ->
            Flux.just(new TextBlockDeltaEvent("r1", "b1", "好的，我来帮你查一下。"))
        ).collectList().block();
        long elapsedMs = System.currentTimeMillis() - startMs;

        assertNotNull(events);
        assertEquals(1, events.size());
        assertTrue(elapsedMs < 300L, "Shadow mode must not block stream; elapsed=" + elapsedMs + "ms");
    }

    @Test
    void judgeJsonParserHandlesFencedJsonAndInvalidJsonFailOpen() {
        MissingToolJudgeClient.JudgeResult ok = MissingToolJudgeClient.parseJudgeJson(
            "```json\n{\"verdict\":\"MISSING_TOOL_CALL\",\"confidence\":0.88,\"suggested_tool\":\"query_logs\",\"reason\":\"未调用\"}\n```",
            42L, "mimo-v2.6-flash");
        assertTrue(ok.isMissingToolCall(0.75));
        assertEquals("query_logs", ok.suggestedTool());

        MissingToolJudgeClient.JudgeResult bad = MissingToolJudgeClient.parseJudgeJson("not valid json", 10L, "mimo-v2.6-flash");
        assertTrue(bad.errorFailOpen());
        assertFalse(bad.isMissingToolCall(0.75));
    }
}
