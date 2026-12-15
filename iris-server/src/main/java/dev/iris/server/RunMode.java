package dev.iris.server;

import com.fasterxml.jackson.databind.JsonNode;

/** Execution is selected by a trusted entry point, never by the tenant or environment name. */
enum RunMode {
  LIVE("live"),
  TOOL_SIMULATION("tool_simulation"),
  TEST("test");

  static final String MANUAL = "_playground_simulation";
  final String value;

  RunMode(String value) {
    this.value = value;
  }

  static RunMode session(JsonNode config) {
    if (config.has("_trial_execution_id") || config.has("_simulation")) return TEST;
    return config.path(MANUAL).asBoolean() ? TOOL_SIMULATION : LIVE;
  }

  static boolean internal(JsonNode run) {
    String mode = run.path("mode").asText();
    return TOOL_SIMULATION.value.equals(mode)
        || TEST.value.equals(mode)
        || run.path("principal").has("trial")
        || session(run.at("/snapshot/config")) != LIVE;
  }
}
