-- Zero limits preserve the behaviour of existing installations. Rates are CNY per million tokens.
ALTER TABLE iris_tenant
  ADD monthly_token_limit BIGINT NOT NULL DEFAULT 0,
  ADD monthly_cost_limit DECIMAL(20,6) NOT NULL DEFAULT 0,
  ADD price_per_million DECIMAL(14,4) NOT NULL DEFAULT 0,
  ADD storage_limit_bytes BIGINT NOT NULL DEFAULT 0,
  ADD storage_used_bytes BIGINT NOT NULL DEFAULT 0;

CREATE TABLE iris_quota_month (
  tenant_id BIGINT UNSIGNED NOT NULL, period CHAR(7) CHARACTER SET ascii NOT NULL,
  used_tokens BIGINT NOT NULL DEFAULT 0, reserved_tokens BIGINT NOT NULL DEFAULT 0,
  estimated_tokens BIGINT NOT NULL DEFAULT 0, unpriced_tokens BIGINT NOT NULL DEFAULT 0,
  used_cost DECIMAL(32,10) NOT NULL DEFAULT 0, reserved_cost DECIMAL(32,10) NOT NULL DEFAULT 0,
  PRIMARY KEY (tenant_id,period)
) ENGINE=InnoDB;

CREATE TABLE iris_quota_call (
  id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
  tenant_id BIGINT UNSIGNED NOT NULL, period CHAR(7) CHARACTER SET ascii NOT NULL,
  kind VARCHAR(24) NOT NULL, model_key VARCHAR(128) NOT NULL,
  state VARCHAR(16) NOT NULL, tokens BIGINT NOT NULL, rate DECIMAL(14,4) NOT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  KEY ix_quota_expiry(state,created_at), KEY ix_quota_period(tenant_id,period,kind)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- Charge each logical document once, including its replacement while indexing.
ALTER TABLE iris_knowledge_document ADD quota_bytes BIGINT NOT NULL DEFAULT 0;
UPDATE iris_knowledge_document d
 LEFT JOIN iris_knowledge_revision a ON a.id=d.active_revision_id
 LEFT JOIN iris_knowledge_revision p ON p.id=d.pending_revision_id
 SET d.quota_bytes=GREATEST(COALESCE(OCTET_LENGTH(a.source_blob),0),COALESCE(OCTET_LENGTH(p.source_blob),0))
 WHERE d.status='active';
-- Older uploads have no independent marker for a completed PUT. Reserve their declared sizes.
ALTER TABLE iris_media_ref ADD quota_counted INT NOT NULL DEFAULT 0;
UPDATE iris_media_ref SET quota_counted=1 WHERE status IN ('ready','uploading');
UPDATE iris_tenant t
 LEFT JOIN (SELECT b.tenant_id,SUM(d.quota_bytes) AS bytes_used FROM iris_knowledge_base b
 JOIN iris_knowledge_document d ON d.knowledge_id=b.id GROUP BY b.tenant_id) k ON k.tenant_id=t.id
 LEFT JOIN (SELECT a.tenant_id,SUM(m.size_bytes) AS bytes_used FROM iris_client_app a
 JOIN iris_media_ref m ON BINARY m.app_id=a.id WHERE m.quota_counted=1 GROUP BY a.tenant_id) m ON m.tenant_id=t.id
 SET t.storage_used_bytes=COALESCE(k.bytes_used,0)+COALESCE(m.bytes_used,0);
