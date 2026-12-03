package io.agentmanager.framework.guard;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class StreamingRepetitionDetectorTest {

    private StreamingRepetitionDetector newDefaultDetector() {
        return new StreamingRepetitionDetector(2048, 24, 128, 16, 128, 3, 5);
    }

    @Test
    void detectsTrailingSubstringRepetition() {
        StreamingRepetitionDetector detector = newDefaultDetector();
        String chunk = "正在分析集群节点状态并尝试重新拉取镜像配置";
        StreamingRepetitionDetector.Detection hit = null;
        for (int i = 0; i < 8; i++) {
            hit = detector.feed(chunk);
            if (hit != null) {
                break;
            }
        }
        assertNotNull(hit);
        assertEquals("trailing_substring", hit.kind());
    }

    @Test
    void detectsRepeatedIdenticalSentences() {
        StreamingRepetitionDetector detector = newDefaultDetector();
        StreamingRepetitionDetector.Detection hit = null;
        for (int i = 1; i <= 6; i++) {
            hit = detector.feed("正在重新检查集群节点状态失败，准备重试。\n");
            if (hit != null) {
                break;
            }
        }
        assertNotNull(hit);
        assertEquals("sentence_repeat", hit.kind());
    }

    @Test
    void doesNotFalsePositiveOnMarkdownSeparatorsOrNormalProse() {
        StreamingRepetitionDetector detector = newDefaultDetector();
        assertNull(detector.feed("| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |\n".repeat(6)));
        assertNull(detector.feed("================================================================================\n".repeat(6)));
        for (int i = 0; i < 40; i++) {
            assertNull(detector.feed("模块 " + (char)('A' + (i % 26)) + "-" + (char)('a' + ((i * 7) % 26)) + " 的部署状态正常，实例副本数与健康检查均已通过验证，日志编号为 req-" + (1000 + i * 7) + "。\n"));
        }
    }

    @Test
    void streamingOverheadStaysSubLinearAndFast() {
        StreamingRepetitionDetector detector = newDefaultDetector();
        StringBuilder corpus = new StringBuilder(50_000);
        for (int i = 0; i < 1000; i++) {
            corpus.append("服务实例 svc-").append(i).append(" 在节点 node-").append(i % 17)
                .append(" 上运行健康，耗时 ").append((i * 13) % 97).append("ms。\n");
        }
        String text = corpus.toString();
        long startNs = System.nanoTime();
        for (int i = 0; i < text.length(); i += 4) {
            detector.feed(text.substring(i, Math.min(text.length(), i + 4)));
        }
        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
        assertTrue(elapsedMs < 200L, "Expected < 200ms for 50k chars, actual=" + elapsedMs + "ms");
    }
}
