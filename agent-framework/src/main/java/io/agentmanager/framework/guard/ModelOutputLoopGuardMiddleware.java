package io.agentmanager.framework.guard;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.agentmanager.framework.config.GuardConfig;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.CustomEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.ThinkingBlockDeltaEvent;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.model.GenerateOptions;
import io.micrometer.core.instrument.MeterRegistry;
import reactor.core.publisher.Flux;

public class ModelOutputLoopGuardMiddleware implements MiddlewareBase {

    private static final Logger log = LoggerFactory.getLogger(ModelOutputLoopGuardMiddleware.class);
    private static final double FREQUENCY_PENALTY_STEP = 0.3;
    private static final double MAX_FREQUENCY_PENALTY = 1.0;

    private final GuardConfig.LoopGuardConfig config;
    private final MeterRegistry meterRegistry;

    public ModelOutputLoopGuardMiddleware(GuardConfig.LoopGuardConfig config, MeterRegistry meterRegistry) {
        this.config = config != null ? config : GuardConfig.LoopGuardConfig.defaults();
        this.meterRegistry = meterRegistry;
    }

    @Override
    public Flux<AgentEvent> onModelCall(
        Agent agent,
        RuntimeContext ctx,
        ModelCallInput input,
        Function<ModelCallInput, Flux<AgentEvent>> next
    ) {
        GuardConfig.GuardMode mode = config.resolvedMode();
        if (mode == GuardConfig.GuardMode.OFF) {
            return next.apply(input);
        }
        return Flux.defer(() -> executeAttempt(ctx, input, next, mode, 0));
    }

    private Flux<AgentEvent> executeAttempt(
        RuntimeContext ctx,
        ModelCallInput input,
        Function<ModelCallInput, Flux<AgentEvent>> next,
        GuardConfig.GuardMode mode,
        int attempt
    ) {
        StreamingRepetitionDetector textDetector = newDetector();
        StreamingRepetitionDetector thinkingDetector = newDetector();
        AtomicBoolean textEmitted = new AtomicBoolean(false);
        AtomicBoolean shadowLogged = new AtomicBoolean(false);
        boolean canRetryThinking = mode == GuardConfig.GuardMode.ENFORCE && attempt < config.maxRepetitionRetries();
        List<AgentEvent> bufferedThinking = new ArrayList<>();
        int[] bufferedThinkingChars = {0};
        boolean[] thinkingFlushed = {!canRetryThinking};
        String sid = ctx != null ? ctx.getSessionId() : null;
        String modelName = input != null && input.model() != null ? input.model().getModelName() : "unknown";

        Flux<AgentEvent> guarded = next.apply(input).concatMap(event -> {
            if (event instanceof ThinkingBlockDeltaEvent e) {
                StreamingRepetitionDetector.Detection hit = thinkingDetector.feed(e.getDelta());
                if (hit != null) {
                    if (mode == GuardConfig.GuardMode.SHADOW) {
                        if (shadowLogged.compareAndSet(false, true)) {
                            recordMetric("thinking_repetition", "shadow_logged");
                            log.warn("[loop-guard][shadow] thinking repetition detected (sid={}, model={}, kind={}, chars={}, snippet={})",
                                sid, modelName, hit.kind(), hit.totalChars(), hit.snippet());
                        }
                        return Flux.just(event);
                    }
                    bufferedThinking.clear();
                    return Flux.error(new RepetitionDetectedException(
                        "thinking_repetition", hit.kind(), hit.snippet(), textEmitted.get() || thinkingFlushed[0]));
                }
                if (!thinkingFlushed[0]) {
                    bufferedThinking.add(event);
                    bufferedThinkingChars[0] += e.getDelta() != null ? e.getDelta().length() : 0;
                    if (bufferedThinkingChars[0] >= config.windowChars()) {
                        thinkingFlushed[0] = true;
                        List<AgentEvent> flush = new ArrayList<>(bufferedThinking);
                        bufferedThinking.clear();
                        return Flux.fromIterable(flush);
                    }
                    return Flux.empty();
                }
                return Flux.just(event);
            }
            List<AgentEvent> prefix = null;
            if (!thinkingFlushed[0] && !bufferedThinking.isEmpty()) {
                thinkingFlushed[0] = true;
                prefix = new ArrayList<>(bufferedThinking);
                bufferedThinking.clear();
            }
            if (event instanceof TextBlockDeltaEvent e) {
                StreamingRepetitionDetector.Detection hit = textDetector.feed(e.getDelta());
                if (hit != null) {
                    if (mode == GuardConfig.GuardMode.SHADOW) {
                        if (shadowLogged.compareAndSet(false, true)) {
                            recordMetric("text_repetition", "shadow_logged");
                            log.warn("[loop-guard][shadow] text repetition detected (sid={}, model={}, kind={}, chars={}, snippet={})",
                                sid, modelName, hit.kind(), hit.totalChars(), hit.snippet());
                        }
                        textEmitted.set(true);
                        if (prefix != null) {
                            prefix.add(event);
                            return Flux.fromIterable(prefix);
                        }
                        return Flux.just(event);
                    }
                    return Flux.error(new RepetitionDetectedException("text_repetition", hit.kind(), hit.snippet(), textEmitted.get()));
                }
                textEmitted.set(true);
            }
            if (prefix != null) {
                prefix.add(event);
                return Flux.fromIterable(prefix);
            }
            return Flux.just(event);
        }).concatWith(Flux.defer(() -> {
            if (!thinkingFlushed[0] && !bufferedThinking.isEmpty()) {
                thinkingFlushed[0] = true;
                List<AgentEvent> flush = new ArrayList<>(bufferedThinking);
                bufferedThinking.clear();
                return Flux.fromIterable(flush);
            }
            return Flux.empty();
        }));

        return guarded.onErrorResume(RepetitionDetectedException.class, ex -> {
            if (!ex.textAlreadyEmitted() && attempt < config.maxRepetitionRetries()) {
                recordMetric(ex.loopType(), "cancelled_and_retried");
                log.warn("[loop-guard][enforce] cancelling and retrying model call (sid={}, model={}, attempt={}, type={}, kind={}, snippet={})",
                    sid, modelName, attempt + 1, ex.loopType(), ex.kind(), ex.snippet());
                ModelCallInput adjusted = withIncreasedPenalty(input);
                return executeAttempt(ctx, adjusted, next, mode, attempt + 1);
            }
            recordMetric(ex.loopType(), "aborted");
            log.warn("[loop-guard][enforce] aborting repetitive stream (sid={}, model={}, attempt={}, type={}, textEmitted={}, snippet={})",
                sid, modelName, attempt, ex.loopType(), ex.textAlreadyEmitted(), ex.snippet());
            if (ex.textAlreadyEmitted()) {
                return Flux.just(new CustomEvent(
                    "guard.loop.aborted",
                    Map.of(
                        "type", ex.loopType(),
                        "kind", ex.kind(),
                        "snippet", ex.snippet()
                    )));
            }
            return Flux.error(ex);
        });
    }

