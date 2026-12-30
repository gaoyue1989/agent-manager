package io.agentmanager.framework.service;

import java.io.IOException;
import java.time.Duration;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.agentmanager.framework.config.AgentManagerProperties;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ModelHttpException;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.model.transport.HttpTransportException;
import reactor.core.publisher.Flux;
import reactor.util.retry.Retry;

public class RetryBeforeFirstChunkModelWrapper implements Model {

    private static final Logger log = LoggerFactory.getLogger(RetryBeforeFirstChunkModelWrapper.class);

    public static final int DEFAULT_MAX_ATTEMPTS = 3;
    public static final Duration DEFAULT_INITIAL_BACKOFF = Duration.ofSeconds(2);
    public static final Duration DEFAULT_MAX_BACKOFF = Duration.ofSeconds(30);
    private static final double DEFAULT_JITTER = 0.5;

    private final Model delegate;
    private final int defaultMaxAttempts;
    private final Duration defaultInitialBackoff;
    private final Duration defaultMaxBackoff;

    public RetryBeforeFirstChunkModelWrapper(Model delegate,
                                             int maxAttempts,
                                             Duration initialBackoff,
                                             Duration maxBackoff) {
        this.delegate = delegate;
        this.defaultMaxAttempts = Math.max(1, maxAttempts);
        this.defaultInitialBackoff = initialBackoff != null && !initialBackoff.isNegative()
            ? initialBackoff : DEFAULT_INITIAL_BACKOFF;
        Duration resolvedMax = maxBackoff != null && !maxBackoff.isNegative()
            ? maxBackoff : DEFAULT_MAX_BACKOFF;
        this.defaultMaxBackoff = resolvedMax.compareTo(this.defaultInitialBackoff) < 0
            ? this.defaultInitialBackoff : resolvedMax;
    }

    public static Model wrap(Model delegate, AgentManagerProperties.HarnessConfig harness) {
        int maxAttempts = harness != null ? harness.modelMaxAttempts() : DEFAULT_MAX_ATTEMPTS;
        Duration initialBackoff = harness != null
            ? Duration.ofMillis(Math.max(0L, harness.modelRetryInitialBackoffMs()))
            : DEFAULT_INITIAL_BACKOFF;
        Duration maxBackoff = harness != null
            ? Duration.ofMillis(Math.max(0L, harness.modelRetryMaxBackoffMs()))
            : DEFAULT_MAX_BACKOFF;
        return new RetryBeforeFirstChunkModelWrapper(delegate, maxAttempts, initialBackoff, maxBackoff);
    }

    @Override
    public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools,
                                     GenerateOptions options) {
        ExecutionConfig reqExec = options != null ? options.getExecutionConfig() : null;
        int maxAttempts = reqExec != null && reqExec.getMaxAttempts() != null
            ? Math.max(1, reqExec.getMaxAttempts())
            : defaultMaxAttempts;
        Duration initialBackoff = reqExec != null && reqExec.getInitialBackoff() != null
            ? reqExec.getInitialBackoff()
            : defaultInitialBackoff;
        Duration maxBackoff = reqExec != null && reqExec.getMaxBackoff() != null
            ? reqExec.getMaxBackoff()
            : defaultMaxBackoff;
        if (maxBackoff.compareTo(initialBackoff) < 0) {
            maxBackoff = initialBackoff;
        }

        GenerateOptions singleAttemptOptions = forceSingleAttempt(options);
        if (maxAttempts <= 1) {
            return delegate.stream(messages, tools, singleAttemptOptions);
        }

        AtomicBoolean emitted = new AtomicBoolean(false);
        Retry retrySpec = Retry.backoff(maxAttempts - 1, initialBackoff)
            .maxBackoff(maxBackoff)
            .jitter(DEFAULT_JITTER)
            .filter(err -> {
                if (!isRetryableError(err)) {
                    return false;
                }
                if (emitted.get()) {
                    log.warn("Suppressing retry for model '{}' because stream already emitted content: {}",
                        getModelName(), err.getMessage());
                    return false;
                }
                return true;
            })
            .doBeforeRetry(signal -> log.warn(
                "Retrying model '{}' before first substantive chunk (attempt {}/{}) due to: {}",
                getModelName(), signal.totalRetriesInARow() + 1, maxAttempts - 1,
                signal.failure().getMessage()))
            .onRetryExhaustedThrow((spec, signal) -> signal.failure());

        return Flux.defer(() -> {
                emitted.set(false);
                return delegate.stream(messages, tools, singleAttemptOptions)
                    .doOnNext(resp -> {
                        if (hasSubstantivePayload(resp)) {
                            emitted.set(true);
                        }
                    });
            })
            .retryWhen(retrySpec);
    }

    static GenerateOptions forceSingleAttempt(GenerateOptions options) {
        if (options == null) {
            return null;
        }
        ExecutionConfig exec = options.getExecutionConfig();
        if (exec == null || exec.getMaxAttempts() == null || exec.getMaxAttempts() <= 1) {
            return options;
        }
        ExecutionConfig singleAttempt = ExecutionConfig.mergeConfigs(
            ExecutionConfig.builder().maxAttempts(1).build(), exec);
        return GenerateOptions.mergeOptions(
            GenerateOptions.builder().executionConfig(singleAttempt).build(), options);
    }

    static boolean hasSubstantivePayload(ChatResponse response) {
        if (response == null || response.getContent() == null || response.getContent().isEmpty()) {
            return false;
        }
        for (ContentBlock block : response.getContent()) {
            if (block instanceof TextBlock tb) {
                if (tb.getText() != null && !tb.getText().isEmpty()) {
                    return true;
                }
            } else if (block instanceof ThinkingBlock th) {
                if (th.getThinking() != null && !th.getThinking().isEmpty()) {
                    return true;
                }
            } else if (block != null) {
                return true;
            }
        }
        return false;
    }

    static boolean isRetryableError(Throwable error) {
        if (error == null) {
            return false;
        }
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable current = error;
        while (current != null && visited.add(current)) {
            if (current instanceof HttpTransportException hte) {
                return hte.isRetryable();
            }
            if (current instanceof ModelHttpException mhe) {
                if (mhe.getStatusCode() != null) {
                    return mhe.isRetryableHttpStatus();
                }
            } else if (current instanceof TimeoutException || current instanceof IOException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    @Override
    public String getModelName() {
        return delegate.getModelName();
    }

    @Override
    public boolean supportsNativeStructuredOutput() {
        return delegate.supportsNativeStructuredOutput();
    }

    @Override
    public boolean supportsNativeStructuredOutputWithTools() {
        return delegate.supportsNativeStructuredOutputWithTools();
    }

    @Override
    public int getContextWindowSize() {
        return delegate.getContextWindowSize();
    }
}
