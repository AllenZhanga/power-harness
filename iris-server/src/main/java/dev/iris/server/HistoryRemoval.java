package dev.iris.server;

import dev.iris.api.*;
import dev.iris.identity.Identity;
import dev.iris.runtimeredis.RedisSupport;
import dev.iris.storagejdbc.Database;
import java.util.*;
import org.springframework.stereotype.Service;

@Service
final class HistoryRemoval {
  // Older personal and member sessions did not record the entry point. Preserve them by default.
  static final String CONSOLE_RUNS =
      "NOT EXISTS (SELECT 1 FROM iris_run ar WHERE ar.session_id=s.id AND ("
          + " COALESCE(JSON_UNQUOTE(JSON_EXTRACT(ar.principal_json,'$.actor')),'key:') LIKE 'key:%'"
          + " OR (s.owner_id IS NOT NULL AND"
          + " COALESCE(JSON_UNQUOTE(JSON_EXTRACT(ar.principal_json,'$.console_debug')),'false')<>'true')))";

  private final Database db;
  private final RedisSupport redis;

  HistoryRemoval(Database db, RedisSupport redis) {
    this.db = db;
    this.redis = redis;
  }

  void execution(String id, Set<String> ids) {
    var u = Identity.current();
    var e =
        db.one(
            "SELECT status,source_run_id FROM iris_test_execution WHERE id=? AND tenant_id=? AND"
                + " environment=? FOR UPDATE",
            id,
            u.tenant(),
            u.environment());
    if (!Set.of("completed", "failed", "cancelled").contains(e.path("status").asText()))
      throw RemovalGuard.used("执行中的测试 " + id);
    db.update("DELETE FROM iris_test_execution WHERE id=?", id);
    ids.add(id);
    if (e.hasNonNull("source_run_id")) return; // A replay never owns its source.
    var owned = new TreeMap<String, Long>();
    for (var s :
        db.rows(
            "SELECT id,version FROM iris_session WHERE tenant_id=? AND environment=? AND app_id=?"
                + " AND parent_session_id IS NULL AND"
                + " JSON_UNQUOTE(JSON_EXTRACT(config_snapshot_json,'$._trial_execution_id'))=? FOR"
                + " UPDATE",
            u.tenant(),
            u.environment(),
            u.consoleApp(),
            id)) {
      String sid = s.path("id").asText();
      if (db.count(
                  "SELECT COUNT(*) FROM iris_run WHERE session_id=? AND"
                      + " COALESCE(JSON_UNQUOTE(JSON_EXTRACT(principal_json,'$.trial')),'')<>?",
                  sid,
                  id)
              == 0
          && db.count(
                  "SELECT COUNT(*) FROM iris_message WHERE session_id=? AND run_id IS NULL AND"
                      + " source_reply_id IS NULL",
                  sid)
              == 0) owned.put(sid, s.path("version").asLong());
    }
    if (!owned.isEmpty()) sessions(owned, ids);
  }

