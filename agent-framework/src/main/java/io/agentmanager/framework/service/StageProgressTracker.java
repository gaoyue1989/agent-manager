package io.agentmanager.framework.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

import io.agentmanager.framework.controller.AgentEventSseSerializer;
import io.agentscope.core.event.AgentEndEvent;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ModelCallEndEvent;
import io.agentscope.core.event.ModelCallStartEvent;
import io.agentscope.core.event.RequireUserConfirmEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.TextBlockEndEvent;
import io.agentscope.core.event.ToolCallStartEvent;

public final class StageProgressTracker {

    private static final int MAX_TAG_CONTENT_LEN = StageProgressParser.MAX_TAG_CONTENT_LEN;

    private final String sessionId;
    private final String replyId;
    private final TurnToolSummaryTracker.Emitter emitter;
    private final UnaryOperator<String> nameNormalizer;
    private final Consumer<TextBlockDeltaEvent> textFlushEmitter;

    private final StringBuilder pending = new StringBuilder();
    private final StringBuilder tagBuffer = new StringBuilder();
    private final StringBuilder linePrefix = new StringBuilder();
    private final List<String> stages = new ArrayList<>();
    private final List<String> iterTools = new ArrayList<>();

    private String activeTag;
    private String activeOpenLiteral;
    private boolean stripLeadingNewlines;
    private boolean stageEmittedInIter;
    private boolean summaryEmitted;
    private boolean awaitingConfirm;
    private boolean stopped;
    private boolean inFence;
    private char fenceChar;
    private int fenceLen;
    private boolean atLineStart = true;
    private int detailsDepth;
    private String lastTextReplyId;
    private String lastTextBlockId;

    public StageProgressTracker(String sessionId, String replyId,
                                TurnToolSummaryTracker.Emitter emitter,
                                UnaryOperator<String> nameNormalizer) {
        this(sessionId, replyId, emitter, nameNormalizer, null);
    }

    public StageProgressTracker(String sessionId, String replyId,
                                TurnToolSummaryTracker.Emitter emitter,
                                UnaryOperator<String> nameNormalizer,
                                Consumer<TextBlockDeltaEvent> textFlushEmitter) {
        this.sessionId = sessionId;
        this.replyId = replyId;
        this.emitter = emitter;
        this.nameNormalizer = nameNormalizer != null ? nameNormalizer : UnaryOperator.identity();
        this.textFlushEmitter = textFlushEmitter;
    }

    public void markStopped() {
        this.stopped = true;
    }

    public AgentEvent process(AgentEvent event) {
        if (event == null || AgentEventSseSerializer.isRemoteForwarded(event)) {
            return event;
        }
        if (event instanceof RequireUserConfirmEvent) {
            awaitingConfirm = true;
            return event;
        }
        if (event instanceof io.agentscope.core.event.AgentResultEvent res
                && res.getResult() != null
                && res.getResult().getGenerateReason() == io.agentscope.core.message.GenerateReason.INTERRUPTED) {
            stopped = true;
            return event;
        }
        if (event instanceof ModelCallStartEvent) {
            flushPendingAsText();
            stageEmittedInIter = false;
            iterTools.clear();
            return event;
        }
        if (event instanceof ToolCallStartEvent tc) {
            if (tc.getToolCallName() != null && !tc.getToolCallName().isBlank()) {
                iterTools.add(nameNormalizer.apply(tc.getToolCallName()));
            }
            return event;
        }
        if (event instanceof TextBlockDeltaEvent delta) {
            if (isDirectReturn(delta)) {
                return event;
            }
            lastTextReplyId = delta.getReplyId();
            lastTextBlockId = delta.getBlockId();
            String raw = delta.getDelta();
            if (raw == null || raw.isEmpty()) {
                return event;
            }
            String visible = consumeText(raw);
            if (visible.isEmpty()) {
                return null;
            }
            if (visible.equals(raw)) {
                return event;
            }
            return new TextBlockDeltaEvent(
                delta.getId(), delta.getCreatedAt(), delta.getReplyId(), delta.getBlockId(), visible);
        }
        if (event instanceof TextBlockEndEvent) {
            flushPendingAsText();
            return event;
        }
        if (event instanceof ModelCallEndEvent) {
            flushPendingAsText();
            if (!iterTools.isEmpty() && !stageEmittedInIter) {
                String fallback = StageProgressParser.fallbackStageForTools(iterTools);
                emitStage(fallback);
            }
            iterTools.clear();
            return event;
        }
        if (event instanceof AgentEndEvent) {
            flushPendingAsText();
            if (!summaryEmitted && !stages.isEmpty() && !awaitingConfirm && !stopped) {
                emitSummary(StageProgressParser.fallbackTurnSummary(stages));
            }
            return event;
        }
        return event;
    }

