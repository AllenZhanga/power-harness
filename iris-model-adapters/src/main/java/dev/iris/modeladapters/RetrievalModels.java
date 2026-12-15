package dev.iris.modeladapters;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.iris.api.*;
import dev.iris.spi.Secrets;
import java.net.http.*;
import java.util.*;

/** Independent retrieval model calls; no ChatClient, hidden generation or implicit fallback. */
public final class RetrievalModels {
  public interface Meter {
    JsonNode invoke(JsonNode model, JsonNode payload, java.util.function.Supplier<JsonNode> work);
  }

  private final Meter meter;
  private final ModelHttp http;
  private final Set<String> allowed;

  public RetrievalModels(Secrets secrets) {
    this(secrets, ChatCompletionsClient.client(), ModelEndpoints.allowed());
  }

  RetrievalModels(Secrets secrets, HttpClient http, Set<String> allowed) {
    this(secrets, http, allowed, (model, payload, work) -> work.get());
  }

  public RetrievalModels(Secrets secrets, Meter meter) {
    this(secrets, ChatCompletionsClient.client(), ModelEndpoints.allowed(), meter);
  }

  private RetrievalModels(Secrets secrets, HttpClient http, Set<String> allowed, Meter meter) {
    this.meter = Objects.requireNonNull(meter);
    this.http = new ModelHttp(secrets, http, allowed);
    this.allowed = Set.copyOf(allowed);
  }

  public static String type(JsonNode model) {
    String p = model.path("provider").asText();
    if (p.endsWith("-embedding")) return "embedding";
    if (p.endsWith("-rerank")) return "rerank";
    return p.endsWith("-asr") ? "asr" : "chat";
  }

  public static void validate(JsonNode model) {
    validate(model, ModelEndpoints.allowed());
  }

  private static void validate(JsonNode model, Set<String> allowed) {
    ModelEndpoints.base(model, allowed);
    Json.required(model, "model_id");
    if (!Set.of("openai-compatible-embedding", "openai-compatible-rerank")
        .contains(model.path("provider").asText()))
      throw new Failure(422, "INVALID_RETRIEVAL_MODEL", "请选择独立的 Embedding 或 rerank 模型");
    if (model.hasNonNull("secret_ref")) Json.required(model, "secret_ref");
    if (model.has("dimensions")
        && (!type(model).equals("embedding")
            || !model.path("dimensions").isIntegralNumber()
            || model.path("dimensions").asInt() < 1
            || model.path("dimensions").asInt() > 16000))
      throw new Failure(422, "INVALID_DIMENSIONS", "Embedding 维度需要为 1–16000 的整数");
    if (model.has("batch_size")
        && (!model.path("batch_size").isIntegralNumber()
            || model.path("batch_size").asInt() < 1
            || model.path("batch_size").asInt() > 32))
      throw new Failure(422, "INVALID_RETRIEVAL_MODEL", "Embedding批量大小为1–32");
    if (!Set.of("/rerank", "/reranks").contains(model.path("rerank_path").asText("/reranks")))
      throw new Failure(422, "INVALID_RETRIEVAL_MODEL", "rerank_path为/rerank或/reranks");
    for (String key : List.of("query_prefix", "document_prefix", "rerank_instructions"))
      if (model.has(key)
          && (!model.path(key).isTextual() || model.path(key).asText().length() > 1000))
        throw new Failure(422, "INVALID_RETRIEVAL_MODEL", "模型文本前缀过长或格式无效");
  }

  private JsonNode call(JsonNode model, String path, ObjectNode body) {
    validate(model, allowed);
    return meter.invoke(model, body, () -> send(model, path, body));
  }

  private JsonNode send(JsonNode model, String path, ObjectNode body) {
    try {
      return http.post(
          model,
          path,
          "application/json",
          Json.MAPPER.writeValueAsBytes(body),
          (status, input) -> {
            if (status != 200)
              throw new Failure(502, "RETRIEVAL_MODEL_HTTP_" + status, "检索模型返回 HTTP " + status);
            return Json.parseStrict(ModelHttp.text(input));
          });
    } catch (Failure e) {
      throw e;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new Failure(502, "RETRIEVAL_MODEL_INTERRUPTED", "检索模型调用中断");
    } catch (Exception e) {
      throw new Failure(502, "RETRIEVAL_MODEL_UNAVAILABLE", "检索模型连接失败或响应无效");
    }
  }

  public List<JsonNode> embed(JsonNode model, List<String> texts, boolean query) {
    if (!type(model).equals("embedding") || texts.isEmpty() || texts.size() > 32) throw protocol();
    String prefix = model.path(query ? "query_prefix" : "document_prefix").asText("");
    var input = Json.arr();
    texts.forEach(t -> input.add(prefix + t));
    var body =
        Json.obj("model", model.path("model_id"), "input", input, "encoding_format", "float");
    if (model.has("dimensions")) body.set("dimensions", model.path("dimensions"));
    JsonNode data = call(model, "/embeddings", body).path("data");
    if (!data.isArray() || data.size() != texts.size()) throw protocol();
    JsonNode[] vectors = new JsonNode[texts.size()];
    int dimension = -1;
    for (var item : data) {
      int index = item.path("index").asInt(-1);
      var vector = item.path("embedding");
      if (!item.path("index").isIntegralNumber()
          || index < 0
          || index >= vectors.length
          || vectors[index] != null
          || !vector.isArray()
          || vector.isEmpty()
          || vector.size() > 16000) throw protocol();
      if (dimension != -1 && dimension != vector.size()) throw protocol();
      dimension = vector.size();
      double norm = 0;
      for (var value : vector) {
        if (!value.isNumber()
            || (!Double.isFinite(value.asDouble()) || Math.abs(value.asDouble()) > Float.MAX_VALUE))
          throw protocol();
        norm += value.asDouble() * value.asDouble();
      }
      if (norm == 0 || (model.has("dimensions") && dimension != model.path("dimensions").asInt()))
        throw protocol();
      vectors[index] = vector;
    }
    return List.of(vectors);
  }

  /** Scores are indexed against the supplied candidates, never provider-returned document text. */
  public List<Double> rerank(JsonNode model, String query, List<String> documents) {
    if (!type(model).equals("rerank") || documents.isEmpty() || documents.size() > 100)
      throw protocol();
    var payload =
        Json.obj(
            "model",
            model.path("model_id"),
            "query",
            query,
            "documents",
            documents,
            "top_n",
            documents.size(),
            "return_documents",
            false);
    if (!model.path("rerank_instructions").asText("").isBlank())
      payload.set("instruct", model.path("rerank_instructions"));
    var results =
        call(model, model.path("rerank_path").asText("/reranks"), payload).path("results");
    if (!results.isArray() || results.size() != documents.size()) throw protocol();
    Double[] scores = new Double[documents.size()];
    for (var item : results) {
      int i = item.path("index").asInt(-1);
      var score = item.path("relevance_score");
      if (!item.path("index").isIntegralNumber()
          || i < 0
          || i >= scores.length
          || scores[i] != null
          || !score.isNumber()
          || !Double.isFinite(score.asDouble())) throw protocol();
      scores[i] = score.asDouble();
    }
    return List.of(scores);
  }

  private static Failure protocol() {
    return new Failure(502, "RETRIEVAL_MODEL_PROTOCOL", "检索模型返回的数量、索引、向量或分数无效");
  }
}
