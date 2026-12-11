SET @ddl_mc_structured_output = IF(
  (SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS
   WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = '${table_prefix}model_config'
     AND COLUMN_NAME = 'structured_output_mode') = 0,
  'ALTER TABLE ${table_prefix}model_config ADD COLUMN structured_output_mode VARCHAR(32) NOT NULL DEFAULT ''without_tools'' AFTER context_length',
  'SELECT 1');
PREPARE stmt_mc_structured_output FROM @ddl_mc_structured_output;
EXECUTE stmt_mc_structured_output;
DEALLOCATE PREPARE stmt_mc_structured_output;
