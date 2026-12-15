package dev.iris.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import dev.iris.api.*;
import dev.iris.storagejdbc.Database;

/** Durable registration and attempt transitions for Java, HTTP and caller actions. */
final class ActionStore {
  private final RunLease lease;
  private final Database db;
  private final RunStreams streams;
  private final String worker;

  ActionStore(RunLease lease, RunStreams streams) {
    this.lease = lease;
    this.db = lease.db();
    this.worker = lease.worker();
    this.streams = streams;
  }

  ObjectNode registerAction(JsonNode call, JsonNode cfg, JsonNode args) {
    boolean writing = cfg.path("effect").asText().equals("write");
    String hash = Json.sha256(Json.canonical(args));
    return lease.write(
        writing,
        () -> {
          var recorded =
              db.optional(
                  "SELECT * FROM iris_action WHERE run_id=? AND provider_tool_call_id=? FOR"
                      + " UPDATE",
                  lease.runId(),
                  call.path("id").asText());
          if (recorded != null) {
            if (!recorded.path("tool_version_id").asText().equals(cfg.path("_version_id").asText())
                || !recorded.path("arguments_hash").asText().equals(hash))
              throw new Failure(409, "ACTION_REQUEST_CONFLICT", "已记录的动作请求与检查点不一致");
            // A different run could have left a write unresolved while this one waited.
            if (writing
                && "requested".equals(recorded.path("status").asText())
                && recorded.path("approval").isObject()
                && db.optional(
                        """
                        SELECT id FROM iris_action WHERE session_id=? AND tool_id=? AND effect='write'
                        AND status IN ('executing','unknown') LIMIT 1
                        """,
                        lease.sessionId(),
                        recorded.path("tool_id").asText())
                    != null) throw new Failure(409, "OPERATION_PENDING", "同一工具存在执行中或结果未知的写操作");
            return recorded;
          }
          String tool = cfg.path("_config_key").asText();
          var run = lease.run();
          boolean simulation = writing && RunMode.internal(run);
          boolean manual =
              RunMode.TOOL_SIMULATION.value.equals(run.path("mode").asText())
                  && !dev.iris.authorization.Policy.knowledgeTool(cfg);
          String executor = manual ? "caller" : cfg.path("execution_mode").asText();
          if (writing
              && (simulation
                  ? db.count(
                          "SELECT COUNT(*) FROM iris_action WHERE session_id=? AND effect='write'"
                              + " AND status IN"
                              + " ('awaiting_approval','requested','executing','unknown')",
                          lease.sessionId())
                      > 0
                  : hasPendingWrite(tool, hash))) return null;
          String id = Json.id("act");
          ObjectNode executionContext = ToolContexts.freeze(db, lease.runId(), id);
          boolean approval = writing && cfg.at("/approval/required").asBoolean();
          db.update(
              "INSERT INTO"
                  + " iris_action(id,session_id,run_id,tool_version_id,tool_id,operation_key,provider_tool_call_id,execution_mode,effect,arguments_json,arguments_hash,execution_context_json,status,approval_expires_at)"
                  + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,DATE_ADD(UTC_TIMESTAMP(3),INTERVAL ?"
                  + " SECOND))",
              id,
              lease.sessionId(),
              lease.runId(),
              cfg.path("_version_id").asText(),
              tool,
              writing ? (simulation ? "sim-" + id : id) : null,
              call.path("id").asText(),
              executor,
              cfg.path("effect").asText(),
              args.toString(),
              hash,
              executionContext.toString(),
              approval ? "awaiting_approval" : "requested",
              approval ? cfg.at("/approval/timeout_seconds").asInt(86400) : null);
          streams.publish(
              lease.runId(),
              approval ? "tool.awaiting_approval" : "tool.requested",
              Json.obj("action_id", id, "tool", tool, "execution_mode", executor));
          db.event(
              lease.sessionId(),
              lease.runId(),
              approval ? "action.awaiting_approval" : "action.requested",
              Json.obj("action_id", id, "tool", tool, "arguments", args));
          return db.one("SELECT * FROM iris_action WHERE id=?", id);
        });
  }

  // A prior read rejected by the matches contract cannot substantiate the same request.
  boolean mismatched(JsonNode tool, JsonNode args) {
    for (var row :
        db.rows(
            "SELECT result_json FROM iris_action WHERE run_id=? AND tool_version_id=? AND"
                + " arguments_hash=? AND status='failed'",
            lease.runId(),
            tool.path("_version_id").asText(),
            Json.sha256(Json.canonical(args))))
      if (row.at("/result/error/code").asText().equals("INAPPLICABLE_RESULT")) return true;
    return false;
  }

  // Only unresolved writes can block a new Action. Never infer intent from business fields.
  boolean hasPendingWrite(String tool, String hash) {
    return db.optional(
            "SELECT a.id FROM iris_action a JOIN iris_session s ON s.id=a.session_id JOIN iris_run"
                + " r ON r.id=a.run_id WHERE s.app_id=? AND a.tool_id=? AND a.effect='write' AND"
                + " (a.operation_key IS NULL OR a.operation_key NOT LIKE 'sim-%') AND a.status IN"
                + " ('awaiting_approval','requested','executing','unknown') AND (a.arguments_hash=?"
                + " OR (a.session_id=? AND a.status IN ('executing','unknown'))) AND (a.status IN"
                + " ('executing','unknown') OR r.status IN ('running','needs_action','queued'))"
                + " LIMIT 1",
            lease.appId(), tool, hash, lease.sessionId())
        != null;
  }

  static void cancelUnstarted(Database db, String rid) {
    db.update(
        "UPDATE iris_action SET status='cancelled',version=version+1 WHERE run_id=? AND status IN"
            + " ('requested','awaiting_approval')",
        rid);
  }

  void markExecuting(ObjectNode a) {
    lease.write(
        () -> {
          int changed =
              db.update(
                  "UPDATE iris_action SET status='executing',claim_owner=?,version=version+1"
                      + " WHERE id=? AND status='requested'",
                  worker,
                  a.path("id").asText());
          if (changed != 1) throw new Failure(409, "ACTION_NOT_CLAIMABLE", "动作状态已变化，无法重复执行");
          db.update(
              "INSERT INTO iris_action_attempt(id,action_id,attempt_no,executor_id,status)"
                  + " VALUES(?,?,1,?,'executing')",
              Json.id("attempt"),
              a.path("id").asText(),
              worker);
          return null;
        });
  }

  void finishAction(ObjectNode a, String status, JsonNode output) {
    // A valid late result is recorded even after cancel; terminal runs never restart.
    db.tx(
        () -> {
          db.one("SELECT id FROM iris_session WHERE id=? FOR UPDATE", lease.sessionId());
          int changed =
              db.update(
                  "UPDATE iris_action SET status=?,result_json=?,version=version+1 WHERE id=? AND"
                      + " status='executing' AND claim_owner=?",
                  status,
                  output.toString(),
                  a.path("id").asText(),
                  worker);
          if (changed == 0) {
            db.event(
                lease.sessionId(),
                lease.runId(),
                "action.late_result",
                Json.obj("action_id", a.path("id"), "worker_id", worker, "output", output));
            return null;
          }
          db.update(
              "UPDATE iris_action_attempt SET status=?,result_json=?,finished_at=UTC_TIMESTAMP(3)"
                  + " WHERE action_id=? AND executor_id=? AND status='executing'",
              status,
              output.toString(),
              a.path("id").asText(),
              worker);
          streams.publish(
              lease.runId(),
              "tool." + status,
              Json.obj("action_id", a.path("id"), "status", status));
          db.event(
              lease.sessionId(),
              lease.runId(),
              "action." + status,
              Json.obj("action_id", a.path("id").asText(), "output", output));
          return null;
        });
  }
}