    public List<String> stages() {
        return List.copyOf(stages);
    }

    private String consumeText(String chunk) {
        StringBuilder out = new StringBuilder();
        int i = 0;
        while (i < chunk.length()) {
            char ch = chunk.charAt(i++);
            if (activeTag == null) {
                trackFenceChar(ch);
                if (inFence) {
                    if (!pending.isEmpty()) {
                        appendVisible(out, pending.toString());
                        pending.setLength(0);
                    }
                    appendVisible(out, String.valueOf(ch));
                    continue;
                }
                pending.append(ch);
                String p = pending.toString();
                String pLower = p.toLowerCase(Locale.ROOT);
                if (endsWithDetailsOpen(pLower)) {
                    detailsDepth++;
                    appendVisible(out, p);
                    pending.setLength(0);
                } else if (pLower.endsWith("</details>")) {
                    if (detailsDepth > 0) {
                        detailsDepth--;
                    }
                    appendVisible(out, p);
                    pending.setLength(0);
                } else if (pLower.endsWith(StageProgressParser.STAGE_OPEN)) {
                    int openLen = StageProgressParser.STAGE_OPEN.length();
                    appendVisible(out, p.substring(0, p.length() - openLen));
                    activeOpenLiteral = p.substring(p.length() - openLen);
                    pending.setLength(0);
                    activeTag = "stage";
                    tagBuffer.setLength(0);
                } else if (detailsDepth == 0 && pLower.endsWith(StageProgressParser.SUMMARY_OPEN)) {
                    int openLen = StageProgressParser.SUMMARY_OPEN.length();
                    appendVisible(out, p.substring(0, p.length() - openLen));
                    activeOpenLiteral = p.substring(p.length() - openLen);
                    pending.setLength(0);
                    activeTag = "summary";
                    tagBuffer.setLength(0);
                } else {
                    int keep = trailingPrefixLength(pLower);
                    if (p.length() > keep) {
                        appendVisible(out, p.substring(0, p.length() - keep));
                        pending.delete(0, p.length() - keep);
                    }
                }
            } else {
                tagBuffer.append(ch);
                String closeTag = "stage".equals(activeTag)
                    ? StageProgressParser.STAGE_CLOSE
                    : StageProgressParser.SUMMARY_CLOSE;
                String content = tagBuffer.toString();
                String contentLower = content.toLowerCase(Locale.ROOT);
                if (contentLower.endsWith(closeTag)) {
                    String inner = content.substring(0, content.length() - closeTag.length());
                    if (inner.length() <= MAX_TAG_CONTENT_LEN) {
                        if ("stage".equals(activeTag)) {
                            emitStage(inner);
                        } else {
                            emitSummary(inner);
                        }
                        stripLeadingNewlines = true;
                    } else {
                        String openTag = activeOpenLiteral != null
                            ? activeOpenLiteral
                            : ("stage".equals(activeTag) ? StageProgressParser.STAGE_OPEN : StageProgressParser.SUMMARY_OPEN);
                        appendVisible(out, openTag + content);
                    }
                    activeTag = null;
                    activeOpenLiteral = null;
                    tagBuffer.setLength(0);
                } else if (tagBuffer.length() >= MAX_TAG_CONTENT_LEN + closeTag.length()) {
                    String openTag = activeOpenLiteral != null
                        ? activeOpenLiteral
                        : ("stage".equals(activeTag) ? StageProgressParser.STAGE_OPEN : StageProgressParser.SUMMARY_OPEN);
                    appendVisible(out, openTag + content);
                    activeTag = null;
                    activeOpenLiteral = null;
                    tagBuffer.setLength(0);
                }
            }
        }
        return out.toString();
    }

    private void trackFenceChar(char ch) {
        if (ch == '\n') {
            String line = linePrefix.toString().stripLeading();
            if (line.length() >= 3 && (line.charAt(0) == '`' || line.charAt(0) == '~')) {
                char fc = line.charAt(0);
                int run = 0;
                while (run < line.length() && line.charAt(run) == fc) {
                    run++;
                }
                if (run >= 3) {
                    if (!inFence) {
                        inFence = true;
                        fenceChar = fc;
                        fenceLen = run;
                    } else if (fc == fenceChar && run >= fenceLen) {
                        inFence = false;
                        fenceChar = 0;
                        fenceLen = 0;
                    }
                }
            }
            linePrefix.setLength(0);
            atLineStart = true;
            return;
        }
        if (atLineStart || linePrefix.length() < 16) {
            linePrefix.append(ch);
            if (ch != ' ' && ch != '	') {
                atLineStart = false;
            }
        }
    }

