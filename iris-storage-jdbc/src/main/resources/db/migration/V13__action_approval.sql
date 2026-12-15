ALTER TABLE iris_action
  ADD COLUMN approval_expires_at DATETIME(3) NULL,
  ADD COLUMN approval_json LONGTEXT NULL,
  ADD INDEX ix_action_approval (status, approval_expires_at);
