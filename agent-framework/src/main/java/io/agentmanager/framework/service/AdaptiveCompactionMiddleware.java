package io.agentmanager.framework.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.model.Model;
import io.agentscope.core.state.AgentState;
import io.agentscope.harness.agent.memory.MemoryFlushManager;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;
import io.agentscope.harness.agent.memory.compaction.CompactionL2Bridge;
import io.agentscope.harness.agent.memory.compaction.ConversationCompactor;
import io.agentscope.harness.agent.memory.compaction.TokenCounterUtil;
import reactor.core.publisher.Flux;

public class AdaptiveCompactionMiddleware implements MiddlewareBase {

    private static final Logger log = LoggerFactory.getLogger(AdaptiveCompactionMiddleware.class);

    private static final String METADATA_SYNTHETIC = "agentscope_synthetic";
    private static final String METADATA_CONFIRM_RESULTS = "agentscope_confirm_results";
    private static final int DEFAULT_CONTEXT_WINDOW = 128_000;
    private static final int DEFAULT_SOFT_CAP_TOKENS = 240_000;

    static final String CHINESE_SUMMARY_PROMPT = """
        <role>
        上下文精炼压缩助手
        </role>

        <instructions>
        请将下方历史对话压缩为高密度、结构化的中文工作记忆（用于替换旧上下文，避免信息丢失或重复执行已完成操作）。
        严格要求：
        1. 必须原样保留所有精确标识符、数值与硬性约束（如各类实体 ID/名称、文件路径与 URL、关键参数与格式要求、核心数据指标，以及用户已确认或明确拒绝的操作），禁止模糊概括。
        2. 只保留继续当前任务所需的事实、结论与决策，删除寒暄、重复试错日志与冗长中间过程。
        3. 仅输出压缩后的结构化摘要，不要添加多余说明。

        按以下四个小节输出（无内容写「无」）：
        ## 会话目标与核心约束
        ## 已完成进展与关键事实
        ## 关键产物与路径
        ## 待推进事项
        </instructions>

        <messages>
        {messages}
        </messages>
        """;

    public record AdaptivePlan(
        int contextWindow,
        int outputReserve,
        int systemAndToolsTokens,
        int usableHistoryTokens,
        int triggerTokens,
        int truncateArgsTriggerTokens,
        int pruneProtectTokens,
        int pruneMinimumTokens,
        int keepTokensMin,
        int keepTokensMax
    ) {}

    private final Model compactionModel;
    private volatile ConversationCompactor compactor;
    private volatile boolean hasFlushManager;
    private final SessionUserStore sessionUserStore;
    private final ModelCatalog modelCatalog;
    private final int softCapTokens;
    private final boolean flushBeforeCompact;
    private final boolean offloadBeforeCompact;
    private final String summaryPrompt;

    public AdaptiveCompactionMiddleware(Model compactionModel,
                                        SessionUserStore sessionUserStore,
                                        ModelCatalog modelCatalog,
                                        int softCapTokens,
                                        boolean offloadBeforeCompact) {
        this(compactionModel, sessionUserStore, modelCatalog, softCapTokens,
            false, offloadBeforeCompact, null);
    }

    public AdaptiveCompactionMiddleware(Model compactionModel,
                                        SessionUserStore sessionUserStore,
                                        ModelCatalog modelCatalog,
                                        int softCapTokens,
                                        boolean offloadBeforeCompact,
                                        String summaryPrompt) {
        this(compactionModel, sessionUserStore, modelCatalog, softCapTokens,
            false, offloadBeforeCompact, summaryPrompt);
    }

    public AdaptiveCompactionMiddleware(Model compactionModel,
                                        SessionUserStore sessionUserStore,
                                        ModelCatalog modelCatalog,
                                        int softCapTokens,
                                        boolean flushBeforeCompact,
                                        boolean offloadBeforeCompact,
                                        String summaryPrompt) {
        this.compactionModel = compactionModel;
        this.compactor = new ConversationCompactor(compactionModel, null);
        this.hasFlushManager = false;
        this.sessionUserStore = sessionUserStore;
        this.modelCatalog = modelCatalog;
        this.softCapTokens = softCapTokens > 0 ? softCapTokens : DEFAULT_SOFT_CAP_TOKENS;
        this.flushBeforeCompact = flushBeforeCompact;
        this.offloadBeforeCompact = offloadBeforeCompact;
        this.summaryPrompt = resolveSummaryPrompt(summaryPrompt);
    }

    public void attachFlushManager(MemoryFlushManager flushManager) {
        this.compactor = new ConversationCompactor(this.compactionModel, flushManager);
        this.hasFlushManager = flushManager != null;
    }

