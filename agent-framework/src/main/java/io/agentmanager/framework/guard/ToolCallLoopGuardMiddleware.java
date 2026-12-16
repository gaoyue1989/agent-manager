package io.agentmanager.framework.guard;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import io.agentmanager.framework.config.GuardConfig;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ToolCallEndEvent;
import io.agentscope.core.event.ToolCallStartEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.ToolResultStartEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.ToolChoice;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.tool.ToolResultMessageBuilder;
import io.micrometer.core.instrument.MeterRegistry;
import reactor.core.publisher.Flux;

public class ToolCallLoopGuardMiddleware implements MiddlewareBase {

    private static final Logger log = LoggerFactory.getLogger(ToolCallLoopGuardMiddleware.class);
    private static final int MAX_HISTORY_SIZE = 12;
    private static final int STRIP_ALL_HARD_STOP_THRESHOLD = 2;

    private static final ObjectMapper CANONICAL_MAPPER = new ObjectMapper()
        .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

    private final GuardConfig.LoopGuardConfig config;
    private final MeterRegistry meterRegistry;

    public ToolCallLoopGuardMiddleware(GuardConfig.LoopGuardConfig config, MeterRegistry meterRegistry) {
        this.config = config != null ? config : GuardConfig.LoopGuardConfig.defaults();
        this.meterRegistry = meterRegistry;
    }

    public static boolean isHardStopped(RuntimeContext ctx) {
        if (ctx == null) {
            return false;
        }
        TurnToolLoopState state = ctx.get(TurnToolLoopState.class);
        return state != null && state.hasHardStop();
    }

    public static boolean isAllToolsDisabled(RuntimeContext ctx) {
        if (ctx == null) {
            return false;
        }
        TurnToolLoopState state = ctx.get(TurnToolLoopState.class);
        return state != null && state.isStripAllTools();
    }

    private static GenerateOptions withToolChoiceNone(GenerateOptions base) {
        GenerateOptions override = GenerateOptions.builder()
            .toolChoice(new ToolChoice.None())
            .build();
        return GenerateOptions.mergeOptions(override, base);
    }

    @Override
    public Flux<AgentEvent> onReasoning(
        Agent agent,
        RuntimeContext ctx,
        ReasoningInput input,
        Function<ReasoningInput, Flux<AgentEvent>> next
    ) {
        if (config.resolvedMode() != GuardConfig.GuardMode.ENFORCE
            || ctx == null
            || input == null
            || input.tools() == null
            || input.tools().isEmpty()) {
            return next.apply(input);
        }

        TurnToolLoopState turnState = ctx.get(TurnToolLoopState.class);
        if (turnState == null) {
            return next.apply(input);
        }

        if (turnState.isStripAllTools()) {
            recordMetric("all_tools", "tools_stripped");
            log.warn("[tool-loop-guard][enforce] disabling tool calling via tool_choice=none after repeated hard stops (sid={}, tools={})",
                ctx.getSessionId(), input.tools().size());
            return next.apply(new ReasoningInput(input.messages(), input.tools(), withToolChoiceNone(input.options())));
        }

        Set<String> blocked = turnState.blockedToolsSnapshot();
        if (blocked.isEmpty()) {
            return next.apply(input);
        }

        List<ToolSchema> kept = new ArrayList<>(input.tools().size());
        for (ToolSchema schema : input.tools()) {
            String name = schema != null ? schema.getName() : null;
            if (name == null || !blocked.contains(name)) {
                kept.add(schema);
            }
        }
        if (kept.size() == input.tools().size()) {
            return next.apply(input);
        }

        if (kept.isEmpty()) {
            recordMetric("all_tools", "tools_stripped");
            log.warn("[tool-loop-guard][enforce] disabling tool calling via tool_choice=none because all tools are blocked {} (sid={})",
                blocked, ctx.getSessionId());
            return next.apply(new ReasoningInput(input.messages(), input.tools(), withToolChoiceNone(input.options())));
        }

        recordMetric("blocked_tool", "tools_stripped");
        log.warn("[tool-loop-guard][enforce] stripping blocked tool schemas {} (sid={}, remaining={})",
            blocked, ctx.getSessionId(), kept.size());
        return next.apply(new ReasoningInput(input.messages(), List.copyOf(kept), input.options()));
    }

