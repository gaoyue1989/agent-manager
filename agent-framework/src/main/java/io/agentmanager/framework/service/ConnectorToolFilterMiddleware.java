package io.agentmanager.framework.service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.agentmanager.framework.connector.ConnectorSpec;
import io.agentmanager.framework.connector.ConnectorSpecs;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.model.ToolSchema;
import reactor.core.publisher.Flux;

public class ConnectorToolFilterMiddleware implements MiddlewareBase {

    private static final Logger log = LoggerFactory.getLogger(ConnectorToolFilterMiddleware.class);

    public static final String METADATA_CONNECTORS_KEY = "connectors";

    record TurnConnectorScope(Set<String> allowedPrefixes) {
    }

    private final McpToolRegistrar mcpToolRegistrar;

    public ConnectorToolFilterMiddleware(McpToolRegistrar mcpToolRegistrar) {
        this.mcpToolRegistrar = mcpToolRegistrar;
    }

    @Override
    public Flux<AgentEvent> onReasoning(Agent agent, RuntimeContext ctx, ReasoningInput input,
                                        Function<ReasoningInput, Flux<AgentEvent>> next) {
        if (ctx == null || input == null || mcpToolRegistrar == null) {
            return next.apply(input);
        }
        java.util.Set<String> prefixes = Set.of();
        try {
            var specs = turnConnectors(input.messages());
            prefixes = allowedPrefixes(specs);
        } catch (Exception e) {
            log.warn("[connector-filter] resolve per-turn connectors failed: {}", e.getMessage());
        }
        ctx.put(TurnConnectorScope.class, new TurnConnectorScope(prefixes));
        var scope = ctx.get(TurnConnectorScope.class);
        var schemas = input.tools();
        if (scope == null || schemas == null || schemas.isEmpty()) {
            return next.apply(input);
        }
        List<ToolSchema> kept = new ArrayList<>(schemas.size());
        boolean changed = false;
        for (var schema : schemas) {
            var name = schema.getName();
            if (mcpToolRegistrar.isDynamicTool(name) && !matchesPrefix(name, scope.allowedPrefixes())) {
                changed = true;
                continue;
            }
            kept.add(schema);
        }
        if (!changed) {
            return next.apply(input);
        }
        return next.apply(new ReasoningInput(input.messages(), List.copyOf(kept), input.options()));
    }

    @Override
    public Flux<AgentEvent> onAgent(Agent agent, RuntimeContext ctx, AgentInput input,
                                    Function<AgentInput, Flux<AgentEvent>> next) {
        return ActingDenials.bridge(ctx, input, next);
    }

    @Override
    public Flux<AgentEvent> onActing(Agent agent, RuntimeContext ctx, ActingInput input,
                                     Function<ActingInput, Flux<AgentEvent>> next) {
        var scope = ctx != null ? ctx.get(TurnConnectorScope.class) : null;
        var calls = input == null ? null : input.toolCalls();
        if (scope == null || calls == null || calls.isEmpty() || mcpToolRegistrar == null) {
            return next.apply(input);
        }
        var denied = new ArrayList<ToolUseBlock>();
        for (var tub : calls) {
            var name = tub.getName();
            if (name != null && mcpToolRegistrar.isDynamicTool(name)
                    && !matchesPrefix(name, scope.allowedPrefixes())) {
                denied.add(tub);
            }
        }
        if (denied.isEmpty()) {
            return next.apply(input);
        }
        log.info("[connector-filter] denying connector tools {} (sid={})",
            denied.stream().map(ToolUseBlock::getName).toList(), ctx.getSessionId());
        return ActingDenials.deny(agent, ctx, input, ActingDenials.identitySet(denied),
            tub -> "Error: connector tool '" + tub.getName()
                + "' is not enabled for this turn's connectors; the call was not executed.",
            next);
    }

    static List<ConnectorSpec> turnConnectors(List<Msg> msgs) {
        if (msgs == null) {
            return null;
        }
        for (int i = msgs.size() - 1; i >= 0; i--) {
            var msg = msgs.get(i);
            if (msg == null || msg.getRole() != MsgRole.USER) {
                continue;
            }
            var metadata = msg.getMetadata();
            if (metadata == null || !metadata.containsKey(METADATA_CONNECTORS_KEY)) {
                return null;
            }
            return ConnectorSpecs.fromMetadata(metadata.get(METADATA_CONNECTORS_KEY));
        }
        return null;
    }

    static Set<String> allowedPrefixes(Collection<ConnectorSpec> specs) {
        if (specs == null || specs.isEmpty()) {
            return Set.of();
        }
        var prefixes = new java.util.LinkedHashSet<String>();
        for (var spec : specs) {
            if (spec != null) {
                prefixes.add(spec.toolPrefix());
            }
        }
        return Set.copyOf(prefixes);
    }

    private static boolean matchesPrefix(String toolName, Set<String> prefixes) {
        for (var prefix : prefixes) {
            if (toolName.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }
}
