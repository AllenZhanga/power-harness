package dev.iris.spi;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;

/** Exactly one provider request. No hidden retries or tool execution. */
public interface ModelClient {
  record Request(ObjectNode model, ArrayNode messages, ArrayNode tools, int maxOutputTokens) {}

  record Response(ObjectNode message, JsonNode usage, long durationMs) {}

  Response generate(Request request);

  default Response stream(Request request, java.util.function.Consumer<ObjectNode> delta) {
    throw new dev.iris.api.Failure(422, "UNSUPPORTED_MODEL_CAPABILITY", "模型不支持流式");
  }

  default JsonNode capabilities() {
    return dev.iris.api.Json.obj(
        "input_modalities",
        new String[] {"text"},
        "tool_calling",
        true,
        "streaming",
        false,
        "asr",
        false);
  }
}
