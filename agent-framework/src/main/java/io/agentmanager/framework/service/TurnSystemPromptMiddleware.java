package io.agentmanager.framework.service;

import java.util.List;
import java.util.function.Function;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.middleware.AgentInput;
import io.agentscope.core.middleware.MiddlewareBase;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public class TurnSystemPromptMiddleware implements MiddlewareBase {

    public static final String METADATA_SYSTEM_PROMPT_KEY = "systemPrompt";
    public static final int MAX_SYSTEM_PROMPT_LENGTH = 65536;

    record TurnSystemPrompt(String value) {
    }

    @Override
    public int order() {
        return -10;
    }

    @Override
    public Flux<AgentEvent> onAgent(Agent agent, RuntimeContext ctx, AgentInput input,
                                    Function<AgentInput, Flux<AgentEvent>> next) {
        if (ctx != null && input != null) {
            var prompt = extractTurnSystemPrompt(input.msgs());
            ctx.put(TurnSystemPrompt.class, new TurnSystemPrompt(prompt));
        }
        return next.apply(input);
    }

    @Override
    public Mono<String> onSystemPrompt(Agent agent, RuntimeContext ctx, String systemPrompt) {
        if (ctx == null) {
            return Mono.justOrEmpty(systemPrompt);
        }
        var holder = ctx.get(TurnSystemPrompt.class);
        if (holder == null || holder.value() == null || holder.value().isBlank()) {
            return Mono.justOrEmpty(systemPrompt);
        }
        var extra = holder.value().strip();
        if (systemPrompt == null || systemPrompt.isBlank()) {
            return Mono.just(extra);
        }
        return Mono.just(systemPrompt + "\n\n" + extra);
    }

    static String extractTurnSystemPrompt(List<Msg> msgs) {
        if (msgs == null) {
            return null;
        }
        for (int i = msgs.size() - 1; i >= 0; i--) {
            var msg = msgs.get(i);
            if (msg == null || msg.getRole() != MsgRole.USER) {
                continue;
            }
            var metadata = msg.getMetadata();
            if (metadata == null || !metadata.containsKey(METADATA_SYSTEM_PROMPT_KEY)) {
                return null;
            }
            var raw = metadata.get(METADATA_SYSTEM_PROMPT_KEY);
            if (raw instanceof String s && !s.isBlank()) {
                return s;
            }
            return null;
        }
        return null;
    }
}
