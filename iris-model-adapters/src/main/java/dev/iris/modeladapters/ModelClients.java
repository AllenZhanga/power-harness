package dev.iris.modeladapters;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.iris.api.*;
import dev.iris.spi.*;
import java.util.*;

/** Shared selection and wire parameters for normal chat, connection probes and output review. */
public final class ModelClients {
  private ModelClients() {}

  private static final Set<String> RESERVED =
      Set.of(
          "model",
          "messages",
          "tools",
          "tool_choice",
          "n",
          "stream",
          "max_tokens",
          "max_completion_tokens",
          "response_format",
          "api_key",
          "authorization",
          "headers",
          "base_url");

  public static ModelClient chat(JsonNode model, Secrets secrets) {
    return switch (model.path("provider").asText()) {
      case "mock" -> new MockModelClient();
      case "deepseek", "openai-compatible" -> {
        validate(model);
        yield new ChatCompletionsClient(secrets, model);
      }
      default -> throw new Failure(422, "UNSUPPORTED_PROVIDER", "没有对应的 Chat 模型适配器");
    };
  }

  public static AsrModelClient asr(JsonNode model, Secrets secrets) {
    return switch (model.path("provider").asText()) {
      case "deepseek-asr" -> new DeepSeekAsrClient(secrets);
      case "openai-compatible-asr" -> {
        validate(model);
        yield new OpenAiAsrClient(secrets);
      }
      default -> throw new Failure(422, "UNSUPPORTED_PROVIDER", "没有对应的 ASR 适配器");
    };
  }

  public static void validate(JsonNode model) {
    ModelEndpoints.base(model);
    Json.required(model, "model_id");
    if (model.has("secret_ref") && !model.path("secret_ref").isNull())
      Json.required(model, "secret_ref");
    for (String flag : List.of("streaming", "vision"))
      if (model.has(flag) && !model.path(flag).isBoolean()) throw invalid(flag + " 必须是布尔值");
    if (!Set.of("max_tokens", "max_completion_tokens")
        .contains(model.path("token_limit_field").asText("max_tokens")))
      throw invalid("token_limit_field 只能是 max_tokens 或 max_completion_tokens");
    if (!Set.of("json_object", "prompt").contains(model.path("json_mode").asText("json_object")))
      throw invalid("json_mode 只能是 json_object 或 prompt");
    if (model.has("request_options")) {
      if (!model.path("request_options").isObject()
          || model.path("request_options").toString().length() > 8000)
        throw invalid("request_options 需要不超过8000字符的 JSON 对象");
      model
          .path("request_options")
          .fieldNames()
          .forEachRemaining(
              key -> {
                if (!key.matches("[A-Za-z_][A-Za-z0-9_]{0,63}") || RESERVED.contains(key))
                  throw invalid("供应商参数不能覆盖运行协议字段：" + key);
                if (model.path("provider").asText().endsWith("-asr")
                    && (!Set.of("language", "prompt").contains(key)
                        || !model.path("request_options").path(key).isTextual()))
                  throw invalid("ASR 扩展参数仅支持 language、prompt 文本");
              });
    }
  }

  public static ObjectNode parameters(JsonNode model, int maxTokens) {
    ObjectNode value =
        Json.obj(
            "model", model.path("model_id"), "stream", model.path("streaming").asBoolean(true));
    value.put(model.path("token_limit_field").asText("max_tokens"), maxTokens);
    if (model.path("provider").asText().equals("deepseek")) {
      value.set("thinking", Json.obj("type", Json.text(model, "thinking", "disabled")));
      value.set("stream_options", Json.obj("include_usage", true));
    }
    model
        .path("request_options")
        .fields()
        .forEachRemaining(e -> value.set(e.getKey(), e.getValue()));
    if (model.has("response_format") && !model.path("json_mode").asText().equals("prompt"))
      value.set("response_format", model.path("response_format"));
    return value;
  }

  private static Failure invalid(String message) {
    return new Failure(422, "INVALID_MODEL_CONFIG", message);
  }
}
