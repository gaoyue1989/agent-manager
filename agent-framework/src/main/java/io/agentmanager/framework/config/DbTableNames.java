package io.agentmanager.framework.config;

import java.util.Map;
import java.util.regex.Pattern;

public final class DbTableNames {

    public static final int MAX_PREFIX_LENGTH = 40;
    private static final Pattern VALID_PREFIX = Pattern.compile("^[a-z][a-z0-9_]*$");
    private static final DbTableNames UNPREFIXED = new DbTableNames("");

    public static final String LOGICAL_AGENT_STATE = "agent_state";
    public static final String LOGICAL_AGENT_FS = "agent_fs";
    public static final String LOGICAL_SESSION_USER = "session_user";
    public static final String LOGICAL_SESSION_MESSAGE = "session_message";
    public static final String LOGICAL_CONFIRM_CONTEXT = "confirm_context";
    public static final String LOGICAL_TURN_LEASE = "turn_lease";
    public static final String LOGICAL_TOOL_AUDIT_LOG = "tool_audit_log";
    public static final String LOGICAL_GUARD_JUDGE_LOG = "guard_judge_log";
    public static final String LOGICAL_FILE_ASSET = "file_asset";
    public static final String LOGICAL_MODEL_CONFIG = "model_config";
    public static final String LOGICAL_UI_CONTEXT = "ui_context";
    public static final String LOGICAL_TURN_INTENT = "turn_intent";
    public static final String LOGICAL_TURN_STOP = "turn_stop";
    public static final String LOGICAL_SANDBOX_USER = "sandbox_user";
    public static final String LOGICAL_SANDBOX_BINDING = "sandbox_binding";
    public static final String LOGICAL_REMOTE_TASK_REGISTRY = "remote_task_registry";
    public static final String LOGICAL_SESSION_CONTEXT = "session_context";
    public static final String LOGICAL_SKILL_STATE = "skill_state";
    public static final String LOGICAL_GLOBAL_SKILL_SYNC = "global_skill_sync";
    public static final String LOGICAL_SESSION_ARCHIVE_ACK = "session_archive_ack";
    public static final String LOGICAL_FLYWAY_SCHEMA_HISTORY = "flyway_schema_history";

    private final String prefix;
    private final Map<String, String> logicalToPhysical;

    private DbTableNames(String prefix) {
        this.prefix = prefix;
        this.logicalToPhysical = Map.ofEntries(
            Map.entry(LOGICAL_AGENT_STATE, prefix + LOGICAL_AGENT_STATE),
            Map.entry(LOGICAL_AGENT_FS, prefix + LOGICAL_AGENT_FS),
            Map.entry(LOGICAL_SESSION_USER, prefix + LOGICAL_SESSION_USER),
            Map.entry(LOGICAL_SESSION_MESSAGE, prefix + LOGICAL_SESSION_MESSAGE),
            Map.entry(LOGICAL_CONFIRM_CONTEXT, prefix + LOGICAL_CONFIRM_CONTEXT),
            Map.entry(LOGICAL_TURN_LEASE, prefix + LOGICAL_TURN_LEASE),
            Map.entry(LOGICAL_TOOL_AUDIT_LOG, prefix + LOGICAL_TOOL_AUDIT_LOG),
            Map.entry(LOGICAL_GUARD_JUDGE_LOG, prefix + LOGICAL_GUARD_JUDGE_LOG),
            Map.entry(LOGICAL_FILE_ASSET, prefix + LOGICAL_FILE_ASSET),
            Map.entry(LOGICAL_MODEL_CONFIG, prefix + LOGICAL_MODEL_CONFIG),
            Map.entry(LOGICAL_UI_CONTEXT, prefix + LOGICAL_UI_CONTEXT),
            Map.entry(LOGICAL_TURN_INTENT, prefix + LOGICAL_TURN_INTENT),
            Map.entry(LOGICAL_TURN_STOP, prefix + LOGICAL_TURN_STOP),
            Map.entry(LOGICAL_SANDBOX_USER, prefix + LOGICAL_SANDBOX_USER),
            Map.entry(LOGICAL_SANDBOX_BINDING, prefix + LOGICAL_SANDBOX_BINDING),
            Map.entry(LOGICAL_REMOTE_TASK_REGISTRY, prefix + LOGICAL_REMOTE_TASK_REGISTRY),
            Map.entry(LOGICAL_SESSION_CONTEXT, prefix + LOGICAL_SESSION_CONTEXT),
            Map.entry(LOGICAL_SKILL_STATE, prefix + LOGICAL_SKILL_STATE),
            Map.entry(LOGICAL_GLOBAL_SKILL_SYNC, prefix + LOGICAL_GLOBAL_SKILL_SYNC),
            Map.entry(LOGICAL_SESSION_ARCHIVE_ACK, prefix + LOGICAL_SESSION_ARCHIVE_ACK),
            Map.entry(LOGICAL_FLYWAY_SCHEMA_HISTORY, prefix + LOGICAL_FLYWAY_SCHEMA_HISTORY)
        );
    }

