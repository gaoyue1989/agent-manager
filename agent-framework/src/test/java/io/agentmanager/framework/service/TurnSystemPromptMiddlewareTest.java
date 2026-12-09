package io.agentmanager.framework.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.middleware.AgentInput;
import reactor.core.publisher.Flux;

class TurnSystemPromptMiddlewareTest {

    private final TurnSystemPromptMiddleware middleware = new TurnSystemPromptMiddleware();

    @Test
    void appendsTurnSystemPromptFromLatestUserMessage() {
        var ctx = RuntimeContext.builder().sessionId("s1").userId("u-1__designer").build();
        var userMsg = Msg.builder()
            .name("user")
            .role(MsgRole.USER)
            .textContent("hi")
            .metadata(Map.of(TurnSystemPromptMiddleware.METADATA_SYSTEM_PROMPT_KEY, "You are a UI designer."))
            .build();
        var input = new AgentInput(List.of(userMsg));

        middleware.onAgent(null, ctx, input, in -> Flux.empty()).collectList().block();
        var result = middleware.onSystemPrompt(null, ctx, "Base prompt").block();
        assertEquals("Base prompt\n\nYou are a UI designer.", result);
    }

    @Test
    void returnsTurnPromptAloneWhenBasePromptBlank() {
        var ctx = RuntimeContext.builder().sessionId("s2").userId("u-1__designer").build();
        var userMsg = Msg.builder()
            .name("user")
            .role(MsgRole.USER)
            .textContent("hi")
            .metadata(Map.of(TurnSystemPromptMiddleware.METADATA_SYSTEM_PROMPT_KEY, "Buddy persona"))
            .build();

        middleware.onAgent(null, ctx, new AgentInput(List.of(userMsg)), in -> Flux.empty()).collectList().block();
        assertEquals("Buddy persona", middleware.onSystemPrompt(null, ctx, "").block());
        assertEquals("Buddy persona", middleware.onSystemPrompt(null, ctx, null).block());
    }

    @Test
    void doesNotLeakPreviousTurnSystemPrompt() {
        var ctx = RuntimeContext.builder().sessionId("s3").userId("u-1__designer").build();
        var msg1 = Msg.builder()
            .name("user")
            .role(MsgRole.USER)
            .textContent("turn1")
            .metadata(Map.of(TurnSystemPromptMiddleware.METADATA_SYSTEM_PROMPT_KEY, "Persona A"))
            .build();
        var msg2 = Msg.builder()
            .name("user")
            .role(MsgRole.USER)
            .textContent("turn2")
            .build();

        middleware.onAgent(null, ctx, new AgentInput(List.of(msg1)), in -> Flux.empty()).collectList().block();
        assertEquals("Base\n\nPersona A", middleware.onSystemPrompt(null, ctx, "Base").block());

        middleware.onAgent(null, ctx, new AgentInput(List.of(msg1, msg2)), in -> Flux.empty()).collectList().block();
        assertEquals("Base", middleware.onSystemPrompt(null, ctx, "Base").block());
    }

    @Test
    void ignoresNullContextOrBlankPrompt() {
        assertEquals("Base", middleware.onSystemPrompt(null, null, "Base").block());
        assertNull(TurnSystemPromptMiddleware.extractTurnSystemPrompt(null));
    }
}