    @Override
    public Flux<AgentEvent> onActing(
        Agent agent,
        RuntimeContext ctx,
        ActingInput input,
        Function<ActingInput, Flux<AgentEvent>> next
    ) {
        GuardConfig.GuardMode mode = config.resolvedMode();
        if (mode == GuardConfig.GuardMode.OFF || input == null || input.toolCalls() == null || input.toolCalls().isEmpty()) {
            return next.apply(input);
        }

        TurnToolLoopState turnState = getOrCreateState(ctx);
        List<ToolUseBlock> allowed = new ArrayList<>(input.toolCalls().size());
        List<InterceptedCall> intercepted = new ArrayList<>();

        boolean stripAllAtBatchStart = turnState.isStripAllTools();
        Set<String> blockedAtBatchStart = turnState.blockedToolsSnapshot();
        Map<String, Boolean> batchHardStopByTool = new HashMap<>();
        Set<String> blockedRetryRecordedInBatch = new HashSet<>();

        for (ToolUseBlock tub : input.toolCalls()) {
            String toolName = tub.getName() != null ? tub.getName() : "";
            if (mode == GuardConfig.GuardMode.ENFORCE
                && (stripAllAtBatchStart || blockedAtBatchStart.contains(toolName))) {
                if (blockedRetryRecordedInBatch.add(toolName)) {
                    int interventionCount = turnState.incrementIntervention(toolName);
                    turnState.recordHardStop(toolName);
                    recordMetric("tool_blocked_retry", "tool_hard_stopped");
                    log.warn("[tool-loop-guard][enforce] intercepting blocked tool retry (sid={}, tool={}, intervention={})",
                        ctx != null ? ctx.getSessionId() : null, toolName, interventionCount);
                }
                intercepted.add(new InterceptedCall(tub, buildInterventionMessage(toolName, "tool_blocked_retry", true)));
                continue;
            }
            String fingerprint = computeFingerprint(toolName, tub);
            String loopType = turnState.evaluateAndRecord(toolName, fingerprint, config);
            if (loopType != null) {
                if (mode == GuardConfig.GuardMode.SHADOW) {
                    recordMetric(loopType, "shadow_logged");
                    log.warn("[tool-loop-guard][shadow] loop detected (sid={}, tool={}, type={})",
                        ctx != null ? ctx.getSessionId() : null, toolName, loopType);
                    allowed.add(tub);
                } else {
                    Boolean existingHardStop = batchHardStopByTool.get(toolName);
                    boolean hardStop;
                    if (existingHardStop != null) {
                        hardStop = existingHardStop;
                    } else {
                        int interventionCount = turnState.incrementIntervention(toolName);
                        hardStop = interventionCount > config.maxToolLoopInterventions();
                        batchHardStopByTool.put(toolName, hardStop);
                        if (hardStop) {
                            turnState.recordHardStop(toolName);
                        }
                        recordMetric(loopType, hardStop ? "tool_hard_stopped" : "tool_intercepted");
                        log.warn("[tool-loop-guard][enforce] intercepting tool call (sid={}, tool={}, type={}, intervention={})",
                            ctx != null ? ctx.getSessionId() : null, toolName, loopType, interventionCount);
                    }
                    intercepted.add(new InterceptedCall(tub, buildInterventionMessage(toolName, loopType, hardStop)));
                }
            } else {
                allowed.add(tub);
            }
        }

        if (intercepted.isEmpty()) {
            return observeErrors(next.apply(input), turnState);
        }

        AgentState agentState = RuntimeContext.resolveAgentState(ctx, agent);
        if (agentState == null) {
            return observeErrors(next.apply(input), turnState);
        }

        List<AgentEvent> syntheticEvents = new ArrayList<>(intercepted.size() * 5);
        for (InterceptedCall ic : intercepted) {
            emitInterception(agent, agentState, syntheticEvents, ic.tub(), ic.message());
        }

        if (allowed.isEmpty()) {
            return Flux.fromIterable(syntheticEvents);
        }
        return Flux.concat(
            Flux.fromIterable(syntheticEvents),
            observeErrors(next.apply(new ActingInput(allowed)), turnState));
    }

