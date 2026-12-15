package dev.iris.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.iris.api.Failure;

/** JSON API envelope; JSON delivery supports text reply plus structured result. */
public final class OutputContract {
  private OutputContract() {}

  public static boolean requiresRespond(JsonNode agent) {
    return agent.path("require_respond").asBoolean(false);
  }

  public static void validateConfiguration(JsonNode agent) {
    if (agent.has("require_respond") && !agent.path("require_respond").isBoolean())
      throw new Failure(422, "INVALID_OUTPUT_CONFIG", "require_respond 必须是布尔值");
    if (requiresRespond(agent) && agent.path("output_format").asText("text").equals("json"))
      throw new Failure(422, "INVALID_OUTPUT_CONFIG", "显式结束状态仅用于文本交付");
    if (!java.util.Set.of("text", "json").contains(agent.path("output_format").asText("text")))
      throw new Failure(422, "INVALID_OUTPUT_CONFIG", "output_format 必须为 text 或 json");
    if (agent.hasNonNull("output_schema")
        && !agent.path("output_format").asText("text").equals("json"))
      throw new Failure(422, "INVALID_OUTPUT_CONFIG", "业务 Schema 仅用于 JSON 返回格式");
    if (agent.has("reply_instructions") && !agent.path("reply_instructions").isTextual())
      throw new Failure(422, "INVALID_OUTPUT_CONFIG", "reply_instructions 必须是文本");
  }

  public static ObjectNode nativeOutput(JsonNode agent, String text) {
    if (requiresRespond(agent))
      throw new Failure(422, "RESPOND_REQUIRED", "必须独立调用 respond 提交状态和答复，不能用正文结束");
    if (!agent.path("output_format").asText("text").equals("json"))
      return dev.iris.api.Json.obj("status", "completed", "reply", text);
    JsonNode value;
    try {
      value = dev.iris.api.Json.parseStrict(text);
    } catch (Exception invalid) {
      throw new Failure(422, "INVALID_JSON_OUTPUT", "JSON 格式需要完整有效的 JSON，不自动修补");
    }
    if (!value.isObject() && !value.isArray())
      throw new Failure(422, "INVALID_JSON_OUTPUT", "业务 JSON 需要对象或数组");
    return dev.iris.api.Json.obj("status", "completed", "result", value);
  }

  public static ObjectNode normalize(JsonNode agent, ObjectNode output) {
    validateConfiguration(agent);
    output
        .fieldNames()
        .forEachRemaining(
            key -> {
              if (!java.util.Set.of("status", "reply", "result", "handoff").contains(key))
                throw new Failure(422, "INVALID_MODEL_OUTPUT", "未知回复字段：" + key);
            });
    if (requiresRespond(agent)) {
      boolean handoff = output.path("status").asText().equals("handoff");
      if (handoff != output.has("handoff")
          || (handoff && (!output.path("handoff").isObject() || output.path("handoff").isEmpty())))
        throw new Failure(422, "INVALID_MODEL_OUTPUT", "仅 handoff 状态须提供非空 handoff 对象");
      if (!output.path("reply").isTextual() || output.path("reply").asText().isBlank())
        throw new Failure(422, "INVALID_MODEL_OUTPUT", "明确结束状态时 reply 必须为非空字符串");
    } else if (!output.has("status")) output.put("status", "completed");
    if (!java.util.Set.of("completed", "needs_input", "handoff")
        .contains(output.path("status").asText()))
      throw new Failure(422, "INVALID_MODEL_OUTPUT", "无效结束状态");
    if (agent.path("output_format").asText("text").equals("text") && output.has("result"))
      throw new Failure(422, "INVALID_MODEL_OUTPUT", "文本格式使用 reply；需要业务 JSON 时选择 JSON 返回格式");
    if (output.has("reply") && !output.path("reply").isTextual() && !output.path("reply").isArray())
      throw new Failure(422, "INVALID_MODEL_OUTPUT", "reply 必须为文字或内容片段");
    if (output.path("reply").isArray()) {
      if (output.path("reply").isEmpty() || output.path("reply").size() > 100)
        throw new Failure(422, "INVALID_MODEL_OUTPUT", "reply 内容片段需要 1–100 项");
      for (var part : output.path("reply")) {
        if (!part.isObject() || !part.path("type").isTextual())
          throw new Failure(422, "INVALID_MODEL_OUTPUT", "reply 片段必须为带 type 的对象");
        String type = part.path("type").asText();
        if (type.equals("text")) {
          if (!part.path("text").isTextual())
            throw new Failure(422, "INVALID_MODEL_OUTPUT", "text 片段需要 text 字符串");
        } else if (java.util.Set.of("image", "audio").contains(type)) {
          if (!part.path("resource_ref").isTextual()
              || part.path("resource_ref").asText().isBlank())
            throw new Failure(422, "INVALID_MODEL_OUTPUT", "媒体片段需要 resource_ref");
        } else throw new Failure(422, "INVALID_MODEL_OUTPUT", "未知 reply 片段类型");
      }
    }
    if (output.has("result")
        && !output.path("result").isObject()
        && !output.path("result").isArray())
      throw new Failure(422, "INVALID_MODEL_OUTPUT", "result 必须为 JSON 对象或数组");
    if (output.path("status").asText().equals("completed")
        && agent.path("output_format").asText("text").equals("json")
        && !output.has("result")) throw new Failure(422, "SCHEMA_VALIDATION", "完成时缺少已配置的业务 result");
    if (!output.has("reply") && !output.has("result") && !output.has("handoff"))
      throw new Failure(422, "INVALID_MODEL_OUTPUT", "缺少回复、业务结果或交接信息");
    return output.deepCopy();
  }
}
