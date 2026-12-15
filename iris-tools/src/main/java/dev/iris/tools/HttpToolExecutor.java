package dev.iris.tools;

import com.fasterxml.jackson.databind.*;
import dev.iris.api.*;
import dev.iris.spi.Secrets;
import java.io.ByteArrayOutputStream;
import java.net.*;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.StringJoiner;
import java.util.concurrent.*;

public final class HttpToolExecutor {
  private final Secrets secrets;
  private final Set<String> hosts;
  private final HttpClient http;

  public HttpToolExecutor(Secrets secrets, Set<String> allowedHosts) {
    this(secrets, allowedHosts, client());
  }

  private static HttpClient client() {
    var builder =
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER);
    var tls = ToolTls.context();
    if (tls != null) builder.sslContext(tls);
    return builder.build();
  }

  HttpToolExecutor(Secrets secrets, Set<String> allowedHosts, HttpClient http) {
    this.secrets = secrets;
    this.hosts = Set.copyOf(allowedHosts);
    this.http = http;
  }

  public JsonNode execute(
      JsonNode config, JsonNode args, String idempotencyKey, JsonNode executionContext) {
    URI uri;
    try {
      uri = URI.create(config.path("url").asText());
    } catch (Exception e) {
      throw new Failure(422, "TOOL_URL_DENIED", "无效工具地址");
    }
    if (!"https".equals(uri.getScheme())
        || uri.getUserInfo() != null
        || uri.getHost() == null
        || !hosts.contains(uri.getHost()))
      throw new Failure(422, "TOOL_URL_DENIED", "HTTP 工具必须使用部署允许的 HTTPS 主机");
    try {
      boolean trustedPrivate =
          Set.of(System.getenv().getOrDefault("IRIS_TOOL_PRIVATE_HOSTS", "").split(","))
              .contains(uri.getHost());
      for (InetAddress address : InetAddress.getAllByName(uri.getHost()))
        if (!trustedPrivate
            && (address.isAnyLocalAddress()
                || address.isLoopbackAddress()
                || address.isLinkLocalAddress()
                || address.isSiteLocalAddress()))
          throw new Failure(422, "TOOL_URL_DENIED", "禁止访问内部网络地址");
      String method = config.path("method").asText("POST");
      if (method.equals("GET")) {
        StringJoiner query = new StringJoiner("&");
        args.fields()
            .forEachRemaining(
                e ->
                    query.add(
                        URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8)
                            + "="
                            + URLEncoder.encode(
                                e.getValue().isTextual()
                                    ? e.getValue().asText()
                                    : e.getValue().toString(),
                                StandardCharsets.UTF_8)));
        if (query.length() > 0)
          uri = URI.create(uri.toString() + (uri.getRawQuery() == null ? "?" : "&") + query);
      }
      var builder =
          HttpRequest.newBuilder(uri)
              .timeout(Duration.ofMillis(Math.min(30000, config.path("timeout_ms").asInt(10000))))
              .header("Content-Type", "application/json")
              .header(
                  dev.iris.spi.ToolExecutionContext.HEADER,
                  dev.iris.spi.ToolExecutionContext.header(executionContext))
              .header("Idempotency-Key", idempotencyKey);
      if (config.hasNonNull("secret_ref"))
        builder.header(
            "Authorization", "Bearer " + secrets.resolve(config.path("secret_ref").asText()));
      if (method.equals("GET")) builder.GET();
      else if (method.equals("POST"))
        builder.POST(HttpRequest.BodyPublishers.ofString(args.toString()));
      else throw new Failure(422, "TOOL_METHOD_DENIED", "只支持 GET 或 POST 工具");
      var response = http.send(builder.build(), ignored -> limitedBody(100000));
      if (response.statusCode() < 200 || response.statusCode() >= 300)
        throw new Failure(
            502,
            config.path("effect").asText().equals("write")
                ? "TOOL_RESULT_UNKNOWN"
                : "TOOL_HTTP_ERROR",
            "工具返回 HTTP " + response.statusCode());
      if (response.body().length > 100000)
        throw new Failure(502, "TOOL_RESULT_UNKNOWN", "工具结果过大，需核实执行结果");
      return Json.parse(new String(response.body(), StandardCharsets.UTF_8));
    } catch (Failure e) {
      throw e;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new Failure(502, "TOOL_RESULT_UNKNOWN", "工具执行中断，需核实结果");
    } catch (Exception e) {
      throw new Failure(502, "TOOL_RESULT_UNKNOWN", "工具执行超时或连接失败，需核实结果");
    }
  }

  /** Cancel reception before an unbounded response can consume the worker heap. */
  static HttpResponse.BodySubscriber<byte[]> limitedBody(int limit) {
    return new HttpResponse.BodySubscriber<>() {
      final CompletableFuture<byte[]> body = new CompletableFuture<>();
      final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
      Flow.Subscription subscription;

      public CompletionStage<byte[]> getBody() {
        return body;
      }

      public void onSubscribe(Flow.Subscription value) {
        subscription = value;
        value.request(1);
      }

      public void onNext(List<ByteBuffer> chunks) {
        if (body.isDone()) return;
        for (ByteBuffer chunk : chunks) {
          if ((long) bytes.size() + chunk.remaining() > limit) {
            body.completeExceptionally(new java.io.IOException("Tool response exceeds limit"));
            subscription.cancel();
            return;
          }
          byte[] data = new byte[chunk.remaining()];
          chunk.get(data);
          bytes.writeBytes(data);
        }
        subscription.request(1);
      }

      public void onError(Throwable error) {
        body.completeExceptionally(error);
      }

      public void onComplete() {
        body.complete(bytes.toByteArray());
      }
    };
  }
}