    private Flux<AgentEvent> observeErrors(Flux<AgentEvent> stream, TurnToolLoopState turnState) {
        return stream.doOnNext(event -> {
            if (event instanceof ToolResultEndEvent e) {
                turnState.recordOutcome(e.getToolCallName(), e.getState() == ToolResultState.ERROR);
            }
        });
    }

    private static TurnToolLoopState getOrCreateState(RuntimeContext ctx) {
        if (ctx == null) {
            return new TurnToolLoopState();
        }
        TurnToolLoopState existing = ctx.get(TurnToolLoopState.class);
        if (existing != null) {
            return existing;
        }
        TurnToolLoopState created = new TurnToolLoopState();
        ctx.put(TurnToolLoopState.class, created);
        return created;
    }

    static String computeFingerprint(String toolName, ToolUseBlock tub) {
        String argsPayload;
        try {
            if (tub.getInput() != null && !tub.getInput().isEmpty()) {
                argsPayload = CANONICAL_MAPPER.writeValueAsString(tub.getInput());
            } else {
                argsPayload = tub.getContent() != null ? tub.getContent().trim() : "";
            }
        } catch (Exception e) {
            argsPayload = tub.getContent() != null ? tub.getContent().trim() : "";
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest((toolName + ":" + argsPayload).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 12);
        } catch (Exception e) {
            return toolName + ":" + argsPayload.hashCode();
        }
    }

    private static String buildInterventionMessage(String toolName, String loopType, boolean hardStop) {
        if (hardStop) {
            return "[Guard] 工具 " + toolName + " 多次触发死循环拦截（" + loopType
                + "），已达到本轮最大纠偏次数。请立即停止重试该工具，直接基于已有上下文向用户给出当前结论或说明阻塞原因。";
        }
        return "[Guard] 检测到工具 " + toolName + " 陷入重复调用循环（" + loopType
            + "），本次调用已被拦截。请检查已有结果、更换参数或改用其他工具；若信息已足够或遇到外部阻塞，请直接向用户说明情况并结束本轮。";
    }

    private static void emitInterception(
        Agent agent,
        AgentState state,
        List<AgentEvent> syntheticEvents,
        ToolUseBlock tub,
        String errorMsg
    ) {
        String toolId = tub.getId() != null && !tub.getId().isBlank()
            ? tub.getId()
            : "guard_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String toolName = tub.getName() != null ? tub.getName() : "_loop_blocked";
        String replyId = UUID.randomUUID().toString().replace("-", "");

        syntheticEvents.add(new ToolCallStartEvent(replyId, toolId, toolName));
        syntheticEvents.add(new ToolCallEndEvent(replyId, toolId, toolName));
        syntheticEvents.add(new ToolResultStartEvent(replyId, toolId, toolName));
        syntheticEvents.add(new ToolResultTextDeltaEvent(replyId, toolId, toolName, errorMsg));
        syntheticEvents.add(new ToolResultEndEvent(replyId, toolId, toolName, ToolResultState.ERROR));

        ToolResultBlock errorResult = ToolResultBlock.builder()
            .id(toolId)
            .name(toolName)
            .output(List.of(TextBlock.builder().text(errorMsg).build()))
            .state(ToolResultState.ERROR)
            .build();

        Msg errorResultMsg = ToolResultMessageBuilder.buildToolResultMsg(errorResult, tub, agent.getName());
        state.contextMutable().add(errorResultMsg);
    }

    private void recordMetric(String type, String action) {
        if (meterRegistry != null) {
            meterRegistry.counter("agent.guard.loop", "type", type, "action", action).increment();
        }
    }

    private record InterceptedCall(ToolUseBlock tub, String message) {}

    static final class TurnToolLoopState {
        private final Deque<String> recentFingerprints = new ArrayDeque<>(MAX_HISTORY_SIZE + 1);
        private final Map<String, Integer> totalFingerprintCounts = new HashMap<>();
        private final Map<String, Integer> consecutiveErrorCounts = new HashMap<>();
        private final Set<String> blockedTools = new HashSet<>();
        private String lastFingerprint;
        private int consecutiveSameCount;
        private final Map<String, Integer> toolInterventionCounts = new HashMap<>();
        private int hardStopCount;
        private boolean stripAllTools;

