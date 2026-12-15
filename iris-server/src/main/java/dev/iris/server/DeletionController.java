package dev.iris.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.iris.api.*;
import dev.iris.identity.Identity;
import dev.iris.storagejdbc.Database;
import java.util.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/admin/v1")
public class DeletionController {
  private final Database db;
  private final ConfigService configs;
  private final ModelSecrets secrets;
  private final DeletionLedger ledger;
  private final HistoryRemoval history;
  private final AttachmentRemoval attachments;

  DeletionController(
      Database db,
      ConfigService configs,
      ModelSecrets secrets,
      DeletionLedger ledger,
      HistoryRemoval history,
      AttachmentRemoval attachments) {
    this.db = db;
    this.configs = configs;
    this.secrets = secrets;
    this.ledger = ledger;
    this.history = history;
    this.attachments = attachments;
  }

  // Serialize with the same app locks used by version writes, submissions and uploads.
  private ObjectNode remove(java.util.function.Consumer<Set<String>> work) {
    var user = Identity.current();
    return db.tx(
        () -> {
          db.rows(
              "SELECT id FROM iris_client_app WHERE tenant_id=? AND environment=? ORDER BY id FOR"
                  + " UPDATE",
              user.tenant(),
              user.environment());
          var ids = new HashSet<String>();
          work.accept(ids);
          ledger.retire(user.consoleApp(), ids);
          return Json.obj("deleted", true);
        });
  }

  @DeleteMapping("/configs/{id}")
  ObjectNode config(
      @PathVariable String id,
      @RequestParam long expected_version,
      @RequestParam String versions_token) {
    return remove(
        ids -> {
          var cfg = configs.get(id);
          RemovalGuard.expected(cfg, expected_version);
          if (!cfg.path("versions_token").asText().equals(versions_token))
            throw new Failure(409, "VERSION_CONFLICT", "版本列表已变化，请刷新后重试");
          if ("workspace".equals(cfg.path("kind").asText())) RemovalGuard.system("平台默认设置");
          RemovalGuard.dependencies(db, cfg, null, false);
          ids.add(id);
          for (var v : cfg.path("versions")) ids.add(v.path("id").asText());
          db.update("DELETE FROM iris_config_version WHERE config_id=?", id);
          db.update("DELETE FROM iris_config WHERE id=?", id);
        });
  }

  @DeleteMapping("/configs/{id}/versions/{vid}")
  ObjectNode version(
      @PathVariable String id, @PathVariable String vid, @RequestParam long expected_version) {
    return remove(
        ids -> {
          var cfg = configs.get(id);
          var v =
              db.one(
                  "SELECT * FROM iris_config_version WHERE id=? AND config_id=? FOR UPDATE",
                  vid,
                  id);
          RemovalGuard.expected(v, expected_version);
          if (!v.path("status").asText().equals("draft"))
            Identity.current().require("config.publish");
          if (vid.equals(cfg.path("published_version_id").asText()))
            throw RemovalGuard.used("当前发布版本，请先发布其他版本");
          RemovalGuard.dependencies(db, cfg, v, false);
          db.update("DELETE FROM iris_config_version WHERE id=? AND config_id=?", vid, id);
          secrets.discardUnused(id, v.path("document"), Json.obj());
          ids.add(vid);
        });
  }

