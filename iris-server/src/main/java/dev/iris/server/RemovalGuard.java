package dev.iris.server;

import com.fasterxml.jackson.databind.JsonNode;
import dev.iris.api.*;
import dev.iris.identity.Identity;
import dev.iris.storagejdbc.Database;
import java.util.*;

/**
 * Resolve typed references, including explicit key@version pins. Never search free-form prompts.
 */
final class RemovalGuard {
  private RemovalGuard() {}

  static Failure used(String name) {
    return new Failure(409, "RESOURCE_IN_USE", "仍被以下资源使用，请先解除关联或清理记录：" + name);
  }

  static void expected(JsonNode row, long version) {
    if (row.path("version").asLong() != version)
      throw new Failure(409, "VERSION_CONFLICT", "内容已变化，请刷新后再操作");
  }

  static void system(String name) {
    throw new Failure(409, "PROTECTED_RESOURCE", name + "受系统保护，不能执行此操作");
  }

  private record Reference(String key, String version) {
    boolean matches(JsonNode value) {
      if (value.isArray()) {
        for (var v : value) if (matches(v)) return true;
        return false;
      }
      String ref = value.asText("");
      return version == null
          ? ref.equals(key) || ref.startsWith(key + "@")
          : ref.equals(key + "@" + version);
    }

    boolean from(String kind, String owner, JsonNode doc) {
      if (owner.equals("workspace"))
        return kind.equals("model") && matches(doc.path("default_model"));
      if (owner.equals("skill")) return kind.equals("tool") && matches(doc.path("required_tools"));
      if (!owner.equals("agent")) return false;
      return switch (kind) {
        case "model" ->
            matches(doc.path("model"))
                || matches(doc.path("asr_model"))
                || matches(doc.at("/guardrail/model"));
        case "tool" -> matches(doc.path("tools"));
        case "skill" -> matches(doc.path("skills"));
        case "policy" -> matches(doc.path("policies"));
        default -> false;
      };
    }
  }

  static void dependencies(Database db, JsonNode config, JsonNode version, boolean disabling) {
    var user = Identity.current();
    String kind = config.path("kind").asText();
    String id = config.path("id").asText();
    var ref =
        new Reference(
            config.path("config_key").asText(),
            version == null ? null : version.path("version_key").asText());
    if (version != null && "draft".equals(version.path("status").asText())) return;
    if (Set.of("model", "tool", "skill", "policy").contains(kind)) {
      String filter = disabling ? " AND c.status='active' AND c.published_version_id=v.id" : "";
      for (var owner :
          db.rows(
              "SELECT c.kind,c.name,v.version_key,v.document_json FROM iris_config c JOIN"
                  + " iris_config_version v ON v.config_id=c.id WHERE c.tenant_id=? AND"
                  + " c.environment=? AND c.kind IN ('workspace','agent','skill') AND c.id<>?"
                  + filter,
              user.tenant(),
              user.environment(),
              id)) {
        if (ref.from(kind, owner.path("kind").asText(), owner.path("document")))
          throw used(owner.path("name").asText() + " · 版本 " + owner.path("version_key").asText());
      }
    }
    if ("agent".equals(kind)) {
      for (var app :
          db.rows(
              "SELECT name,default_agent,allowed_agents_json FROM iris_client_app WHERE tenant_id=?"
                  + " AND environment=?"
                  + (disabling ? " AND status='active'" : ""),
              user.tenant(),
              user.environment()))
        if (ref.matches(app.path("default_agent")) || ref.matches(app.path("allowed_agents")))
          throw used("应用 " + app.path("name").asText());
      if (!disabling)
        for (var test :
            db.rows(
                "SELECT name,fixture_json FROM iris_test_case WHERE tenant_id=? AND environment=?",
                user.tenant(),
                user.environment()))
          if (ref.matches(test.at("/fixture/agent")))
            throw used("测试用例 " + test.path("name").asText());
    }
    if (disabling) return;
    List<? extends JsonNode> versions =
        version == null
            ? db.rows("SELECT id FROM iris_config_version WHERE config_id=?", id)
            : List.of(version);
    for (var v : versions) {
      String vid = v.path("id").asText();
      if ("model".equals(kind)) {
        var kb =
            db.optional(
                "SELECT name FROM iris_knowledge_base WHERE tenant_id=? AND environment=? AND"
                    + " (JSON_UNQUOTE(JSON_EXTRACT(embedding_model_json,'$._version_id'))=? OR"
                    + " JSON_UNQUOTE(JSON_EXTRACT(rerank_model_json,'$._version_id'))=?) LIMIT 1",
                user.tenant(),
                user.environment(),
                vid,
                vid);
        if (kb != null) throw used("知识库 " + kb.path("name").asText());
        var task =
            db.optional("SELECT id FROM iris_model_task WHERE model_version_id=? LIMIT 1", vid);
        if (task != null) throw used("语音任务 " + task.path("id").asText());
      }
      for (String table : List.of("iris_session", "iris_test_execution")) {
        var hit =
            db.optional(
                "SELECT id FROM "
                    + table
                    + " WHERE tenant_id=? AND environment=? AND LOCATE(?,config_snapshot_json)>0"
                    + " LIMIT 1",
                user.tenant(),
                user.environment(),
                Json.stringify(vid));
        if (hit != null)
          throw used((table.equals("iris_session") ? "会话 " : "测试执行 ") + hit.path("id").asText());
      }
    }
  }
}
