package dev.iris.spi;

import com.fasterxml.jackson.databind.JsonNode;

public interface Secrets {
  String resolve(String reference);

  default String resolveModel(JsonNode model) {
    return resolve(model.path("secret_ref").asText("deepseek-api-key"));
  }
}
