package dev.iris.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.iris.api.*;
import dev.iris.core.Schemas;
import java.util.*;

/** Test-only transport. Its receipt ledger is independent of the action/result being graded. */
final class ToolSimulation {
  static void validate(JsonNode rules) {
    if (!rules.isArray() || rules.size() > 100)
      throw new Failure(400, "INVALID_SIMULATION", "每个工具最多 100 条模拟规则");
    for (var r : rules) {
      if (!r.path("when").isObject()
          || !Set.of("success", "empty", "multiple", "rejected", "timeout", "unknown")
              .contains(r.path("kind").asText())
          || (r.has("applied") && !r.path("applied").isBoolean())
          || (!Set.of("timeout", "unknown").contains(r.path("kind").asText()) && !r.has("output")))
        throw new Failure(400, "INVALID_SIMULATION", "规则需要 when 对象、kind 和对应 output");
    }
  }

  static ObjectNode match(JsonNode rules, JsonNode args) {
    for (var rule : rules) if (Json.subset(rule.path("when"), args)) return rule.deepCopy();
    throw new Failure(422, "SIMULATION_MISSING", "没有匹配的模拟返回，未执行真实工具");
  }

  static JsonNode deliver(JsonNode rule) {
    return switch (rule.path("kind").asText()) {
      case "timeout" ->
          throw new Failure(
              504,
              rule.path("applied").asBoolean() ? "TOOL_RESULT_UNKNOWN" : "TOOL_TIMEOUT",
              "模拟请求超时");
      case "unknown" -> throw new Failure(502, "TOOL_RESULT_UNKNOWN", "模拟回执丢失");
      default -> rule.path("output");
    };
  }

  static JsonNode execute(
      RunLease lease, JsonNode config, JsonNode tool, JsonNode args, JsonNode action) {
    var rule = match(config.path("_simulation").path(tool.path("name").asText()), args);
    if (ToolContract.writing(tool) && !rule.has("applied"))
      throw new Failure(422, "SIMULATION_MISSING", "模拟写入必须独立声明 applied");
    var applied = ToolContract.writing(tool) && rule.path("applied").asBoolean();
    var entry =
        Json.obj(
            "action_id",
            action.path("id"),
            "tool",
            tool.path("name"),
            "kind",
            rule.path("kind"),
            "applied",
            applied,
            "receipt",
            rule.path("receipt"));
    lease.write(
        () -> {
          lease.db().event(lease.sessionId(), lease.runId(), "simulation.result", entry);
          return null;
        });
    return deliver(rule);
  }

  static ObjectNode debug(JsonNode tool, JsonNode body) {
    var args = body.path("arguments");
    Schemas.validate(tool.path("input_schema"), args);
    validate(body.path("rules"));
    var rule = match(body.path("rules"), args);
    try {
      var output = deliver(rule);
      if (tool.has("output_schema")) Schemas.validate(tool.path("output_schema"), output);
      ToolContract.applicable(tool, args, output);
      return ToolContract.response(tool, ToolContract.status(tool, output), output)
          .put("kind", rule.path("kind").asText());
    } catch (Failure e) {
      return Json.obj(
          "kind",
          rule.path("kind"),
          "status",
          ToolContract.writing(tool) && !e.code().equals("TOOL_TIMEOUT") ? "unknown" : "failed",
          "error",
          e.code(),
          "message",
          e.getMessage());
    }
  }
}
