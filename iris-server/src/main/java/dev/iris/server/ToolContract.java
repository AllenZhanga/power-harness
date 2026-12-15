package dev.iris.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.iris.api.*;
import java.util.*;

/** Maps provider values to business outcomes. Never infer success from transport status. */
final class ToolContract {
  private static Failure invalid(String message) {
    return new Failure(422, "INVALID_TOOL_CONTRACT", message);
  }

  static void pointer(String path) {
    if (!path.startsWith("/") || path.matches(".*~(?![01]).*"))
      throw invalid("字段路径须为 JSON Pointer");
  }

  static void validate(JsonNode tool) {
    if (tool.has("approval")) {
      var rule = tool.path("approval");
      if (!writing(tool) || !rule.path("required").isBoolean())
        throw invalid("approval 仅用于写工具，required 应为布尔值");
      rule.fieldNames()
          .forEachRemaining(
              k -> {
                if (!Set.of("required", "timeout_seconds").contains(k))
                  throw invalid("未知审批字段 " + k);
              });
      var timeout = rule.path("timeout_seconds");
      if (rule.has("timeout_seconds")
          && (!timeout.isIntegralNumber()
              || !timeout.canConvertToInt()
              || timeout.asInt() < 1
              || timeout.asInt() > 86400)) throw invalid("审批有效期为 1–86400 秒");
    }
    if (!tool.has("contract")) return;
    var c = tool.path("contract");
    if (!c.isObject()) throw invalid("contract 应为对象");
    c.fieldNames()
        .forEachRemaining(
            k -> {
              if (!Set.of("outcome", "history_seconds", "matches").contains(k))
                throw invalid("未知契约字段 " + k);
            });
    if (c.has("matches")) {
      if (writing(tool) || !c.path("matches").isObject() || c.path("matches").isEmpty())
        throw invalid("matches 仅用于查询工具，要求输入路径到返回路径的映射");
      c.path("matches")
          .fields()
          .forEachRemaining(
              e -> {
                pointer(e.getKey());
                pointer(e.getValue().asText());
              });
    }
    if (c.has("history_seconds")
        && (!c.path("history_seconds").isIntegralNumber()
            || c.path("history_seconds").asLong() < 1
            || c.path("history_seconds").asLong() > 2592000)) throw invalid("回执有效期为 1–2592000 秒");
    if (!writing(tool) && c.has("history_seconds")) throw invalid("只有写工具可以配置回执有效期");
    if (!c.has("outcome")) return;
    var rule = c.path("outcome");
    if (!rule.isObject()) throw invalid("outcome 应为对象");
    rule.fieldNames()
        .forEachRemaining(
            k -> {
              if (!Set.of("path", "completed", "accepted", "rejected", "errors", "receipt")
                  .contains(k)) throw invalid("未知判定字段 " + k);
            });
    if (rule.has("errors") && !rule.path("errors").isObject()) throw invalid("errors 应为状态码到说明的映射");
    pointer(rule.path("path").asText());
    if (writing(tool) || rule.has("receipt")) pointer(rule.path("receipt").asText());
    var seen = new HashSet<JsonNode>();
    for (String key : List.of("completed", "accepted", "rejected")) {
      if (!rule.has(key) && !key.equals("completed")) continue;
      if (!rule.path(key).isArray() || rule.path(key).isEmpty()) throw invalid(key + " 需要非空数组");
      for (var v : rule.path(key))
        if (!v.isValueNode() || v.isNull() || !seen.add(v)) throw invalid("业务状态必须为互斥的非空标量");
    }
  }

  static boolean writing(JsonNode tool) {
    return "write".equals(tool.path("effect").asText());
  }

  static void recheck(JsonNode action, JsonNode config) {
    if (!writing(action)) return;
    for (var tool : config.path("tools")) {
      if (tool.path("_version_id").equals(action.path("tool_version_id"))
          && tool.path("_config_key").equals(action.path("tool_id"))
          && writing(tool)) {
        validate(tool);
        if (tool.at("/approval/required").asBoolean()
            && !"approve".equals(action.at("/approval/decision").asText()))
          throw new Failure(409, "APPROVAL_REQUIRED", "该动作尚未获批");
        if (!Json.sha256(Json.canonical(action.path("arguments")))
            .equals(action.path("arguments_hash").asText()))
          throw new Failure(409, "ACTION_REQUEST_CONFLICT", "动作参数与原始请求不一致");
        return;
      }
    }
    throw new Failure(403, "TOOL_NOT_ALLOWED", "写操作与本轮授权的工具版本不一致");
  }

  /** An incompatible read is a negative observation, never material for a later answer. */
  static void applicable(JsonNode tool, JsonNode args, JsonNode output) {
    tool.at("/contract/matches")
        .fields()
        .forEachRemaining(
            e -> {
              var expected = args.at(e.getKey());
              if (expected.isMissingNode()
                  || expected.isNull()
                  || !expected.equals(output.at(e.getValue().asText())))
                throw new Failure(
                    422,
                    "INAPPLICABLE_RESULT",
                    e.getKey() + " 与返回的 " + e.getValue().asText() + " 不一致或缺失，不能作为本次依据。");
            });
  }

  static ObjectNode outcome(JsonNode tool, JsonNode output) {
    var rule = tool.at("/contract/outcome");
    if (rule.isMissingNode()) return Json.obj("state", "unverified");
    var code = output.at(rule.path("path").asText());
    for (var state : List.of("completed", "accepted", "rejected")) {
      for (var value : rule.path(state)) {
        if (!code.equals(value)) continue;
        var out = Json.obj("state", state);
        if (state.equals("rejected")) {
          if (rule.path("errors").has(code.asText()))
            out.set("reason", rule.path("errors").path(code.asText()));
        } else if (rule.has("receipt")) {
          var receipt = output.at(rule.path("receipt").asText());
          if (!(receipt.isIntegralNumber() || receipt.isTextual())
              || !receipt.asText().matches("[\\p{L}\\p{N}._:/-]{1,128}"))
            return Json.obj("state", "unknown");
          out.set("receipt", receipt);
        }
        return out;
      }
    }
    return Json.obj("state", "unknown");
  }

  static String status(JsonNode tool, JsonNode output) {
    return switch (outcome(tool, output).path("state").asText()) {
      case "rejected" -> "failed";
      case "unknown" -> writing(tool) ? "unknown" : "failed";
      default -> "succeeded";
    };
  }

  static ObjectNode response(JsonNode tool, String status, JsonNode output) {
    var result = Json.obj("status", status, "output", output);
    if (tool.path("contract").has("outcome")) result.set("business", outcome(tool, output));
    return result;
  }

  static String description(JsonNode t) {
    String text = t.path("description").asText();
    if (t.has("guidance")) text += "\nguidance: " + t.path("guidance");
    // The provider needs result semantics, never the platform's approval policy.
    var resultRules = Json.obj();
    for (var field : List.of("matches", "outcome"))
      if (t.path("contract").has(field)) resultRules.set(field, t.path("contract").path(field));
    if (!resultRules.isEmpty()) text += "\ncontract: " + resultRules;
    return text;
  }
}