        synchronized void recordHardStop(String toolName) {
            hardStopCount++;
            if (toolName != null && !toolName.isBlank()) {
                if (!blockedTools.add(toolName)) {
                    stripAllTools = true;
                }
            }
            if (hardStopCount >= STRIP_ALL_HARD_STOP_THRESHOLD) {
                stripAllTools = true;
            }
        }

        synchronized boolean isToolBlocked(String toolName) {
            return toolName != null && !toolName.isBlank() && blockedTools.contains(toolName);
        }

        synchronized boolean isStripAllTools() {
            return stripAllTools;
        }

        synchronized boolean hasHardStop() {
            return hardStopCount > 0;
        }

        synchronized Set<String> blockedToolsSnapshot() {
            return blockedTools.isEmpty() ? Set.of() : Set.copyOf(blockedTools);
        }

        synchronized String evaluateAndRecord(String toolName, String fingerprint, GuardConfig.LoopGuardConfig cfg) {
            if (fingerprint.equals(lastFingerprint)) {
                consecutiveSameCount++;
            } else {
                lastFingerprint = fingerprint;
                consecutiveSameCount = 1;
            }
            int total = totalFingerprintCounts.merge(fingerprint, 1, Integer::sum);

            if (recentFingerprints.size() >= MAX_HISTORY_SIZE) {
                recentFingerprints.pollFirst();
            }
            recentFingerprints.addLast(fingerprint);

            boolean exempt = isExemptTool(toolName, cfg.exemptTools());
            if (!exempt && consecutiveSameCount >= cfg.toolSameArgsConsecutiveLimit()) {
                return "tool_same_args_consecutive";
            }
            if (!exempt && total >= cfg.toolSameArgsTotalLimit()) {
                return "tool_same_args_total";
            }
            if (consecutiveErrorCounts.getOrDefault(toolName, 0) >= cfg.toolConsecutiveErrorLimit()) {
                consecutiveErrorCounts.remove(toolName);
                return "tool_error_loop";
            }
            if (!exempt && isPingPongCycle()) {
                return "tool_ping_pong";
            }
            return null;
        }

        synchronized void recordOutcome(String toolName, boolean isError) {
            if (toolName == null || toolName.isBlank()) {
                return;
            }
            if (isError) {
                consecutiveErrorCounts.merge(toolName, 1, Integer::sum);
            } else {
                consecutiveErrorCounts.remove(toolName);
            }
        }

        static boolean isExemptTool(String toolName, String exemptSpec) {
            if (toolName == null || toolName.isBlank() || exemptSpec == null || exemptSpec.isBlank()) {
                return false;
            }
            String lower = toolName.trim().toLowerCase(java.util.Locale.ROOT);
            for (String raw : exemptSpec.split(",")) {
                String pat = raw.trim().toLowerCase(java.util.Locale.ROOT);
                if (pat.isEmpty()) {
                    continue;
                }
                if (matchesGlob(lower, pat)) {
                    return true;
                }
            }
            return false;
        }

        private static boolean matchesGlob(String text, String pattern) {
            int t = 0, p = 0, starIdx = -1, matchIdx = 0;
            while (t < text.length()) {
                if (p < pattern.length() && (pattern.charAt(p) == '?' || pattern.charAt(p) == text.charAt(t))) {
                    t++;
                    p++;
                } else if (p < pattern.length() && pattern.charAt(p) == '*') {
                    starIdx = p++;
                    matchIdx = t;
                } else if (starIdx != -1) {
                    p = starIdx + 1;
                    t = ++matchIdx;
                } else {
                    return false;
                }
            }
            while (p < pattern.length() && pattern.charAt(p) == '*') {
                p++;
            }
            return p == pattern.length();
        }

        synchronized int incrementIntervention(String toolName) {
            String key = toolName != null ? toolName : "";
            return toolInterventionCounts.merge(key, 1, Integer::sum);
        }

        private boolean isPingPongCycle() {
            if (recentFingerprints.size() < 6) {
                return false;
            }
            List<String> list = new ArrayList<>(recentFingerprints);
            int n = list.size();
            String a = list.get(n - 6);
            String b = list.get(n - 5);
            if (a.equals(b)) {
                return false;
            }
            return a.equals(list.get(n - 4))
                && b.equals(list.get(n - 3))
                && a.equals(list.get(n - 2))
                && b.equals(list.get(n - 1));
        }
    }
}
