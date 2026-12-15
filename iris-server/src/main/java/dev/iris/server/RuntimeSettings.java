package dev.iris.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.iris.api.*;
import java.util.*;

/** Explicit workspace defaults and ceilings; no invisible per-worker clamps. */
public final class RuntimeSettings {
  public static final List<String> BUDGETS =
      List.of(
          "max_model_calls",
          "max_tool_calls",
          "max_same_action_retries",
          "max_active_duration_ms",
          "max_input_chars",
          "max_output_tokens_per_call");

  private RuntimeSettings() {}

  public static void validate(JsonNode workspace) {
    if (workspace.has("default_model")) Json.required(workspace, "default_model");
    for (String key : BUDGETS) {
      var defaults = workspace.path("budget_defaults").path(key);
      var limits = workspace.path("budget_limits").path(key);
      long minimum = Set.of("max_tool_calls", "max_same_action_retries").contains(key) ? 0 : 1;
      if (!defaults.isIntegralNumber()
          || !limits.isIntegralNumber()
          || defaults.asLong() < minimum
          || limits.asLong() < defaults.asLong()
          || limits.asLong() > Integer.MAX_VALUE)
        throw new Failure(422, "BUDGET_RANGE", "平台参数无效：" + key);
    }
    if (workspace.has("probe_prompt") && !workspace.path("probe_prompt").isTextual())
      throw new Failure(422, "INVALID_PROMPT", "probe_prompt 必须为文本");
  }

  public static ObjectNode resolve(JsonNode workspace, JsonNode agent) {
    validate(workspace);
    ObjectNode values = Json.obj(), sources = Json.obj();
    if (agent.has("budget") && !agent.path("budget").isObject())
      throw new Failure(422, "BUDGET_RANGE", "budget 必须为对象");
    agent
        .path("budget")
        .fieldNames()
        .forEachRemaining(
            key -> {
              if (!BUDGETS.contains(key)) throw new Failure(422, "BUDGET_RANGE", "未知预算参数：" + key);
            });
    for (String key : BUDGETS) {
      JsonNode value =
          agent.path("budget").has(key)
              ? agent.path("budget").path(key)
              : workspace.path("budget_defaults").path(key);
      long min = Set.of("max_tool_calls", "max_same_action_retries").contains(key) ? 0 : 1;
      if (!value.isIntegralNumber()
          || value.asLong() < min
          || value.asLong() > workspace.path("budget_limits").path(key).asLong())
        throw new Failure(422, "BUDGET_RANGE", key + " 超出平台允许范围");
      values.set(key, value);
      sources.put(
          key,
          agent.path("budget").has(key)
              ? "agent.budget." + key
              : "workspace.budget_defaults." + key);
    }
    return Json.obj(
        "budget", values, "sources", sources, "limits", workspace.path("budget_limits"));
  }
}
