package io.agentmanager.framework.controller;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Event;
import io.agentscope.core.agent.EventType;
import io.agentscope.core.agent.StreamOptions;
import io.agentscope.core.event.AgentEndEvent;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentStartEvent;
import io.agentscope.core.event.ModelCallEndEvent;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.model.Model;
import io.agentmanager.framework.service.RequestBodyLoggingModelWrapper;
import io.agentscope.core.event.RequireUserConfirmEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.ThinkingBlockDeltaEvent;
import io.agentscope.core.event.ToolCallDeltaEvent;
import io.agentscope.core.event.ToolCallEndEvent;
import io.agentscope.core.event.ToolCallStartEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.ToolResultStartEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.Msg;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolCallState;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import reactor.core.publisher.Flux;

public final class StructuredEventBridge {

    static final int MAX_OUTPUT_SCHEMA_BYTES = 32 * 1024;
    private static final ObjectMapper JSON = new ObjectMapper();

    private StructuredEventBridge() {
    }

    static String validateOutputSchema(JsonNode schema) {
        if (schema == null || schema.isNull()) {
            return null;
        }
        if (!schema.isObject() || schema.isEmpty()) {
            return "invalid_output_schema: outputSchema must be a non-empty JSON Schema object";
        }
        int bytes = schema.toString().getBytes(StandardCharsets.UTF_8).length;
        if (bytes > MAX_OUTPUT_SCHEMA_BYTES) {
            return "output_schema_too_large: outputSchema exceeds max size " + MAX_OUTPUT_SCHEMA_BYTES + " bytes";
        }
        return null;
    }

    static StreamOptions streamOptions() {
        return StreamOptions.builder()
            .eventTypes(EventType.REASONING, EventType.TOOL_RESULT, EventType.AGENT_RESULT)
            .incremental(true)
            .includeReasoningChunk(true)
            .includeReasoningResult(true)
            .build();
    }

    // SDK 2.0.4 中这是唯一带 schema 的流式入口，且已标记 forRemoval；后续升级 SDK 时需同步替换
    @SuppressWarnings("deprecation")
    public static Flux<Event> streamStructured(HarnessAgent agent, List<Msg> messages,
                                               JsonNode outputSchema, RuntimeContext ctx) {
        return streamStructured(agent, messages, outputSchema, ctx, null);
    }

    public static Flux<Event> streamStructured(HarnessAgent agent, List<Msg> messages,
                                               JsonNode outputSchema, RuntimeContext ctx,
                                               Model activeModel) {
        if (activeModel == null) {
            return agent.stream(messages, streamOptions(), outputSchema, ctx);
        }
        return Flux.create(sink -> {
            try (var ignored = RequestBodyLoggingModelWrapper.withStructuredModel(activeModel)) {
                var sub = agent.stream(messages, streamOptions(), outputSchema, ctx)
                    .subscribe(sink::next, sink::error, sink::complete);
                sink.onDispose(sub);
            } catch (Exception e) {
                sink.error(e);
            }
        });
    }

    public static Object extractStructuredData(Msg msg) {
        if (msg == null || !msg.hasStructuredData()) {
            return null;
        }
        var meta = msg.getMetadata();
        return meta != null ? meta.get("_structured_output") : null;
    }

