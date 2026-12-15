package dev.iris.server;

import com.fasterxml.jackson.databind.JsonNode;
import dev.iris.api.*;
import dev.iris.storagejdbc.Database;
import java.util.*;
import org.springframework.stereotype.Component;

/** Retain only an idempotency tombstone. Retrying a deleted write must never repeat it. */
@Component
final class DeletionLedger {
  private final Database db;
  private final RunService runs;

  DeletionLedger(Database db, RunService runs) {
    this.db = db;
    this.runs = runs;
  }

  static String target(JsonNode result) {
    for (String field :
        List.of(
            "id",
            "key_id",
            "session_id",
            "resource_ref",
            "task_id",
            "reply_id",
            "action_id",
            "run_id",
            "document_id"))
      if (result.path(field).isTextual() && result.path(field).asText().length() <= 64)
        return result.path(field).asText();
    return null;
  }

  void retire(String app, Set<String> ids) {
    retire(app, ids, true);
  }

  void retire(String app, Set<String> ids, boolean includeLegacy) {
    if (ids.isEmpty()) return;
    var values = new ArrayList<Object>();
    values.add(app);
    values.addAll(ids);
    String set = String.join(",", Collections.nCopies(ids.size(), "?"));
    String retire =
        "UPDATE iris_request_dedup SET"
            + " response_json='{\"_deleted\":true}',response_ciphertext=NULL,resource_id=NULL WHERE"
            + " ";
    db.update(retire + "app_id=? AND resource_id IN (" + set + ")", values.toArray());
    if (!includeLegacy) return;
    // Pre-0.1.3 admin replies and multi-resource imports lack a target column.
    String cursor = "";
    while (true) {
      var rows =
          db.rows(
              "SELECT id,response_ciphertext FROM iris_request_dedup WHERE app_id=? AND resource_id"
                  + " IS NULL AND response_ciphertext IS NOT NULL AND id>? ORDER BY id LIMIT 64",
              app,
              cursor);
      for (var row : rows) {
        cursor = row.path("id").asText();
        var result = Json.parse(runs.crypt(row.path("response_ciphertext").asText(), false));
        var target = target(result);
        boolean remove = target != null && ids.contains(target);
        for (var item : result.path("items"))
          if (ids.contains(item.path("config_id").asText())
              || ids.contains(item.path("version_id").asText())) remove = true;
        if (remove) db.update(retire + "id=?", cursor);
      }
      if (rows.size() < 64) break;
    }
  }
}
