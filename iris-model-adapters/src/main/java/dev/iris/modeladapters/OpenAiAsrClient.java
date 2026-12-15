package dev.iris.modeladapters;

import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.iris.api.*;
import dev.iris.spi.*;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * Optional OpenAI-compatible file transcription. Never processes video or decides business steps.
 */
public final class OpenAiAsrClient implements AsrModelClient {
  private final Secrets secrets;

  public OpenAiAsrClient(Secrets secrets) {
    this.secrets = secrets;
  }

  public ObjectNode transcribe(Request request) {
    var model = request.model();
    try {
      String boundary = "iris-" + UUID.randomUUID();
      var buffer = new ByteArrayOutputStream();
      field(buffer, boundary, "model", Json.required(model, "model_id"));
      field(buffer, boundary, "response_format", "json");
      for (var fields = model.path("request_options").fields(); fields.hasNext(); ) {
        var entry = fields.next();
        field(buffer, boundary, entry.getKey(), entry.getValue().asText());
      }
      String extension =
          switch (request.mimeType()) {
            case "audio/wav" -> ".wav";
            case "audio/mpeg" -> ".mp3";
            case "audio/ogg" -> ".ogg";
            default -> throw new Failure(422, "UNSUPPORTED_MEDIA", "ASR 需要支持的音频类型");
          };
      buffer.write(
          ("--"
                  + boundary
                  + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"speech"
                  + extension
                  + "\"\r\nContent-Type: "
                  + request.mimeType()
                  + "\r\n\r\n")
              .getBytes(StandardCharsets.UTF_8));
      buffer.write(request.audio());
      buffer.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
      var http = new ModelHttp(secrets, ChatCompletionsClient.client(), ModelEndpoints.allowed());
      var body =
          http.post(
              model,
              "/audio/transcriptions",
              "multipart/form-data; boundary=" + boundary,
              buffer.toByteArray(),
              (status, input) -> {
                if (status != 200)
                  throw new Failure(502, "ASR_HTTP_" + status, "ASR 返回 HTTP " + status);
                return Json.parseStrict(ModelHttp.text(input));
              });
      if (!body.path("text").isTextual() || body.path("text").asText().isBlank())
        throw new Failure(422, "EMPTY_TRANSCRIPT", "音频未返回有效转写");
      ObjectNode output =
          Json.obj("transcript", body.path("text"), "source_resource_ref", request.resourceRef());
      if (body.path("duration").isNumber())
        output.put("duration_ms", (long) (body.path("duration").asDouble() * 1000));
      if (body.path("usage").isObject()) output.set("usage", body.path("usage"));
      return output;
    } catch (Failure e) {
      throw e;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new Failure(502, "ASR_INTERRUPTED", "ASR 请求被中断");
    } catch (Exception e) {
      throw new Failure(502, "ASR_UNAVAILABLE", "ASR 连接失败或响应无效");
    }
  }

  private static void field(
      ByteArrayOutputStream buffer, String boundary, String name, String value)
      throws java.io.IOException {
    buffer.write(
        ("--"
                + boundary
                + "\r\nContent-Disposition: form-data; name=\""
                + name
                + "\"\r\n\r\n"
                + value
                + "\r\n")
            .getBytes(StandardCharsets.UTF_8));
  }
}
