package io.agentmanager.framework.service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import org.junit.jupiter.api.Test;

import io.agentmanager.framework.connector.ConnectorSpec;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.model.ToolSchema;
import reactor.core.publisher.Flux;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ConnectorToolFilterMiddlewareTest {

    private static final Set<String> DYNAMIC = Set.of(
        "mcp__jira__v1-2-0__search",
        "mcp__github__v1-0-1__search");

    private McpToolRegistrar registrar() {
        var registrar = mock(McpToolRegistrar.class);
        when(registrar.isDynamicTool(anyString())).thenAnswer(inv -> DYNAMIC.contains(inv.getArgument(0)));
        return registrar;
    }

    private static Msg userMsg(Object connectors) {
        var md = new LinkedHashMap<String, Object>();
        if (connectors != null) {
            md.put(ConnectorToolFilterMiddleware.METADATA_CONNECTORS_KEY, connectors);
        }
        return Msg.builder().role(MsgRole.USER).textContent("hi").metadata(md).build();
    }

    private static ToolSchema schema(String name) {
        return ToolSchema.builder().name(name).description("d").build();
    }

    private static List<String> names(List<ToolSchema> schemas) {
        return schemas.stream().map(ToolSchema::getName).toList();
    }

    @Test
    void reasoningKeepsOnlyCurrentTurnConnectorToolsAndStaticTools() {
        var passed = new AtomicReference<ReasoningInput>();
        var ctx = RuntimeContext.builder().sessionId("s1").userId("u1").build();
        var specs = List.of(new ConnectorSpec("jira", "1.2.0"));
        var schemas = List.of(schema("read_file"), schema("mcp__static__query"),
            schema("mcp__jira__v1-2-0__search"), schema("mcp__github__v1-0-1__search"));
        Function<ReasoningInput, Flux<AgentEvent>> next = input -> {
            passed.set(input);
            return Flux.empty();
        };
        new ConnectorToolFilterMiddleware(registrar())
            .onReasoning(mock(Agent.class), ctx,
                new ReasoningInput(List.of(userMsg(specs)), schemas, null), next)
            .blockLast();
        assertNotNull(passed.get());
        assertEquals(List.of("read_file", "mcp__static__query", "mcp__jira__v1-2-0__search"),
            names(passed.get().tools()));
    }

    @Test
    void missingConnectorsMetadataHidesAllDynamicTools() {
        var passed = new AtomicReference<ReasoningInput>();
        var ctx = RuntimeContext.builder().sessionId("s1").userId("u1").build();
        var schemas = List.of(schema("read_file"), schema("mcp__jira__v1-2-0__search"));
        new ConnectorToolFilterMiddleware(registrar())
            .onReasoning(mock(Agent.class), ctx,
                new ReasoningInput(List.of(userMsg(null)), schemas, null),
                input -> {
                    passed.set(input);
                    return Flux.empty();
                })
            .blockLast();
        assertEquals(List.of("read_file"), names(passed.get().tools()));
    }

    @Test
    void actingDeniesDynamicToolNotAllowedThisTurn() {
        var ctx = RuntimeContext.builder().sessionId("s1").userId("u1").build();
        var middleware = new ConnectorToolFilterMiddleware(registrar());
        var specs = List.of(new ConnectorSpec("jira", "1.2.0"));
        middleware.onReasoning(mock(Agent.class), ctx,
            new ReasoningInput(List.of(userMsg(specs)), List.of(), null), input -> Flux.empty()).blockLast();

        var agent = mock(Agent.class);
        var defaultState = mock(io.agentscope.core.state.AgentState.class);
        when(defaultState.contextMutable()).thenReturn(new java.util.ArrayList<Msg>());
        when(agent.getAgentState()).thenReturn(defaultState);
        var perCallState = mock(io.agentscope.core.state.AgentState.class);
        when(perCallState.contextMutable()).thenReturn(new java.util.ArrayList<Msg>());
        ctx.setAgentState(perCallState);

        var passed = new AtomicReference<ActingInput>();
        var events = middleware.onActing(agent, ctx, new ActingInput(List.of(
                new ToolUseBlock("t1", "mcp__jira__v1-2-0__search", Map.of()),
                new ToolUseBlock("t2", "mcp__github__v1-0-1__search", Map.of()))),
            input -> {
                passed.set(input);
                return Flux.empty();
            }).collectList().block();
        assertNotNull(passed.get());
        assertEquals(List.of("mcp__jira__v1-2-0__search"),
            passed.get().toolCalls().stream().map(ToolUseBlock::getName).toList());
        assertTrue(events != null && !events.isEmpty());
    }
}
