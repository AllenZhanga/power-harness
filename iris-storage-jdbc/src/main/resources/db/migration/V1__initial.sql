CREATE TABLE iris_client_app (
 id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
 tenant_id BIGINT UNSIGNED NOT NULL DEFAULT 1, environment VARCHAR(16) NOT NULL DEFAULT 'test',
 app_key VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, name VARCHAR(128) NOT NULL,
 status VARCHAR(32) NOT NULL DEFAULT 'active', default_agent VARCHAR(128),
 allowed_agents_json LONGTEXT NOT NULL, scopes_json LONGTEXT NOT NULL, quota_json LONGTEXT NOT NULL,
 auth_version BIGINT NOT NULL DEFAULT 1, version BIGINT NOT NULL DEFAULT 1,
 created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 UNIQUE KEY uk_app(tenant_id,environment,app_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE iris_api_key (
 id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY, app_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 key_prefix VARCHAR(32) NOT NULL, secret_hash CHAR(64) CHARACTER SET ascii NOT NULL, scopes_json LONGTEXT NOT NULL,
 status VARCHAR(32) NOT NULL DEFAULT 'active', expires_at DATETIME(3), revoked_at DATETIME(3), rotated_from_id VARCHAR(64), last_used_at DATETIME(3),
 created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), KEY ix_key_app(app_id,status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE iris_config (
 id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY, tenant_id BIGINT UNSIGNED NOT NULL DEFAULT 1,
 environment VARCHAR(16) NOT NULL DEFAULT 'test', kind VARCHAR(32) NOT NULL, config_key VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 name VARCHAR(128) NOT NULL, published_version_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin, status VARCHAR(32) NOT NULL DEFAULT 'active',
 version BIGINT NOT NULL DEFAULT 1, created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 UNIQUE KEY uk_config(tenant_id,environment,kind,config_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE iris_config_version (
 id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY, config_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 version_key VARCHAR(32) NOT NULL, status VARCHAR(32) NOT NULL DEFAULT 'draft', document_json LONGTEXT NOT NULL,
 digest CHAR(64) NOT NULL, validation_json LONGTEXT, version BIGINT NOT NULL DEFAULT 1, published_at DATETIME(3),
 created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 UNIQUE KEY uk_config_version(config_id,version_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE iris_session (
 id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY, app_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 tenant_id BIGINT UNSIGNED NOT NULL DEFAULT 1, environment VARCHAR(16) NOT NULL DEFAULT 'test',
 agent_key VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, default_sender_id VARCHAR(128) NOT NULL DEFAULT 'default',
 profile_version_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, config_snapshot_json LONGTEXT NOT NULL,
 case_id VARCHAR(128), parent_session_id VARCHAR(64), status VARCHAR(32) NOT NULL DEFAULT 'open',
 context_json LONGTEXT NOT NULL, working_state_json LONGTEXT NOT NULL, summary_json LONGTEXT NOT NULL,
 active_run_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin, next_run_seq BIGINT NOT NULL DEFAULT 1, next_event_seq BIGINT NOT NULL DEFAULT 1,
 version BIGINT NOT NULL DEFAULT 1, created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 KEY ix_session_app(app_id,created_at), KEY ix_session_status(status,updated_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE iris_run (
 id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY, session_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 run_seq BIGINT NOT NULL, input_message_ids_json LONGTEXT NOT NULL, input_context_json LONGTEXT NOT NULL,
 status VARCHAR(32) NOT NULL DEFAULT 'queued', mode VARCHAR(32) NOT NULL DEFAULT 'sandbox',
 stop_reason VARCHAR(128), snapshot_json LONGTEXT, checkpoint_json LONGTEXT, budget_json LONGTEXT NOT NULL,
 model_calls INT NOT NULL DEFAULT 0, asr_calls INT NOT NULL DEFAULT 0, tool_calls INT NOT NULL DEFAULT 0, active_elapsed_ms BIGINT NOT NULL DEFAULT 0,
 worker_id VARCHAR(64), lease_until DATETIME(3), fencing_token BIGINT NOT NULL DEFAULT 0,
 result_json LONGTEXT, error_json LONGTEXT, expires_at DATETIME(3) NOT NULL,
 version BIGINT NOT NULL DEFAULT 1, created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 UNIQUE KEY uk_run_seq(session_id,run_seq), KEY ix_run_queue(status,lease_until), KEY ix_session_run(session_id,status,run_seq)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE iris_message (
 id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY, session_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 run_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin, client_message_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin,
 sender_id VARCHAR(128), sender_name VARCHAR(128), actor VARCHAR(32) NOT NULL DEFAULT 'user',
 parts_json LONGTEXT NOT NULL, content_hash CHAR(64) NOT NULL, source_reply_id VARCHAR(64), message_seq BIGINT NOT NULL,
 created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), UNIQUE KEY uk_client_message(session_id,client_message_id),
 UNIQUE KEY uk_message_seq(session_id,message_seq), KEY ix_message_run(run_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE iris_session_event (
 id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY, session_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 run_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin, event_seq BIGINT NOT NULL, event_type VARCHAR(64) NOT NULL, payload_json LONGTEXT NOT NULL,
 created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), UNIQUE KEY uk_event_seq(session_id,event_seq), KEY ix_event_run(run_id,event_seq)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE iris_reply (
 id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY, session_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 run_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, parts_json LONGTEXT NOT NULL, delivery_status VARCHAR(32) NOT NULL DEFAULT 'generated',
 created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), KEY ix_reply_run(run_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE iris_delivery_receipt (
 id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY, reply_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 receipt_key VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, status VARCHAR(32) NOT NULL, actual_parts_json LONGTEXT,
 external_message_id VARCHAR(128), created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), UNIQUE KEY uk_receipt(reply_id,receipt_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE iris_action (
 id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY, session_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 run_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, tool_version_id VARCHAR(64) NOT NULL, tool_id VARCHAR(128) NOT NULL,
 operation_key VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin, provider_tool_call_id VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 execution_mode VARCHAR(32) NOT NULL, effect VARCHAR(16) NOT NULL, arguments_json LONGTEXT NOT NULL, arguments_hash CHAR(64) NOT NULL,
 status VARCHAR(32) NOT NULL DEFAULT 'requested', claim_token_hash CHAR(64), claim_owner VARCHAR(64), claim_until DATETIME(3),
 result_json LONGTEXT, error_json LONGTEXT, version BIGINT NOT NULL DEFAULT 1,
 created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 UNIQUE KEY uk_tool_call(run_id,provider_tool_call_id), UNIQUE KEY uk_operation(operation_key), KEY ix_action_run(run_id,status), KEY ix_action_session(session_id,status,effect)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE iris_action_attempt (
 id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY, action_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 attempt_no INT NOT NULL, executor_id VARCHAR(64) NOT NULL, status VARCHAR(32) NOT NULL,
 external_execution_id VARCHAR(128), result_json LONGTEXT, error_json LONGTEXT,
 started_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), finished_at DATETIME(3), UNIQUE KEY uk_attempt(action_id,attempt_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE iris_request_dedup (
 id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY, app_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 operation_scope VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, idempotency_key VARCHAR(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 payload_hash CHAR(64) NOT NULL, resource_id VARCHAR(64), response_json LONGTEXT, response_ciphertext LONGTEXT,
 created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), UNIQUE KEY uk_dedup(app_id,operation_scope,idempotency_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE iris_model_call (
 id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY, run_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin,
 task_id VARCHAR(64), call_type VARCHAR(16) NOT NULL DEFAULT 'chat', round_no INT, attempt_no INT NOT NULL DEFAULT 1,
 model_version_id VARCHAR(64) NOT NULL, request_snapshot_json LONGTEXT NOT NULL, response_snapshot_json LONGTEXT,
 usage_json LONGTEXT, status VARCHAR(32) NOT NULL DEFAULT 'started', error_json LONGTEXT, duration_ms BIGINT,
 started_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), finished_at DATETIME(3), UNIQUE KEY uk_round(run_id,round_no), KEY ix_model_task(task_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE iris_model_task (
 id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY, app_id VARCHAR(64) NOT NULL, run_id VARCHAR(64),
 task_type VARCHAR(32) NOT NULL, model_version_id VARCHAR(64) NOT NULL, input_json LONGTEXT NOT NULL, options_json LONGTEXT NOT NULL,
 status VARCHAR(32) NOT NULL DEFAULT 'queued', result_json LONGTEXT, error_json LONGTEXT,
 created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE iris_media_ref (
 id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY, app_id VARCHAR(64) NOT NULL, upload_id VARCHAR(64),
 resource_kind VARCHAR(32) NOT NULL DEFAULT 'upload', storage_ref VARCHAR(255) NOT NULL, filename VARCHAR(255), mime_type VARCHAR(128) NOT NULL,
 size_bytes BIGINT NOT NULL, sha256 CHAR(64), status VARCHAR(32) NOT NULL DEFAULT 'uploading', source_media_id VARCHAR(64),
 created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), UNIQUE KEY uk_upload(upload_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE iris_outbox (
 id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY, aggregate_id VARCHAR(64) NOT NULL, event_type VARCHAR(64) NOT NULL,
 payload_json LONGTEXT NOT NULL, status VARCHAR(16) NOT NULL DEFAULT 'pending', attempts INT NOT NULL DEFAULT 0,
 created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), KEY ix_outbox(status,created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE iris_test_case (
 id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY, name VARCHAR(128) NOT NULL, revision INT NOT NULL DEFAULT 1,
 fixture_json LONGTEXT NOT NULL, expected_json LONGTEXT NOT NULL,
 created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE iris_test_execution (
 id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY, test_case_id VARCHAR(64), source_run_id VARCHAR(64), session_id VARCHAR(64),
 mode VARCHAR(32) NOT NULL, config_snapshot_json LONGTEXT NOT NULL, status VARCHAR(32) NOT NULL DEFAULT 'queued', assertions_json LONGTEXT,
 created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
