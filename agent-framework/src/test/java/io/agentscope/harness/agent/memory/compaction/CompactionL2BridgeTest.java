package io.agentscope.harness.agent.memory.compaction;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.UnaryOperator;

import org.junit.jupiter.api.Test;

import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig.PruneConfig;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig.TruncateArgsConfig;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * CompactionL2Bridge 三段合并/语义还原单测。
 *
 * <p>钉住 L2 压缩桥接层几条不钉就会静默丢历史的行为：
 * <ol>
 *   <li>pruneToolResults 只对「超限且带 pruned 标记」的工具结果做预遮蔽（output 换成 "ok"、
 *       id/name 保留），compactor 原样返回传入列表时桥必须逐字节还原原 messages；</li>
 *   <li>超限但无 pruned 标记（或超 maxOutputChars+64 宽容带）不是已裁剪结果，不得预遮蔽，
 *       且此时原列表直传 compactor、返回值直接透传；</li>
 *   <li>compactor 返回新 Msg 实例时按位合并：遮蔽位还原原块，非遮蔽位取 compactor 的新块；
 *       非遮蔽位无变化则整条消息直接返回原实例（不做无谓拷贝）；</li>
 *   <li>truncateArgs 的 withContent 还原必须保留原 Msg 的 role/name 语义、只取新 content；
 *       同引用或变尺寸时直接透传；</li>
 *   <li>pruneToolResults 在 compactor 变更列表尺寸时直接透传该列表（不按位合并）。</li>
 * </ol>
 *
 * <p>ConversationCompactor 来自 SDK jar，pruneToolResults/truncateArgs 是 package-private，
 * 可编程 stub 子类必须与本桥同包才能覆写这两个方法。
 */
class CompactionL2BridgeTest {

    private static final int MAX_OUTPUT_CHARS = 10;

    /** 与 SDK ConversationCompactor.buildPrunePreview 产物同构的已裁剪标记文本 */
    private static final String PRUNED_PREVIEW =
        "abcdefghijk" + "\n\n...(7 chars pruned)...\n\n";

    private static ToolResultBlock toolResult(String id, String name, String text) {
        return ToolResultBlock.builder()
            .id(id)
            .name(name)
            .output(List.of(TextBlock.builder().text(text).build()))
            .build();
    }

    private static Msg msgOf(ContentBlock... blocks) {
        return Msg.builder()
            .role(MsgRole.TOOL)
            .name("tool-msg")
            .content(Arrays.asList(blocks))
            .build();
    }

    static final class StubCompactor extends ConversationCompactor {

        List<Msg> pruneInput;
        List<Msg> truncateInput;
        UnaryOperator<List<Msg>> pruneOperator;
        UnaryOperator<List<Msg>> truncateOperator;

        StubCompactor() {
            super(null, null);
        }

        @Override
        List<Msg> pruneToolResults(List<Msg> messages, CompactionConfig.PruneConfig config) {
            this.pruneInput = messages;
            return pruneOperator != null ? pruneOperator.apply(messages) : messages;
        }

        @Override
        List<Msg> truncateArgs(List<Msg> messages, CompactionConfig.TruncateArgsConfig config) {
            this.truncateInput = messages;
            return truncateOperator != null ? truncateOperator.apply(messages) : messages;
        }
    }

    @Test
    void prunesOnlyOverLimitTextWithMarkerThenRestoresOriginals() {
        PruneConfig config = PruneConfig.builder().maxOutputChars(MAX_OUTPUT_CHARS).build();

        ToolResultBlock pruned = toolResult("tr-1", "read_file", PRUNED_PREVIEW);
        ToolResultBlock shortBlock = toolResult("tr-2", "run_cmd", "short");
        Msg msg = msgOf(pruned, shortBlock);
        List<Msg> messages = List.of(msg);

        StubCompactor compactor = new StubCompactor();
        List<Msg> result = CompactionL2Bridge.pruneToolResults(compactor, messages, config);

        assertNotNull(compactor.pruneInput);
        assertNotSame(messages, compactor.pruneInput, "有预遮蔽时 compactor 收到的是 masked 副本");
        List<ContentBlock> received = compactor.pruneInput.get(0).getContent();
        ToolResultBlock masked = (ToolResultBlock) received.get(0);
        assertEquals("tr-1", masked.getId(), "遮蔽块保留工具调用 id");
        assertEquals("read_file", masked.getName(), "遮蔽块保留工具名");
        assertEquals("ok", ((TextBlock) masked.getOutput().get(0)).getText(),
            "预遮蔽把 output 压成单块 \"ok\"，避免超限文本进入 compactor");
        assertSame(shortBlock, received.get(1), "未超限的块保持原对象引用");

        assertSame(messages, result,
            "compactor 原样返回 masked 列表时，桥必须还原原 messages（遮蔽只是临时视图）");

        ToolResultBlock raw = toolResult("tr-3", "run_cmd", "abcdefghijk");
        ToolResultBlock huge = toolResult("tr-4", "run_cmd", "x".repeat(MAX_OUTPUT_CHARS + 65));
        Msg rawMsg = msgOf(raw, huge);
        List<Msg> rawMessages = List.of(rawMsg);

        StubCompactor untouched = new StubCompactor();
        List<Msg> stubReturn = new ArrayList<>(rawMessages);
        untouched.pruneOperator = in -> stubReturn;

        List<Msg> passthrough = CompactionL2Bridge.pruneToolResults(untouched, rawMessages, config);

        assertSame(rawMessages, untouched.pruneInput,
            "无已裁剪块时原列表直传 compactor，不做任何预遮蔽");
        assertSame(stubReturn, passthrough, "无预遮蔽时桥直接透传 compactor 返回值");
    }

