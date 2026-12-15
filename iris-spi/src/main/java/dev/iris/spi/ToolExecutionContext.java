package dev.iris.spi;

import com.fasterxml.jackson.databind.JsonNode;
import dev.iris.api.*;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

/** Transport encoding only; receivers must still authenticate Iris and enforce business access. */
public final class ToolExecutionContext {
  public static final String HEADER = "X-Iris-Execution-Context";

  private ToolExecutionContext() {}

  public static String header(JsonNode context) {
    byte[] bytes = Json.stringify(context).getBytes(StandardCharsets.UTF_8);
    if (!context.isObject() || bytes.length > 6000)
      throw new Failure(422, "EXECUTION_CONTEXT_LIMIT", "工具执行上下文大小超限或缺失");
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }
}
