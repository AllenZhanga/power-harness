-- Iris | MySQL 5.7.44 | schema V13 | UTF-8
-- 首次安装专用。请选择独立空库，仅执行一次。应用启动时设置 SPRING_FLYWAY_ENABLED=false。
-- 不创建数据库或账号。默认租户之外的引导数据由 Iris 首次启动时写入。
SET NAMES utf8mb4;

CREATE TABLE `iris_action` (
  `id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `session_id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `run_id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `tool_version_id` varchar(64) NOT NULL,
  `tool_id` varchar(128) NOT NULL,
  `operation_key` varchar(128) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL,
  `provider_tool_call_id` varchar(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `execution_mode` varchar(32) NOT NULL,
  `effect` varchar(16) NOT NULL,
  `arguments_json` longtext NOT NULL,
  `arguments_hash` char(64) NOT NULL,
  `status` varchar(32) NOT NULL DEFAULT 'requested',
  `claim_token_hash` char(64) DEFAULT NULL,
  `claim_owner` varchar(64) DEFAULT NULL,
  `claim_until` datetime(3) DEFAULT NULL,
  `result_json` longtext,
  `error_json` longtext,
  `version` bigint(20) NOT NULL DEFAULT '1',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `execution_context_json` longtext,
  `approval_expires_at` datetime(3) DEFAULT NULL,
  `approval_json` longtext,
  KEY `ix_action_approval` (`status`,`approval_expires_at`),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_tool_call` (`run_id`,`provider_tool_call_id`),
  UNIQUE KEY `uk_operation` (`operation_key`),
  KEY `ix_action_run` (`run_id`,`status`),
  KEY `ix_action_session` (`session_id`,`status`,`effect`),
  KEY `ix_pending_write` (`tool_id`,`effect`,`status`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE `iris_action_attempt` (
  `id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `action_id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `attempt_no` int(11) NOT NULL,
  `executor_id` varchar(64) NOT NULL,
  `status` varchar(32) NOT NULL,
  `external_execution_id` varchar(128) DEFAULT NULL,
  `result_json` longtext,
  `error_json` longtext,
  `started_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `finished_at` datetime(3) DEFAULT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_attempt` (`action_id`,`attempt_no`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE `iris_api_key` (
  `id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `app_id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `key_prefix` varchar(32) NOT NULL,
  `secret_hash` char(64) CHARACTER SET ascii NOT NULL,
  `scopes_json` longtext NOT NULL,
  `status` varchar(32) NOT NULL DEFAULT 'active',
  `expires_at` datetime(3) DEFAULT NULL,
  `revoked_at` datetime(3) DEFAULT NULL,
  `rotated_from_id` varchar(64) DEFAULT NULL,
  `last_used_at` datetime(3) DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  KEY `ix_key_app` (`app_id`,`status`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE `iris_audit` (
  `id` bigint(20) unsigned NOT NULL AUTO_INCREMENT,
  `tenant_id` bigint(20) unsigned NOT NULL,
  `environment` varchar(16) NOT NULL,
  `actor` varchar(128) NOT NULL,
  `operation` varchar(255) NOT NULL,
  `resource` varchar(255) NOT NULL,
  `status` int(11) NOT NULL,
  `trace_id` varchar(64) NOT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  KEY `ix_audit` (`tenant_id`,`environment`,`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE `iris_client_app` (
  `id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `tenant_id` bigint(20) unsigned NOT NULL DEFAULT '1',
  `environment` varchar(16) NOT NULL DEFAULT 'default',
  `app_key` varchar(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `name` varchar(128) NOT NULL,
  `status` varchar(32) NOT NULL DEFAULT 'active',
  `default_agent` varchar(128) DEFAULT NULL,
  `allowed_agents_json` longtext NOT NULL,
  `scopes_json` longtext NOT NULL,
  `quota_json` longtext NOT NULL,
  `auth_version` bigint(20) NOT NULL DEFAULT '1',
  `version` bigint(20) NOT NULL DEFAULT '1',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_app` (`tenant_id`,`environment`,`app_key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE `iris_config` (
  `id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `tenant_id` bigint(20) unsigned NOT NULL DEFAULT '1',
  `environment` varchar(16) NOT NULL DEFAULT 'default',
  `kind` varchar(32) NOT NULL,
  `config_key` varchar(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `name` varchar(128) NOT NULL,
  `published_version_id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL,
  `status` varchar(32) NOT NULL DEFAULT 'active',
  `version` bigint(20) NOT NULL DEFAULT '1',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_config` (`tenant_id`,`environment`,`kind`,`config_key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE `iris_config_version` (
  `id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `config_id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `version_key` varchar(32) NOT NULL,
  `status` varchar(32) NOT NULL DEFAULT 'draft',
  `document_json` longtext NOT NULL,
  `digest` char(64) NOT NULL,
  `validation_json` longtext,
  `version` bigint(20) NOT NULL DEFAULT '1',
  `published_at` datetime(3) DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `capability_report_json` longtext,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_config_version` (`config_id`,`version_key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE `iris_delivery_receipt` (
  `id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `reply_id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `receipt_key` varchar(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `status` varchar(32) NOT NULL,
  `actual_parts_json` longtext,
  `external_message_id` varchar(128) DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_receipt` (`reply_id`,`receipt_key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE `iris_demo_ticket` (
  `id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `operation_key` varchar(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `input_json` longtext NOT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_demo_operation` (`operation_key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE `iris_directory` (
  `tenant_id` bigint(20) unsigned NOT NULL,
  `kind` varchar(16) NOT NULL,
  `code` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `name` varchar(128) NOT NULL,
  `parent_code` varchar(64) NOT NULL,
  `grants_json` json NOT NULL,
  PRIMARY KEY (`tenant_id`,`kind`,`code`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE `iris_knowledge_base` (
  `id` varchar(64) COLLATE utf8mb4_unicode_ci NOT NULL,
  `name` varchar(128) COLLATE utf8mb4_unicode_ci NOT NULL,
  `description` text COLLATE utf8mb4_unicode_ci NOT NULL,
  `tenant_id` bigint(20) NOT NULL,
  `environment` varchar(32) COLLATE utf8mb4_unicode_ci NOT NULL,
  `app_ids_json` json NOT NULL,
  `embedding_model_json` json NOT NULL,
  `rerank_model_json` json DEFAULT NULL,
  `options_json` json NOT NULL,
  `version` bigint(20) NOT NULL DEFAULT '1',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  KEY `ix_knowledge_authority` (`tenant_id`,`environment`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE `iris_knowledge_chunk` (
  `id` varchar(64) COLLATE utf8mb4_unicode_ci NOT NULL,
  `revision_id` varchar(64) COLLATE utf8mb4_unicode_ci NOT NULL,
  `ordinal` int(11) NOT NULL,
  `content` mediumtext COLLATE utf8mb4_unicode_ci NOT NULL,
  `location_json` json NOT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uq_knowledge_chunk` (`revision_id`,`ordinal`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE `iris_knowledge_document` (
  `id` varchar(64) COLLATE utf8mb4_unicode_ci NOT NULL,
  `knowledge_id` varchar(64) COLLATE utf8mb4_unicode_ci NOT NULL,
  `title` varchar(128) COLLATE utf8mb4_unicode_ci NOT NULL,
  `status` varchar(16) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'active',
  `active_revision_id` varchar(64) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `pending_revision_id` varchar(64) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `version` bigint(20) NOT NULL DEFAULT '1',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `quota_bytes` bigint(20) NOT NULL DEFAULT '0',
  PRIMARY KEY (`id`),
  KEY `ix_knowledge_documents` (`knowledge_id`,`status`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE `iris_knowledge_embedding` (
  `chunk_id` varchar(64) COLLATE utf8mb4_unicode_ci NOT NULL,
  `vector_bytes` mediumblob NOT NULL,
  PRIMARY KEY (`chunk_id`),
  CONSTRAINT `fk_knowledge_embedding_chunk` FOREIGN KEY (`chunk_id`) REFERENCES `iris_knowledge_chunk` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE `iris_knowledge_revision` (
  `id` varchar(64) COLLATE utf8mb4_unicode_ci NOT NULL,
  `document_id` varchar(64) COLLATE utf8mb4_unicode_ci NOT NULL,
  `filename` varchar(256) COLLATE utf8mb4_unicode_ci NOT NULL,
  `source_blob` longblob NOT NULL,
  `scope_json` json NOT NULL,
  `options_json` json NOT NULL,
  `status` varchar(16) COLLATE utf8mb4_unicode_ci NOT NULL DEFAULT 'queued',
  `chunk_count` int(11) NOT NULL DEFAULT '0',
  `indexed_chunks` int(11) NOT NULL DEFAULT '0',
  `error_json` json DEFAULT NULL,
  `worker_token` varchar(64) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `lease_until` datetime(3) DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  KEY `ix_knowledge_jobs` (`status`,`lease_until`),
  KEY `ix_knowledge_revisions` (`document_id`,`created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE `iris_media_ref` (
  `id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `app_id` varchar(64) NOT NULL,
  `upload_id` varchar(64) DEFAULT NULL,
  `resource_kind` varchar(32) NOT NULL DEFAULT 'upload',
  `storage_ref` varchar(255) NOT NULL,
  `filename` varchar(255) DEFAULT NULL,
  `mime_type` varchar(128) NOT NULL,
  `size_bytes` bigint(20) NOT NULL,
  `sha256` char(64) DEFAULT NULL,
  `status` varchar(32) NOT NULL DEFAULT 'uploading',
  `source_media_id` varchar(64) DEFAULT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `origin_json` longtext,
  `quota_counted` int(11) NOT NULL DEFAULT '0',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_upload` (`upload_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE `iris_member` (
  `id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `tenant_id` bigint(20) unsigned NOT NULL,
  `username` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `display_name` varchar(128) NOT NULL,
  `password_hash` varchar(256) DEFAULT NULL,
  `issuer_hash` char(64) CHARACTER SET ascii DEFAULT NULL,
  `oidc_subject` varchar(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin DEFAULT NULL,
  `enabled` int(11) NOT NULL DEFAULT '1',
  `department` varchar(64) NOT NULL,
  `roles_json` json NOT NULL,
  `groups_json` json NOT NULL,
  `attributes_json` json NOT NULL,
  `version` bigint(20) NOT NULL DEFAULT '1',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uq_username` (`tenant_id`,`username`),
  UNIQUE KEY `uq_subject` (`tenant_id`,`oidc_subject`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE `iris_message` (
  `id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `session_id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `run_id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL,
  `client_message_id` varchar(128) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL,
  `sender_id` varchar(128) DEFAULT NULL,
  `sender_name` varchar(128) DEFAULT NULL,
  `actor` varchar(32) NOT NULL DEFAULT 'user',
  `parts_json` longtext NOT NULL,
  `content_hash` char(64) NOT NULL,
  `source_reply_id` varchar(64) DEFAULT NULL,
  `message_seq` bigint(20) NOT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_message_seq` (`session_id`,`message_seq`),
  UNIQUE KEY `uk_client_message` (`session_id`,`client_message_id`),
  KEY `ix_message_run` (`run_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE `iris_model_call` (
  `id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `run_id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL,
  `task_id` varchar(64) DEFAULT NULL,
  `call_type` varchar(16) NOT NULL DEFAULT 'chat',
  `round_no` int(11) DEFAULT NULL,
  `attempt_no` int(11) NOT NULL DEFAULT '1',
  `model_version_id` varchar(64) NOT NULL,
  `request_snapshot_json` longtext NOT NULL,
  `response_snapshot_json` longtext,
  `usage_json` longtext,
  `status` varchar(32) NOT NULL DEFAULT 'started',
  `error_json` longtext,
  `duration_ms` bigint(20) DEFAULT NULL,
  `started_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `finished_at` datetime(3) DEFAULT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_round` (`run_id`,`round_no`),
  KEY `ix_model_task` (`task_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE `iris_model_credential` (
  `id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `config_id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `ciphertext` text CHARACTER SET ascii NOT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  CONSTRAINT `fk_model_credential_config` FOREIGN KEY (`config_id`) REFERENCES `iris_config` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE `iris_model_task` (
  `id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `app_id` varchar(64) NOT NULL,
  `run_id` varchar(64) DEFAULT NULL,
  `task_type` varchar(32) NOT NULL,
  `model_version_id` varchar(64) NOT NULL,
  `input_json` longtext NOT NULL,
  `options_json` longtext NOT NULL,
  `status` varchar(32) NOT NULL DEFAULT 'queued',
  `result_json` longtext,
  `error_json` longtext,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `worker_id` varchar(64) DEFAULT NULL,
  `lease_until` datetime(3) DEFAULT NULL,
  PRIMARY KEY (`id`),
  KEY `ix_task_recovery` (`status`,`lease_until`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE `iris_outbox` (
  `id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `aggregate_id` varchar(64) NOT NULL,
  `event_type` varchar(64) NOT NULL,
  `payload_json` longtext NOT NULL,
  `status` varchar(16) NOT NULL DEFAULT 'pending',
  `attempts` int(11) NOT NULL DEFAULT '0',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  KEY `ix_outbox` (`status`,`created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE `iris_quota_call` (
  `id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `tenant_id` bigint(20) unsigned NOT NULL,
  `period` char(7) CHARACTER SET ascii NOT NULL,
  `kind` varchar(24) NOT NULL,
  `model_key` varchar(128) NOT NULL,
  `state` varchar(16) NOT NULL,
  `tokens` bigint(20) NOT NULL,
  `rate` decimal(14,4) NOT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  KEY `ix_quota_expiry` (`state`,`created_at`),
  KEY `ix_quota_period` (`tenant_id`,`period`,`kind`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE `iris_quota_month` (
  `tenant_id` bigint(20) unsigned NOT NULL,
  `period` char(7) CHARACTER SET ascii NOT NULL,
  `used_tokens` bigint(20) NOT NULL DEFAULT '0',
  `reserved_tokens` bigint(20) NOT NULL DEFAULT '0',
  `estimated_tokens` bigint(20) NOT NULL DEFAULT '0',
  `unpriced_tokens` bigint(20) NOT NULL DEFAULT '0',
  `used_cost` decimal(32,10) NOT NULL DEFAULT '0.0000000000',
  `reserved_cost` decimal(32,10) NOT NULL DEFAULT '0.0000000000',
  PRIMARY KEY (`tenant_id`,`period`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE `iris_reply` (
  `id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `session_id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `run_id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `parts_json` longtext NOT NULL,
  `delivery_status` varchar(32) NOT NULL DEFAULT 'generated',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  KEY `ix_reply_run` (`run_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE `iris_request_dedup` (
  `id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `app_id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `operation_scope` varchar(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `idempotency_key` varchar(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `payload_hash` char(64) NOT NULL,
  `resource_id` varchar(64) DEFAULT NULL,
  `response_json` longtext,
  `response_ciphertext` longtext,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_dedup` (`app_id`,`operation_scope`,`idempotency_key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE `iris_run` (
  `id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `session_id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `run_seq` bigint(20) NOT NULL,
  `input_message_ids_json` longtext NOT NULL,
  `input_context_json` longtext NOT NULL,
  `status` varchar(32) NOT NULL DEFAULT 'queued',
  `mode` varchar(32) NOT NULL DEFAULT 'live',
  `stop_reason` varchar(128) DEFAULT NULL,
  `snapshot_json` longtext,
  `checkpoint_json` longtext,
  `budget_json` longtext NOT NULL,
  `model_calls` int(11) NOT NULL DEFAULT '0',
  `asr_calls` int(11) NOT NULL DEFAULT '0',
  `tool_calls` int(11) NOT NULL DEFAULT '0',
  `active_elapsed_ms` bigint(20) NOT NULL DEFAULT '0',
  `worker_id` varchar(64) DEFAULT NULL,
  `lease_until` datetime(3) DEFAULT NULL,
  `fencing_token` bigint(20) NOT NULL DEFAULT '0',
  `result_json` longtext,
  `error_json` longtext,
  `expires_at` datetime(3) NOT NULL,
  `version` bigint(20) NOT NULL DEFAULT '1',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `execution_context_json` longtext,
  `principal_json` json DEFAULT NULL,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_run_seq` (`session_id`,`run_seq`),
  KEY `ix_run_queue` (`status`,`lease_until`),
  KEY `ix_session_run` (`session_id`,`status`,`run_seq`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE `iris_session` (
  `id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `app_id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `tenant_id` bigint(20) unsigned NOT NULL DEFAULT '1',
  `environment` varchar(16) NOT NULL DEFAULT 'default',
  `agent_key` varchar(128) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `default_sender_id` varchar(128) NOT NULL DEFAULT 'default',
  `profile_version_id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `config_snapshot_json` longtext NOT NULL,
  `parent_session_id` varchar(64) DEFAULT NULL,
  `status` varchar(32) NOT NULL DEFAULT 'open',
  `context_json` longtext NOT NULL,
  `working_state_json` longtext NOT NULL,
  `summary_json` longtext NOT NULL,
  `active_run_id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL,
  `next_run_seq` bigint(20) NOT NULL DEFAULT '1',
  `next_event_seq` bigint(20) NOT NULL DEFAULT '1',
  `version` bigint(20) NOT NULL DEFAULT '1',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `owner_id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL,
  PRIMARY KEY (`id`),
  KEY `ix_session_app` (`app_id`,`created_at`),
  KEY `ix_session_status` (`status`,`updated_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE `iris_session_event` (
  `id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `session_id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `run_id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL,
  `event_seq` bigint(20) NOT NULL,
  `event_type` varchar(64) NOT NULL,
  `payload_json` longtext NOT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_event_seq` (`session_id`,`event_seq`),
  KEY `ix_event_run` (`run_id`,`event_seq`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE `iris_tenant` (
  `id` bigint(20) unsigned NOT NULL AUTO_INCREMENT,
  `code` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `name` varchar(128) NOT NULL,
  `environment` varchar(16) NOT NULL,
  `enabled` int(11) NOT NULL DEFAULT '1',
  `rpm` int(11) NOT NULL DEFAULT '0',
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `monthly_token_limit` bigint(20) NOT NULL DEFAULT '0',
  `monthly_cost_limit` decimal(20,6) NOT NULL DEFAULT '0.000000',
  `price_per_million` decimal(14,4) NOT NULL DEFAULT '0.0000',
  `storage_limit_bytes` bigint(20) NOT NULL DEFAULT '0',
  `storage_used_bytes` bigint(20) NOT NULL DEFAULT '0',
  PRIMARY KEY (`id`),
  UNIQUE KEY `code` (`code`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE `iris_test_case` (
  `id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `name` varchar(128) NOT NULL,
  `revision` int(11) NOT NULL DEFAULT '1',
  `fixture_json` longtext NOT NULL,
  `expected_json` longtext NOT NULL,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `tenant_id` bigint(20) unsigned NOT NULL DEFAULT '1',
  `environment` varchar(16) NOT NULL DEFAULT 'default',
  PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE `iris_test_execution` (
  `id` varchar(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  `test_case_id` varchar(64) DEFAULT NULL,
  `source_run_id` varchar(64) DEFAULT NULL,
  `session_id` varchar(64) DEFAULT NULL,
  `mode` varchar(32) NOT NULL,
  `config_snapshot_json` longtext NOT NULL,
  `status` varchar(32) NOT NULL DEFAULT 'queued',
  `assertions_json` longtext,
  `created_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `updated_at` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  `worker_id` varchar(64) DEFAULT NULL,
  `lease_until` datetime(3) DEFAULT NULL,
  `tenant_id` bigint(20) unsigned NOT NULL DEFAULT '1',
  `environment` varchar(16) NOT NULL DEFAULT 'default',
  PRIMARY KEY (`id`),
  KEY `ix_test_recovery` (`status`,`lease_until`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT INTO `iris_tenant` (`id`, `code`, `name`, `environment`)
VALUES (1, 'default', '默认工作空间', 'default');
