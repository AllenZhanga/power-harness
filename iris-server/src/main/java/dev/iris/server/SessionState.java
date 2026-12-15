package dev.iris.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** Shared storage under the session lock. Tasks and facts own separate keys. */
final class SessionState {
  static boolean current(JsonNode checkpoint, String subject) {
    for (var message : checkpoint.path("current_messages"))
      if (message.path("sender_id").asText().equals(subject)) return true;
    return false;
  }

  static ObjectNode state(RunLease lease) {
    return (ObjectNode)
        lease
            .db()
            .one("SELECT working_state_json FROM iris_session WHERE id=?", lease.sessionId())
            .path("working_state");
  }

  static void save(RunLease lease, ObjectNode state) {
    lease
        .db()
        .update(
            "UPDATE iris_session SET"
                + " working_state_json=?,version=version+1,updated_at=UTC_TIMESTAMP(3) WHERE id=?",
            state.toString(),
            lease.sessionId());
  }
}
