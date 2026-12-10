package io.agentmanager.framework.guard;

import java.util.List;
import java.util.Map;

import reactor.core.publisher.Mono;

public interface MissingToolJudgeClient {

    Mono<JudgeResult> evaluate(JudgeRequest request);

    record JudgeRequest(
        String userGoal,
        List<String> availableTools,
        List<String> executedToolsThisTurn,
        String assistantReply
    ) {}

    record JudgeResult(
        String verdict,
        double confidence,
        String suggestedTool,
        String reason,
        long latencyMs,
        String model,
        boolean errorFailOpen,
        Map<String, Double> probs
    ) {
        public JudgeResult(
            String verdict,
            double confidence,
            String suggestedTool,
            String reason,
            long latencyMs,
            String model,
            boolean errorFailOpen
        ) {
            this(verdict, confidence, suggestedTool, reason, latencyMs, model, errorFailOpen, Map.of());
        }

        public boolean isMissingToolCall(double minConfidence) {
            return !errorFailOpen
                && "MISSING_TOOL_CALL".equalsIgnoreCase(verdict)
                && confidence >= minConfidence;
        }

        public static JudgeResult failOpen(String reason, long latencyMs, String model) {
            return new JudgeResult("COMPLETED", 0.0, "", reason != null ? reason : "error",
                latencyMs, model != null ? model : "", true, Map.of());
        }
    }
}
