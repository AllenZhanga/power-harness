package dev.iris.modeladapters;

import com.fasterxml.jackson.databind.node.*;
import dev.iris.api.*;
import dev.iris.spi.ModelClient;
import java.io.*;
import java.util.*;
import java.util.function.Consumer;

/** Aggregates actual provider SSE chunks and emits only public content/tool deltas. */
public final class ChatStream {
  private ChatStream() {}

  public static ModelClient.Response read(InputStream input, Consumer<ObjectNode> sink, long start)
      throws IOException {
    StringBuilder content = new StringBuilder();
    StringBuilder reasoning = new StringBuilder();
    Map<Integer, ObjectNode> calls = new TreeMap<>();
    ObjectNode[] usage = {Json.obj()};
    boolean[] ended = {false};
    try (var reader =
        new BufferedReader(new InputStreamReader(input, java.nio.charset.StandardCharsets.UTF_8))) {
      StringBuilder data = new StringBuilder();
      String line;
      while ((line = reader.readLine()) != null) {
        if (line.isEmpty()) {
          if (data.isEmpty()) continue;
          String value = data.toString();
          data.setLength(0);
          if (value.equals("[DONE]")) {
            ended[0] = true;
            break;
          }
          var frame = Json.parse(value);
          if (frame.path("usage").isObject()) usage[0] = (ObjectNode) frame.path("usage");
          String reason = frame.path("choices").path(0).path("finish_reason").asText("");
          if (!reason.isEmpty() && !java.util.Set.of("stop", "tool_calls").contains(reason))
            throw new Failure(502, "MODEL_STREAM_INCOMPLETE", "模型流未正常完成：" + reason);
          var delta = frame.path("choices").path(0).path("delta");
          if (!delta.isObject()) continue;
          ObjectNode safe = Json.obj();
          if (delta.path("reasoning_content").isTextual())
            reasoning.append(delta.path("reasoning_content").asText());
          if (delta.path("content").isTextual()) {
            content.append(delta.path("content").asText());
            safe.set("content", delta.path("content"));
          }
          if (delta.path("tool_calls").isArray()) {
            safe.set("tool_calls", delta.path("tool_calls"));
            for (var part : delta.path("tool_calls")) {
              int index = part.path("index").asInt();
              ObjectNode call =
                  calls.computeIfAbsent(
                      index,
                      i ->
                          Json.obj(
                              "id",
                              "",
                              "type",
                              "function",
                              "function",
                              Json.obj("name", "", "arguments", "")));
              if (part.hasNonNull("id")) call.put("id", part.path("id").asText());
              var f = (ObjectNode) call.path("function");
              if (part.path("function").hasNonNull("name"))
                f.put(
                    "name", f.path("name").asText() + part.path("function").path("name").asText());
              if (part.path("function").hasNonNull("arguments"))
                f.put(
                    "arguments",
                    f.path("arguments").asText()
                        + part.path("function").path("arguments").asText());
            }
          }
          if (content.length()
                  + reasoning.length()
                  + calls.values().stream().mapToInt(x -> x.toString().length()).sum()
              > 1000000) throw new Failure(502, "MODEL_OUTPUT_LIMIT", "模型流输出过大");
          if (!safe.isEmpty()) sink.accept(safe);
        } else if (line.startsWith("data:")) {
          if (!data.isEmpty()) data.append('\n');
          data.append(line.substring(5).stripLeading());
          if (data.length() > 1000000) throw new Failure(502, "MODEL_OUTPUT_LIMIT", "模型流帧过大");
        }
      }
    }
    if (!ended[0]) throw new Failure(502, "MODEL_STREAM_TRUNCATED", "模型流中断，未收到结束标记");
    ObjectNode message = Json.obj("role", "assistant");
    if (!reasoning.isEmpty()) message.put("reasoning_content", reasoning.toString());
    if (!content.isEmpty()) message.put("content", content.toString());
    if (!calls.isEmpty()) message.set("tool_calls", Json.MAPPER.valueToTree(calls.values()));
    return new ModelClient.Response(message, usage[0], (System.nanoTime() - start) / 1000000);
  }
}