    public static DbTableNames unprefixed() {
        return UNPREFIXED;
    }

    public static DbTableNames of(String rawPrefix) {
        if (rawPrefix == null || rawPrefix.isEmpty()) {
            return UNPREFIXED;
        }
        if (rawPrefix.length() > MAX_PREFIX_LENGTH) {
            throw new IllegalArgumentException(
                "AGENT_DB_TABLE_PREFIX length must be <= " + MAX_PREFIX_LENGTH + ": " + rawPrefix);
        }
        if (!VALID_PREFIX.matcher(rawPrefix).matches()) {
            throw new IllegalArgumentException(
                "AGENT_DB_TABLE_PREFIX must match ^[a-z][a-z0-9_]*$: " + rawPrefix);
        }
        return new DbTableNames(rawPrefix);
    }

    public String prefix() {
        return prefix;
    }

    public boolean isPrefixed() {
        return !prefix.isEmpty();
    }

    public String resolve(String logicalName) {
        var resolved = logicalToPhysical.get(logicalName);
        if (resolved == null) {
            throw new IllegalArgumentException("Unknown logical table: " + logicalName);
        }
        return resolved;
    }

    public String agentState() {
        return prefix + LOGICAL_AGENT_STATE;
    }

    public String agentFs() {
        return prefix + LOGICAL_AGENT_FS;
    }

    public String sessionUser() {
        return prefix + LOGICAL_SESSION_USER;
    }

    public String sessionMessage() {
        return prefix + LOGICAL_SESSION_MESSAGE;
    }

    public String confirmContext() {
        return prefix + LOGICAL_CONFIRM_CONTEXT;
    }

    public String turnLease() {
        return prefix + LOGICAL_TURN_LEASE;
    }

    public String toolAuditLog() {
        return prefix + LOGICAL_TOOL_AUDIT_LOG;
    }

    public String guardJudgeLog() {
        return prefix + LOGICAL_GUARD_JUDGE_LOG;
    }

    public String fileAsset() {
        return prefix + LOGICAL_FILE_ASSET;
    }

    public String modelConfig() {
        return prefix + LOGICAL_MODEL_CONFIG;
    }

    public String uiContext() {
        return prefix + LOGICAL_UI_CONTEXT;
    }

    public String turnIntent() {
        return prefix + LOGICAL_TURN_INTENT;
    }

    public String turnStop() {
        return prefix + LOGICAL_TURN_STOP;
    }

    public String sandboxUser() {
        return prefix + LOGICAL_SANDBOX_USER;
    }

    public String sandboxBinding() {
        return prefix + LOGICAL_SANDBOX_BINDING;
    }

    public String remoteTaskRegistry() {
        return prefix + LOGICAL_REMOTE_TASK_REGISTRY;
    }

    public String sessionContext() {
        return prefix + LOGICAL_SESSION_CONTEXT;
    }

    public String skillState() {
        return prefix + LOGICAL_SKILL_STATE;
    }

    public String globalSkillSync() {
        return prefix + LOGICAL_GLOBAL_SKILL_SYNC;
    }

    public String sessionArchiveAck() {
        return prefix + LOGICAL_SESSION_ARCHIVE_ACK;
    }

    public String flywaySchemaHistory() {
        return prefix + LOGICAL_FLYWAY_SCHEMA_HISTORY;
    }
}
