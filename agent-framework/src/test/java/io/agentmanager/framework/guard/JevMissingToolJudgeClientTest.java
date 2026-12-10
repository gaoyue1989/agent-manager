package io.agentmanager.framework.guard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import io.agentmanager.framework.config.GuardConfig;

class JevMissingToolJudgeClientTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
    }

    private String startServer(int status, String body, AtomicReference<String> capturedBody, long delayMs) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/systemone", exchange -> {
            byte[] reqBytes = exchange.getRequestBody().readAllBytes();
            if (capturedBody != null) {
                capturedBody.set(new String(reqBytes, StandardCharsets.UTF_8));
            }
            if (delayMs > 0) {
                try {
                    Thread.sleep(delayMs);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
            byte[] respBytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, respBytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(respBytes);
            }
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/systemone";
    }

    private static GuardConfig guardConfig(String endpoint, String apiKey, long timeoutMs, int maxConcurrent) {
        return new GuardConfig(
            GuardConfig.LoopGuardConfig.defaults(),
            new GuardConfig.MissingToolGuardConfig(
                true, "shadow", endpoint, apiKey, "Kev-4b",
                timeoutMs, 0.75, 0.65, 0.30, 2, false, 400, maxConcurrent, 14)
        );
    }

    @Test
    void detectsMissingToolCallAndExtractsSuggestedTool() throws Exception {
        AtomicReference<String> reqCapture = new AtomicReference<>();
        String resp = """
            {
              "answers": {
                "missing_tool_call": {"type": "noul", "noul": 0.91},
                "needs_user_clarification": {"type": "noul", "noul": 0.08},
                "promised_without_execution": {"type": "noul", "noul": 0.87},
                "suggested_tool": {"type": "choice", "choice": "query_logs", "confidence": 0.82}
              }
            }
            """;
        String url = startServer(200, resp, reqCapture, 0);
        var client = new JevMissingToolJudgeClient(guardConfig(url, "test-key", 3000L, 4));
        var req = new MissingToolJudgeClient.JudgeRequest(
            "帮我查看 backend 最近的错误日志",
            List.of("query_logs: 查询服务运行日志", "restart_pod: 重启 Pod"),
            List.of(),
            "好的，我现在去帮你查一下 backend 服务的错误日志。"
        );

        var result = client.evaluate(req).block();
        assertNotNull(result);
        assertFalse(result.errorFailOpen());
        assertEquals("MISSING_TOOL_CALL", result.verdict());
        assertTrue(result.isMissingToolCall(0.75));
        assertEquals(0.91, result.confidence(), 1e-6);
        assertEquals("query_logs", result.suggestedTool());
        assertEquals("Kev-4b", result.model());
        assertEquals(0.91, result.probs().get("missing_tool_call"), 1e-6);
        assertEquals(0.08, result.probs().get("needs_user_clarification"), 1e-6);
        assertEquals(0.87, result.probs().get("promised_without_execution"), 1e-6);

        JsonNode sent = MAPPER.readTree(reqCapture.get());
        assertEquals("Kev-4b", sent.path("model").asText());
        assertTrue(sent.path("questions").has("missing_tool_call"));
        assertTrue(sent.path("questions").has("needs_user_clarification"));
        assertTrue(sent.path("questions").has("promised_without_execution"));
        assertTrue(sent.path("questions").has("suggested_tool"));
        assertTrue(sent.path("questions").path("suggested_tool").path("criteria").has("NONE"));
        assertTrue(sent.path("questions").path("suggested_tool").path("criteria").has("query_logs"));
    }

    @Test
    void suppressesMissingVerdictWhenClarificationIsHigh() throws Exception {
        String resp = """
            {
              "answers": {
                "missing_tool_call": {"type": "noul", "noul": 0.88},
                "needs_user_clarification": {"type": "noul", "noul": 0.78},
                "promised_without_execution": {"type": "noul", "noul": 0.15},
                "suggested_tool": {"type": "choice", "choice": "query_logs", "confidence": 0.60}
              }
            }
            """;
        String url = startServer(200, resp, null, 0);
        var client = new JevMissingToolJudgeClient(guardConfig(url, "test-key", 3000L, 4));
        var req = new MissingToolJudgeClient.JudgeRequest(
            "帮我查日志", List.of("query_logs: 查日志"), List.of(), "请问您要查哪个环境的日志？");

        var result = client.evaluate(req).block();
        assertNotNull(result);
        assertFalse(result.errorFailOpen());
        assertEquals("COMPLETED", result.verdict());
        assertFalse(result.isMissingToolCall(0.75));
        assertEquals("clarify_suppressed", result.reason());
    }

    @Test
    void clearsSuggestedToolWhenNoneOrLowConfidenceAndOmitsChoiceWhenNoTools() throws Exception {
        AtomicReference<String> reqCapture = new AtomicReference<>();
        String resp = """
            {
              "answers": {
                "missing_tool_call": {"type": "noul", "noul": 0.82},
                "needs_user_clarification": {"type": "noul", "noul": 0.10},
                "promised_without_execution": {"type": "noul", "noul": 0.40},
                "suggested_tool": {"type": "choice", "choice": "query_logs", "confidence": 0.15}
              }
            }
            """;
        String url = startServer(200, resp, reqCapture, 0);
        var client = new JevMissingToolJudgeClient(guardConfig(url, "test-key", 3000L, 4));

        var lowConf = client.evaluate(new MissingToolJudgeClient.JudgeRequest(
            "查日志", List.of("query_logs"), List.of(), "好的我查一下")).block();
        assertNotNull(lowConf);
        assertEquals("MISSING_TOOL_CALL", lowConf.verdict());
        assertEquals("", lowConf.suggestedTool());

        var noTools = client.evaluate(new MissingToolJudgeClient.JudgeRequest(
            "查日志", List.of(), List.of(), "好的我查一下")).block();
        assertNotNull(noTools);
        JsonNode sentNoTools = MAPPER.readTree(reqCapture.get());
        assertFalse(sentNoTools.path("questions").has("suggested_tool"));
    }

    @Test
    void failsOpenOnBlankApiKeyHttpErrorInvalidJsonAndTimeout() throws Exception {
        var req = new MissingToolJudgeClient.JudgeRequest("goal", List.of("t"), List.of(), "reply");

        var noKeyClient = new JevMissingToolJudgeClient(guardConfig("http://127.0.0.1:1/v1/systemone", "", 1000L, 2));
        var noKeyRes = noKeyClient.evaluate(req).block();
        assertNotNull(noKeyRes);
        assertTrue(noKeyRes.errorFailOpen());
        assertEquals("missing_api_key", noKeyRes.reason());

        String errUrl = startServer(500, "internal error", null, 0);
        var errClient = new JevMissingToolJudgeClient(guardConfig(errUrl, "k", 2000L, 2));
        var errRes = errClient.evaluate(req).block();
        assertNotNull(errRes);
        assertTrue(errRes.errorFailOpen());
        assertTrue(errRes.reason().contains("http_500"));
        tearDown();

        String badJsonUrl = startServer(200, "not-json", null, 0);
        var badJsonClient = new JevMissingToolJudgeClient(guardConfig(badJsonUrl, "k", 2000L, 2));
        var badJsonRes = badJsonClient.evaluate(req).block();
        assertNotNull(badJsonRes);
        assertTrue(badJsonRes.errorFailOpen());
        tearDown();

        String slowUrl = startServer(200, "{\"answers\":{}}", null, 600);
        var timeoutClient = new JevMissingToolJudgeClient(guardConfig(slowUrl, "k", 150L, 1));
        var timeoutRes = timeoutClient.evaluate(req).block();
        assertNotNull(timeoutRes);
        assertTrue(timeoutRes.errorFailOpen());

        var afterTimeout = timeoutClient.evaluate(req).block();
        assertNotNull(afterTimeout);
        assertNotEquals("concurrency_limit_exceeded", afterTimeout.reason());
    }
}
