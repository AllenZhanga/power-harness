package dev.iris.server;

import com.fasterxml.jackson.databind.node.*;
import dev.iris.api.*;
import dev.iris.identity.*;
import dev.iris.storagejdbc.Database;
import java.util.*;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.stereotype.Component;

@Component
public class Bootstrap implements SmartInitializingSingleton {
  private final Database db;
  private final ConfigService configs;
  private final ModelSecrets secrets;

  public Bootstrap(Database db, ConfigService configs, ModelSecrets secrets) {
    this.db = db;
    this.configs = configs;
    this.secrets = secrets;
  }

  @Override
  public void afterSingletonsInstantiated() {
    // Run after database initialization and before serving requests or starting scheduled jobs.
    DefaultEnvironmentUpgrade.apply(db, secrets);
    String environment =
        db.one("SELECT environment FROM iris_tenant WHERE id=1").path("environment").asText();
    try (var bound = Identity.bind(Identity.system(1, environment))) {
      initialize();
    }
  }

  private void initialize() {
    // Initialize only once. Existing installations keep their workspace and credentials.
    if (db.count("SELECT COUNT(*) FROM iris_client_app WHERE id='app_bootstrap'") == 0) {
      seedWorkspace();
      db.update(
          "INSERT INTO"
              + " iris_client_app(id,environment,app_key,name,default_agent,allowed_agents_json,scopes_json,quota_json)"
              + " VALUES('app_bootstrap',?,'console','工作空间控制台',NULL,'[\"*\"]','[\"runs:read\",\"runs:write\",\"tools:execute\",\"media:read\",\"media:write\"]','{\"requests_per_minute\":240,\"max_queue\":100}')",
          Identity.current().environment());
    }
    String raw = secrets.resolve("iris-api-key");
    String[] parts = raw.split("_", 3);
    if (parts.length != 3) throw new IllegalStateException("Bootstrap API key format invalid");
    if (db.count("SELECT COUNT(*) FROM iris_api_key WHERE id=?", parts[1]) == 0)
      db.update(
          "INSERT INTO iris_api_key(id,app_id,key_prefix,secret_hash,scopes_json)"
              + " VALUES(?,'app_bootstrap',?,?, '[\"*\"]')",
          parts[1],
          raw.substring(0, Math.min(18, raw.length())),
          Json.sha256(raw));
    secrets.resolve("admin-password");
    secrets.resolve("encryption-key");
  }

  void seedWorkspace() {
    String kind = "workspace", key = "default", name = "平台默认设置";
    ObjectNode document = configs.template(kind);
    var cfg =
        db.optional(
            "SELECT * FROM iris_config WHERE kind=? AND config_key=? AND tenant_id=? AND"
                + " environment=?",
            kind,
            key,
            Identity.current().tenant(),
            Identity.current().environment());
    if (cfg != null && cfg.hasNonNull("published_version_id")) return;
    if (cfg == null) cfg = configs.create(Json.obj("kind", kind, "config_key", key, "name", name));
    String id = cfg.path("id").asText();
    var versions = db.rows("SELECT * FROM iris_config_version WHERE config_id=?", id);
    var v =
        versions.isEmpty()
            ? configs.draft(id, Json.obj("version_key", "1.0.0", "document", document))
            : versions.getFirst();
    var validation = configs.validate(id, v.path("id").asText());
    if (!validation.path("valid").asBoolean())
      throw new IllegalStateException("Bootstrap configuration invalid: " + key + " " + validation);
    configs.publish(
        id,
        v.path("id").asText(),
        Json.obj(
            "expected_version",
            v.path("version").asLong(),
            "validated_digest",
            validation.path("digest").asText()));
  }
}
