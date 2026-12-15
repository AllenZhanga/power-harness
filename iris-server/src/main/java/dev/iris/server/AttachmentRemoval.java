package dev.iris.server;

import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.iris.api.*;
import dev.iris.identity.Identity;
import dev.iris.storagejdbc.*;
import java.util.*;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
final class AttachmentRemoval {
  private final Database db;
  private final MediaService media;
  private final DeletionLedger ledger;
  private String cursor = "";

  AttachmentRemoval(Database db, MediaService media, DeletionLedger ledger) {
    this.db = db;
    this.media = media;
    this.ledger = ledger;
  }

  ObjectNode list(int offset) {
    if (offset < 0) throw new Failure(400, "INVALID_CURSOR", "无效页码");
    var user = Identity.current();
    var files =
        db.rows(
            "SELECT m.id,m.filename,m.size_bytes,m.created_at,m.status,m.resource_kind,a.name AS"
                + " app_name FROM iris_media_ref m JOIN iris_client_app a ON a.id=m.app_id WHERE"
                + " a.tenant_id=? AND a.environment=? AND m.status IN ('uploading','ready') AND"
                + " (?=1 OR m.app_id=?) ORDER BY m.created_at DESC,m.id LIMIT 31 OFFSET ?",
            user.tenant(),
            user.environment(),
            user.allows("app.manage") ? 1 : 0,
            user.consoleApp(),
            offset);
    boolean more = files.size() > 30;
    if (more) files.removeLast();
    return Json.obj("items", files, "has_more", more);
  }

  private boolean referenced(String id, String app, Identity user) {
    String needle = Json.stringify(id);
    return db.count(
                "SELECT COUNT(*) FROM iris_message m JOIN iris_session s ON s.id=m.session_id WHERE"
                    + " s.app_id=? AND LOCATE(?,m.parts_json)>0",
                app,
                needle)
            > 0
        || db.count(
                "SELECT COUNT(*) FROM iris_reply r JOIN iris_session s ON s.id=r.session_id WHERE"
                    + " s.app_id=? AND LOCATE(?,r.parts_json)>0",
                app,
                needle)
            > 0
        || db.count(
                "SELECT COUNT(*) FROM iris_model_task WHERE app_id=? AND LOCATE(?,input_json)>0",
                app,
                needle)
            > 0
        || db.count("SELECT COUNT(*) FROM iris_media_ref WHERE source_media_id=?", id) > 0
        || db.count(
                "SELECT COUNT(*) FROM iris_config_version v JOIN iris_config c ON c.id=v.config_id"
                    + " WHERE c.tenant_id=? AND c.environment=? AND LOCATE(?,v.document_json)>0",
                user.tenant(),
                user.environment(),
                needle)
            > 0
        || db.count(
                "SELECT COUNT(*) FROM iris_test_case WHERE tenant_id=? AND environment=? AND"
                    + " LOCATE(?,fixture_json)>0",
                user.tenant(),
                user.environment(),
                needle)
            > 0
        || db.count(
                "SELECT COUNT(*) FROM iris_test_execution WHERE tenant_id=? AND environment=? AND"
                    + " LOCATE(?,config_snapshot_json)>0",
                user.tenant(),
                user.environment(),
                needle)
            > 0;
  }

  ObjectNode remove(String id, String status) {
    var user = Identity.current();
    db.tx(
        () -> {
          db.rows(
              "SELECT id FROM iris_client_app WHERE tenant_id=? AND environment=? ORDER BY id FOR"
                  + " UPDATE",
              user.tenant(),
              user.environment());
          var row =
              db.one(
                  "SELECT m.* FROM iris_media_ref m JOIN iris_client_app a ON a.id=m.app_id WHERE"
                      + " m.id=? AND a.tenant_id=? AND a.environment=? FOR UPDATE",
                  id,
                  user.tenant(),
                  user.environment());
          if (!Set.of("uploading", "ready").contains(status)
              || !row.path("status").asText().equals(status))
            throw new Failure(409, "VERSION_CONFLICT", "附件状态已变化，请刷新");
          String app = row.path("app_id").asText();
          if (!app.equals(user.consoleApp())) user.require("app.manage");
          if (referenced(id, app, user)) throw RemovalGuard.used("消息、模型任务、配置或测试正在引用该附件");
          if (row.path("quota_counted").asInt() == 1)
            TenantQuota.storage(db, user.tenant(), -row.path("size_bytes").asLong());
          ledger.retire(
              app, Set.of(id), !"console_temp".equals(row.path("resource_kind").asText()));
          db.update("UPDATE iris_media_ref SET status='deleting',quota_counted=0 WHERE id=?", id);
          return null;
        });
    finish(id);
    return Json.obj("deleted", true);
  }

  // Commit the retirement before touching the file. A crash or filesystem error is retryable.
  private void finish(String id) {
    media.eraseLocalFile(id);
    db.update("DELETE FROM iris_media_ref WHERE id=? AND status='deleting'", id);
  }

  @Scheduled(initialDelay = 30000, fixedDelay = 60000)
  void sweep() {
    var rows =
        db.rows(
            "SELECT m.id,m.status,m.app_id,a.tenant_id,a.environment FROM iris_media_ref m JOIN"
                + " iris_client_app a ON a.id=m.app_id WHERE m.id>? AND (m.status='deleting' OR"
                + " (m.resource_kind='console_temp' AND m.created_at<UTC_TIMESTAMP()-INTERVAL 1 DAY"
                + " AND m.status IN ('ready','uploading'))) ORDER BY m.id LIMIT 20",
            cursor);
    for (var row : rows) {
      cursor = row.path("id").asText();
      try (var scope =
          Identity.bind(
              Identity.system(row.path("tenant_id").asLong(), row.path("environment").asText()))) {
        String state = row.path("status").asText();
        if ("deleting".equals(state)) finish(cursor);
        // Check outside the write transaction first. Recheck under lock before removing.
        else if (!referenced(cursor, row.path("app_id").asText(), Identity.current()))
          remove(cursor, state);
      } catch (Failure e) {
        if (e.status() >= 500)
          org.slf4j.LoggerFactory.getLogger(getClass())
              .warn("attachment_cleanup_error={}", e.code());
      }
    }
    if (rows.size() < 20) cursor = "";
  }
}
