package dev.iris.spi;

import com.fasterxml.jackson.databind.JsonNode;

/** Implement as a Spring bean in the host application; Registry names must be unique. */
public interface ToolExecutor {
  record Context(
      String runId,
      String sessionId,
      String actionId,
      String idempotencyKey,
      JsonNode configuration,
      JsonNode executionContext) {
    public Context {
      configuration = configuration.deepCopy();
      executionContext = executionContext.deepCopy();
    }
  }

  String name();

  JsonNode execute(JsonNode arguments, Context context);

  default boolean sandboxSafe() {
    return false;
  }
}