  @DeleteMapping("/apps/{id}")
  ObjectNode app(@PathVariable String id, @RequestParam long expected_version) {
    return remove(
        ids -> {
          var u = Identity.current();
          if (id.equals(u.consoleApp())) RemovalGuard.system("控制台应用");
          var app =
              db.one(
                  "SELECT version,status FROM iris_client_app WHERE id=? AND tenant_id=? AND"
                      + " environment=? FOR UPDATE",
                  id,
                  u.tenant(),
                  u.environment());
          RemovalGuard.expected(app, expected_version);
          if (!"inactive".equals(app.path("status").asText()))
            throw RemovalGuard.used("启用中的应用，请先停用");
          for (var table : List.of("iris_session", "iris_media_ref", "iris_model_task")) {
            var hit = db.optional("SELECT id FROM " + table + " WHERE app_id=? LIMIT 1", id);
            if (hit != null)
              throw RemovalGuard.used(
                  switch (table) {
                        case "iris_session" -> "会话 ";
                        case "iris_media_ref" -> "附件 ";
                        default -> "模型任务 ";
                      }
                      + hit.path("id").asText());
          }
          var kb =
              db.optional(
                  "SELECT name FROM iris_knowledge_base WHERE tenant_id=? AND environment=? AND"
                      + " JSON_CONTAINS(app_ids_json,JSON_QUOTE(?)) LIMIT 1",
                  u.tenant(),
                  u.environment(),
                  id);
          if (kb != null) throw RemovalGuard.used("知识库 " + kb.path("name").asText());
          ids.add(id);
          for (var key : db.rows("SELECT id FROM iris_api_key WHERE app_id=?", id))
            ids.add(key.path("id").asText());
          db.update("DELETE FROM iris_api_key WHERE app_id=?", id);
          db.update("DELETE FROM iris_request_dedup WHERE app_id=?", id);
          db.update("DELETE FROM iris_client_app WHERE id=?", id);
        });
  }

  @DeleteMapping("/api-keys/{id}")
  ObjectNode key(@PathVariable String id) {
    return remove(
        ids -> {
          var u = Identity.current();
          var k =
              db.one(
                  "SELECT k.status,k.app_id FROM iris_api_key k JOIN iris_client_app a ON"
                      + " a.id=k.app_id WHERE k.id=? AND a.tenant_id=? AND a.environment=? FOR"
                      + " UPDATE",
                  id,
                  u.tenant(),
                  u.environment());
          if (!"revoked".equals(k.path("status").asText())) throw RemovalGuard.used("有效密钥，请先撤销");
          if (u.tenant() == 1 && id.equals(secrets.resolve("iris-api-key").split("_", 3)[1]))
            RemovalGuard.system("初始化密钥");
          db.update(
              "UPDATE iris_api_key SET rotated_from_id=NULL WHERE app_id=? AND rotated_from_id=?",
              k.path("app_id").asText(),
              id);
          db.update("DELETE FROM iris_api_key WHERE id=?", id);
          ids.add(id);
        });
  }

  @DeleteMapping("/test-cases/{id}")
  ObjectNode test(@PathVariable String id, @RequestParam long expected_version) {
    return remove(
        ids -> {
          var user = Identity.current();
          var item =
              db.one(
                  "SELECT revision AS version FROM iris_test_case WHERE id=? AND tenant_id=? AND"
                      + " environment=? FOR UPDATE",
                  id,
                  user.tenant(),
                  user.environment());
          RemovalGuard.expected(item, expected_version);
          var hit =
              db.optional("SELECT id FROM iris_test_execution WHERE test_case_id=? LIMIT 1", id);
          if (hit != null) throw RemovalGuard.used("测试执行 " + hit.path("id").asText() + "，请先删除执行记录");
          db.update("DELETE FROM iris_test_case WHERE id=?", id);
          ids.add(id);
        });
  }

  @DeleteMapping("/test-executions/{id}")
  ObjectNode execution(@PathVariable String id) {
    return remove(ids -> history.execution(id, ids));
  }

  @DeleteMapping("/sessions/{id}")
  ObjectNode session(@PathVariable String id, @RequestParam long expected_version) {
    return remove(ids -> history.sessions(Map.of(id, expected_version), ids));
  }

  @PostMapping("/sessions/delete-selected")
  ObjectNode sessions(@RequestBody JsonNode body, jakarta.servlet.http.HttpServletRequest request) {
    var items = body.path("sessions");
    if (!items.isArray() || items.isEmpty() || items.size() > 50)
      throw new Failure(400, "INVALID_SELECTION", "请一次选择 1–50 个会话");
    var versions = new TreeMap<String, Long>();
    items.forEach(s -> versions.put(Json.required(s, "id"), s.path("version").asLong(-1)));
    request.setAttribute("audit_target", String.join(",", versions.keySet()));
    return remove(ids -> history.sessions(versions, ids));
  }

  @GetMapping("/media")
  ObjectNode files(@RequestParam(defaultValue = "0") int cursor) {
    return attachments.list(cursor);
  }

  @DeleteMapping("/media/{id}")
  ObjectNode file(@PathVariable String id, @RequestParam String expected_status) {
    return attachments.remove(id, expected_status);
  }
}
