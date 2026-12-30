package io.agentmanager.framework.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import org.junit.jupiter.api.Test;

import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.model.transport.HttpTransportException;
import io.agentscope.extensions.model.openai.exception.OpenAIException;
import reactor.core.publisher.Flux;

class RetryBeforeFirstChunkModelWrapperTest {

    private static OpenAIException streamingClosedException() {
        HttpTransportException transport = new HttpTransportException(
            "SSE/NDJSON stream failed: java.io.IOException: closed",
            new IOException("closed"));
        return new OpenAIException("HTTP transport error during streaming: " + transport.getMessage(), transport);
    }

    private static ChatResponse textChunk(String text) {
        return ChatResponse.builder()
            .content(List.of(TextBlock.builder().text(text).build()))
            .build();
    }

    private static ChatResponse thinkingChunk(String thinking) {
        return ChatResponse.builder()
            .content(List.of(ThinkingBlock.builder().thinking(thinking).build()))
            .build();
    }

    private static ChatResponse toolUseChunk() {
        return ChatResponse.builder()
            .content(List.of(ToolUseBlock.builder().id("call_1").name("search").input(Map.of("q", "test")).build()))
            .build();
    }

    private static Model stubModel(String name, Function<Integer, Flux<ChatResponse>> handler, AtomicInteger calls) {
        return new Model() {
            @Override
            public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                return Flux.defer(() -> handler.apply(calls.incrementAndGet()));
            }

            @Override
            public String getModelName() {
                return name;
            }
        };
    }

    @Test
    void shouldRetryOpenAiStreamingIoExceptionWithNullStatusCodeBeforeFirstChunk() {
        AtomicInteger calls = new AtomicInteger();
        Model delegate = stubModel("primary", attempt -> {
            if (attempt <= 2) {
                return Flux.error(streamingClosedException());
            }
            return Flux.just(textChunk("hello"), textChunk(" world"));
        }, calls);

        Model wrapped = new RetryBeforeFirstChunkModelWrapper(
            delegate, 3, Duration.ofMillis(1), Duration.ofMillis(5));

        List<ChatResponse> result = wrapped.stream(List.of(), List.of(), null).collectList().block();
        assertEquals(3, calls.get());
        assertEquals(2, result.size());
    }

    @Test
    void shouldNotRetryAfterSubstantiveTextChunkEmitted() {
        AtomicInteger calls = new AtomicInteger();
        Model delegate = stubModel("primary",
            attempt -> Flux.concat(Flux.just(textChunk("partial")), Flux.error(streamingClosedException())),
            calls);

        Model wrapped = new RetryBeforeFirstChunkModelWrapper(
            delegate, 3, Duration.ofMillis(1), Duration.ofMillis(5));

        OpenAIException thrown = assertThrows(OpenAIException.class,
            () -> wrapped.stream(List.of(), List.of(), null).collectList().block());
        assertEquals(1, calls.get());
        assertTrue(thrown.getMessage().contains("IOException: closed"));
    }

    @Test
    void shouldNotRetryAfterThinkingOrToolUseChunkEmitted() {
        AtomicInteger thinkingCalls = new AtomicInteger();
        Model thinkingModel = new RetryBeforeFirstChunkModelWrapper(
            stubModel("m1", a -> Flux.concat(Flux.just(thinkingChunk("step 1")), Flux.error(streamingClosedException())), thinkingCalls),
            3, Duration.ofMillis(1), Duration.ofMillis(5));
        assertThrows(OpenAIException.class, () -> thinkingModel.stream(List.of(), List.of(), null).collectList().block());
        assertEquals(1, thinkingCalls.get());

        AtomicInteger toolCalls = new AtomicInteger();
        Model toolModel = new RetryBeforeFirstChunkModelWrapper(
            stubModel("m2", a -> Flux.concat(Flux.just(toolUseChunk()), Flux.error(streamingClosedException())), toolCalls),
            3, Duration.ofMillis(1), Duration.ofMillis(5));
        assertThrows(OpenAIException.class, () -> toolModel.stream(List.of(), List.of(), null).collectList().block());
        assertEquals(1, toolCalls.get());
    }

    @Test
    void shouldRetryWhenOnlyEmptyShellChunkEmittedBeforeFailure() {
        AtomicInteger calls = new AtomicInteger();
        Model delegate = stubModel("primary", attempt -> {
            if (attempt == 1) {
                return Flux.concat(Flux.just(textChunk("")), Flux.error(streamingClosedException()));
            }
            return Flux.just(textChunk("recovered"));
        }, calls);

        Model wrapped = new RetryBeforeFirstChunkModelWrapper(
            delegate, 3, Duration.ofMillis(1), Duration.ofMillis(5));

        List<ChatResponse> result = wrapped.stream(List.of(), List.of(), null).collectList().block();
        assertEquals(2, calls.get());
        assertTrue(result.stream().anyMatch(RetryBeforeFirstChunkModelWrapper::hasSubstantivePayload));
    }

    @Test
    void shouldNotRetryNonRetryable4xxErrors() {
        for (int status : List.of(400, 401, 403, 404)) {
            AtomicInteger calls = new AtomicInteger();
            Model delegate = stubModel("primary",
                attempt -> Flux.error(OpenAIException.create(status, "client error " + status, null, null)),
                calls);
            Model wrapped = new RetryBeforeFirstChunkModelWrapper(
                delegate, 3, Duration.ofMillis(1), Duration.ofMillis(5));

            assertThrows(OpenAIException.class, () -> wrapped.stream(List.of(), List.of(), null).collectList().block());
            assertEquals(1, calls.get(), "status " + status + " must not retry");
        }
    }

    @Test
    void shouldRetry429And5xxErrors() {
        for (int status : List.of(429, 502, 503)) {
            AtomicInteger calls = new AtomicInteger();
            Model delegate = stubModel("primary", attempt -> {
                if (attempt == 1) {
                    return Flux.error(OpenAIException.create(status, "transient " + status, null, null));
                }
                return Flux.just(textChunk("ok"));
            }, calls);
            Model wrapped = new RetryBeforeFirstChunkModelWrapper(
                delegate, 3, Duration.ofMillis(1), Duration.ofMillis(5));

            List<ChatResponse> result = wrapped.stream(List.of(), List.of(), null).collectList().block();
            assertEquals(2, calls.get(), "status " + status + " should retry");
            assertEquals(1, result.size());
        }
    }

    @Test
    void shouldPreserveOriginalExceptionAndTriggerFallbackAfterExhaustion() {
        AtomicInteger primaryCalls = new AtomicInteger();
        AtomicInteger fallbackCalls = new AtomicInteger();
        OpenAIException original = streamingClosedException();

        Model primary = new RetryBeforeFirstChunkModelWrapper(
            stubModel("primary", attempt -> Flux.error(original), primaryCalls),
            3, Duration.ofMillis(1), Duration.ofMillis(5));

        OpenAIException thrown = assertThrows(OpenAIException.class,
            () -> primary.stream(List.of(), List.of(), null).collectList().block());
        assertSame(original, thrown);
        assertEquals(3, primaryCalls.get());

        primaryCalls.set(0);
        Model fallback = stubModel("fallback", attempt -> Flux.just(textChunk("from-fallback")), fallbackCalls);
        Model withFallback = FallbackModelWrapper.wrap(primary, fallback);

        List<ChatResponse> result = withFallback.stream(List.of(), List.of(), null).collectList().block();
        assertEquals(3, primaryCalls.get());
        assertEquals(1, fallbackCalls.get());
        assertEquals("from-fallback", ((TextBlock) result.get(0).getContent().get(0)).getText());
    }

    @Test
    void shouldRespectPerRequestMaxAttemptsOverride() {
        AtomicInteger calls = new AtomicInteger();
        Model delegate = stubModel("primary", attempt -> Flux.error(streamingClosedException()), calls);
        Model wrapped = new RetryBeforeFirstChunkModelWrapper(
            delegate, 3, Duration.ofMillis(1), Duration.ofMillis(5));

        GenerateOptions noRetry = GenerateOptions.builder()
            .executionConfig(ExecutionConfig.builder().maxAttempts(1).build())
            .build();
        assertThrows(OpenAIException.class, () -> wrapped.stream(List.of(), List.of(), noRetry).collectList().block());
        assertEquals(1, calls.get());
    }

    @Test
    void isRetryableErrorShouldClassifyCorrectly() {
        assertTrue(RetryBeforeFirstChunkModelWrapper.isRetryableError(streamingClosedException()));
        assertTrue(RetryBeforeFirstChunkModelWrapper.isRetryableError(new TimeoutException("timeout")));
        assertTrue(RetryBeforeFirstChunkModelWrapper.isRetryableError(new IOException("reset")));
        assertTrue(RetryBeforeFirstChunkModelWrapper.isRetryableError(OpenAIException.create(429, "rate limit", null, null)));
        assertTrue(RetryBeforeFirstChunkModelWrapper.isRetryableError(OpenAIException.create(503, "unavailable", null, null)));
        assertFalse(RetryBeforeFirstChunkModelWrapper.isRetryableError(OpenAIException.create(400, "bad req", null, null)));
        assertFalse(RetryBeforeFirstChunkModelWrapper.isRetryableError(new IllegalArgumentException("bad arg")));
        assertInstanceOf(OpenAIException.class, streamingClosedException());
    }
}
