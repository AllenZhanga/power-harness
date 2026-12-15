package dev.iris.server;

import com.fasterxml.jackson.databind.node.*;
import dev.iris.api.*;
import dev.iris.storagejdbc.Database;

/** Ownership and transaction boundary shared by the components of one run. */
record RunLease(
    Database db, String worker, String runId, String sessionId, String appId, long token) {
  ObjectNode run() {
    return db.one("SELECT * FROM iris_run WHERE id=?", runId());
  }

  void saveCheckpoint(ObjectNode checkpoint) {
    db.update(
        "UPDATE iris_run SET checkpoint_json=?,version=version+1 WHERE id=?",
        checkpoint.toString(),
        runId);
  }

  void guard() {
    if (db.count(
            "SELECT COUNT(*) FROM iris_run WHERE id=? AND status='running' AND worker_id=? AND"
                + " fencing_token=? AND lease_until>UTC_TIMESTAMP(3)",
            runId(),
            worker,
            token())
        == 0) throw new Failure(409, "LEASE_LOST", "运行已停止或执行租约已变化");
  }

  <T> T write(java.util.function.Supplier<T> task) {
    return write(false, task);
  }

  <T> T write(boolean lockApp, java.util.function.Supplier<T> task) {
    return db.tx(
        () -> {
          // Serialize write registration across sessions before taking the session lock, as in
          // RunService.
          if (lockApp) db.one("SELECT id FROM iris_client_app WHERE id=? FOR UPDATE", appId());
          db.one("SELECT id FROM iris_session WHERE id=? FOR UPDATE", sessionId());
          guard();
          return task.get();
        });
  }
}
