package io.agentmanager.framework.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Event;
import io.agentscope.core.agent.EventType;
import io.agentscope.core.event.AgentEventType;
import io.agentscope.core.event.RequireUserConfirmEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.ToolCallStartEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolCallState;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import reactor.core.publisher.Flux;

class StructuredEventBridgeTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void validateOutputSchemaAcceptsValidObjectAndRejectsInvalidOrOversized() throws Exception {
        assertNull(StructuredEventBridge.validateOutputSchema(null));
        assertNull(StructuredEventBridge.validateOutputSchema(JSON.readTree("{\"type\":\"object\"}")));

        assertNotNull(StructuredEventBridge.validateOutputSchema(JSON.readTree("{}")));
        assertNotNull(StructuredEventBridge.validateOutputSchema(JSON.readTree("[]")));
        assertNotNull(StructuredEventBridge.validateOutputSchema(JSON.readTree("\"str\"")));

        var oversized = JSON.createObjectNode();
        oversized.put("type", "object");
        oversized.put("pad", "x".repeat(StructuredEventBridge.MAX_OUTPUT_SCHEMA_BYTES + 1));
        var err = StructuredEventBridge.validateOutputSchema(oversized);
        assertNotNull(err);
        assertTrue(err.startsWith("output_schema_too_large:"));
    }

    @Test
    void adaptFiltersSyntheticStructuredToolAndEmitsFallbackJsonText() {
        var realCallMsg = Msg.builder()
            .role(MsgRole.ASSISTANT)
            .content(List.of(
                new ToolUseBlock("tc-1", "get_weather", Map.of("city", "上海")),
                new ToolUseBlock("tc-syn", ReActAgent.STRUCTURED_OUTPUT_TOOL_NAME, Map.of("city", "上海"))))
            .build();
        var toolResultMsg = Msg.builder()
            .role(MsgRole.TOOL)
            .content(List.of(
                new ToolResultBlock("tc-1", "get_weather", List.of(TextBlock.builder().text("18C").build()),
                    null, ToolResultState.SUCCESS),
                new ToolResultBlock("tc-syn", ReActAgent.STRUCTURED_OUTPUT_TOOL_NAME,
                    List.of(TextBlock.builder().text("ok").build()), null, ToolResultState.SUCCESS)))
            .build();
        var finalMsg = Msg.builder()
            .role(MsgRole.ASSISTANT)
            .content(List.of(TextBlock.builder().text("{\"city\":\"上海\"}").build()))
            .metadata(Map.of("_structured_output", Map.of("city", "上海", "temp", 18)))
            .build();

        var events = StructuredEventBridge.adapt(Flux.just(
            new Event(EventType.REASONING, realCallMsg, true),
            new Event(EventType.TOOL_RESULT, toolResultMsg, true),
            new Event(EventType.AGENT_RESULT, finalMsg, true)
        ), "sid-1", "rid-1").collectList().block();

        assertNotNull(events);
        assertEquals(AgentEventType.AGENT_START, events.get(0).getType());
        assertEquals(AgentEventType.AGENT_END, events.get(events.size() - 1).getType());

        var toolStarts = events.stream()
            .filter(e -> e instanceof ToolCallStartEvent)
            .map(e -> ((ToolCallStartEvent) e).getToolCallName())
            .toList();
        assertEquals(List.of("get_weather"), toolStarts);

        var toolResultEnds = events.stream()
            .filter(e -> e instanceof ToolResultEndEvent)
            .map(e -> ((ToolResultEndEvent) e).getToolCallName())
            .toList();
        assertEquals(List.of("get_weather"), toolResultEnds);

        var texts = events.stream()
            .filter(e -> e instanceof TextBlockDeltaEvent)
            .map(e -> ((TextBlockDeltaEvent) e).getDelta())
            .toList();
        assertEquals(1, texts.size());
        assertTrue(texts.get(0).contains("\"city\":\"上海\""));
    }

    @Test
    void adaptEmitsRequireUserConfirmOnlyForAskingToolsInMixedBatch() {
        var allowedCall = new ToolUseBlock("tc-ok", "read_info", Map.of("id", "1"))
            .withState(ToolCallState.ALLOWED);
        var askingCall = new ToolUseBlock("tc-ask", "delete_record", Map.of("id", "2"))
            .withState(ToolCallState.ASKING);
        var pendingDeniedCall = new ToolUseBlock("tc-denied", "drop_table", Map.of("id", "3"))
            .withState(ToolCallState.PENDING);
        var syntheticCall = new ToolUseBlock("tc-syn", ReActAgent.STRUCTURED_OUTPUT_TOOL_NAME, Map.of("ok", true))
            .withState(ToolCallState.ASKING);

        var reasoningMsg = Msg.builder()
            .role(MsgRole.ASSISTANT)
            .content(List.of(allowedCall, askingCall, pendingDeniedCall, syntheticCall))
            .build();
        var askResult = Msg.builder()
            .role(MsgRole.ASSISTANT)
            .content(List.of(allowedCall, askingCall, pendingDeniedCall, syntheticCall))
            .generateReason(GenerateReason.PERMISSION_ASKING)
            .build();

        var events = StructuredEventBridge.adapt(Flux.just(
            new Event(EventType.REASONING, reasoningMsg, true),
            new Event(EventType.AGENT_RESULT, askResult, true)
        ), "sid-ask", "rid-ask").collectList().block();

        assertNotNull(events);
        var confirmEvents = events.stream()
            .filter(e -> e instanceof RequireUserConfirmEvent)
            .map(e -> (RequireUserConfirmEvent) e)
            .toList();
        assertEquals(1, confirmEvents.size());
        assertEquals(1, confirmEvents.get(0).getToolCalls().size());
        assertEquals("delete_record", confirmEvents.get(0).getToolCalls().get(0).getName());
        assertEquals("tc-ask", confirmEvents.get(0).getToolCalls().get(0).getId());
        assertTrue(events.stream().noneMatch(e -> e instanceof TextBlockDeltaEvent));
        assertEquals(AgentEventType.AGENT_END, events.get(events.size() - 1).getType());
    }

    @Test
    void bridgesChatUsageIntoModelCallEndEvent() {
        var usage = io.agentscope.core.model.ChatUsage.builder()
            .inputTokens(100)
            .outputTokens(20)
            .build();
        var msg = io.agentscope.core.message.Msg.builder()
            .role(io.agentscope.core.message.MsgRole.ASSISTANT)
            .textContent("ok")
            .usage(usage)
            .build();
        var reasoning = new io.agentscope.core.agent.Event(
            io.agentscope.core.agent.EventType.REASONING, msg, true);
        var events = StructuredEventBridge.adapt(reactor.core.publisher.Flux.just(reasoning), "s1", "r1")
            .collectList()
            .block();
        assertNotNull(events);
        var modelEnds = events.stream()
            .filter(e -> e instanceof io.agentscope.core.event.ModelCallEndEvent)
            .map(e -> (io.agentscope.core.event.ModelCallEndEvent) e)
            .toList();
        assertEquals(1, modelEnds.size());
        assertEquals(100, modelEnds.get(0).getUsage().getInputTokens());
        assertEquals(20, modelEnds.get(0).getUsage().getOutputTokens());
    }

    @Test
    void structuredModelScopePropagatesAcrossBoundedElasticThreadHop() throws Exception {
        var defaultModel = org.mockito.Mockito.mock(io.agentscope.core.model.Model.class);
        org.mockito.Mockito.when(defaultModel.supportsNativeStructuredOutput()).thenReturn(true);
        org.mockito.Mockito.when(defaultModel.supportsNativeStructuredOutputWithTools()).thenReturn(true);

        var sessionModel = org.mockito.Mockito.mock(io.agentscope.core.model.Model.class);
        org.mockito.Mockito.when(sessionModel.supportsNativeStructuredOutput()).thenReturn(false);
        org.mockito.Mockito.when(sessionModel.supportsNativeStructuredOutputWithTools()).thenReturn(false);

        var wrapper = new io.agentmanager.framework.service.RequestBodyLoggingModelWrapper(
                defaultModel, () -> defaultModel);

        Boolean nativeOnElastic;
        try (var ignored = io.agentmanager.framework.service.RequestBodyLoggingModelWrapper.withStructuredModel(sessionModel)) {
            nativeOnElastic = reactor.core.publisher.Mono.fromCallable(wrapper::supportsNativeStructuredOutput)
                    .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic())
                    .block();
        }
        assertEquals(Boolean.FALSE, nativeOnElastic);
        assertEquals(true, wrapper.supportsNativeStructuredOutput());
    }
}
