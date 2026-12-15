package dev.iris.modeladapters;

import com.fasterxml.jackson.databind.node.*;
import dev.iris.api.*;
import dev.iris.spi.*;
import java.net.http.*;
import java.time.Duration;

/** Provider-neutral port, explicit capability checks and zero implicit retries. */
public final class ChatCompletionsClient implements ModelClient {
  private final ModelHttp http;
  private final com.fasterxml.jackson.databind.JsonNode configuration;

  public ChatCompletionsClient(
      Secrets secrets, com.fasterxml.jackson.databind.JsonNode configuration) {
    this(secrets, configuration, client(), ModelEndpoints.allowed());
  }

  ChatCompletionsClient(
      Secrets secrets,
      com.fasterxml.jackson.databind.JsonNode configuration,
      HttpClient http,
      java.util.Set<String> allowed) {
    this.configuration = configuration.deepCopy();
    this.http = new ModelHttp(secrets, http, allowed);
  }

  static HttpClient client() {
    var builder =
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER);
    var tls = TrustedTls.fromCaFile(System.getenv("IRIS_MODEL_CA_FILE"));
    if (tls != null) builder.sslContext(tls);
    return builder.build();
  }

  private ObjectNode payload(Request request, boolean stream) {
    ObjectNode value = ModelClients.parameters(request.model(), request.maxOutputTokens());
    value.put("stream", stream);
    if (!stream) value.remove("stream_options");
    value.set("messages", request.messages());
    if (!request.tools().isEmpty()) value.set("tools", request.tools());
    return value;
  }

  private <T> T post(Request request, boolean stream, ModelHttp.Reader<T> reader)
      throws java.io.IOException, InterruptedException {
    return http.post(
        request.model(),
        "/chat/completions",
        "application/json",
        Json.MAPPER.writeValueAsBytes(payload(request, stream)),
        (status, input) -> {
          if (status != 200)
            throw new Failure(502, "MODEL_HTTP_" + status, "模型请求返回 HTTP " + status);
          return reader.read(status, input);
        });
  }

  @Override
  public com.fasterxml.jackson.databind.JsonNode capabilities() {
    return Json.obj(
        "streaming", configuration.path("streaming").asBoolean(true), "tool_calling", true);
  }

  @Override
  public Response stream(Request r, java.util.function.Consumer<ObjectNode> delta) {
    long start = System.nanoTime();
    try {
      return post(r, true, (status, input) -> ChatStream.read(input, delta, start));
    } catch (Failure e) {
      throw e;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new Failure(502, "MODEL_STREAM_INTERRUPTED", "模型流中断");
    } catch (Exception e) {
      throw new Failure(502, "MODEL_STREAM_ERROR", "模型流连接失败");
    }
  }

  @Override
  public Response generate(Request r) {
    long start = System.nanoTime();
    try {
      var body = post(r, false, (status, input) -> Json.parseStrict(ModelHttp.text(input)));
      String finish = body.path("choices").path(0).path("finish_reason").asText("");
      if (!java.util.Set.of("stop", "tool_calls").contains(finish))
        throw new Failure(502, "MODEL_OUTPUT_INCOMPLETE", "模型未正常完成输出");
      var raw = body.path("choices").path(0).path("message");
      if (!raw.isObject()) throw new Failure(502, "MODEL_PROTOCOL_ERROR", "模型响应缺少 message");
      // Keep provider continuation data internally; public output uses content/tool deltas only.
      ObjectNode message = Json.obj("role", "assistant");
      if (raw.has("reasoning_content"))
        message.set("reasoning_content", raw.get("reasoning_content"));
      if (raw.has("content")) message.set("content", raw.get("content"));
      if (raw.has("tool_calls")) message.set("tool_calls", raw.get("tool_calls"));
      return new Response(message, body.path("usage"), (System.nanoTime() - start) / 1_000_000);
    } catch (Failure e) {
      throw e;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new Failure(502, "MODEL_INTERRUPTED", "模型请求被中断");
    } catch (Exception e) {
      throw new Failure(502, "MODEL_UNAVAILABLE", "模型连接失败或超时");
    }
  }
}
