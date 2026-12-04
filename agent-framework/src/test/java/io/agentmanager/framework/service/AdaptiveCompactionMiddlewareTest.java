package io.agentmanager.framework.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.harness.agent.memory.compaction.ConversationCompactor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AdaptiveCompactionMiddlewareTest {

    @Test
    void computesDistinctPlansFor30k200kAnd1MThinkingModels() {
        var plan30k = AdaptiveCompactionMiddleware.computePlan(30_000, 8_192, true, 5_000, 240_000);
        var plan200k = AdaptiveCompactionMiddleware.computePlan(200_000, 32_768, true, 6_000, 240_000);
        var plan1m = AdaptiveCompactionMiddleware.computePlan(1_000_000, 65_536, true, 6_000, 240_000);

        assertEquals(32_768, plan200k.outputReserve());
        assertTrue(plan200k.triggerTokens() >= 110_000 && plan200k.triggerTokens() <= 120_000);

        assertEquals(65_536, plan1m.outputReserve());
        assertEquals(240_000, plan1m.triggerTokens());

        assertTrue(plan30k.triggerTokens() >= 11_000 && plan30k.triggerTokens() <= 14_000);
        assertTrue(plan200k.triggerTokens() > plan30k.triggerTokens());
        assertTrue(plan1m.triggerTokens() > plan200k.triggerTokens());
        assertTrue(plan200k.truncateArgsTriggerTokens() < plan200k.triggerTokens());
    }

    @Test
    void reservesLessOutputBudgetForNonThinkingModel() {
        var thinking = AdaptiveCompactionMiddleware.computePlan(200_000, 4_096, true, 6_000, 240_000);
        var nonThinking = AdaptiveCompactionMiddleware.computePlan(200_000, 4_096, false, 6_000, 240_000);

        assertEquals(32_000, thinking.outputReserve());
        assertEquals(8_000, nonThinking.outputReserve());
        assertTrue(nonThinking.triggerTokens() > thinking.triggerTokens());
    }

    @Test
    void stripsOnlyHistoricalThinkingBlocksAndPreservesCurrentTurn() {
        var msgs = new ArrayList<>(List.of(
            Msg.builder().role(MsgRole.USER).textContent("Turn 1").build(),
            Msg.builder().role(MsgRole.ASSISTANT).content(List.of(
                ThinkingBlock.builder().thinking("old thinking ".repeat(100)).build(),
                TextBlock.builder().text("Turn 1 answer").build()
            )).build(),
            Msg.builder().role(MsgRole.USER).name(ConversationCompactor.SUMMARY_MSG_NAME)
                .textContent("summary").build(),
            Msg.builder().role(MsgRole.USER).textContent("Turn 2").build(),
            Msg.builder().role(MsgRole.ASSISTANT).content(List.of(
                ThinkingBlock.builder().thinking("current turn thinking").build(),
                ToolUseBlock.builder().id("call_1").name("execute").build()
            )).build()
        ));

        int stripped = AdaptiveCompactionMiddleware.stripHistoricalThinkingInPlace(msgs);
        assertEquals(1300, stripped);
        assertEquals(1, msgs.get(1).getContent().size());
        assertTrue(msgs.get(1).getContent().get(0) instanceof TextBlock);
        assertEquals(2, msgs.get(4).getContent().size());
        assertTrue(msgs.get(4).getContent().get(0) instanceof ThinkingBlock);
    }

    @Test
    void estimatesCjkAwareTokensAcrossBlockTypes() {
        String zh = "信用卡商户生态建设与新户风控专题汇报".repeat(100);
        int zhTokens = AdaptiveCompactionMiddleware.estimateStringTokens(zh);
        assertTrue(zhTokens >= 1200 && zhTokens <= 1500);

        var msgs = List.of(
            Msg.builder().role(MsgRole.ASSISTANT).content(List.of(
                ThinkingBlock.builder().thinking(zh).build(),
                ToolUseBlock.builder().id("c1").name("write_file").input(Map.of("content", zh)).build()
            )).build(),
            Msg.builder().role(MsgRole.TOOL).content(List.of(
                ToolResultBlock.builder().id("c1").name("write_file")
                    .output(List.of(TextBlock.builder().text("ok").build())).build()
            )).build()
        );
        int total = AdaptiveCompactionMiddleware.estimateCjkAwareTokens(msgs);
        assertTrue(total >= 2500);
    }

    @Test
    void defaultSummaryPromptIsDomainAgnosticAndSupportsOverride() {
        String p = AdaptiveCompactionMiddleware.CHINESE_SUMMARY_PROMPT;
        assertFalse(p.contains("packageId"));
        assertFalse(p.contains("serviceId"));
        assertFalse(p.contains("k8sName"));
        assertFalse(p.contains("色号"));
        assertFalse(p.contains("页码"));
        assertEquals(p, AdaptiveCompactionMiddleware.resolveSummaryPrompt("  "));
        assertEquals("custom {messages}", AdaptiveCompactionMiddleware.resolveSummaryPrompt("custom {messages}"));
    }

    @Test
    void parseSoftCapTokensHandlesBlankInvalidAndPositiveValues() {
        assertEquals(240_000, AdaptiveCompactionMiddleware.parseSoftCapTokens(null));
        assertEquals(240_000, AdaptiveCompactionMiddleware.parseSoftCapTokens(""));
        assertEquals(240_000, AdaptiveCompactionMiddleware.parseSoftCapTokens("   "));
        assertEquals(240_000, AdaptiveCompactionMiddleware.parseSoftCapTokens("240k"));
        assertEquals(240_000, AdaptiveCompactionMiddleware.parseSoftCapTokens("0"));
        assertEquals(240_000, AdaptiveCompactionMiddleware.parseSoftCapTokens("-100"));
        assertEquals(180_000, AdaptiveCompactionMiddleware.parseSoftCapTokens("180000"));
    }

    @Test
    void resolveSummaryPromptAppendsMessagesBlockWhenPlaceholderMissing() {
        String resolved = AdaptiveCompactionMiddleware.resolveSummaryPrompt("Summarize briefly.");
        assertTrue(resolved.startsWith("Summarize briefly."));
        assertTrue(resolved.contains("{messages}"));
    }

    @Test
    void estimateCjkAwareTokensDoesNotDoubleCountToolUseInputAndContent() {
        String payload = "{\"content\":\"" + "a".repeat(4000) + "\"}";
        var contentOnly = List.of(Msg.builder().role(MsgRole.ASSISTANT).content(List.of(
            ToolUseBlock.builder().id("t1").name("write_file").content(payload).build()
        )).build());
        var bothSet = List.of(Msg.builder().role(MsgRole.ASSISTANT).content(List.of(
            ToolUseBlock.builder().id("t1").name("write_file")
                .input(Map.of("content", "a".repeat(4000)))
                .content(payload).build()
        )).build());
        assertEquals(
            AdaptiveCompactionMiddleware.estimateCjkAwareTokens(contentOnly),
            AdaptiveCompactionMiddleware.estimateCjkAwareTokens(bothSet));
    }

}
