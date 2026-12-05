package io.agentscope.harness.agent.memory.compaction;

import java.util.ArrayList;
import java.util.List;

import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;

public final class CompactionL2Bridge {

    private CompactionL2Bridge() {
    }

    public static List<Msg> truncateArgs(ConversationCompactor compactor, List<Msg> messages,
                                         CompactionConfig.TruncateArgsConfig config) {
        List<Msg> truncated = compactor.truncateArgs(messages, config);
        if (truncated == messages || truncated.size() != messages.size()) {
            return truncated;
        }
        List<Msg> preserved = new ArrayList<>(truncated.size());
        for (int i = 0; i < truncated.size(); i++) {
            Msg orig = messages.get(i);
            Msg next = truncated.get(i);
            if (next != orig && orig != null && next != null) {
                preserved.add(orig.withContent(next.getContent()));
            } else {
                preserved.add(next);
            }
        }
        return preserved;
    }

    public static List<Msg> pruneToolResults(ConversationCompactor compactor, List<Msg> messages,
                                             CompactionConfig.PruneConfig config) {
        List<Msg> pruned = compactor.pruneToolResults(messages, config);
        if (pruned == messages || pruned.size() != messages.size()) {
            return pruned;
        }
        List<Msg> result = new ArrayList<>(pruned.size());
        for (int i = 0; i < pruned.size(); i++) {
            Msg orig = messages.get(i);
            Msg next = pruned.get(i);
            if (next == orig || orig == null || next == null) {
                result.add(next);
                continue;
            }
            List<ContentBlock> origBlocks = orig.getContent();
            List<ContentBlock> nextBlocks = next.getContent();
            if (origBlocks == null || nextBlocks == null || origBlocks.size() != nextBlocks.size()) {
                result.add(next);
                continue;
            }
            boolean anyChanged = false;
            List<ContentBlock> merged = new ArrayList<>(nextBlocks.size());
            for (int j = 0; j < nextBlocks.size(); j++) {
                ContentBlock ob = origBlocks.get(j);
                ContentBlock nb = nextBlocks.get(j);
                if (ob != nb && isAlreadyPrunedToolResult(ob)) {
                    merged.add(ob);
                } else {
                    if (ob != nb) {
                        anyChanged = true;
                    }
                    merged.add(nb);
                }
            }
            result.add(anyChanged ? orig.withContent(merged) : orig);
        }
        return result;
    }

    private static boolean isAlreadyPrunedToolResult(ContentBlock block) {
        if (!(block instanceof ToolResultBlock tr) || tr.getOutput() == null) {
            return false;
        }
        for (ContentBlock ob : tr.getOutput()) {
            if (ob instanceof TextBlock tb && tb.getText() != null) {
                String text = tb.getText();
                if (text.contains("\n\n...(") && text.contains(" chars pruned)...\n\n")) {
                    return true;
                }
            }
        }
        return false;
    }
}
