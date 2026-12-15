-- Each Run retains its original input_context_json, including any caller-supplied case_id.
ALTER TABLE iris_session DROP COLUMN case_id;
ALTER TABLE iris_action ADD INDEX ix_pending_write (tool_id, effect, status);
