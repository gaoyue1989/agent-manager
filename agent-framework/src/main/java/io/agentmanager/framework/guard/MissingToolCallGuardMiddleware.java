package io.agentmanager.framework.guard;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.agentmanager.framework.config.GuardConfig;
import io.agentmanager.framework.service.LLMLogger;
import io.agentmanager.framework.service.PresetAnswerMiddleware;
import io.agentmanager.framework.service.SessionKeyResolver;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.CustomEvent;
import io.agentscope.core.event.RequestStopEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.ToolCallEndEvent;
import io.agentscope.core.event.ToolCallStartEvent;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.Task;
import io.micrometer.core.instrument.MeterRegistry;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public class MissingToolCallGuardMiddleware implements MiddlewareBase {

    private static final Logger log = LoggerFactory.getLogger(MissingToolCallGuardMiddleware.class);
    private static final int MAX_CAPTURED_TEXT_CHARS = 1024;
    private static final int MAX_TOOLS_IN_PROMPT = 30;
    private static final int PENDING_TASK_SHORT_REPLY_CHARS = 200;

    private static final Pattern PSEUDO_TOOL_TAG_PATTERN = Pattern.compile(
        "<tool_call>|<function_calls>|<invoke\\s+name=",
        Pattern.CASE_INSENSITIVE
    );

    private static final Pattern PROMISE_CUE_PATTERN = Pattern.compile(
        "(我来帮你|正在查询|正在为您|让我先|接下来我将|马上执行|稍等|正在调用|先帮您查|我现在去查|我来查一下|let me check|i will run|i'll check|i'm going to|let me search|calling the tool)",
        Pattern.CASE_INSENSITIVE
    );

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private final GuardConfig.MissingToolGuardConfig config;
    private final MissingToolJudgeClient judgeClient;
    private final MeterRegistry meterRegistry;
    private final GuardJudgeLogStore guardJudgeLogStore;
    private final LLMLogger llmLogger;
    private final SessionKeyResolver sessionKeyResolver;

    public MissingToolCallGuardMiddleware(
        GuardConfig.MissingToolGuardConfig config,
        MissingToolJudgeClient judgeClient,
        MeterRegistry meterRegistry
    ) {
        this(config, judgeClient, meterRegistry, null, null, null);
    }

    public MissingToolCallGuardMiddleware(
        GuardConfig.MissingToolGuardConfig config,
        MissingToolJudgeClient judgeClient,
        MeterRegistry meterRegistry,
        GuardJudgeLogStore guardJudgeLogStore,
        LLMLogger llmLogger,
        SessionKeyResolver sessionKeyResolver
    ) {
        this.config = config != null ? config : GuardConfig.MissingToolGuardConfig.defaults();
        this.judgeClient = judgeClient;
        this.meterRegistry = meterRegistry;
        this.guardJudgeLogStore = guardJudgeLogStore;
        this.llmLogger = llmLogger;
        this.sessionKeyResolver = sessionKeyResolver;
    }

    @Override
    public Flux<AgentEvent> onReasoning(
        Agent agent,
        RuntimeContext ctx,
        ReasoningInput input,
        Function<ReasoningInput, Flux<AgentEvent>> next
    ) {
        GuardConfig.GuardMode mode = config.resolvedMode();
        if (mode == GuardConfig.GuardMode.OFF
            || input == null
            || input.tools() == null
            || input.tools().isEmpty()
            || (ctx != null && ctx.get(PresetAnswerMiddleware.PresetAnswer.class) != null)
            || ToolCallLoopGuardMiddleware.isHardStopped(ctx)) {
            return next.apply(input);
        }

        TurnNudgeState nudgeState = getOrCreateNudgeState(ctx);
        if (nudgeState.count() >= config.maxNudges()) {
            return next.apply(input);
        }

        return Flux.defer(() -> runGuardedReasoning(agent, ctx, input, next, mode, nudgeState));
    }

    private Flux<AgentEvent> runGuardedReasoning(
        Agent agent,
        RuntimeContext ctx,
        ReasoningInput input,
        Function<ReasoningInput, Flux<AgentEvent>> next,
        GuardConfig.GuardMode mode,
        TurnNudgeState nudgeState
    ) {
        AtomicBoolean hasToolCall = new AtomicBoolean(false);
        AtomicBoolean hasRequestStop = new AtomicBoolean(false);
        AtomicBoolean hasLoopAborted = new AtomicBoolean(false);
        AtomicInteger totalTextChars = new AtomicInteger(0);
        StringBuilder capturedHead = new StringBuilder(256);
        StringBuilder capturedTail = new StringBuilder(512);
        final int headLimit = 512;
        final int tailLimit = MAX_CAPTURED_TEXT_CHARS;

        Flux<AgentEvent> primaryStream = next.apply(input).doOnNext(event -> {
            if (event instanceof ToolCallStartEvent || event instanceof ToolCallEndEvent) {
                hasToolCall.set(true);
            } else if (event instanceof RequestStopEvent) {
                hasRequestStop.set(true);
            } else if (event instanceof CustomEvent ce && "guard.loop.aborted".equals(ce.getName())) {
                hasLoopAborted.set(true);
            } else if (event instanceof TextBlockDeltaEvent e) {
                String delta = e.getDelta();
                if (delta != null && !delta.isEmpty()) {
                    totalTextChars.addAndGet(delta.length());
                    int headRem = headLimit - capturedHead.length();
                    if (headRem > 0) {
                        capturedHead.append(delta.length() <= headRem ? delta : delta.substring(0, headRem));
                    }
                    capturedTail.append(delta);
                    if (capturedTail.length() > tailLimit) {
                        capturedTail.delete(0, capturedTail.length() - tailLimit);
                    }
                }
            }
        });

        if (mode == GuardConfig.GuardMode.SHADOW) {
            return primaryStream.doOnComplete(() -> {
                if (hasToolCall.get() || hasRequestStop.get() || hasLoopAborted.get() || totalTextChars.get() == 0) {
                    return;
                }
                String replyText = combineHeadAndTail(capturedHead, capturedTail, totalTextChars.get());
                triggerShadowEvaluation(agent, ctx, input, replyText, totalTextChars.get());
            });
        }

        return primaryStream.concatWith(Flux.defer(() -> {
            if (hasToolCall.get() || hasRequestStop.get() || hasLoopAborted.get() || totalTextChars.get() == 0) {
                return Flux.empty();
            }
            if (nudgeState.count() >= config.maxNudges()) {
                return Flux.empty();
            }
            String replyText = combineHeadAndTail(capturedHead, capturedTail, totalTextChars.get());
            int replyLen = totalTextChars.get();

            String ruleHit = checkDeterministicRules(agent, ctx, input, replyText, replyLen);
            if (ruleHit != null) {
                return executeNudge(agent, ctx, input, next, mode, nudgeState, replyText, ruleHit, "");
            }

            if (judgeClient == null || !shouldInvokeJudge(replyText, replyLen)) {
                return Flux.empty();
            }

            MissingToolJudgeClient.JudgeRequest judgeReq = buildJudgeRequest(input, replyText);
            return judgeClient.evaluate(judgeReq)
                .flatMapMany(result -> {
                    boolean nudgeTriggered = result.isMissingToolCall(config.minConfidence());
                    recordJudgeOutcome(ctx, "enforce", judgeReq, result, nudgeTriggered);
                    String sid = resolveSessionId(ctx);
                    if (nudgeTriggered) {
                        log.warn("[missing-tool-guard][enforce] judge detected missing tool call (sid={}, model={}, confidence={}, suggested={}, latency={}ms, reason={})",
                            sid, result.model(), result.confidence(), result.suggestedTool(), result.latencyMs(), result.reason());
                        return executeNudge(agent, ctx, input, next, mode, nudgeState, replyText, "llm_judge", result.suggestedTool());
                    }
                    log.debug("[missing-tool-guard][enforce] judge passed (sid={}, model={}, verdict={}, confidence={}, latency={}ms)",
                        sid, result.model(), result.verdict(), result.confidence(), result.latencyMs());
                    return Flux.empty();
                });
        }));
    }

    private void triggerShadowEvaluation(
        Agent agent,
        RuntimeContext ctx,
        ReasoningInput input,
        String replyText,
        int replyLen
    ) {
        String sid = resolveSessionId(ctx);
        String ruleHit = checkDeterministicRules(agent, ctx, input, replyText, replyLen);
        if (ruleHit != null) {
            recordLayerMetric(ruleHit, "shadow_hit");
            log.warn("[missing-tool-guard][shadow] rule hit (sid={}, layer={}, replyLen={})", sid, ruleHit, replyLen);
            return;
        }
        if (judgeClient == null || !shouldInvokeJudge(replyText, replyLen)) {
            return;
        }
        MissingToolJudgeClient.JudgeRequest judgeReq = buildJudgeRequest(input, replyText);
        judgeClient.evaluate(judgeReq)
            .onErrorResume(err -> Mono.empty())
            .subscribe(result -> {
                recordJudgeOutcome(ctx, "shadow", judgeReq, result, false);
                if (result.isMissingToolCall(config.minConfidence())) {
                    log.warn("[missing-tool-guard][shadow] judge hit (sid={}, model={}, confidence={}, suggested={}, latency={}ms, reason={})",
                        sid, result.model(), result.confidence(), result.suggestedTool(), result.latencyMs(), result.reason());
                } else {
                    log.debug("[missing-tool-guard][shadow] judge completed (sid={}, model={}, verdict={}, confidence={}, latency={}ms)",
                        sid, result.model(), result.verdict(), result.confidence(), result.latencyMs());
                }
            });
    }

    private Flux<AgentEvent> executeNudge(
        Agent agent,
        RuntimeContext ctx,
        ReasoningInput input,
        Function<ReasoningInput, Flux<AgentEvent>> next,
        GuardConfig.GuardMode mode,
        TurnNudgeState nudgeState,
        String replyText,
        String layer,
        String suggestedTool
    ) {
        int attempt = nudgeState.increment();
        recordLayerMetric(layer, "nudged");
        String sid = ctx != null ? ctx.getSessionId() : null;
        log.warn("[missing-tool-guard][enforce] triggering nudge re-reasoning (sid={}, layer={}, attempt={}, suggestedTool={})",
            sid, layer, attempt, suggestedTool);

        Msg assistantMsg = Msg.builder()
            .name(agent != null ? agent.getName() : "assistant")
            .role(MsgRole.ASSISTANT)
            .content(TextBlock.builder().text(replyText).build())
            .build();
        String validatedTool = validateSuggestedTool(suggestedTool, input.tools());
        Msg nudgeMsg = Msg.builder()
            .role(MsgRole.USER)
            .content(TextBlock.builder().text(buildNudgePrompt(validatedTool)).build())
            .metadata(Map.of("agentscope_synthetic", Boolean.TRUE))
            .build();

        List<Msg> updatedMessages = new ArrayList<>(input.messages() != null ? input.messages().size() + 2 : 2);
        if (input.messages() != null) {
            updatedMessages.addAll(input.messages());
        }
        updatedMessages.add(assistantMsg);
        updatedMessages.add(nudgeMsg);

        ReasoningInput nudgedInput = new ReasoningInput(updatedMessages, input.tools(), input.options());
        AtomicBoolean recovered = new AtomicBoolean(false);
        return runGuardedReasoning(agent, ctx, nudgedInput, next, mode, nudgeState)
            .doOnNext(event -> {
                if (event instanceof ToolCallStartEvent || event instanceof ToolCallEndEvent) {
                    if (recovered.compareAndSet(false, true)) {
                        recordLayerMetric(layer, "nudge_recovered");
                    }
                }
            });
    }

    static String checkDeterministicRules(
        Agent agent,
        RuntimeContext ctx,
        ReasoningInput input,
        String replyText,
        int replyLen
    ) {
        if (PSEUDO_TOOL_TAG_PATTERN.matcher(replyText).find()) {
            return "rule_pseudo_call";
        }
        if (containsPseudoToolJson(replyText, input.tools())) {
            return "rule_pseudo_call";
        }
        if (replyLen < PENDING_TASK_SHORT_REPLY_CHARS && hasInProgressTask(agent, ctx)) {
            return "rule_pending_task";
        }
        return null;
    }

    private static boolean containsPseudoToolJson(String replyText, List<ToolSchema> tools) {
        if (replyText.indexOf("\"name\"") < 0 || replyText.indexOf("\"arguments\"") < 0) {
            return false;
        }
        for (ToolSchema tool : tools) {
            if (tool != null && tool.getName() != null && replyText.contains("\"" + tool.getName() + "\"")) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasInProgressTask(Agent agent, RuntimeContext ctx) {
        if (agent == null || ctx == null) {
            return false;
        }
        AgentState state = RuntimeContext.resolveAgentState(ctx, agent);
        if (state == null || state.getTasksContext() == null || state.getTasksContext().getTasks() == null) {
            return false;
        }
        for (Task task : state.getTasksContext().getTasks()) {
            if (task != null && task.getState() == Task.State.IN_PROGRESS) {
                return true;
            }
        }
        return false;
    }

    boolean shouldInvokeJudge(String replyText, int replyLen) {
        if (config.judgeAllNoToolTurns()) {
            return true;
        }
        if (replyLen <= config.shortReplyMaxChars()) {
            return true;
        }
        int tailStart = Math.max(0, replyText.length() - 150);
        return PROMISE_CUE_PATTERN.matcher(replyText.substring(tailStart)).find();
    }

    private static MissingToolJudgeClient.JudgeRequest buildJudgeRequest(ReasoningInput input, String replyText) {
        String userGoal = "";
        List<String> executedTools = new ArrayList<>();
        if (input.messages() != null) {
            for (int i = input.messages().size() - 1; i >= 0; i--) {
                Msg msg = input.messages().get(i);
                if (msg == null) {
                    continue;
                }
                if (msg.getRole() == MsgRole.USER) {
                    if (isSyntheticOrConfirmMsg(msg)) {
                        continue;
                    }
                    String text = msg.getTextContent();
                    if (text != null && !text.isBlank()) {
                        userGoal = text;
                        break;
                    }
                }
                if (msg.getContent() != null && executedTools.size() < 5) {
                    for (ContentBlock block : msg.getContent()) {
                        if (block instanceof ToolUseBlock tub && tub.getName() != null) {
                            executedTools.add(tub.getName());
                        }
                    }
                }
            }
        }

        List<String> availableTools = new ArrayList<>();
        if (input.tools() != null) {
            int limit = Math.min(MAX_TOOLS_IN_PROMPT, input.tools().size());
            for (int i = 0; i < limit; i++) {
                ToolSchema schema = input.tools().get(i);
                if (schema == null || schema.getName() == null) {
                    continue;
                }
                String desc = schema.getDescription() != null ? schema.getDescription().replace('\n', ' ').trim() : "";
                if (desc.length() > 60) {
                    desc = desc.substring(0, 60);
                }
                availableTools.add(desc.isEmpty() ? schema.getName() : schema.getName() + ": " + desc);
            }
        }
        return new MissingToolJudgeClient.JudgeRequest(userGoal, availableTools, executedTools, replyText);
    }

    private static String combineHeadAndTail(StringBuilder head, StringBuilder tail, int totalChars) {
        if (totalChars <= tail.length()) {
            return tail.toString();
        }
        return head.toString() + "\n...\n" + tail.toString();
    }

    private static boolean isSyntheticOrConfirmMsg(Msg msg) {
        if (msg.getMetadata() != null) {
            Object syn = msg.getMetadata().get("agentscope_synthetic");
            if (Boolean.TRUE.equals(syn) || "true".equalsIgnoreCase(String.valueOf(syn))) {
                return true;
            }
            Object cr = msg.getMetadata().get("confirm_resume");
            if (Boolean.TRUE.equals(cr) || "true".equalsIgnoreCase(String.valueOf(cr))) {
                return true;
            }
        }
        return false;
    }

    public static String validateSuggestedTool(String suggestedTool, List<ToolSchema> tools) {
        if (suggestedTool == null || suggestedTool.isBlank() || tools == null) {
            return "";
        }
        String candidate = suggestedTool.trim();
        for (ToolSchema schema : tools) {
            if (schema != null && candidate.equals(schema.getName())) {
                return candidate;
            }
        }
        return "";
    }

    private static String buildNudgePrompt(String suggestedTool) {
        String toolHint = suggestedTool != null && !suggestedTool.isBlank()
            ? "（如 " + suggestedTool + "）" : "";
        return "[System Reminder] 你上一条回复描述了即将执行的操作或以纯文本输出了工具调用，但没有实际发出任何工具调用（tool_calls 为空）。"
            + "请不要只做口头说明，立即通过工具调用通道调用所需工具" + toolHint + "继续完成任务；如果确实无需调用工具，请直接给出完整最终答复。";
    }

    private static TurnNudgeState getOrCreateNudgeState(RuntimeContext ctx) {
        if (ctx == null) {
            return new TurnNudgeState();
        }
        TurnNudgeState existing = ctx.get(TurnNudgeState.class);
        if (existing != null) {
            return existing;
        }
        TurnNudgeState created = new TurnNudgeState();
        ctx.put(TurnNudgeState.class, created);
        return created;
    }

    private void recordLayerMetric(String layer, String outcome) {
        if (meterRegistry != null) {
            meterRegistry.counter("agent.guard.missing_tool", "layer", layer, "outcome", outcome).increment();
        }
    }

    private void recordJudgeOutcome(
        RuntimeContext ctx,
        String mode,
        MissingToolJudgeClient.JudgeRequest req,
        MissingToolJudgeClient.JudgeResult result,
        boolean nudgeTriggered
    ) {
        recordJudgeMetric(result);
        String sid = resolveSessionId(ctx);
        String model = result.model() != null ? result.model() : "";
        if (llmLogger != null && sid != null && !sid.isBlank()) {
            Map<String, Object> reqInfo = new LinkedHashMap<>();
            reqInfo.put("caller", "missing_tool_guard");
            reqInfo.put("mode", mode);
            reqInfo.put("model", model);
            reqInfo.put("user_goal", req.userGoal());
            reqInfo.put("assistant_reply", req.assistantReply());
            reqInfo.put("available_tools_count", req.availableTools() != null ? req.availableTools().size() : 0);

            Map<String, Object> respInfo = new LinkedHashMap<>();
            respInfo.put("verdict", result.verdict());
            respInfo.put("confidence", result.confidence());
            respInfo.put("suggested_tool", result.suggestedTool());
            respInfo.put("nudge_triggered", nudgeTriggered);
            respInfo.put("error_fail_open", result.errorFailOpen());
            respInfo.put("latency_ms", result.latencyMs());
            respInfo.put("reason", result.reason());
            respInfo.put("probs", result.probs());
            llmLogger.logCall(sid, reqInfo, respInfo);
        }
        if (guardJudgeLogStore != null) {
            guardJudgeLogStore.record(new GuardJudgeLogStore.GuardJudgeRecord(
                sid != null ? sid : "",
                "",
                mode,
                model,
                result.verdict() != null ? result.verdict() : "COMPLETED",
                result.confidence(),
                result.suggestedTool() != null ? result.suggestedTool() : "",
                nudgeTriggered,
                result.errorFailOpen(),
                (int) Math.min(Integer.MAX_VALUE, Math.max(0L, result.latencyMs())),
                toJsonQuietly(result.probs()),
                toJsonQuietly(req),
                result.reason() != null ? result.reason() : "",
                Instant.now()
            ));
        }
    }

    private String resolveSessionId(RuntimeContext ctx) {
        if (ctx == null) {
            return null;
        }
        if (sessionKeyResolver != null) {
            String resolved = sessionKeyResolver.canonicalSessionId(ctx);
            if (resolved != null && !resolved.isBlank()) {
                return resolved;
            }
        }
        return ctx.getSessionId();
    }

    private static String toJsonQuietly(Object obj) {
        if (obj == null) {
            return null;
        }
        try {
            return OBJECT_MAPPER.writeValueAsString(obj);
        } catch (Exception e) {
            return null;
        }
    }

    private void recordJudgeMetric(MissingToolJudgeClient.JudgeResult result) {
        if (meterRegistry != null) {
            String model = result.model() != null && !result.model().isBlank() ? result.model() : "unknown";
            String verdict = result.verdict() != null ? result.verdict() : "unknown";
            String outcome = result.errorFailOpen()
                ? "fail_open"
                : ("MISSING_TOOL_CALL".equalsIgnoreCase(verdict) ? "missing" : "completed");
            meterRegistry.counter(
                "agent.guard.missing_tool.judge",
                "verdict", verdict,
                "model", model
            ).increment();
            meterRegistry.timer(
                "agent.guard.missing_tool.judge.latency",
                "model", model,
                "outcome", outcome
            ).record(Math.max(0L, result.latencyMs()), TimeUnit.MILLISECONDS);
        }
    }

    static final class TurnNudgeState {
        private final AtomicInteger count = new AtomicInteger(0);

        int count() {
            return count.get();
        }

        int increment() {
            return count.incrementAndGet();
        }
    }
}
