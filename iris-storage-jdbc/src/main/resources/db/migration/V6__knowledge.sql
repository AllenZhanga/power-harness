CREATE TABLE iris_knowledge_base (
  id VARCHAR(64) PRIMARY KEY,
  name VARCHAR(128) NOT NULL,
  description TEXT NOT NULL,
  tenant_id BIGINT NOT NULL,
  environment VARCHAR(32) NOT NULL,
  app_ids_json JSON NOT NULL,
  embedding_model_json JSON NOT NULL,
  rerank_model_json JSON NULL,
  options_json JSON NOT NULL,
  version BIGINT NOT NULL DEFAULT 1,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  KEY ix_knowledge_authority(tenant_id,environment)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE iris_knowledge_document (
  id VARCHAR(64) PRIMARY KEY,
  knowledge_id VARCHAR(64) NOT NULL,
  title VARCHAR(128) NOT NULL,
  status VARCHAR(16) NOT NULL DEFAULT 'active',
  active_revision_id VARCHAR(64) NULL,
  pending_revision_id VARCHAR(64) NULL,
  version BIGINT NOT NULL DEFAULT 1,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  KEY ix_knowledge_documents(knowledge_id,status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE iris_knowledge_revision (
  id VARCHAR(64) PRIMARY KEY,
  document_id VARCHAR(64) NOT NULL,
  filename VARCHAR(256) NOT NULL,
  source_blob LONGBLOB NOT NULL,
  scope_json JSON NOT NULL,
  options_json JSON NOT NULL,
  status VARCHAR(16) NOT NULL DEFAULT 'queued',
  chunk_count INT NOT NULL DEFAULT 0,
  indexed_chunks INT NOT NULL DEFAULT 0,
  error_json JSON NULL,
  worker_token VARCHAR(64) NULL,
  lease_until DATETIME(3) NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  KEY ix_knowledge_jobs(status,lease_until),
  KEY ix_knowledge_revisions(document_id,created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE iris_knowledge_chunk (
  id VARCHAR(64) PRIMARY KEY,
  revision_id VARCHAR(64) NOT NULL,
  ordinal INT NOT NULL,
  content MEDIUMTEXT NOT NULL,
  location_json JSON NOT NULL,
  UNIQUE KEY uq_knowledge_chunk(revision_id,ordinal)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
