package io.agentscope.harness.agent.memory.compaction;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;

public final class CompactionL2Bridge {

    private static final Pattern PRUNED_MARKER = Pattern.compile("\\n\\n\\.\\.\\.\\(\\d+ chars pruned\\)\\.\\.\\.\\n\\n");
    private static final int PRUNED_LENGTH_SLACK = 64;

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
        if (messages == null || messages.isEmpty() || config == null) {
            return messages;
        }
        int maxOutputChars = config.getMaxOutputChars();
        List<Msg> masked = new ArrayList<>(messages.size());
        boolean[][] maskedBlocks = new boolean[messages.size()][];
        boolean anyMasked = false;
        for (int i = 0; i < messages.size(); i++) {
            Msg orig = messages.get(i);
            if (orig == null || orig.getContent() == null) {
                masked.add(orig);
                continue;
            }
            List<ContentBlock> origBlocks = orig.getContent();
            List<ContentBlock> nextBlocks = null;
            for (int j = 0; j < origBlocks.size(); j++) {
                ContentBlock b = origBlocks.get(j);
                if (b instanceof ToolResultBlock tr && isAlreadyPrunedToolResult(tr, maxOutputChars)) {
                    if (nextBlocks == null) {
                        nextBlocks = new ArrayList<>(origBlocks);
                        maskedBlocks[i] = new boolean[origBlocks.size()];
                    }
                    maskedBlocks[i][j] = true;
                    anyMasked = true;
                    nextBlocks.set(j, ToolResultBlock.builder()
                        .id(tr.getId())
                        .name(tr.getName())
                        .output(List.of(TextBlock.builder().text("ok").build()))
                        .build());
                }
            }
            masked.add(nextBlocks != null ? orig.withContent(nextBlocks) : orig);
        }

        List<Msg> pruned = compactor.pruneToolResults(anyMasked ? masked : messages, config);
        if (!anyMasked) {
            return pruned;
        }
        if (pruned == masked) {
            return messages;
        }
        if (pruned.size() != messages.size()) {
            return pruned;
        }
        List<Msg> restored = new ArrayList<>(pruned.size());
        for (int i = 0; i < pruned.size(); i++) {
            Msg orig = messages.get(i);
            Msg maskedMsg = masked.get(i);
            Msg afterMsg = pruned.get(i);
            if (maskedBlocks[i] == null) {
                restored.add(afterMsg);
                continue;
            }
            if (afterMsg == maskedMsg) {
                restored.add(orig);
                continue;
            }
            List<ContentBlock> origBlocks = orig.getContent();
            List<ContentBlock> afterBlocks = afterMsg.getContent();
            if (origBlocks == null || afterBlocks == null || origBlocks.size() != afterBlocks.size()) {
                restored.add(afterMsg);
                continue;
            }
            List<ContentBlock> merged = new ArrayList<>(afterBlocks.size());
            boolean changedBeyondMask = false;
            for (int j = 0; j < afterBlocks.size(); j++) {
                if (maskedBlocks[i][j]) {
                    merged.add(origBlocks.get(j));
                } else {
                    ContentBlock ab = afterBlocks.get(j);
                    if (ab != origBlocks.get(j)) {
                        changedBeyondMask = true;
                    }
                    merged.add(ab);
                }
            }
            restored.add(changedBeyondMask ? orig.withContent(merged) : orig);
        }
        return restored;
    }

    private static boolean isAlreadyPrunedToolResult(ToolResultBlock tr, int maxOutputChars) {
        List<ContentBlock> output = tr.getOutput();
        if (output == null || output.isEmpty()) {
            return false;
        }
        boolean foundPrunedPreview = false;
        for (ContentBlock ob : output) {
            if (ob instanceof TextBlock tb && tb.getText() != null) {
                String text = tb.getText();
                if (text.length() > maxOutputChars) {
                    if (text.length() <= maxOutputChars + PRUNED_LENGTH_SLACK
                            && PRUNED_MARKER.matcher(text).find()) {
                        foundPrunedPreview = true;
                    } else {
                        return false;
                    }
                }
            }
        }
        return foundPrunedPreview;
    }
}
