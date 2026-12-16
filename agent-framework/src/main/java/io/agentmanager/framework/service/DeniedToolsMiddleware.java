package io.agentmanager.framework.service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.model.ToolSchema;
import reactor.core.publisher.Flux;

public class DeniedToolsMiddleware implements MiddlewareBase {

    private static final Logger log = LoggerFactory.getLogger(DeniedToolsMiddleware.class);

    private final Set<String> deniedTools;

    public DeniedToolsMiddleware(Collection<String> deniedTools) {
        var normalized = new LinkedHashSet<String>();
        if (deniedTools != null) {
            for (var name : deniedTools) {
                if (name != null && !name.isBlank()) {
                    normalized.add(name.trim());
                }
            }
        }
        this.deniedTools = Set.copyOf(normalized);
    }

    Set<String> deniedTools() {
        return deniedTools;
    }

    @Override
    public Flux<AgentEvent> onReasoning(Agent agent, RuntimeContext ctx, ReasoningInput input,
                                        Function<ReasoningInput, Flux<AgentEvent>> next) {
        if (input == null || deniedTools.isEmpty()) {
            return next.apply(input);
        }
        var schemas = input.tools();
        if (schemas == null || schemas.isEmpty()) {
            return next.apply(input);
        }
        List<ToolSchema> kept = new ArrayList<>(schemas.size());
        for (var schema : schemas) {
            var name = schema.getName();
            if (name == null || !deniedTools.contains(name)) {
                kept.add(schema);
            }
        }
        if (kept.size() == schemas.size()) {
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
        if (input == null || deniedTools.isEmpty()) {
            return next.apply(input);
        }
        var allCalls = input.toolCalls();
        if (allCalls == null || allCalls.isEmpty()) {
            return next.apply(input);
        }
        var denied = new ArrayList<ToolUseBlock>();
        for (var tub : allCalls) {
            var name = tub.getName();
            if (name != null && deniedTools.contains(name)) {
                denied.add(tub);
            }
        }
        if (denied.isEmpty()) {
            return next.apply(input);
        }
        log.info("[denied-tools] blocking tool calls {} configured in deniedTools (sid={})",
            denied.stream().map(ToolUseBlock::getName).toList(),
            ctx != null ? ctx.getSessionId() : null);

        return ActingDenials.deny(agent, ctx, input, ActingDenials.identitySet(denied),
            tub -> "Error: tool '" + tub.getName()
                + "' is disabled by deniedTools; the call was not executed.",
            next);
    }
}
