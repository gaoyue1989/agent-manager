package io.agentmanager.framework.guard;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.agentmanager.framework.config.AgentManagerProperties;
import io.agentmanager.framework.config.GuardConfig;
import io.agentmanager.framework.service.ModelCatalog;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.transport.HttpTransportConfig;
import io.agentscope.core.model.transport.JdkHttpTransport;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import reactor.core.publisher.Mono;

@Service
public class MissingToolJudgeClient {

    private static final Logger log = LoggerFactory.getLogger(MissingToolJudgeClient.class);
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private static final String SYSTEM_PROMPT = """
        你是 Agent 工具调用完整性裁判。请判断助手的回复是否“本应调用工具或承诺执行操作，但实际漏掉了工具调用就提前结束”。
        判定准则：
        1. 若助手已直接回答用户问题、给出了完整总结、或合理向用户追问澄清/确认 -> 返回 COMPLETED。
        2. 若助手声称“正在查询/将要执行/让我看看”等未完成动作，或把工具调用写成了纯文本，却未真正发起工具调用 -> 返回 MISSING_TOOL_CALL。
        仅输出严格 JSON（reason 控制在 15 字以内），不要输出任何额外解释：
        {"verdict":"COMPLETED|MISSING_TOOL_CALL","confidence":0.0,"suggested_tool":"","reason":""}
        """;

    private final ModelCatalog modelCatalog;
    private final AgentManagerProperties.LLMConfig systemLlm;
    private final GuardConfig.MissingToolGuardConfig config;
    private final Semaphore concurrencyLimiter;

    private volatile Model fallbackGatewayModel;
    private volatile String fallbackGatewayModelId;

    public MissingToolJudgeClient(
        ModelCatalog modelCatalog,
        AgentManagerProperties props,
        GuardConfig guardConfig
    ) {
        this.modelCatalog = modelCatalog;
        this.systemLlm = props != null ? props.llm() : null;
        this.config = guardConfig != null ? guardConfig.effectiveMissingTool() : GuardConfig.MissingToolGuardConfig.defaults();
        this.concurrencyLimiter = new Semaphore(Math.max(1, this.config.maxConcurrentJudges()));
    }

    public record JudgeRequest(
        String userGoal,
        List<String> availableTools,
        List<String> executedTools,
        String assistantReply
    ) {}

    public record JudgeResult(
        String verdict,
        double confidence,
        String suggestedTool,
        String reason,
        long latencyMs,
        String judgeModel,
        boolean errorFailOpen
    ) {
        public boolean isMissingToolCall(double minConfidence) {
            return !errorFailOpen
                && "MISSING_TOOL_CALL".equalsIgnoreCase(verdict)
                && confidence >= minConfidence;
        }

        public static JudgeResult failOpen(String reason, long latencyMs, String judgeModel) {
            return new JudgeResult("ERROR_FAIL_OPEN", 0.0, "", reason, latencyMs, judgeModel, true);
        }
    }

    public Mono<JudgeResult> evaluate(JudgeRequest request) {
        return Mono.defer(() -> {
            String modelId = config.modelId();
            if (modelId == null || modelId.isBlank()) {
                return Mono.just(JudgeResult.failOpen("judge_model_unconfigured", 0L, ""));
            }
            if (!concurrencyLimiter.tryAcquire()) {
                return Mono.just(JudgeResult.failOpen("concurrency_limit_exceeded", 0L, modelId));
            }
            AtomicBoolean acquired = new AtomicBoolean(true);
            Runnable releaseOnce = () -> {
                if (acquired.compareAndSet(true, false)) {
                    concurrencyLimiter.release();
                }
            };

            long startMs = System.currentTimeMillis();
            Model model = resolveJudgeModel(modelId);
            if (model == null) {
                releaseOnce.run();
                return Mono.just(JudgeResult.failOpen("judge_model_unavailable", 0L, modelId));
            }

            List<Msg> messages = List.of(
                Msg.builder()
                    .role(MsgRole.SYSTEM)
                    .content(TextBlock.builder().text(SYSTEM_PROMPT).build())
                    .build(),
                Msg.builder()
                    .role(MsgRole.USER)
                    .content(TextBlock.builder().text(buildUserPayload(request)).build())
                    .build()
            );

            GenerateOptions options = GenerateOptions.builder()
                .temperature(0.0)
                .maxTokens(config.maxTokens())
                .additionalBodyParam("thinking", Map.of("type", "disabled"))
                .executionConfig(ExecutionConfig.builder()
                    .maxAttempts(1)
                    .timeout(Duration.ofMillis(config.timeoutMs()))
                    .build())
                .build();

            return model.stream(messages, List.of(), options)
                .collectList()
                .timeout(Duration.ofMillis(config.timeoutMs()))
                .map(responses -> parseJudgeResponses(responses, System.currentTimeMillis() - startMs, modelId))
                .onErrorResume(err -> {
                    long elapsed = System.currentTimeMillis() - startMs;
                    log.debug("[missing-tool-judge] fail-open on error (model={}, elapsed={}ms): {}",
                        modelId, elapsed, err.getMessage());
                    return Mono.just(JudgeResult.failOpen(err.getClass().getSimpleName(), elapsed, modelId));
                })
                .doFinally(sig -> releaseOnce.run());
        });
    }

