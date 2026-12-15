package dev.iris.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.iris.api.*;
import dev.iris.storagejdbc.Database;
import java.util.Set;

/** The caller owns reviewer identity and policy. Iris accepts one decision per frozen action. */
final class ActionApprovals {
  private ActionApprovals() {}

  static void validate(JsonNode body) {
    if (!body.isObject()
        || !Set.of("approve", "reject").contains(body.path("decision").asText())
        || !body.path("operator_id").isTextual()
        || body.path("operator_id").asText().isBlank()
        || body.path("operator_id").asText().length() > 128
        || (body.has("reason")
            && (!body.path("reason").isTextual() || body.path("reason").asText().length() > 1024)))
      throw new Failure(400, "INVALID_DECISION", "需提供 approve 或 reject、操作人标识和可选原因");
    body.fieldNames()
        .forEachRemaining(
            k -> {
              if (!Set.of("decision", "operator_id", "reason").contains(k))
                throw new Failure(400, "INVALID_DECISION", "审批仅接收 decision、operator_id 和 reason");
            });
  }

  // Lock order matches cancel and claim. The DB clock arbitrates even between sweeps.
  static void decide(Database db, String sid, String rid, String aid, JsonNode decision) {
    db.one("SELECT id FROM iris_session WHERE id=? FOR UPDATE", sid);
    var run =
        db.one(
            "SELECT status,stop_reason FROM iris_run WHERE id=? AND session_id=? FOR UPDATE",
            rid,
            sid);
    var action =
        db.one(
            "SELECT status,IF(approval_expires_at<=UTC_TIMESTAMP(3),1,0) AS expired,"
                + " UTC_TIMESTAMP(3) AS decided_at FROM iris_action WHERE id=? AND run_id=? FOR"
                + " UPDATE",
            aid,
            rid);
    boolean timeout = decision == null;
    if (!"needs_action".equals(run.path("status").asText())
        || !"approval_required".equals(run.path("stop_reason").asText())
        || !"awaiting_approval".equals(action.path("status").asText())) {
      if (timeout) return;
      throw new Failure(409, "ACTION_NOT_PENDING", "该动作已不在等待审批");
    }
    if ((action.path("expired").asInt() == 1) != timeout) {
      if (timeout) return;
      throw new Failure(409, "APPROVAL_EXPIRED", "审批已过期");
    }
    ObjectNode audit = timeout ? Json.obj("decision", "expired") : decision.deepCopy();
    audit.set("decided_at", action.path("decided_at"));
    boolean passed = "approve".equals(audit.path("decision").asText());
    String state = passed ? "requested" : timeout ? "expired" : "rejected";
    // Reviewer metadata and free-form internal comments never enter the model transcript.
    var result =
        passed
            ? null
            : Json.obj(
                    "status",
                    "rejected",
                    "executed",
                    false,
                    "error",
                    Json.obj("code", timeout ? "APPROVAL_EXPIRED" : "APPROVAL_REJECTED"))
                .toString();
    db.update(
        "UPDATE iris_action SET"
            + " status=?,approval_json=?,result_json=?,updated_at=UTC_TIMESTAMP(3),version=version+1"
            + " WHERE id=?",
        state,
        audit.toString(),
        result,
        aid);
    db.event(sid, rid, "action.decision", Json.obj("action_id", aid, "approval", audit));
    if (db.optional(
            "SELECT id FROM iris_action WHERE run_id=? AND status='awaiting_approval' LIMIT 1 FOR"
                + " UPDATE",
            rid)
        != null) return;
    // Replay only unanswered tool calls from the saved assistant message, under a fresh lease.
    db.update(
        """
        UPDATE iris_run SET status='queued',stop_reason=NULL,version=version+1,
          expires_at=TIMESTAMPADD(MICROSECOND,TIMESTAMPDIFF(MICROSECOND,updated_at,UTC_TIMESTAMP(3)),expires_at),
          updated_at=UTC_TIMESTAMP(3) WHERE id=?
        """,
        rid);
    db.wake(rid);
  }

  static void expire(Database db) {
    for (var row :
        db.rows(
            """
            SELECT a.id,a.run_id,a.session_id FROM iris_action a JOIN iris_run r ON r.id=a.run_id
            WHERE a.status='awaiting_approval' AND a.approval_expires_at<=UTC_TIMESTAMP(3)
              AND r.status='needs_action' AND r.stop_reason='approval_required'
            ORDER BY a.approval_expires_at LIMIT 100
            """))
      db.tx(
          () -> {
            decide(
                db,
                row.path("session_id").asText(),
                row.path("run_id").asText(),
                row.path("id").asText(),
                null);
            return null;
          });
  }
}