    static int parseSoftCapTokens(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_SOFT_CAP_TOKENS;
        }
        try {
            int parsed = Integer.parseInt(raw.trim());
            if (parsed > 0) {
                return parsed;
            }
            log.warn("[adaptive-compact] invalid soft cap tokens '{}', falling back to {}",
                raw, DEFAULT_SOFT_CAP_TOKENS);
        } catch (NumberFormatException e) {
            log.warn("[adaptive-compact] non-numeric soft cap tokens '{}', falling back to {}",
                raw, DEFAULT_SOFT_CAP_TOKENS);
        }
        return DEFAULT_SOFT_CAP_TOKENS;
    }

    static String resolveSummaryPrompt(String customPrompt) {
        if (customPrompt == null || customPrompt.isBlank()) {
            return CHINESE_SUMMARY_PROMPT;
        }
        if (!customPrompt.contains("{messages}")) {
            log.warn("[adaptive-compact] custom summary prompt missing {messages} placeholder, appending default block");
            return customPrompt.stripTrailing() + "\n\n<messages>\n{messages}\n</messages>";
        }
        return customPrompt;
    }

    @Override
    public int order() {
        return 1;
    }

    @Override
    public Flux<AgentEvent> onReasoning(Agent agent, RuntimeContext ctx, ReasoningInput input,
                                        Function<ReasoningInput, Flux<AgentEvent>> next) {
        if (input == null || agent == null) {
            return next.apply(input);
        }
        RuntimeContext safeCtx = ctx != null ? ctx : RuntimeContext.empty();
        AgentState state = RuntimeContext.resolveAgentState(safeCtx, agent);
        if (state == null || state.getContext() == null || state.getContext().isEmpty()) {
            return next.apply(input);
        }

        List<Msg> working = new ArrayList<>(state.getContext());
        int strippedChars = stripHistoricalThinkingInPlace(working);
        if (strippedChars > 0) {
            state.contextMutable().clear();
            state.contextMutable().addAll(working);
            log.info("[adaptive-compact] stripped historical ThinkingBlocks (~{} chars, sid={})",
                strippedChars, safeCtx.getSessionId());
        }

        ModelCatalog.ModelBudget budget = resolveActiveBudget(safeCtx);
        int sysAndTools = estimateSystemAndToolsTokens(input);
        AdaptivePlan plan = computePlan(budget.contextLength(), budget.maxTokens(), budget.enableThinking(),
            sysAndTools, softCapTokens);

        int realTokens = estimateCjkAwareTokens(working);
        int sdkTokens = TokenCounterUtil.calculateToken(working);
        double sdkScale = realTokens > 0
            ? Math.max(0.45, Math.min(1.0, (double) sdkTokens / realTokens))
            : 1.0;

        int sdkTrigger = Math.max(2_000, (int) Math.round(plan.triggerTokens() * sdkScale));
        int sdkTruncateTrigger = Math.max(1_000, (int) Math.round(plan.truncateArgsTriggerTokens() * sdkScale));
        int sdkPruneProtect = Math.max(2_000, (int) Math.round(plan.pruneProtectTokens() * sdkScale));
        int sdkPruneMin = Math.max(1_000, (int) Math.round(plan.pruneMinimumTokens() * sdkScale));
        int sdkKeepMin = Math.max(1_000, (int) Math.round(plan.keepTokensMin() * sdkScale));
        int sdkKeepMax = Math.max(sdkKeepMin + 500, (int) Math.round(plan.keepTokensMax() * sdkScale));
        int sdkKeepTokens = clamp((int) Math.round(sdkTokens * 0.15), sdkKeepMin, sdkKeepMax);

        ConversationCompactor activeCompactor = this.compactor;
        boolean flushReady = this.hasFlushManager;

        CompactionConfig.TruncateArgsConfig truncateArgsConfig = CompactionConfig.TruncateArgsConfig.builder()
            .triggerMessages(0)
            .triggerTokens(sdkTruncateTrigger)
            .keepMessages(8)
            .maxArgLength(1500)
            .build();
        CompactionConfig.PruneConfig pruneConfig = CompactionConfig.PruneConfig.builder()
            .protectTokens(sdkPruneProtect)
            .minimumTokens(sdkPruneMin)
            .maxOutputChars(1500)
            .build();

        CompactionConfig dynamicConfig = CompactionConfig.builder()
            .triggerMessages(0)
            .triggerTokens(sdkTrigger)
            .reserved(plan.outputReserve())
            .keepMessages(10)
            .keepTokens(sdkKeepTokens)
            .keepTokensMin(sdkKeepMin)
            .keepTokensMax(sdkKeepMax)
            .flushBeforeCompact(this.flushBeforeCompact && flushReady)
            .offloadBeforeCompact(this.offloadBeforeCompact && flushReady)
            .summaryPrompt(summaryPrompt)
            .truncateArgs(truncateArgsConfig)
            .prune(pruneConfig)
            .build();

        List<Msg> afterTruncate = CompactionL2Bridge.truncateArgs(
            activeCompactor, working, truncateArgsConfig);
        List<Msg> afterPrune = CompactionL2Bridge.pruneToolResults(
            activeCompactor, afterTruncate, pruneConfig);
        boolean l2Changed = !afterPrune.equals(working);
        List<Msg> l2Working = l2Changed ? new ArrayList<>(afterPrune) : working;
        if (l2Changed) {
            state.contextMutable().clear();
            state.contextMutable().addAll(l2Working);
            int l2RealTokens = estimateCjkAwareTokens(l2Working);
            log.info("[adaptive-compact] L2 applied (sid={}, realTokens {}->{})",
                safeCtx.getSessionId(), realTokens, l2RealTokens);
        }

        long t0 = System.currentTimeMillis();
        return activeCompactor.compactIfNeeded(safeCtx, l2Working, dynamicConfig, safeCtx.getSessionId(), null)
            .flatMapMany(opt -> {
                List<Msg> effectiveContext = l2Working;
                if (opt.isPresent()) {
                    List<Msg> compacted = opt.get();
                    int afterRealTokens = estimateCjkAwareTokens(compacted);
                    long durMs = System.currentTimeMillis() - t0;
                    log.info("[adaptive-compact] applied in {}ms (sid={}, W={}, thinking={}, triggerReal={}, "
                            + "msgs {}->{}, realTokens {}->{}, strippedThinkingChars={})",
                        durMs, safeCtx.getSessionId(), plan.contextWindow(), budget.enableThinking(),
                        plan.triggerTokens(), l2Working.size(), compacted.size(),
                        realTokens, afterRealTokens, strippedChars);
                    state.contextMutable().clear();
                    state.contextMutable().addAll(compacted);
                    effectiveContext = compacted;
                } else if (strippedChars == 0 && !l2Changed) {
                    return next.apply(input);
                }
                List<Msg> rebuilt = rebuildInputMessages(input.messages(), effectiveContext);
                return next.apply(new ReasoningInput(rebuilt, input.tools(), input.options()));
            });
    }

    static AdaptivePlan computePlan(int contextLength, int maxTokens, boolean enableThinking,
                                    int systemAndToolsTokens, int softCapTokens) {
        int w = contextLength > 0 ? contextLength : DEFAULT_CONTEXT_WINDOW;
        int reserveFloor = enableThinking ? Math.min(32_000, (int) (0.25 * w)) : Math.min(8_000, (int) (0.15 * w));
        int reserveCap = enableThinking ? (int) (0.35 * w) : (int) (0.20 * w);
        int rawReserve = Math.max(maxTokens > 0 ? maxTokens : reserveFloor, reserveFloor);
        int outputReserve = Math.max(2_000, Math.min(rawReserve, Math.max(reserveFloor, reserveCap)));
        int usable = Math.max(w - outputReserve - Math.max(0, systemAndToolsTokens), 6_000);
        int cap = softCapTokens > 0 ? softCapTokens : DEFAULT_SOFT_CAP_TOKENS;
        int trigger = Math.min((int) Math.floor(0.72 * usable), cap);
        int truncateTrigger = (int) Math.floor(0.45 * trigger);
        int pruneProtect = clamp((int) Math.floor(0.20 * trigger), 4_000, 40_000);
        int pruneMin = clamp((int) Math.floor(0.10 * trigger), 2_000, 20_000);
        int keepMax = clamp((int) Math.floor(0.15 * trigger), 4_000, 24_000);
        int keepMin = Math.min(3_000, Math.max(1_500, keepMax / 2));
        return new AdaptivePlan(w, outputReserve, systemAndToolsTokens, usable,
            trigger, truncateTrigger, pruneProtect, pruneMin, keepMin, keepMax);
    }

    static int stripHistoricalThinkingInPlace(List<Msg> messages) {
        int lastRealUserIdx = -1;
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (isRealUserMessage(messages.get(i))) {
                lastRealUserIdx = i;
                break;
            }
        }
        if (lastRealUserIdx <= 0) {
            return 0;
        }
        int strippedChars = 0;
        for (int i = 0; i < lastRealUserIdx; i++) {
            Msg m = messages.get(i);
            if (m == null || m.getRole() != MsgRole.ASSISTANT || m.getContent() == null) {
                continue;
            }
            boolean hasThinking = false;
            int removed = 0;
            for (ContentBlock b : m.getContent()) {
                if (b instanceof ThinkingBlock tb) {
                    hasThinking = true;
                    if (tb.getThinking() != null) {
                        removed += tb.getThinking().length();
                    }
                }
            }
            if (!hasThinking) {
                continue;
            }
            List<ContentBlock> kept = new ArrayList<>(m.getContent().size());
            for (ContentBlock b : m.getContent()) {
                if (!(b instanceof ThinkingBlock)) {
                    kept.add(b);
                }
            }
            if (kept.isEmpty()) {
                kept.add(TextBlock.builder().text("").build());
            }
            messages.set(i, m.withContent(kept));
            strippedChars += removed;
        }
        return strippedChars;
    }

    private static boolean isRealUserMessage(Msg m) {
        if (m == null || m.getRole() != MsgRole.USER) {
            return false;
        }
        if (ConversationCompactor.SUMMARY_MSG_NAME.equals(m.getName())) {
            return false;
        }
        Map<String, Object> meta = m.getMetadata();
        if (meta != null && (Boolean.TRUE.equals(meta.get(METADATA_SYNTHETIC))
                || meta.containsKey(METADATA_CONFIRM_RESULTS))) {
            return false;
        }
        return true;
    }

    static int estimateCjkAwareTokens(List<Msg> messages) {
        if (messages == null || messages.isEmpty()) {
            return 0;
        }
        int total = 0;
        for (Msg m : messages) {
            if (m == null || m.getContent() == null) {
                continue;
            }
            total += 6;
            for (ContentBlock b : m.getContent()) {
                if (b instanceof TextBlock tb) {
                    total += estimateStringTokens(tb.getText());
                } else if (b instanceof ThinkingBlock th) {
                    total += estimateStringTokens(th.getThinking());
                } else if (b instanceof ToolUseBlock tu) {
                    total += 12 + estimateStringTokens(tu.getName());
                    String rawContent = tu.getContent();
                    if (rawContent != null && !rawContent.isEmpty()) {
                        total += estimateStringTokens(rawContent);
                    } else if (tu.getInput() != null && !tu.getInput().isEmpty()) {
                        total += estimateStringTokens(tu.getInput().toString());
                    }
                } else if (b instanceof ToolResultBlock tr) {
                    total += 10 + estimateStringTokens(tr.getName());
                    if (tr.getOutput() != null) {
                        for (ContentBlock ob : tr.getOutput()) {
                            if (ob instanceof TextBlock otb) {
                                total += estimateStringTokens(otb.getText());
                            }
                        }
                    }
                }
            }
        }
        return total;
    }

    private static int estimateSystemAndToolsTokens(ReasoningInput input) {
        int tokens = 0;
        if (input.messages() != null) {
            for (Msg m : input.messages()) {
                if (m != null && m.getRole() == MsgRole.SYSTEM && m.getContent() != null) {
                    for (ContentBlock b : m.getContent()) {
                        if (b instanceof TextBlock tb) {
                            tokens += estimateStringTokens(tb.getText());
                        }
                    }
                }
            }
        }
        if (input.tools() != null) {
            tokens += input.tools().size() * 140;
        }
        return tokens;
    }

    static int estimateStringTokens(String s) {
        if (s == null || s.isEmpty()) {
            return 0;
        }
        int cjk = 0;
        int len = s.length();
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            if ((c >= 0x4E00 && c <= 0x9FFF) || (c >= 0x3000 && c <= 0x303F) || (c >= 0xFF00 && c <= 0xFFEF)) {
                cjk++;
            }
        }
        int nonCjk = len - cjk;
        return (int) Math.ceil(cjk * 0.75 + nonCjk * 0.27);
    }

    private ModelCatalog.ModelBudget resolveActiveBudget(RuntimeContext ctx) {
        String modelId = null;
        if (ctx != null && sessionUserStore != null) {
            String sid = ctx.getSessionId();
            String key = SessionKeyNamespace.isGatewaySessionId(sid) ? ctx.getUserId() : sid;
            if (key != null && !key.isBlank()) {
                try {
                    modelId = sessionUserStore.findModelBySession(key);
                } catch (Exception ignored) {
                }
            }
        }
        if (modelCatalog != null) {
            return modelCatalog.resolveBudget(modelId);
        }
        return new ModelCatalog.ModelBudget(DEFAULT_CONTEXT_WINDOW, 4096, true);
    }

    private static List<Msg> rebuildInputMessages(List<Msg> originalInput, List<Msg> compactedContext) {
        List<Msg> rebuilt = new ArrayList<>(compactedContext.size() + 2);
        if (originalInput != null) {
            for (Msg m : originalInput) {
                if (m != null && m.getRole() == MsgRole.SYSTEM) {
                    rebuilt.add(m);
                }
            }
        }
        rebuilt.addAll(compactedContext);
        return List.copyOf(rebuilt);
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
