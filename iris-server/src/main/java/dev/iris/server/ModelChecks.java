package dev.iris.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import dev.iris.api.*;
import dev.iris.spi.ModelClient;
import dev.iris.storagejdbc.Database;
import java.util.*;

/** Synthetic conversations only. No tool is registered or executed during a probe. */
final class ModelChecks {
  static final List<String> CHECKS =
      List.of(
          "chat",
          "stream",
          "json",
          "tool",
          "sequential",
          "parallel",
          "vision",
          "vision_tool",
          "long_input");
  private final Database db;
  private final ModelClient client;
  private final ObjectNode model;
  private final ArrayNode requests = Json.arr();

  ModelChecks(Database db, ModelClient client, ObjectNode model) {
    this.db = db;
    this.client = client;
    this.model = model.deepCopy();
    this.model.remove("response_format");
  }

  static ArrayNode warnings(JsonNode agent, JsonNode model, JsonNode report) {
    var required = new LinkedHashSet<>(List.of("chat"));
    if (model.path("streaming").asBoolean(true)) required.add("stream");
    if (agent.path("output_format").asText().equals("json")) required.add("json");
    if (required.contains("json")
        || dev.iris.core.OutputContract.requiresRespond(agent)
        || !agent.path("tools").isEmpty()
        || !agent.path("skills").isEmpty()
        || !agent.path("knowledge_bases").isEmpty()
        || !agent.path("builtin_tools").isEmpty()) {
      required.add("tool");
      required.add("sequential");
    }
    if (model.path("vision").asBoolean()) {
      required.add("vision");
      if (required.contains("tool")) required.add("vision_tool");
    }
    var result = Json.arr();
    for (String name : required) {
      String status = report.path(name).path("status").asText("untested");
      if (!status.equals("passed")) result.add(Json.obj("check", name, "status", status));
    }
    return result;
  }

  ObjectNode run(String name, int length) {
    if (!CHECKS.contains(name) || length < 1024 || length > 128000)
      throw new Failure(400, "INVALID_PROBE", "能力名称无效，长输入范围为 1024–128000 字符");
    var result =
        Json.obj(
            "checked_at",
            java.time.Instant.now().toString(),
            "model_id",
            model.path("model_id"),
            "requests",
            requests);
    long started = System.nanoTime();
    try {
      check(name, length);
      result.put("status", "passed");
    } catch (Failure e) {
      result.put("status", "failed").put("code", e.code()).put("reason", e.getMessage());
    } catch (RuntimeException e) {
      result.put("status", "failed").put("reason", "端点未返回符合测试约定的响应");
    }
    return result.put("elapsed_ms", (System.nanoTime() - started) / 1000000);
  }

  private ObjectNode call(ArrayNode messages, ArrayNode tools, boolean stream) {
    var request = new ModelClient.Request(model, messages, tools, 512);
    var info =
        Json.obj(
            "input_chars",
            messages.toString().length(),
            "stream",
            stream,
            "tools",
            tools.size(),
            "max_tokens",
            512,
            "json_mode",
            model.has("response_format") ? model.path("json_mode").asText("json_object") : "off");
    requests.add(info);
    StringBuilder deltas = new StringBuilder();
    ModelClient transport =
        stream ? r -> client.stream(r, d -> deltas.append(d.path("content").asText(""))) : client;
    var response = ModelQuota.probe(db, transport, request);
    info.set("usage", response.usage());
    if (stream)
      require(
          !deltas.isEmpty()
              && deltas.toString().equals(response.message().path("content").asText()),
          "流式增量为空或与最终内容不一致");
    return response.message();
  }

  private static void require(boolean valid, String reason) {
    if (!valid) throw new Failure(422, "PROBE_MISMATCH", reason);
  }

