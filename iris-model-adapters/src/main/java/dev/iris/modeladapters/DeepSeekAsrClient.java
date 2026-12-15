package dev.iris.modeladapters;

import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.iris.api.*;
import dev.iris.spi.*;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;

/** Native DeepSeek file ASR adapter. No retries and no conversation side effects. */
public final class DeepSeekAsrClient implements AsrModelClient {
  private final Secrets secrets;

  public DeepSeekAsrClient(Secrets secrets) {
    this.secrets = secrets;
  }

  @Override
  public ObjectNode transcribe(AsrModelClient.Request request) {
    var model = request.model();
    if (!Set.of("audio/wav", "audio/ogg").contains(request.mimeType())
        || request.audio().length > 8 * 1024 * 1024)
      throw new Failure(422, "UNSUPPORTED_ASR_AUDIO", "DeepSeek ASR 需要 8MB 内的 PCM WAV 或 Ogg Opus");
    try {
      String boundary = "iris" + UUID.randomUUID().toString().replace("-", "");
      ByteArrayOutputStream buffer = new ByteArrayOutputStream();
      buffer.write(
          ("--"
                  + boundary
                  + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"speech"
                  + (request.mimeType().equals("audio/wav") ? ".wav" : ".ogg")
                  + "\"\r\nContent-Type: "
                  + request.mimeType()
                  + "\r\n\r\n")
              .getBytes(java.nio.charset.StandardCharsets.UTF_8));
      buffer.write(request.audio());
      buffer.write(
          ("\r\n--" + boundary + "--\r\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
      var req =
          HttpRequest.newBuilder(URI.create("https://api.deepseek.com/v1/tools/asr"))
              .timeout(Duration.ofSeconds(60))
              .header("Authorization", "Bearer " + secrets.resolveModel(model))
              .header("Content-Type", "multipart/form-data; boundary=" + boundary)
              .POST(HttpRequest.BodyPublishers.ofByteArray(buffer.toByteArray()))
              .build();
      var response =
          HttpClient.newBuilder()
              .connectTimeout(Duration.ofSeconds(10))
              .build()
              .send(req, HttpResponse.BodyHandlers.ofString());
      if (response.statusCode() != 200)
        throw new Failure(
            502, "ASR_HTTP_" + response.statusCode(), "ASR 返回 HTTP " + response.statusCode());
      var r = Json.parse(response.body());
      if (r.path("text").asText().isBlank())
        throw new Failure(422, "EMPTY_TRANSCRIPT", "音频未识别到有效语音");
      return Json.obj(
          "transcript",
          r.path("text").asText(),
          "duration_ms",
          r.path("duration_ms").asLong(),
          "source_resource_ref",
          request.resourceRef());
    } catch (Failure e) {
      throw e;
    } catch (Exception e) {
      throw new Failure(502, "ASR_UNAVAILABLE", "ASR 连接失败或超时");
    }
  }
}
