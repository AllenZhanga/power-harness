package dev.iris.server;

import com.fasterxml.jackson.databind.JsonNode;
import dev.iris.api.Json;
import dev.iris.identity.Identity;
import dev.iris.modeladapters.RetrievalModels;
import dev.iris.spi.ModelClient;
import dev.iris.storagejdbc.*;
import java.nio.charset.StandardCharsets;
import java.util.function.Supplier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
final class ModelQuota implements RetrievalModels.Meter {
  private final Database db;

  ModelQuota(Database db) {
    this.db = db;
  }

  static long estimate(ModelClient.Request request) {
    // This local adapter deterministically reports one token in each direction.
    if ("mock".equals(request.model().path("provider").asText())) return 2;
    return bytes(request.messages()) + bytes(request.tools()) + 32L + request.maxOutputTokens();
  }

  private static long bytes(JsonNode body) {
    return body.toString().getBytes(StandardCharsets.UTF_8).length;
  }

  @Override
  public JsonNode invoke(JsonNode model, JsonNode payload, Supplier<JsonNode> work) {
    String call = Json.id("retrieval");
    TenantQuota.reserve(
        db, Identity.current().tenant(), call, RetrievalModels.type(model), model, bytes(payload));
    JsonNode response;
    try {
      response = work.get();
    } catch (RuntimeException e) {
      TenantQuota.release(db, call);
      throw e;
    }
    TenantQuota.settle(db, call, response.path("usage"));
    return response;
  }

  static ModelClient.Response probe(Database db, ModelClient client, ModelClient.Request request) {
    String call = Json.id("probe");
    TenantQuota.reserve(
        db, Identity.current().tenant(), call, "probe", request.model(), estimate(request));
    ModelClient.Response response;
    try {
      response = client.generate(request);
    } catch (RuntimeException e) {
      TenantQuota.release(db, call);
      throw e;
    }
    TenantQuota.settle(db, call, response.usage());
    return response;
  }

  @Scheduled(fixedDelay = 60000)
  void recover() {
    TenantQuota.recover(db);
  }
}