  private void check(String name, int length) {
    String code = UUID.randomUUID().toString().substring(0, 8);
    var messages = Json.arr();
    var tools = Json.arr();
    var colors = List.of("red", "green", "blue");
    int color = java.util.concurrent.ThreadLocalRandom.current().nextInt(3);
    boolean vision = name.startsWith("vision");
    String target = vision ? colors.get(color) : code;
    String prompt =
        switch (name) {
          case "json" -> {
            model.set("response_format", Json.obj("type", "json_object"));
            yield "只输出 JSON 对象，value 字段为字符串 " + code;
          }
          case "vision", "vision_tool" ->
              "判断图片颜色，只能选 red、green 或 blue。"
                  + (name.equals("vision") ? "只输出颜色英文。" : "调用一次 echo_probe，参数 value 填颜色英文。");
          case "tool" -> "只调用一次 echo_probe，参数 value 填 " + code;
          case "parallel" -> "同一轮调用两次 echo_probe，value 分别为 " + code + " 和 second。";
          case "sequential" ->
              "先调用 echo_probe，value 为 " + code + "。收到结果后再次调用 echo_probe，value 为上一次返回的 next 值。";
          case "long_input" -> {
            String a = "密号 " + code + "。", b = "只输出开头的八位密号。";
            yield a + "文".repeat(length - a.length() - b.length()) + b;
          }
          default -> "只输出 " + code;
        };
    if (Set.of("tool", "vision_tool", "parallel", "sequential").contains(name))
      tools.add(
          Json.obj(
              "type",
              "function",
              "function",
              Json.obj(
                  "name",
                  "echo_probe",
                  "parameters",
                  Json.obj(
                      "type",
                      "object",
                      "required",
                      List.of("value"),
                      "properties",
                      Json.obj("value", Json.obj("type", "string")),
                      "additionalProperties",
                      false))));
    JsonNode content = TextNode.valueOf(prompt);
    if (vision)
      content =
          Json.arr()
              .add(Json.obj("type", "text", "text", prompt))
              .add(Json.obj("type", "image_url", "image_url", Json.obj("url", sample(color))));
    messages.add(Json.obj("role", "user", "content", content));
    var response = call(messages, tools, name.equals("stream"));
    if (name.equals("long_input"))
      ((ObjectNode) requests.get(0)).put("text_chars", prompt.length());
    if (tools.isEmpty()) {
      String text = response.path("content").asText().strip();
      if (name.equals("json"))
        require(Json.obj("value", target).equals(Json.parseStrict(text)), "JSON 结果与约定不符");
      else require(target.equalsIgnoreCase(text), "未准确返回指定内容");
      return;
    }
    expect(response, name.equals("parallel") ? Set.of(target, "second") : Set.of(target));
    if (name.equals("sequential")) {
      String next = UUID.randomUUID().toString().substring(0, 8);
      messages
          .add(response)
          .add(
              Json.obj(
                  "role",
                  "tool",
                  "tool_call_id",
                  response.at("/tool_calls/0/id"),
                  "content",
                  Json.obj("next", next).toString()));
      expect(call(messages, tools, false), Set.of(next));
    }
  }

  static void expect(JsonNode response, Set<String> expected) {
    var ids = new HashSet<String>();
    var missing = new HashSet<>(expected);
    for (var call : response.path("tool_calls")) {
      require(
          ids.add(Json.required(call, "id"))
              && call.at("/function/name").asText().equals("echo_probe"),
          "工具名或调用 ID 不正确");
      var args = Json.parseStrict(call.at("/function/arguments").asText());
      require(
          args.size() == 1
              && args.path("value").isTextual()
              && missing.remove(args.path("value").asText()),
          "工具参数不匹配");
    }
    require(missing.isEmpty(), "调用次数不足");
  }

  private static String sample(int channel) {
    var image = new java.awt.image.BufferedImage(96, 96, java.awt.image.BufferedImage.TYPE_INT_RGB);
    for (int x = 0; x < 96; x++)
      for (int y = 0; y < 96; y++) image.setRGB(x, y, 255 << ((2 - channel) * 8));
    var bytes = new java.io.ByteArrayOutputStream();
    try {
      javax.imageio.ImageIO.write(image, "png", bytes);
    } catch (java.io.IOException e) {
      throw new IllegalStateException(e);
    }
    return "data:image/png;base64," + Base64.getEncoder().encodeToString(bytes.toByteArray());
  }
}
