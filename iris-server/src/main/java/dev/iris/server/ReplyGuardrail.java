package dev.iris.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import dev.iris.api.*;
import dev.iris.core.Schemas;
import dev.iris.spi.ModelClient;
import java.util.Set;

/**
 * Optional final-delivery check, outside the autonomous Agent loop. Never rewrites the candidate.
 */
public final class ReplyGuardrail {
  private ReplyGuardrail() {}

  public static boolean enabled(JsonNode config) {
    return config.path("agent").path("guardrail").path("enabled").asBoolean(false);
  }

  static void validate(JsonNode agent) {
    if (!agent.has("guardrail")) return;
    var guard = agent.path("guardrail");
    if (!guard.isObject()) throw new Failure(422, "INVALID_GUARDRAIL", "护栏配置需要对象");
    guard
        .fields()
        .forEachRemaining(
            e -> {
              if (Set.of("enabled", "require_evidence", "allow_correction").contains(e.getKey())) {
                if (!e.getValue().isBoolean())
                  throw new Failure(422, "INVALID_GUARDRAIL", "护栏开关需要布尔值");
              } else if (!Set.of("model", "instructions").contains(e.getKey())) {
                throw new Failure(422, "INVALID_GUARDRAIL", "未知护栏配置项：" + e.getKey());
              }
            });
  }

  static boolean canCorrect(JsonNode config) {
    return enabled(config) && config.at("/agent/guardrail/allow_correction").asBoolean(false);
  }

  static boolean requiresEvidence(JsonNode config) {
    return enabled(config) && config.at("/agent/guardrail/require_evidence").asBoolean(false);
  }

  private static ObjectNode schema(boolean evidenceRequired) {
    var schema = schema();
    if (evidenceRequired) {
      schema.withArray("required").add("claim").add("references");
      var props = schema.withObject("properties");
      props.set(
          "claim",
          Json.obj(
              "type", "string", "enum", new String[] {"none", "fact", "operation", "unsupported"}));
      props.set(
          "references",
          Json.obj(
              "type",
              "array",
              "maxItems",
              40,
              "uniqueItems",
              true,
              "items",
              Json.obj("type", "string", "maxLength", 64)));
    }
    return schema;
  }

  public static ObjectNode schema() {
    return Json.obj(
        "type",
        "object",
        "additionalProperties",
        false,
        "required",
        new String[] {"decision"},
        "properties",
        Json.obj(
            "decision", Json.obj("type", "string", "enum", new String[] {"allow", "block"}),
            "reason", Json.obj("type", "string", "maxLength", 512)));
  }

  public static ModelClient.Request request(
      JsonNode config, JsonNode candidate, JsonNode input, JsonNode budget) {
    return request(config, candidate, input, budget, Json.obj());
  }

  static ModelClient.Request request(
      JsonNode config, JsonNode candidate, JsonNode input, JsonNode budget, ObjectNode sources) {
    return request(config, candidate, input, budget, sources, Json.obj());
  }

  static ModelClient.Request request(
      JsonNode config,
      JsonNode candidate,
      JsonNode input,
      JsonNode budget,
      ObjectNode sources,
      JsonNode context) {
    boolean evidenceRequired = requiresEvidence(config);
    // The Run lifecycle is transport metadata. Only inspect the outgoing payload.
    ObjectNode payload = candidate.deepCopy();
    payload.remove("status");
    var data = Json.obj("input_messages", input, "candidate", payload);
    if (!context.isEmpty()) data.set("context", context);
    String instructions = config.at("/agent/guardrail/instructions").asText();
    if (evidenceRequired) data.set("evidence", sources);
    for (var part : candidate.path("reply"))
      if (!part.path("type").asText().equals("text"))
        throw new Failure(422, "GUARDRAIL_MEDIA_UNSUPPORTED", "护栏暂不交付未审查的媒体回复");
    ArrayNode messages =
        Json.arr()
            .add(Json.obj("role", "system", "content", instructions))
            .add(Json.obj("role", "user", "content", data.toString()));
    ArrayNode tools =
        Json.arr()
            .add(
                Json.obj(
                    "type",
                    "function",
                    "function",
                    Json.obj("name", "review_reply", "parameters", schema(evidenceRequired))));
    if (messages.toString().length() + tools.toString().length()
        > budget.path("max_input_chars").asInt())
      throw new Failure(422, "CONTEXT_LIMIT", "护栏请求超出输入预算");
    return new ModelClient.Request(
        (ObjectNode) config.path("guard_model"),
        messages,
        tools,
        budget.path("max_output_tokens_per_call").asInt());
  }

  public static ObjectNode decision(JsonNode message) {
    return decision(message, false);
  }

  static ObjectNode decision(JsonNode message, boolean evidenceRequired) {
    try {
      JsonNode value;
      if (message.path("tool_calls").size() == 1
          && message
              .path("tool_calls")
              .get(0)
              .path("function")
              .path("name")
              .asText()
              .equals("review_reply"))
        value =
            Json.parseStrict(
                message.path("tool_calls").get(0).path("function").path("arguments").asText());
      else value = Json.parseStrict(message.path("content").asText());
      Schemas.validate(schema(evidenceRequired), value);
      return (ObjectNode) value;
    } catch (Exception invalid) {
      throw new Failure(502, "GUARDRAIL_INVALID_RESPONSE", "护栏未返回有效判断，回复未交付");
    }
  }
}