    public static String structuredOutputPayload(String sessionId, Object data) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("type", "structured_output");
        if (sessionId != null && !sessionId.isBlank()) {
            payload.put("session_id", sessionId);
        }
        payload.put("data", data);
        return AgentEventSseSerializer.payload(payload);
    }

    public static Flux<AgentEvent> adapt(Flux<Event> source, String sessionId, String replyId) {
        return Flux.defer(() -> {
            var emittedText = new AtomicBoolean(false);
            var emittedUsage = new AtomicBoolean(false);
            var pendingToolCalls = new LinkedHashMap<String, ToolUseBlock>();
            var textBlockId = "blk-txt-" + UUID.randomUUID().toString().substring(0, 8);
            var thinkingBlockId = "blk-thk-" + UUID.randomUUID().toString().substring(0, 8);
            var start = Flux.<AgentEvent>just(new AgentStartEvent(sessionId, replyId, "assistant"));
            var mapped = source.concatMapIterable(
                ev -> mapEvent(ev, replyId, textBlockId, thinkingBlockId, emittedText, emittedUsage, pendingToolCalls));
            var end = Flux.<AgentEvent>defer(() -> Flux.just(new AgentEndEvent(replyId)));
            return start.concatWith(mapped).concatWith(end);
        });
    }

    private static List<AgentEvent> mapEvent(Event event, String replyId, String textBlockId,
                                             String thinkingBlockId, AtomicBoolean emittedText,
                                             AtomicBoolean emittedUsage,
                                             Map<String, ToolUseBlock> pendingToolCalls) {
        if (event == null || event.getMessage() == null) {
            return List.of();
        }
        var msg = event.getMessage();
        var out = new ArrayList<AgentEvent>();
        switch (event.getType()) {
            case REASONING -> mapReasoning(event, msg, replyId, textBlockId, thinkingBlockId,
                emittedText, emittedUsage, pendingToolCalls, out);
            case TOOL_RESULT -> mapToolResult(msg, replyId, pendingToolCalls, out);
            case AGENT_RESULT -> mapAgentResult(msg, replyId, textBlockId, emittedText, emittedUsage, pendingToolCalls, out);
            default -> {
            }
        }
        return out;
    }

    private static ChatUsage extractUsage(Msg msg) {
        if (msg == null) {
            return null;
        }
        ChatUsage u = msg.getChatUsage();
        return u != null ? u : msg.getUsage();
    }

    private static void mapReasoning(Event event, Msg msg, String replyId, String textBlockId,
                                     String thinkingBlockId, AtomicBoolean emittedText,
                                     AtomicBoolean emittedUsage,
                                     Map<String, ToolUseBlock> pendingToolCalls, List<AgentEvent> out) {
        List<ContentBlock> blocks = msg.getContent();
        if (blocks == null || blocks.isEmpty()) {
            return;
        }
        if (!event.isLast()) {
            for (ContentBlock block : blocks) {
                if (block instanceof ThinkingBlock tb && tb.getThinking() != null && !tb.getThinking().isEmpty()) {
                    out.add(new ThinkingBlockDeltaEvent(replyId, thinkingBlockId, tb.getThinking()));
                } else if (block instanceof TextBlock tb && tb.getText() != null && !tb.getText().isEmpty()) {
                    emittedText.set(true);
                    out.add(new TextBlockDeltaEvent(replyId, textBlockId, tb.getText()));
                }
            }
            return;
        }
        boolean hasToolCalls = false;
        pendingToolCalls.clear();
        for (ContentBlock block : blocks) {
            if (block instanceof ToolUseBlock tb) {
                hasToolCalls = true;
                if (ReActAgent.STRUCTURED_OUTPUT_TOOL_NAME.equals(tb.getName())) {
                    continue;
                }
                String callId = tb.getId() != null && !tb.getId().isBlank()
                    ? tb.getId() : "tc-" + UUID.randomUUID().toString().substring(0, 8);
                String name = tb.getName() != null ? tb.getName() : "";
                pendingToolCalls.put(callId, tb);
                out.add(new ToolCallStartEvent(replyId, callId, name));
                String argsJson = serializeToolInput(tb);
                if (!argsJson.isEmpty()) {
                    out.add(new ToolCallDeltaEvent(replyId, callId, name, argsJson));
                }
                out.add(new ToolCallEndEvent(replyId, callId, name));
            }
        }
        if (!hasToolCalls && !emittedText.get()) {
            for (ContentBlock block : blocks) {
                if (block instanceof TextBlock tb && tb.getText() != null && !tb.getText().isEmpty()) {
                    emittedText.set(true);
                    out.add(new TextBlockDeltaEvent(replyId, textBlockId, tb.getText()));
                }
            }
        }
        ChatUsage chatUsage = extractUsage(msg);
        if (chatUsage != null) {
            emittedUsage.set(true);
            out.add(new ModelCallEndEvent(replyId, chatUsage));
        }
    }

    private static void mapToolResult(Msg msg, String replyId,
                                      Map<String, ToolUseBlock> pendingToolCalls, List<AgentEvent> out) {
        List<ContentBlock> blocks = msg.getContent();
        if (blocks == null || blocks.isEmpty()) {
            return;
        }
        for (ContentBlock block : blocks) {
            if (block instanceof ToolResultBlock tr) {
                if (ReActAgent.STRUCTURED_OUTPUT_TOOL_NAME.equals(tr.getName())) {
                    continue;
                }
                String callId = tr.getId() != null && !tr.getId().isBlank()
                    ? tr.getId() : "tr-" + UUID.randomUUID().toString().substring(0, 8);
                pendingToolCalls.remove(callId);
                String name = tr.getName() != null ? tr.getName() : "";
                out.add(new ToolResultStartEvent(replyId, callId, name));
                String resultText = extractToolResultText(tr);
                if (!resultText.isEmpty()) {
                    out.add(new ToolResultTextDeltaEvent(replyId, callId, name, resultText));
                }
                ToolResultState state = tr.getState() != null ? tr.getState() : ToolResultState.SUCCESS;
                out.add(new ToolResultEndEvent(replyId, callId, name, state));
            }
        }
    }

    private static void mapAgentResult(Msg msg, String replyId, String textBlockId,
                                       AtomicBoolean emittedText, AtomicBoolean emittedUsage,
                                       Map<String, ToolUseBlock> pendingToolCalls, List<AgentEvent> out) {
        if (!emittedUsage.get()) {
            ChatUsage chatUsage = extractUsage(msg);
            if (chatUsage != null) {
                emittedUsage.set(true);
                out.add(new ModelCallEndEvent(replyId, chatUsage));
            }
        }
        if (msg.getGenerateReason() == GenerateReason.PERMISSION_ASKING) {
            var askingTools = extractAskingToolCalls(msg, pendingToolCalls);
            if (!askingTools.isEmpty()) {
                out.add(new RequireUserConfirmEvent(replyId, askingTools));
            }
            out.add(new AgentResultEvent(msg));
            return;
        }
        if (!emittedText.get()) {
            String fallbackText = null;
            var structuredData = extractStructuredData(msg);
            if (structuredData != null) {
                fallbackText = toJsonQuiet(structuredData);
            }
            if ((fallbackText == null || fallbackText.isEmpty())
                    && msg.getTextContent() != null && !msg.getTextContent().isEmpty()) {
                fallbackText = msg.getTextContent();
            }
            if (fallbackText != null && !fallbackText.isEmpty()) {
                emittedText.set(true);
                out.add(new TextBlockDeltaEvent(replyId, textBlockId, fallbackText));
            }
        }
        out.add(new AgentResultEvent(msg));
    }

    private static List<ToolUseBlock> extractAskingToolCalls(Msg msg,
                                                             Map<String, ToolUseBlock> pendingToolCalls) {
        var fromMsg = new ArrayList<ToolUseBlock>();
        boolean hasMsgToolUse = false;
        if (msg.getContent() != null) {
            for (ContentBlock block : msg.getContent()) {
                if (block instanceof ToolUseBlock tb
                        && !ReActAgent.STRUCTURED_OUTPUT_TOOL_NAME.equals(tb.getName())) {
                    hasMsgToolUse = true;
                    if (tb.getState() == ToolCallState.ASKING) {
                        fromMsg.add(tb);
                    }
                }
            }
        }
        if (hasMsgToolUse) {
            return fromMsg;
        }
        return new ArrayList<>(pendingToolCalls.values());
    }

    private static String serializeToolInput(ToolUseBlock tb) {
        if (tb.getContent() != null && !tb.getContent().isBlank()) {
            return tb.getContent();
        }
        if (tb.getInput() != null && !tb.getInput().isEmpty()) {
            return toJsonQuiet(tb.getInput());
        }
        return "";
    }

    private static String extractToolResultText(ToolResultBlock tr) {
        if (tr.getOutput() == null || tr.getOutput().isEmpty()) {
            return "";
        }
        var sb = new StringBuilder();
        for (ContentBlock item : tr.getOutput()) {
            if (item instanceof TextBlock tb && tb.getText() != null) {
                sb.append(tb.getText());
            }
        }
        return sb.toString();
    }

    private static String toJsonQuiet(Object value) {
        if (value == null) {
            return "";
        }
        try {
            return JSON.writeValueAsString(value);
        } catch (Exception e) {
            return "";
        }
    }
}
