package io.agentmanager.framework.service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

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
import reactor.core.publisher.Mono;

public class DeniedToolsMiddleware implements MiddlewareBase {

    private static final Logger log = LoggerFactory.getLogger(DeniedToolsMiddleware.class);
    private static final Pattern DOMAIN_KNOWLEDGE_SECTION = Pattern.compile(
        "(?m)^## Domain Knowledge\\r?\\n.*?(?=\\r?\\n## |\\z)",
        Pattern.DOTALL
    );
    private static final String DOMAIN_KNOWLEDGE_TOOL_PHRASE = "with read_file, grep, or glob";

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

    boolean requiresPromptSanitization() {
        return isReadFileDenied() || isGlobDenied() || isGrepDenied();
    }

    MiddlewareBase promptSanitizer() {
        return new MiddlewareBase() {
            @Override
            public int order() {
                return 0;
            }

            @Override
            public Mono<String> onSystemPrompt(Agent agent, RuntimeContext ctx, String currentPrompt) {
                return Mono.justOrEmpty(sanitizeSystemPrompt(currentPrompt));
            }
        };
    }

    String sanitizeSystemPrompt(String prompt) {
        if (prompt == null || prompt.isEmpty() || !requiresPromptSanitization()) {
            return prompt;
        }
        boolean readDenied = isReadFileDenied();
        boolean globDenied = isGlobDenied();
        boolean grepDenied = isGrepDenied();

        if (readDenied && globDenied && grepDenied) {
            String stripped = DOMAIN_KNOWLEDGE_SECTION.matcher(prompt).replaceAll("");
            return stripped.replaceAll("\n{3,}", "\n\n").strip();
        }

        if (!prompt.contains(DOMAIN_KNOWLEDGE_TOOL_PHRASE)) {
            return prompt;
        }
        List<String> allowed = new ArrayList<>(3);
        if (!readDenied) {
            allowed.add("read_file");
        }
        if (!grepDenied) {
            allowed.add("grep");
        }
        if (!globDenied) {
            allowed.add("glob");
        }
        String replacement = "with " + String.join(" or ", allowed);
        return prompt.replace(DOMAIN_KNOWLEDGE_TOOL_PHRASE, replacement);
    }

    private boolean isReadFileDenied() {
        return deniedTools.contains("read_file");
    }

    private boolean isGlobDenied() {
        return deniedTools.contains("glob") || deniedTools.contains("glob_files");
    }

    private boolean isGrepDenied() {
        return deniedTools.contains("grep") || deniedTools.contains("grep_files");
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
