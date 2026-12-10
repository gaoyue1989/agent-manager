package io.agentmanager.framework.guard;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.agentmanager.framework.config.GuardConfig;
import reactor.core.publisher.Mono;

@Service
public class JevMissingToolJudgeClient implements MissingToolJudgeClient {

    private static final Logger log = LoggerFactory.getLogger(JevMissingToolJudgeClient.class);
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final String DEFAULT_MODEL = "Kev-4b";
    private static final int MAX_USER_GOAL_CHARS = 500;
    private static final int MAX_REPLY_CHARS = 600;
    private static final int MAX_EXECUTED_TOOLS = 5;

    private final GuardConfig.MissingToolGuardConfig config;
    private final HttpClient httpClient;
    private final Semaphore concurrencyLimiter;

    public JevMissingToolJudgeClient(GuardConfig guardConfig) {
        this.config = guardConfig != null
            ? guardConfig.effectiveMissingTool()
            : GuardConfig.MissingToolGuardConfig.defaults();
        long timeoutMs = Math.max(500L, this.config.timeoutMs());
        this.httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofMillis(Math.min(timeoutMs, 3000L)))
            .build();
        this.concurrencyLimiter = new Semaphore(Math.max(1, this.config.maxConcurrentJudges()));
    }

    @Override
    public Mono<JudgeResult> evaluate(JudgeRequest request) {
        return Mono.defer(() -> {
            long startNs = System.nanoTime();
            String model = resolveModel();
            if (request == null) {
                return Mono.just(JudgeResult.failOpen("null_request", 0L, model));
            }
            String endpoint = config.endpoint();
            if (endpoint == null || endpoint.isBlank()) {
                return Mono.just(JudgeResult.failOpen("missing_endpoint", 0L, model));
            }
            String apiKey = config.apiKey();
            if (apiKey == null || apiKey.isBlank()) {
                return Mono.just(JudgeResult.failOpen("missing_api_key", 0L, model));
            }
            if (!concurrencyLimiter.tryAcquire()) {
                return Mono.just(JudgeResult.failOpen("concurrency_limit_exceeded", 0L, model));
            }
            AtomicBoolean released = new AtomicBoolean(false);
            Runnable releaseOnce = () -> {
                if (released.compareAndSet(false, true)) {
                    concurrencyLimiter.release();
                }
            };
            String payload;
            try {
                payload = buildRequestBody(request, model);
            } catch (Exception e) {
                releaseOnce.run();
                return Mono.just(JudgeResult.failOpen("serialize_error", elapsedMs(startNs), model));
            }
            long timeoutMs = Math.max(500L, config.timeoutMs());
            HttpRequest httpRequest;
            try {
                httpRequest = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint.trim()))
                    .timeout(Duration.ofMillis(timeoutMs + 500L))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + apiKey.trim())
                    .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                    .build();
            } catch (Exception e) {
                releaseOnce.run();
                return Mono.just(JudgeResult.failOpen("invalid_endpoint", elapsedMs(startNs), model));
            }

            return Mono.fromFuture(() -> httpClient.sendAsync(httpRequest, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)))
                .timeout(Duration.ofMillis(timeoutMs))
                .map(resp -> {
                    long latency = elapsedMs(startNs);
                    if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                        return JudgeResult.failOpen("http_" + resp.statusCode(), latency, model);
                    }
                    return parseResponse(resp.body(), latency, model);
                })
                .onErrorResume(err -> {
                    long latency = elapsedMs(startNs);
                    log.debug("JevMissingToolJudgeClient fail-open: model={} latencyMs={} err={}",
                        model, latency, err.getMessage());
                    return Mono.just(JudgeResult.failOpen(err.getClass().getSimpleName(), latency, model));
                })
                .doFinally(sig -> releaseOnce.run());
        });
    }

    private String resolveModel() {
        String m = config.modelId();
        return (m != null && !m.isBlank()) ? m.trim() : DEFAULT_MODEL;
    }

    private String buildRequestBody(JudgeRequest request, String model) throws Exception {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("model", model);

        Map<String, Object> state = new LinkedHashMap<>();
        state.put("user_goal", truncate(request.userGoal(), MAX_USER_GOAL_CHARS));
        List<String> executed = request.executedToolsThisTurn();
        if (executed != null && !executed.isEmpty()) {
            state.put("executed_tools_this_turn",
                executed.size() > MAX_EXECUTED_TOOLS ? executed.subList(0, MAX_EXECUTED_TOOLS) : executed);
        } else {
            state.put("executed_tools_this_turn", List.of());
        }
        state.put("assistant_reply", truncate(request.assistantReply(), MAX_REPLY_CHARS));
        root.put("state", state);

        Map<String, Object> questions = new LinkedHashMap<>();
        questions.put("missing_tool_call", Map.of(
            "type", "noul",
            "instructions", "判断助手回复是否本应调用工具或承诺执行操作，却未真正发起工具调用就提前结束。",
            "criteria", Map.of(
                "true", "助手承诺去查询、检查或执行操作，或把工具调用写成纯文本，但实际没有调用工具。",
                "false", "助手已直接完整回答问题、基于已执行工具结果总结，或合理向用户追问澄清信息。"
            )
        ));
        questions.put("needs_user_clarification", Map.of(
            "type", "noul",
            "instructions", "判断助手回复是否是在合理向用户询问缺失参数、确认条件或澄清需求。",
            "criteria", Map.of(
                "true", "助手明确提出需要用户补充信息、选择范围或确认操作后才能继续。",
                "false", "助手并未要求用户补充信息或确认。"
            )
        ));
        questions.put("promised_without_execution", Map.of(
            "type", "noul",
            "instructions", "判断助手回复中是否出现“我来查一下/正在查看/马上执行/让我看看”等承诺动作但本轮未执行。",
            "criteria", Map.of(
                "true", "助手表达了将要或正在执行查询/操作，但未实际调用工具。",
                "false", "助手没有此类未落地的动作承诺。"
            )
        ));

        Map<String, String> choiceCriteria = buildChoiceCriteria(request.availableTools());
        if (!choiceCriteria.isEmpty()) {
            choiceCriteria.put("NONE", "无需调用任何工具");
            questions.put("suggested_tool", Map.of(
                "type", "choice",
                "instructions", "如果助手遗漏了工具调用，最应该调用哪一个工具？如果无需调用工具则选 NONE。",
                "criteria", choiceCriteria
            ));
        }
        root.put("questions", questions);
        return OBJECT_MAPPER.writeValueAsString(root);
    }

    private static Map<String, String> buildChoiceCriteria(List<String> availableTools) {
        Map<String, String> criteria = new LinkedHashMap<>();
        if (availableTools == null) {
            return criteria;
        }
        for (String item : availableTools) {
            if (item == null || item.isBlank()) {
                continue;
            }
            int colon = item.indexOf(':');
            String name = colon > 0 ? item.substring(0, colon).trim() : item.trim();
            String desc = colon > 0 ? item.substring(colon + 1).trim() : name;
            if (!name.isEmpty() && !criteria.containsKey(name)) {
                criteria.put(name, desc.isEmpty() ? name : desc);
            }
        }
        return criteria;
    }

    private JudgeResult parseResponse(String body, long latencyMs, String model) {
        if (body == null || body.isBlank()) {
            return JudgeResult.failOpen("empty_response", latencyMs, model);
        }
        try {
            JsonNode root = OBJECT_MAPPER.readTree(body);
            JsonNode answers = root.path("answers");
            if (!answers.isObject()) {
                return JudgeResult.failOpen("missing_answers", latencyMs, model);
            }
            double missingProb = readNoul(answers, "missing_tool_call");
            double clarifyProb = readNoul(answers, "needs_user_clarification");
            double promisedProb = readNoul(answers, "promised_without_execution");

            Map<String, Double> probs = new LinkedHashMap<>();
            probs.put("missing_tool_call", missingProb);
            probs.put("needs_user_clarification", clarifyProb);
            probs.put("promised_without_execution", promisedProb);

            String suggestedTool = "";
            JsonNode choiceNode = answers.path("suggested_tool");
            if (choiceNode.isObject()) {
                String choice = choiceNode.path("choice").asText("").trim();
                double choiceConf = clamp01(choiceNode.path("confidence").asDouble(0.0));
                probs.put("choice_confidence", choiceConf);
                if (!choice.isEmpty()
                    && !"NONE".equalsIgnoreCase(choice)
                    && choiceConf >= config.choiceMinConfidence()) {
                    suggestedTool = choice;
                }
            }

            if (clarifyProb >= config.clarifySuppressThreshold()) {
                return new JudgeResult(
                    "COMPLETED", clamp01(1.0 - missingProb), "", "clarify_suppressed",
                    latencyMs, model, false, Map.copyOf(probs));
            }
            if (missingProb >= config.minConfidence()) {
                String reason = promisedProb >= 0.5 ? "promised_without_execution" : "missing_tool_call";
                return new JudgeResult(
                    "MISSING_TOOL_CALL", missingProb, suggestedTool, reason,
                    latencyMs, model, false, Map.copyOf(probs));
            }
            return new JudgeResult(
                "COMPLETED", clamp01(1.0 - missingProb), "", "below_threshold",
                latencyMs, model, false, Map.copyOf(probs));
        } catch (Exception e) {
            return JudgeResult.failOpen("invalid_json", latencyMs, model);
        }
    }

    private static double readNoul(JsonNode answers, String key) {
        JsonNode node = answers.path(key);
        if (node.isObject() && node.has("noul")) {
            return clamp01(node.path("noul").asDouble(0.0));
        }
        return 0.0;
    }

    private static double clamp01(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) {
            return 0.0;
        }
        return Math.max(0.0, Math.min(1.0, v));
    }

    private static String truncate(String text, int maxChars) {
        if (text == null) {
            return "";
        }
        return text.length() <= maxChars ? text : text.substring(0, maxChars);
    }

    private static long elapsedMs(long startNs) {
        return Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
    }
}
