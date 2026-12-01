-- One-time migration for external MySQL instances previously running with +08:00 DATETIME values.
-- Skip this script if your MySQL instance was already running in UTC (including kind oaf-mysql).
-- Precheck before running:
--   SELECT @@global.time_zone, @@system_time_zone, TIMESTAMPDIFF(HOUR, UTC_TIMESTAMP(), NOW());
-- Recommended: run during a write-paused maintenance window after taking a backup.

UPDATE session_user
SET created_at = DATE_SUB(created_at, INTERVAL 8 HOUR),
    updated_at = DATE_SUB(updated_at, INTERVAL 8 HOUR);

UPDATE session_message
SET created_at = DATE_SUB(created_at, INTERVAL 8 HOUR),
    updated_at = DATE_SUB(updated_at, INTERVAL 8 HOUR);

UPDATE confirm_context
SET created_at = DATE_SUB(created_at, INTERVAL 8 HOUR);

UPDATE agent_state
SET created_at = DATE_SUB(created_at, INTERVAL 8 HOUR),
    updated_at = DATE_SUB(updated_at, INTERVAL 8 HOUR);

UPDATE session_context
SET created_at = DATE_SUB(created_at, INTERVAL 8 HOUR),
    updated_at = DATE_SUB(updated_at, INTERVAL 8 HOUR);

UPDATE file_asset
SET created_at = DATE_SUB(created_at, INTERVAL 8 HOUR);

UPDATE model_config
SET created_at = DATE_SUB(created_at, INTERVAL 8 HOUR),
    updated_at = DATE_SUB(updated_at, INTERVAL 8 HOUR);

UPDATE ui_context
SET updated_at = DATE_SUB(updated_at, INTERVAL 8 HOUR);

UPDATE remote_task_registry
SET created_at = DATE_SUB(created_at, INTERVAL 8 HOUR),
    updated_at = DATE_SUB(updated_at, INTERVAL 8 HOUR);

UPDATE skill_state
SET updated_at = DATE_SUB(updated_at, INTERVAL 8 HOUR);

UPDATE agui_interrupt
SET created_at = DATE_SUB(created_at, INTERVAL 8 HOUR),
    updated_at = DATE_SUB(updated_at, INTERVAL 8 HOUR);

DELETE FROM sandbox_binding;
UPDATE sandbox_user
SET binding_count = 0,
    created_at = DATE_SUB(created_at, INTERVAL 8 HOUR),
    updated_at = DATE_SUB(updated_at, INTERVAL 8 HOUR);

-- NOTE on tool_audit_log.created_at:
-- ToolAuditStore writes created_at via Java PreparedStatement.setTimestamp(Instant.now()).
-- Under the default pre-upgrade DSN (serverTimezone=UTC), tool_audit_log.created_at was already
-- written as UTC wall-clock even on +08:00 MySQL instances; subtracting 8 hours would shift it
-- 8 hours too early. Uncomment ONLY if the previous JDBC URL used a non-UTC serverTimezone (+08:00 / Asia/Shanghai).
-- UPDATE tool_audit_log
-- SET created_at = DATE_SUB(created_at, INTERVAL 8 HOUR);

-- Short-TTL transient tables intentionally skipped: turn_lease, turn_intent, turn_stop.
