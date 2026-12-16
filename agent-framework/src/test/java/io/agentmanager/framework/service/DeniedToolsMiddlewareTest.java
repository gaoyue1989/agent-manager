package io.agentmanager.framework.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import org.junit.jupiter.api.Test;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.model.ToolSchema;
import reactor.core.publisher.Flux;

class DeniedToolsMiddlewareTest {

    private static ToolSchema schema(String name) {
        return ToolSchema.builder().name(name).description("d").build();
    }

    private static List<String> names(List<ToolSchema> schemas) {
        return schemas == null ? List.of() : schemas.stream().map(ToolSchema::getName).toList();
    }

    @Test
    void onReasoningShouldStripDeniedToolSchemas() {
        var mw = new DeniedToolsMiddleware(Set.of("load_skill_through_path", "mcp__db__drop"));
        var input = new ReasoningInput(
            List.of(Msg.builder().role(MsgRole.USER).textContent("hi").build()),
            List.of(
                schema("read_file"),
                schema("load_skill_through_path"),
                schema("mcp__db__query"),
                schema("mcp__db__drop")),
            null);
        var passed = new AtomicReference<ReasoningInput>();
        var ctx = RuntimeContext.builder().sessionId("s1").userId("u1").build();

        mw.onReasoning(mock(Agent.class), ctx, input, in -> {
            passed.set(in);
            return Flux.empty();
        }).blockLast();

        assertEquals(List.of("read_file", "mcp__db__query"), names(passed.get().tools()));
    }

    @Test
    void onReasoningShouldPassThroughOriginalInputWhenNoMatch() {
        var mw = new DeniedToolsMiddleware(Set.of("load_skill_through_path"));
        var input = new ReasoningInput(
            List.of(Msg.builder().role(MsgRole.USER).textContent("hi").build()),
            List.of(schema("read_file"), schema("mcp__db__query")),
            null);
        var passed = new AtomicReference<ReasoningInput>();
        var ctx = RuntimeContext.builder().sessionId("s1").userId("u1").build();

        mw.onReasoning(mock(Agent.class), ctx, input, in -> {
            passed.set(in);
            return Flux.empty();
        }).blockLast();

        assertSame(input, passed.get());
    }

    @Test
    void onActingShouldDenyBlockedToolCallsAndAllowOthers() {
        var mw = new DeniedToolsMiddleware(Set.of("load_skill_through_path"));
        var blocked = ToolUseBlock.builder()
            .id("tc-1")
            .name("load_skill_through_path")
            .input(Map.of("path", "skills/demo/SKILL.md"))
            .build();
        var allowed = ToolUseBlock.builder()
            .id("tc-2")
            .name("read_file")
            .input(Map.of("path", "a.txt"))
            .build();
        var input = new ActingInput(List.of(blocked, allowed));
        var forwarded = new ArrayList<String>();
        var ctx = RuntimeContext.builder().sessionId("s1").userId("u1").build();
        var perCall = new ArrayList<Msg>();
        var state = mock(io.agentscope.core.state.AgentState.class);
        org.mockito.Mockito.when(state.contextMutable()).thenReturn(perCall);
        ctx.setAgentState(state);
        Function<ActingInput, Flux<AgentEvent>> next = in -> {
            in.toolCalls().forEach(t -> forwarded.add(t.getName()));
            return Flux.empty();
        };

        var events = mw.onActing(mock(Agent.class), ctx, input, next).collectList().block();
        assertEquals(1, perCall.size());

        assertEquals(List.of("read_file"), forwarded);
        var deniedEvents = events.stream()
            .filter(ToolResultEndEvent.class::isInstance)
            .map(ToolResultEndEvent.class::cast)
            .toList();
        assertEquals(1, deniedEvents.size());
        assertEquals("load_skill_through_path", deniedEvents.get(0).getToolCallName());
        assertEquals("tc-1", deniedEvents.get(0).getToolCallId());
        assertEquals(ToolResultState.DENIED, deniedEvents.get(0).getState());
    }

    @Test
    void emptyDeniedToolsShouldPassThrough() {
        var mw = new DeniedToolsMiddleware(List.of());
        var input = new ReasoningInput(
            List.of(Msg.builder().role(MsgRole.USER).textContent("hi").build()),
            List.of(schema("load_skill_through_path")),
            null);
        var passed = new AtomicReference<ReasoningInput>();
        var ctx = RuntimeContext.builder().sessionId("s1").userId("u1").build();

        mw.onReasoning(mock(Agent.class), ctx, input, in -> {
            passed.set(in);
            return Flux.empty();
        }).blockLast();

        assertSame(input, passed.get());
    }

    @Test
    void promptSanitizerShouldRemoveDomainKnowledgeWhenAllFileReadSearchToolsDenied() {
        var mw = new DeniedToolsMiddleware(List.of("read_file", "glob_files", "grep_files"));
        assertTrue(mw.requiresPromptSanitization());
        var sanitizer = mw.promptSanitizer();
        assertEquals(0, sanitizer.order());

        String prompt = "## AgentStateStore Context\nWorkspace: /workspace\n\n"
            + "## Domain Knowledge\n"
            + "The workspace `knowledge/` tree holds many detailed reference documents.\n"
            + "For content not inlined here, open only the paths you need with read_file, grep, or glob (prefer targeted reads over loading entire trees into the reply).\n\n"
            + "## Workspace Files (Injected)\nLoaded context.";

        String sanitized = sanitizer.onSystemPrompt(null, null, prompt).block();
        assertNotNull(sanitized);
        assertFalse(sanitized.contains("## Domain Knowledge"));
        assertFalse(sanitized.contains("read_file, grep, or glob"));
        assertTrue(sanitized.contains("## AgentStateStore Context"));
        assertTrue(sanitized.contains("## Workspace Files (Injected)"));
    }

    @Test
    void promptSanitizerShouldTrimOnlyDeniedToolsFromDomainKnowledgePhrase() {
        var mw = new DeniedToolsMiddleware(List.of("glob_files", "grep_files"));
        assertTrue(mw.requiresPromptSanitization());

        String prompt = "## Domain Knowledge\n"
            + "For content not inlined here, open only the paths you need with read_file, grep, or glob (prefer targeted reads).";

        String sanitized = mw.promptSanitizer().onSystemPrompt(null, null, prompt).block();
        assertNotNull(sanitized);
        assertTrue(sanitized.contains("with read_file (prefer targeted reads)."));
        assertFalse(sanitized.contains("grep"));
        assertFalse(sanitized.contains("glob"));
    }

    @Test
    void promptSanitizerNotRequiredWhenFileSearchToolsAllowed() {
        var mw = new DeniedToolsMiddleware(List.of("web_search", "load_skill_through_path"));
        assertFalse(mw.requiresPromptSanitization());
    }
}
