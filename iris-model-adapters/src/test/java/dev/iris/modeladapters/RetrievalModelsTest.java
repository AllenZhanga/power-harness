package dev.iris.modeladapters;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import dev.iris.api.*;
import java.net.*;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.Test;

class RetrievalModelsTest {
  @Test
  void embeddingsUseOpenAiContractAndHonorProviderIndexOrder() throws Exception {
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/v1/embeddings",
        exchange -> {
          var body =
              Json.parse(
                  new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
          assertEquals("查询：甲", body.path("input").path(0).asText());
          assertEquals(
              "Bearer unit-secret", exchange.getRequestHeaders().getFirst("Authorization"));
          byte[] response =
              "{\"data\":[{\"index\":1,\"embedding\":[0,1]},{\"index\":0,\"embedding\":[1,0]}]}"
                  .getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(200, response.length);
          exchange.getResponseBody().write(response);
          exchange.close();
        });
    server.start();
    try {
      String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
      var client =
          new RetrievalModels(ref -> "unit-secret", HttpClient.newHttpClient(), Set.of(base));
      var vectors =
          client.embed(
              Json.obj(
                  "provider",
                  "openai-compatible-embedding",
                  "base_url",
                  base,
                  "model_id",
                  "embedding-test",
                  "secret_ref",
                  "test",
                  "query_prefix",
                  "查询："),
              List.of("甲", "乙"),
              true);
      assertEquals("[1,0]", vectors.getFirst().toString());
      assertEquals("[0,1]", vectors.getLast().toString());
    } finally {
      server.stop(0);
    }
  }

  @Test
  void rerankUsesPluralEndpointAndRejectsRepeatedIndices() throws Exception {
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/compatible-api/v1/reranks",
        exchange -> {
          var body =
              Json.parse(
                  new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
          assertTrue(body.has("query"));
          assertFalse(body.has("input"));
          assertEquals(2, body.path("top_n").asInt());
          byte[] response =
              "{\"results\":[{\"index\":0,\"relevance_score\":0.9},{\"index\":0,\"relevance_score\":0.2}]}"
                  .getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(200, response.length);
          exchange.getResponseBody().write(response);
          exchange.close();
        });
    server.start();
    try {
      String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/compatible-api/v1";
      var client = new RetrievalModels(ref -> "", HttpClient.newHttpClient(), Set.of(base));
      var failure =
          assertThrows(
              Failure.class,
              () ->
                  client.rerank(
                      Json.obj(
                          "provider",
                          "openai-compatible-rerank",
                          "base_url",
                          base,
                          "model_id",
                          "qwen3-rerank"),
                      "问题",
                      List.of("甲", "乙")));
      assertEquals("RETRIEVAL_MODEL_PROTOCOL", failure.code());
    } finally {
      server.stop(0);
    }
  }
}
