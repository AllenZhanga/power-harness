CREATE TABLE iris_tenant (
 id BIGINT UNSIGNED PRIMARY KEY AUTO_INCREMENT, code VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL UNIQUE,
 name VARCHAR(128) NOT NULL, environment VARCHAR(16) NOT NULL, enabled INT NOT NULL DEFAULT 1,
 rpm INT NOT NULL DEFAULT 0, created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
INSERT INTO iris_tenant(id,code,name,environment) VALUES(1,'default','默认工作空间','test');
-- Reserve numeric IDs already present in legacy data. Do not auto-enable unprovisioned tenants.
INSERT IGNORE INTO iris_tenant(id,code,name,environment,enabled)
 SELECT tenant_id,CONCAT('legacy-',tenant_id),'旧版租户',LEFT(MIN(environment),16),0
 FROM (SELECT tenant_id,environment COLLATE utf8mb4_bin AS environment FROM iris_client_app UNION SELECT tenant_id,environment COLLATE utf8mb4_bin AS environment FROM iris_config
 UNION SELECT tenant_id,environment COLLATE utf8mb4_bin AS environment FROM iris_knowledge_base) legacy WHERE tenant_id>1 GROUP BY tenant_id;

CREATE TABLE iris_member (
 id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY, tenant_id BIGINT UNSIGNED NOT NULL,
 username VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL, display_name VARCHAR(128) NOT NULL,
 password_hash VARCHAR(256) NULL, issuer_hash CHAR(64) CHARACTER SET ascii NULL, oidc_subject VARCHAR(255) COLLATE utf8mb4_bin NULL, enabled INT NOT NULL DEFAULT 1,
 department VARCHAR(64) NOT NULL, roles_json JSON NOT NULL, groups_json JSON NOT NULL, attributes_json JSON NOT NULL,
 version BIGINT NOT NULL DEFAULT 1, UNIQUE KEY uq_username(tenant_id,username), UNIQUE KEY uq_subject(tenant_id,oidc_subject)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE iris_directory (
 tenant_id BIGINT UNSIGNED NOT NULL, kind VARCHAR(16) NOT NULL, code VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
 name VARCHAR(128) NOT NULL, parent_code VARCHAR(64) NOT NULL, grants_json JSON NOT NULL,
 PRIMARY KEY(tenant_id,kind,code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE TABLE iris_audit (
 id BIGINT UNSIGNED PRIMARY KEY AUTO_INCREMENT, tenant_id BIGINT UNSIGNED NOT NULL, environment VARCHAR(16) NOT NULL,
 actor VARCHAR(128) NOT NULL, operation VARCHAR(255) NOT NULL, resource VARCHAR(255) NOT NULL,
 status INT NOT NULL, trace_id VARCHAR(64) NOT NULL, created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
 KEY ix_audit(tenant_id,environment,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
ALTER TABLE iris_test_case ADD tenant_id BIGINT UNSIGNED NOT NULL DEFAULT 1, ADD environment VARCHAR(16) NOT NULL DEFAULT 'test';
ALTER TABLE iris_test_execution ADD tenant_id BIGINT UNSIGNED NOT NULL DEFAULT 1, ADD environment VARCHAR(16) NOT NULL DEFAULT 'test';
ALTER TABLE iris_session ADD owner_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL;
ALTER TABLE iris_run ADD principal_json JSON NULL;
