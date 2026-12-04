package io.agentscope.harness.agent.memory.compaction;

import java.util.List;

import io.agentscope.core.message.Msg;

public final class CompactionL2Bridge {

    private CompactionL2Bridge() {
    }

    public static List<Msg> truncateArgs(ConversationCompactor compactor, List<Msg> messages,
                                         CompactionConfig.TruncateArgsConfig config) {
        return compactor.truncateArgs(messages, config);
    }

    public static List<Msg> pruneToolResults(ConversationCompactor compactor, List<Msg> messages,
                                             CompactionConfig.PruneConfig config) {
        return compactor.pruneToolResults(messages, config);
    }
}