    private static boolean endsWithDetailsOpen(String pLower) {
        int lt = pLower.lastIndexOf('<');
        if (lt < 0 || !pLower.endsWith(">")) {
            return false;
        }
        String tag = pLower.substring(lt);
        if (!tag.startsWith("<details")) {
            return false;
        }
        return tag.length() == 9 || Character.isWhitespace(tag.charAt(8));
    }

    private void appendVisible(StringBuilder out, String text) {
        if (text == null || text.isEmpty()) {
            return;
        }
        if (stripLeadingNewlines) {
            int idx = 0;
            while (idx < text.length() && (text.charAt(idx) == '\r' || text.charAt(idx) == '\n')) {
                idx++;
            }
            if (idx == text.length()) {
                return;
            }
            stripLeadingNewlines = false;
            out.append(text, idx, text.length());
            return;
        }
        out.append(text);
    }

    private void flushPendingAsText() {
        StringBuilder out = new StringBuilder();
        if (activeTag != null) {
            String openTag = activeOpenLiteral != null
                ? activeOpenLiteral
                : ("stage".equals(activeTag) ? StageProgressParser.STAGE_OPEN : StageProgressParser.SUMMARY_OPEN);
            appendVisible(out, openTag + tagBuffer);
            activeTag = null;
            activeOpenLiteral = null;
            tagBuffer.setLength(0);
        }
        if (!pending.isEmpty()) {
            appendVisible(out, pending.toString());
            pending.setLength(0);
        }
        if (!out.isEmpty()) {
            String flushed = out.toString();
            if (textFlushEmitter != null) {
                textFlushEmitter.accept(new TextBlockDeltaEvent(
                    null, null,
                    lastTextReplyId != null ? lastTextReplyId : replyId,
                    lastTextBlockId,
                    flushed));
                return;
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("type", "TEXT_BLOCK_DELTA");
            payload.put("session_id", sessionId);
            payload.put("delta", flushed);
            if (lastTextReplyId != null) {
                payload.put("replyId", lastTextReplyId);
            }
            if (lastTextBlockId != null) {
                payload.put("blockId", lastTextBlockId);
            }
            emitter.emit("TEXT_BLOCK_DELTA", AgentEventSseSerializer.payload(payload));
        }
    }

    private void emitStage(String rawText) {
        String normalized = StageProgressParser.normalizeLine(rawText);
        if (normalized.isEmpty()) {
            return;
        }
        stageEmittedInIter = true;
        if (!stages.isEmpty() && stages.get(stages.size() - 1).equals(normalized)) {
            return;
        }
        stages.add(normalized);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", "stage_progress");
        payload.put("stageIndex", stages.size());
        payload.put("text", normalized);
        emitter.emit("stage_progress", AgentEventSseSerializer.payload(payload));
    }

    private void emitSummary(String rawSummary) {
        String normalized = StageProgressParser.normalizeLine(rawSummary);
        if (normalized.isEmpty()) {
            return;
        }
        summaryEmitted = true;
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", "turn_progress_summary");
        payload.put("summary", normalized);
        payload.put("stageCount", stages.size());
        emitter.emit("turn_progress_summary", AgentEventSseSerializer.payload(payload));
    }

    private static int trailingPrefixLength(String pLower) {
        int lt = pLower.lastIndexOf('<');
        if (lt >= 0 && pLower.indexOf('>', lt) < 0) {
            String tail = pLower.substring(lt);
            if (tail.length() <= 256 && tail.startsWith("<details")
                    && tail.length() > 8 && Character.isWhitespace(tail.charAt(8))) {
                return tail.length();
            }
        }
        int maxCheck = Math.min(pLower.length(), 10);
        for (int len = maxCheck; len >= 1; len--) {
            String suffix = pLower.substring(pLower.length() - len);
            if (StageProgressParser.STAGE_OPEN.startsWith(suffix)
                    || StageProgressParser.SUMMARY_OPEN.startsWith(suffix)
                    || "<details".startsWith(suffix)
                    || "</details>".startsWith(suffix)) {
                return len;
            }
        }
        return 0;
    }

    private static boolean isDirectReturn(TextBlockDeltaEvent delta) {
        try {
            if (delta.getMetadata() == null) {
                return false;
            }
            if (Boolean.TRUE.equals(delta.getMetadata().get("direct_return"))) {
                return true;
            }
            Object reason = delta.getMetadata().get(AgentEvent.METADATA_GENERATE_REASON);
            return io.agentscope.core.message.GenerateReason.TOOL_RETURN_DIRECT.name().equals(String.valueOf(reason));
        } catch (Exception ignored) {
            return false;
        }
    }
}
