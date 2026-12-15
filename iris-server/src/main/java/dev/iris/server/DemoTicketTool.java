package dev.iris.server;

import com.fasterxml.jackson.databind.JsonNode;
import dev.iris.api.*;
import dev.iris.spi.ToolExecutor;
import dev.iris.storagejdbc.Database;

/** Example Java extension with durable idempotency. Creates TEST tickets only. */
public final class DemoTicketTool implements ToolExecutor {
  private final Database db;

  public DemoTicketTool(Database db) {
    this.db = db;
  }

  public String name() {
    return "demo.ticket";
  }

  public boolean sandboxSafe() {
    return true;
  }

  public JsonNode execute(JsonNode args, Context context) {
    return db.tx(
        () -> {
          db.update(
              "INSERT IGNORE INTO iris_demo_ticket(id,operation_key,input_json) VALUES(?,?,?)",
              "TEST-JAVA-" + Json.id("t"),
              context.idempotencyKey(),
              args.toString());
          return Json.obj(
              "ticket_id",
              db.one(
                      "SELECT id FROM iris_demo_ticket WHERE operation_key=?",
                      context.idempotencyKey())
                  .path("id"),
              "environment",
              "sandbox",
              "execution_context_sha256",
              Json.sha256(Json.canonical(context.executionContext())));
        });
  }
}
