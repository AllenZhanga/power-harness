package dev.iris.knowledge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import dev.iris.api.*;
import dev.iris.spi.ToolExecutor;
import java.util.*;

/** Normal Java tools: bindings are frozen configuration, never model-supplied authority. */
public final class KnowledgeTools implements ToolExecutor {
  private final KnowledgeService service;
  private final boolean read;

  public KnowledgeTools(KnowledgeService service, boolean read) {
    this.service = service;
    this.read = read;
  }

  public String name() {
    return read ? "read_knowledge" : "search_knowledge";
  }

  public boolean sandboxSafe() {
    return true;
  }

  public JsonNode execute(JsonNode arguments, Context context) {
    var authority = context.executionContext();
    if (!authority.hasNonNull("app_id")
        || !authority.hasNonNull("tenant_id")
        || !authority.hasNonNull("environment"))
      throw new Failure(403, "KNOWLEDGE_AUTHORITY_REQUIRED", "知识检索需要服务生成的执行身份");
    var access =
        new KnowledgeService.Authority(
            authority.path("app_id").asText(),
            authority.path("tenant_id").asLong(),
            authority.path("environment").asText(),
            authority.path("attributes"),
            false);
    var ids = new ArrayList<String>();
    context
        .configuration()
        .path("parameters")
        .path("knowledge_ids")
        .forEach(id -> ids.add(id.asText()));
    return read ? service.read(ids, access, arguments) : service.search(ids, access, arguments);
  }

  public static ArrayNode descriptors(
      List<String> ids, String catalog, Map<String, String> descriptions) {
    var list = Json.arr();
    var searchSchema =
        Json.obj(
            "type",
            "object",
            "additionalProperties",
            false,
            "required",
            new String[] {"query"},
            "properties",
            Json.obj(
                "query",
                Json.obj("type", "string", "minLength", 1, "maxLength", 2000),
                "top_k",
                Json.obj("type", "integer", "minimum", 1, "maximum", 20)));
    var readSchema =
        Json.obj(
            "type",
            "object",
            "additionalProperties",
            false,
            "required",
            new String[] {"chunk_id"},
            "properties",
            Json.obj(
                "chunk_id",
                Json.obj("type", "string"),
                "before",
                Json.obj("type", "integer", "minimum", 0, "maximum", 2),
                "after",
                Json.obj("type", "integer", "minimum", 0, "maximum", 2)));
    for (boolean read : List.of(false, true))
      list.add(
          Json.obj(
              "name",
              read ? "read_knowledge" : "search_knowledge",
              "description",
              descriptions.getOrDefault(read ? "read_knowledge" : "search_knowledge", "")
                  + "\n"
                  + catalog,
              "execution_mode",
              "java",
              "handler",
              read ? "read_knowledge" : "search_knowledge",
              "effect",
              "read",
              "input_schema",
              read ? readSchema : searchSchema,
              "parameters",
              Json.obj("knowledge_ids", ids)));
    for (var descriptor : list) {
      ((com.fasterxml.jackson.databind.node.ObjectNode) descriptor)
          .put("_config_key", descriptor.path("name").asText());
      ((com.fasterxml.jackson.databind.node.ObjectNode) descriptor)
          .put("_version_id", "kt_" + Json.sha256(Json.canonical(descriptor)).substring(0, 32));
    }
    return list;
  }
}
