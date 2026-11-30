-- One-time migration for external MySQL instances previously running with +08:00 DATETIME values.
-- Skip this script if your MySQL instance was already running in UTC.
-- Recommended: run during a write-paused maintenance window after taking a backup.

UPDATE session_user
SET created_at = DATE_SUB(created_at, INTERVAL 8 HOUR),
    updated_at = DATE_SUB(updated_at, INTERVAL 8 HOUR);

UPDATE session_message
SET created_at = DATE_SUB(created_at, INTERVAL 8 HOUR),
    updated_at = DATE_SUB(updated_at, INTERVAL 8 HOUR);

UPDATE tool_audit_log
SET created_at = DATE_SUB(created_at, INTERVAL 8 HOUR);

UPDATE confirm_context
SET created_at = DATE_SUB(created_at, INTERVAL 8 HOUR);

UPDATE agent_state
SET updated_at = DATE_SUB(updated_at, INTERVAL 8 HOUR);

UPDATE session_context
SET created_at = DATE_SUB(created_at, INTERVAL 8 HOUR),
    updated_at = DATE_SUB(updated_at, INTERVAL 8 HOUR);

DELETE FROM sandbox_binding;
UPDATE sandbox_user SET binding_count = 0;
