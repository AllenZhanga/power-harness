ALTER TABLE iris_model_task ADD COLUMN worker_id VARCHAR(64), ADD COLUMN lease_until DATETIME(3), ADD KEY ix_task_recovery(status,lease_until);
ALTER TABLE iris_test_execution ADD COLUMN worker_id VARCHAR(64), ADD COLUMN lease_until DATETIME(3), ADD KEY ix_test_recovery(status,lease_until);