    @Test
    void mergesChangedNonMaskedBlocksAndReturnsUntouchedOriginals() {
        PruneConfig config = PruneConfig.builder().maxOutputChars(MAX_OUTPUT_CHARS).build();

        ToolResultBlock pruned = toolResult("tr-1", "read_file", PRUNED_PREVIEW);
        TextBlock untouched = TextBlock.builder().text("untouched").build();
        Msg orig = msgOf(pruned, untouched);
        List<Msg> messages = List.of(orig);

        StubCompactor changed = new StubCompactor();
        TextBlock replaced = TextBlock.builder().text("replaced").build();
        changed.pruneOperator = in -> List.of(
            in.get(0).withContent(List.of(in.get(0).getContent().get(0), replaced)));

        List<Msg> result = CompactionL2Bridge.pruneToolResults(changed, messages, config);

        assertNotSame(orig, result.get(0), "非遮蔽位被 compactor 改动时不得返回原实例");
        List<ContentBlock> merged = result.get(0).getContent();
        assertEquals(2, merged.size());
        assertSame(pruned, merged.get(0), "遮蔽位必须还原原块，compactor 产出的遮蔽块不得落库");
        assertSame(replaced, merged.get(1), "非遮蔽位取 compactor 的新块");
        assertEquals(orig.getRole(), result.get(0).getRole());
        assertEquals(orig.getName(), result.get(0).getName());

        StubCompactor sameRef = new StubCompactor();
        sameRef.pruneOperator = in -> List.of(
            in.get(0).withContent(List.of(in.get(0).getContent().get(0), untouched)));

        List<Msg> unchanged = CompactionL2Bridge.pruneToolResults(sameRef, messages, config);

        assertSame(orig, unchanged.get(0),
            "非遮蔽位仍是原对象引用时按位合并判空变化，直接返回原实例");
    }

    @Test
    void preservesMsgSemanticsOnTruncateArgsAndPassesThroughSizeChange() {
        TruncateArgsConfig truncateConfig = TruncateArgsConfig.builder().build();

        TextBlock origBlock = TextBlock.builder().text("orig").build();
        Msg orig = Msg.builder()
            .role(MsgRole.ASSISTANT)
            .name("assistant")
            .content(List.of(origBlock))
            .build();
        List<Msg> messages = List.of(orig);

        StubCompactor rewritten = new StubCompactor();
        TextBlock newBlock = TextBlock.builder().text("truncated").build();
        Msg rebuilt = Msg.builder()
            .role(MsgRole.TOOL)
            .name("overwritten")
            .content(List.of(newBlock))
            .build();
        rewritten.truncateOperator = in -> List.of(rebuilt);

        List<Msg> result = CompactionL2Bridge.truncateArgs(rewritten, messages, truncateConfig);

        assertEquals(1, result.size());
        Msg preserved = result.get(0);
        assertNotSame(rebuilt, preserved);
        assertEquals(orig.getRole(), preserved.getRole(), "truncateArgs 还原必须保留原 Msg role");
        assertEquals(orig.getName(), preserved.getName(), "truncateArgs 还原必须保留原 Msg name");
        assertEquals(1, preserved.getContent().size());
        assertSame(newBlock, preserved.getContent().get(0), "content 取 compactor 产物");

        StubCompactor identity = new StubCompactor();
        identity.truncateOperator = UnaryOperator.identity();
        assertSame(messages,
            CompactionL2Bridge.truncateArgs(identity, messages, truncateConfig),
            "compactor 返回原列表引用时直接透传");

        List<Msg> bigger = new ArrayList<>(messages);
        bigger.add(orig);
        identity.truncateOperator = in -> bigger;
        assertSame(bigger,
            CompactionL2Bridge.truncateArgs(identity, messages, truncateConfig),
            "compactor 变更列表尺寸时直接透传");

        PruneConfig config = PruneConfig.builder().maxOutputChars(MAX_OUTPUT_CHARS).build();
        ToolResultBlock pruned = toolResult("tr-1", "read_file", PRUNED_PREVIEW);
        Msg toolMsg = msgOf(pruned);
        List<Msg> toolMessages = List.of(toolMsg);

        StubCompactor expanded = new StubCompactor();
        List<Msg> grown = Arrays.asList(toolMsg, toolMsg);
        expanded.pruneOperator = in -> grown;

        assertSame(grown,
            CompactionL2Bridge.pruneToolResults(expanded, toolMessages, config),
            "pruneToolResults 变更列表尺寸时无法按位对齐，直接透传该列表");
    }
}
