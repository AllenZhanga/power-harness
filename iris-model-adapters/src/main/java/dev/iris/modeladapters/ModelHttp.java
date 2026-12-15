package dev.iris.modeladapters;

import com.fasterxml.jackson.databind.JsonNode;
import dev.iris.api.*;
import dev.iris.spi.Secrets;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.*;
import org.apache.hc.client5.http.SystemDefaultDnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.config.*;
import org.apache.hc.client5.http.impl.classic.*;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;
import org.apache.hc.core5.util.Timeout;

/** Only explicitly trusted routes may use the deployment's private CA and network. */
final class ModelHttp {
  private final HttpClient trusted;
  private final Set<String> allowed;
  private final Secrets secrets;

  ModelHttp(Secrets secrets, HttpClient trusted, Set<String> allowed) {
    this.secrets = secrets;
    this.trusted = trusted;
    this.allowed = Set.copyOf(allowed);
  }

  // Validate the actual DNS results used to connect, without a second lookup.
  private static final CloseableHttpClient PUBLIC =
      HttpClients.custom()
          .disableAutomaticRetries()
          .disableCookieManagement()
          .disableRedirectHandling()
          .setConnectionManager(
              PoolingHttpClientConnectionManagerBuilder.create()
                  .setDefaultConnectionConfig(
                      ConnectionConfig.custom().setConnectTimeout(Timeout.ofSeconds(10)).build())
                  .setDnsResolver(
                      new SystemDefaultDnsResolver() {
                        @Override
                        public InetAddress[] resolve(String host) throws UnknownHostException {
                          InetAddress[] addresses = super.resolve(host);
                          for (var address : addresses) ModelEndpoints.requirePublic(address);
                          return addresses;
                        }
                      })
                  .build())
          .build();

  private static final ScheduledExecutorService DEADLINES =
      Executors.newSingleThreadScheduledExecutor(
          Thread.ofPlatform().daemon().name("model-deadline").factory());

  interface Reader<T> {
    T read(int status, InputStream input) throws IOException;
  }

  <T> T post(JsonNode model, String path, String type, byte[] body, Reader<T> reader)
      throws IOException, InterruptedException {
    String base = ModelEndpoints.base(model, allowed);
    URI uri = URI.create(base + path);
    int timeout =
        model.path("timeout_seconds").asInt(path.equals("/audio/transcriptions") ? 60 : 45);
    String auth = model.hasNonNull("secret_ref") ? "Bearer " + secrets.resolveModel(model) : null;
    if (!allowed.contains(base) && !model.path("provider").asText().equals("deepseek")) {
      var post = new HttpPost(uri);
      post.setConfig(
          RequestConfig.custom()
              .setResponseTimeout(Timeout.ofSeconds(timeout))
              .setConnectionRequestTimeout(Timeout.ofSeconds(timeout))
              .build());
      if (auth != null) post.setHeader("Authorization", auth);
      post.setEntity(new ByteArrayEntity(body, ContentType.parse(type)));
      var deadline = DEADLINES.schedule(post::cancel, timeout, TimeUnit.SECONDS);
      try (var response = PUBLIC.executeOpen(null, post, null)) {
        return reader.read(
            response.getCode(),
            response.getEntity() == null
                ? InputStream.nullInputStream()
                : response.getEntity().getContent());
      } finally {
        deadline.cancel(false);
      }
    }

    var builder =
        HttpRequest.newBuilder(uri)
            .timeout(Duration.ofSeconds(timeout))
            .header("Content-Type", type)
            .POST(HttpRequest.BodyPublishers.ofByteArray(body));
    if (auth != null) builder.header("Authorization", auth);
    long start = System.nanoTime();
    var response = trusted.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
    try (var input = response.body()) {
      long remaining = TimeUnit.SECONDS.toNanos(timeout) - (System.nanoTime() - start);
      var deadline =
          DEADLINES.schedule(
              () -> {
                try {
                  input.close();
                } catch (IOException ignored) {
                }
              },
              remaining,
              TimeUnit.NANOSECONDS);
      try {
        return reader.read(response.statusCode(), input);
      } finally {
        deadline.cancel(false);
      }
    }
  }

  static String text(InputStream input) throws IOException {
    int max = 8 * 1024 * 1024;
    byte[] bytes = input.readNBytes(max + 1);
    if (bytes.length > max) throw new Failure(502, "MODEL_OUTPUT_LIMIT", "模型响应过大");
    return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
  }
}