  void sessions(Map<String, Long> selected, Set<String> ids) {
    var u = Identity.current();
    var runIds = new HashSet<String>();
    for (var item : selected.entrySet()) {
      String sid = item.getKey();
      var session =
          db.one(
              "SELECT"
                  + " id,version,app_id,active_run_id,JSON_UNQUOTE(JSON_EXTRACT(config_snapshot_json,'$._trial_execution_id'))"
                  + " AS trial, "
                  + CONSOLE_RUNS
                  + " AS console_runs FROM iris_session s WHERE s.id=? AND s.tenant_id=? AND"
                  + " s.environment=? FOR UPDATE",
              sid,
              u.tenant(),
              u.environment());
      RemovalGuard.expected(session, item.getValue());
      if (!u.consoleApp().equals(session.path("app_id").asText())) RemovalGuard.system("接入应用的业务会话");
      if (session.path("console_runs").asInt() != 1) RemovalGuard.system("业务 API 或个人会话");
      if (session.hasNonNull("active_run_id")) throw RemovalGuard.used("活动会话 " + sid);
      for (var child : db.rows("SELECT id FROM iris_session WHERE parent_session_id=?", sid))
        if (!selected.containsKey(child.path("id").asText()))
          throw RemovalGuard.used("分支会话 " + child.path("id").asText());
      var test =
          db.optional(
              "SELECT id FROM iris_test_execution WHERE tenant_id=? AND environment=? AND"
                  + " (session_id=? OR id=? OR"
                  + " JSON_UNQUOTE(JSON_EXTRACT(assertions_json,'$.baseline.session_id'))=?) LIMIT"
                  + " 1",
              u.tenant(),
              u.environment(),
              sid,
              session.path("trial").asText(""),
              sid);
      if (test != null) throw RemovalGuard.used("测试执行 " + test.path("id").asText());
      for (var run : db.rows("SELECT id,status FROM iris_run WHERE session_id=? FOR UPDATE", sid)) {
        String rid = run.path("id").asText();
        if (Set.of("running", "queued", "needs_action").contains(run.path("status").asText()))
          throw RemovalGuard.used("活动运行 " + rid);
        runIds.add(rid);
      }
      for (var action :
          db.rows("SELECT id,status FROM iris_action WHERE session_id=? FOR UPDATE", sid)) {
        if (Set.of("awaiting_approval", "requested", "executing", "unknown", "claimed")
            .contains(action.path("status").asText()))
          throw RemovalGuard.used("未决操作 " + action.path("id").asText());
        ids.add(action.path("id").asText());
      }
      for (var task :
          db.rows(
              "SELECT t.id,t.status FROM iris_model_task t JOIN iris_run r ON r.id=t.run_id WHERE"
                  + " r.session_id=? FOR UPDATE",
              sid)) {
        if (Set.of("queued", "running").contains(task.path("status").asText()))
          throw RemovalGuard.used("语音任务 " + task.path("id").asText());
        ids.add(task.path("id").asText());
      }
      for (var reply : db.rows("SELECT id FROM iris_reply WHERE session_id=?", sid))
        ids.add(reply.path("id").asText());
      ids.add(sid);
    }
    for (var sid : selected.keySet()) {
      db.update(
          "DELETE d FROM iris_delivery_receipt d JOIN iris_reply r ON r.id=d.reply_id WHERE"
              + " r.session_id=?",
          sid);
      db.update(
          "DELETE t FROM iris_demo_ticket t JOIN iris_action a ON a.operation_key=t.operation_key"
              + " WHERE a.session_id=?",
          sid);
      db.update(
          "DELETE t FROM iris_action_attempt t JOIN iris_action a ON a.id=t.action_id WHERE"
              + " a.session_id=?",
          sid);
      db.update(
          "DELETE c FROM iris_model_call c JOIN iris_model_task t ON t.id=c.task_id JOIN iris_run r"
              + " ON r.id=t.run_id WHERE r.session_id=?",
          sid);
      db.update(
          "DELETE c FROM iris_model_call c JOIN iris_run r ON r.id=c.run_id WHERE r.session_id=?",
          sid);
      db.update(
          "DELETE t FROM iris_model_task t JOIN iris_run r ON r.id=t.run_id WHERE r.session_id=?",
          sid);
      db.update(
          "DELETE o FROM iris_outbox o JOIN iris_run r ON r.id=o.aggregate_id WHERE r.session_id=?",
          sid);
      for (String table :
          List.of("iris_session_event", "iris_reply", "iris_message", "iris_action", "iris_run"))
        db.update("DELETE FROM " + table + " WHERE session_id=?", sid);
      db.update("DELETE FROM iris_session WHERE id=?", sid);
    }
    // These keys are reconstructible caches. Roll back SQL on Redis failure.
    ids.addAll(runIds);
    redis.removeHistory(selected.keySet(), runIds);
  }
}
