package dev.iris.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.iris.api.*;
import dev.iris.identity.*;
import dev.iris.knowledge.KnowledgeService;
import java.io.IOException;
import java.util.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
public class KnowledgeController {
  private final KnowledgeService knowledge;
  private final ConfigService configs;
  private final PublicController api;
  private final dev.iris.runtimeredis.RedisSupport redis;

  public KnowledgeController(
      KnowledgeService knowledge,
      ConfigService configs,
      PublicController api,
      dev.iris.runtimeredis.RedisSupport redis) {
    this.knowledge = knowledge;
    this.configs = configs;
    this.api = api;
    this.redis = redis;
  }

  @GetMapping("/admin/v1/knowledge")
  ObjectNode list() {
    return Json.obj("items", knowledge.list());
  }

  @PostMapping("/admin/v1/knowledge")
  ObjectNode create(
      @RequestAttribute Access access,
      @RequestHeader("Idempotency-Key") String key,
      @RequestBody JsonNode body) {
    var scoped =
        ((ObjectNode) body.deepCopy())
            .put("tenant_id", access.tenantId())
            .put("environment", access.environment());
    return api.generic(access, "knowledge-create", key, scoped, () -> knowledge.create(scoped));
  }

  @PatchMapping("/admin/v1/knowledge/{id}")
  ObjectNode update(@PathVariable String id, @RequestBody JsonNode body) {
    return knowledge.update(id, body);
  }

  @DeleteMapping("/admin/v1/knowledge/{id}")
  ObjectNode deleteBase(@PathVariable String id, @RequestParam long expected_version) {
    knowledge.deleteBase(id, expected_version);
    return Json.obj("deleted", true);
  }

  @GetMapping("/admin/v1/knowledge/{id}/documents")
  ObjectNode documents(@PathVariable String id) {
    return Json.obj("items", knowledge.documents(id));
  }

  @PostMapping(value = "/admin/v1/knowledge/{id}/documents", consumes = "multipart/form-data")
  ObjectNode upload(
      @RequestAttribute Access access,
      @RequestHeader("Idempotency-Key") String key,
      @PathVariable String id,
      @RequestParam MultipartFile file,
      @RequestParam(defaultValue = "{}") String scope,
      @RequestParam(defaultValue = "") String applicability,
      @RequestParam(defaultValue = "") String limitations,
      @RequestParam(required = false) String document_id,
      @RequestParam(required = false) Long expected_version)
      throws IOException {
    JsonNode parsed;
    try {
      parsed = Json.parseStrict(scope);
    } catch (Exception e) {
      throw new Failure(422, "INVALID_KNOWLEDGE", "scope需要JSON对象");
    }
    var guidance = KnowledgeService.guidance(applicability, limitations);
    byte[] bytes = file.getBytes();
    String hash;
    try {
      hash =
          HexFormat.of()
              .formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
    var payload =
        Json.obj(
            "filename",
            file.getOriginalFilename(),
            "sha256",
            hash,
            "scope",
            parsed,
            "guidance",
            guidance,
            "document_id",
            document_id,
            "expected_version",
            expected_version);
    return api.generic(
        access,
        "knowledge-upload:" + id,
        key,
        payload,
        () ->
            knowledge.ingest(
                id,
                document_id,
                file.getOriginalFilename(),
                bytes,
                parsed,
                guidance,
                expected_version));
  }

  @PostMapping("/admin/v1/knowledge/{id}/documents/{document}/reindex")
  ObjectNode reindex(
      @RequestAttribute Access access,
      @RequestHeader("Idempotency-Key") String key,
      @PathVariable String id,
      @PathVariable String document,
      @RequestBody JsonNode body) {
    return api.generic(
        access,
        "knowledge-reindex:" + document,
        key,
        body,
        () -> knowledge.reindex(id, document, body.path("expected_version").asLong(-1)));
  }

  @DeleteMapping("/admin/v1/knowledge/{id}/documents/{document}")
  ObjectNode delete(
      @PathVariable String id, @PathVariable String document, @RequestParam long expected_version) {
    knowledge.delete(id, document, expected_version);
    return Json.obj("deleted", true);
  }

  @PostMapping({"/admin/v1/knowledge/search", "/api/v1/knowledge/search"})
  ObjectNode search(@RequestAttribute Access access, @RequestBody JsonNode body) {
    validateRequest(access, body, false);
    return knowledge.search(bindings(access, body), authority(access, body), body);
  }

  @PostMapping({"/admin/v1/knowledge/read", "/api/v1/knowledge/read"})
  ObjectNode read(@RequestAttribute Access access, @RequestBody JsonNode body) {
    validateRequest(access, body, true);
    return knowledge.read(bindings(access, body), authority(access, body), body);
  }

  private void validateRequest(Access access, JsonNode body, boolean read) {
    if (!body.isObject() || body.toString().length() > 16000)
      throw new Failure(400, "INVALID_KNOWLEDGE_REQUEST", "检索请求需要不超过16000字符的JSON对象");
    var fields = new HashSet<>(Set.of("agent", "knowledge_ids", "execution_context"));
    fields.addAll(
        read ? Set.of("chunk_id", "before", "after") : Set.of("query", "top_k", "mode", "rerank"));
    body.fieldNames()
        .forEachRemaining(
            field -> {
              if (!fields.contains(field))
                throw new Failure(400, "UNKNOWN_FIELD", "检索请求不支持字段：" + field);
            });
    if (!access.admin())
      redis.admission(
          access.appId(), access.app().path("quota").path("requests_per_minute").asInt(120));
  }

  private List<String> bindings(Access access, JsonNode body) {
    if (!access.admin()) access.scope("knowledge:read");
    if (access.admin() || !body.hasNonNull("agent")) {
      if (!body.path("knowledge_ids").isArray()
          || body.path("knowledge_ids").isEmpty()
          || body.path("knowledge_ids").size() > 20)
        throw new Failure(422, "INVALID_KNOWLEDGE", "请选择1–20个知识库");
      var ids = new ArrayList<String>();
      body.path("knowledge_ids").forEach(id -> ids.add(id.asText()));
      return ids;
    }
    access.scope("knowledge:read");
    String agent = Json.required(body, "agent");
    boolean allowed = false;
    for (var ref : access.app().path("allowed_agents"))
      if (ref.asText().equals(agent) || ref.asText().equals("*")) allowed = true;
    if (!allowed) throw new Failure(403, "AGENT_DENIED", "应用没有使用该Agent的权限");
    var ids = new ArrayList<String>();
    for (var id : configs.snapshot(agent).path("agent").path("knowledge_bases"))
      ids.add(id.asText());
    if (body.has("knowledge_ids")) {
      if (!body.path("knowledge_ids").isArray())
        throw new Failure(422, "INVALID_KNOWLEDGE", "knowledge_ids需要数组");
      var chosen = new ArrayList<String>();
      for (var id : body.path("knowledge_ids")) {
        if (!ids.contains(id.asText())) throw new Failure(403, "KNOWLEDGE_DENIED", "Agent没有绑定该知识库");
        chosen.add(id.asText());
      }
      ids = chosen;
    }
    return ids;
  }

  private KnowledgeService.Authority authority(Access access, JsonNode body) {
    return new KnowledgeService.Authority(
        access.appId(),
        access.tenantId(),
        access.environment(),
        ToolContexts.input(body.path("execution_context")),
        access.admin());
  }
}