    private Model resolveJudgeModel(String modelId) {
        if (modelCatalog != null) {
            Optional<Model> managed = modelCatalog.resolve(modelId);
            if (managed.isPresent()) {
                return managed.get();
            }
        }
        if (systemLlm == null || systemLlm.baseUrl() == null || systemLlm.baseUrl().isBlank()
            || systemLlm.apiKey() == null || systemLlm.apiKey().isBlank()) {
            return null;
        }
        Model current = fallbackGatewayModel;
        if (current != null && modelId.equals(fallbackGatewayModelId)) {
            return current;
        }
        synchronized (this) {
            if (fallbackGatewayModel != null && modelId.equals(fallbackGatewayModelId)) {
                return fallbackGatewayModel;
            }
            Duration httpTimeout = Duration.ofMillis(Math.max(1000L, config.timeoutMs()));
            OpenAIChatModel built = OpenAIChatModel.builder()
                .apiKey(systemLlm.apiKey())
                .baseUrl(systemLlm.baseUrl())
                .modelName(modelId)
                .generateOptions(GenerateOptions.builder()
                    .temperature(0.0)
                    .maxTokens(config.maxTokens())
                    .build())
                .httpTransport(JdkHttpTransport.builder()
                    .config(HttpTransportConfig.builder()
                        .connectTimeout(Duration.ofSeconds(2))
                        .readTimeout(httpTimeout)
                        .writeTimeout(Duration.ofSeconds(2))
                        .build())
                    .build())
                .build();
            fallbackGatewayModel = built;
            fallbackGatewayModelId = modelId;
            return built;
        }
    }

    static JudgeResult parseJudgeResponses(List<ChatResponse> responses, long latencyMs, String modelId) {
        StringBuilder raw = new StringBuilder();
        if (responses != null) {
            for (ChatResponse resp : responses) {
                if (resp == null || resp.getContent() == null) {
                    continue;
                }
                for (ContentBlock block : resp.getContent()) {
                    if (block instanceof TextBlock tb && tb.getText() != null) {
                        raw.append(tb.getText());
                    }
                }
            }
        }
        return parseJudgeJson(raw.toString(), latencyMs, modelId);
    }

    static JudgeResult parseJudgeJson(String rawText, long latencyMs, String modelId) {
        if (rawText == null || rawText.isBlank()) {
            return JudgeResult.failOpen("empty_judge_response", latencyMs, modelId);
        }
        int start = rawText.indexOf('{');
        int end = rawText.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return JudgeResult.failOpen("non_json_judge_response", latencyMs, modelId);
        }
        try {
            JsonNode node = OBJECT_MAPPER.readTree(rawText.substring(start, end + 1));
            String verdict = node.path("verdict").asText("COMPLETED");
            double confidence = node.path("confidence").asDouble(0.0);
            String suggestedTool = node.path("suggested_tool").asText("");
            String reason = node.path("reason").asText("");
            return new JudgeResult(verdict, confidence, suggestedTool, reason, latencyMs, modelId, false);
        } catch (Exception e) {
            return JudgeResult.failOpen("invalid_json_judge_response", latencyMs, modelId);
        }
    }

    private static String buildUserPayload(JudgeRequest req) {
        StringBuilder sb = new StringBuilder(512);
        sb.append("<user_goal>").append(truncate(req.userGoal(), 500)).append("</user_goal>\n");
        sb.append("available_tools: ");
        if (req.availableTools() != null && !req.availableTools().isEmpty()) {
            sb.append(String.join("; ", req.availableTools()));
        } else {
            sb.append("(none)");
        }
        sb.append('\n');
        sb.append("executed_tools_this_turn: ");
        if (req.executedTools() != null && !req.executedTools().isEmpty()) {
            sb.append(String.join(", ", req.executedTools()));
        } else {
            sb.append("(none)");
        }
        sb.append('\n');
        sb.append("<assistant_reply>").append(truncate(req.assistantReply(), 600)).append("</assistant_reply>");
        return sb.toString();
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) {
            return "";
        }
        String trimmed = s.trim();
        return trimmed.length() <= maxLen ? trimmed : trimmed.substring(0, maxLen);
    }
}
