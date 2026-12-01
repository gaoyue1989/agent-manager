package io.agentmanager.framework.guard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import io.agentmanager.framework.config.GuardConfig;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.CustomEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.ThinkingBlockDeltaEvent;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.model.GenerateOptions;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import reactor.core.publisher.Flux;

class ModelOutputLoopGuardMiddlewareTest {

    @Test
    void retriesWithIncreasedFrequencyPenaltyWhenThinkingLoopsBeforeText() {
        GuardConfig.LoopGuardConfig cfg = GuardConfig.LoopGuardConfig.defaults();
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ModelOutputLoopGuardMiddleware mw = new ModelOutputLoopGuardMiddleware(cfg, registry);

        AtomicInteger attempts = new AtomicInteger(0);
        AtomicReference<Double> secondAttemptPenalty = new AtomicReference<>();

        ModelCallInput input = new ModelCallInput(
            List.of(),
            List.of(),
            GenerateOptions.builder().frequencyPenalty(0.1).build(),
            null
        );

        List<AgentEvent> events = mw.onModelCall(null, null, input, in -> {
            int cur = attempts.incrementAndGet();
            if (cur == 1) {
                List<AgentEvent> loopEvents = new ArrayList<>();
                for (int i = 0; i < 10; i++) {
                    loopEvents.add(new ThinkingBlockDeltaEvent("r1", "b1", "我需要重新思考这个部署方案并确认参数"));
                }
                return Flux.fromIterable(loopEvents);
            }
            secondAttemptPenalty.set(in.options().getFrequencyPenalty());
            return Flux.just(new TextBlockDeltaEvent("r2", "b2", "正常完成部署检查。"));
        }).collectList().block();

        assertEquals(2, attempts.get());
        assertNotNull(secondAttemptPenalty.get());
        assertEquals(0.4, secondAttemptPenalty.get(), 1e-6);
        assertNotNull(events);
        assertTrue(events.stream().anyMatch(e -> e instanceof TextBlockDeltaEvent td && "正常完成部署检查。".equals(td.getDelta())));
    }

    @Test
    void abortsWithCustomEventWhenTextAlreadyStreamedStartsLooping() {
        GuardConfig.LoopGuardConfig cfg = GuardConfig.LoopGuardConfig.defaults();
        ModelOutputLoopGuardMiddleware mw = new ModelOutputLoopGuardMiddleware(cfg, new SimpleMeterRegistry());

        ModelCallInput input = new ModelCallInput(List.of(), List.of(), GenerateOptions.builder().build(), null);
        List<AgentEvent> events = mw.onModelCall(null, null, input, in -> {
            List<AgentEvent> list = new ArrayList<>();
            list.add(new TextBlockDeltaEvent("r1", "b1", "先输出一段正常前缀文本。"));
            for (int i = 0; i < 12; i++) {
                list.add(new TextBlockDeltaEvent("r1", "b1", "正在持续尝试拉取远端容器镜像列表"));
            }
            return Flux.fromIterable(list);
        }).collectList().block();

        assertNotNull(events);
        assertTrue(events.stream().anyMatch(e -> e instanceof CustomEvent ce && "guard.loop.aborted".equals(ce.getName())));
        assertTrue(events.size() < 12);
    }

    @Test
    void shadowModeDoesNotCancelStream() {
        GuardConfig.LoopGuardConfig cfg = new GuardConfig.LoopGuardConfig(
            true, "shadow", 2048, 24, 128, 16, 128, 3, 5, 1, 3, 4, 3, 2);
        ModelOutputLoopGuardMiddleware mw = new ModelOutputLoopGuardMiddleware(cfg, new SimpleMeterRegistry());
        ModelCallInput input = new ModelCallInput(List.of(), List.of(), GenerateOptions.builder().build(), null);

        List<AgentEvent> events = mw.onModelCall(null, null, input, in -> {
            List<AgentEvent> list = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                list.add(new TextBlockDeltaEvent("r1", "b1", "正在持续尝试拉取远端容器镜像列表"));
            }
            return Flux.fromIterable(list);
        }).collectList().block();

        assertNotNull(events);
        assertEquals(10, events.size());
    }
}