    private StreamingRepetitionDetector newDetector() {
        return new StreamingRepetitionDetector(
            config.windowChars(),
            config.checkIntervalChars(),
            config.minWindowChars(),
            config.minSubstringLen(),
            config.maxSubstringLen(),
            config.substringRepeatThreshold(),
            config.sentenceRepeatThreshold()
        );
    }

    private ModelCallInput withIncreasedPenalty(ModelCallInput input) {
        if (input == null) {
            return null;
        }
        GenerateOptions base = input.options();
        double currentPenalty = base != null && base.getFrequencyPenalty() != null
            ? base.getFrequencyPenalty() : 0.0;
        double nextPenalty = Math.min(MAX_FREQUENCY_PENALTY, currentPenalty + FREQUENCY_PENALTY_STEP);
        GenerateOptions override = GenerateOptions.builder()
            .frequencyPenalty(nextPenalty)
            .build();
        GenerateOptions merged = base != null ? GenerateOptions.mergeOptions(override, base) : override;
        return new ModelCallInput(input.messages(), input.tools(), merged, input.model());
    }

    private void recordMetric(String type, String action) {
        if (meterRegistry != null) {
            meterRegistry.counter("agent.guard.loop", "type", type, "action", action).increment();
        }
    }

    public static final class RepetitionDetectedException extends RuntimeException {
        private final String loopType;
        private final String kind;
        private final String snippet;
        private final boolean textAlreadyEmitted;

        public RepetitionDetectedException(String loopType, String kind, String snippet, boolean textAlreadyEmitted) {
            super("Model repetition detected (" + loopType + "/" + kind + ")");
            this.loopType = loopType;
            this.kind = kind;
            this.snippet = snippet != null ? snippet : "";
            this.textAlreadyEmitted = textAlreadyEmitted;
        }

        public String loopType() {
            return loopType;
        }

        public String kind() {
            return kind;
        }

        public String snippet() {
            return snippet;
        }

        public boolean textAlreadyEmitted() {
            return textAlreadyEmitted;
        }
    }
}
