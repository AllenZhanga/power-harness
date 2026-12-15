package dev.iris.knowledge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import dev.iris.api.*;
import dev.iris.identity.Identity;
import dev.iris.modeladapters.RetrievalModels;
import dev.iris.storagejdbc.Database;
import dev.iris.storagejdbc.TenantQuota;
import java.util.*;
import java.util.function.Function;

/** Shared ingestion, retrieval and evidence service for Java tools, console and public API. */
public final class KnowledgeService {
  private final Database db;
  private final RetrievalModels models;
  private final KnowledgeIndex index;
  private final KnowledgeVectors vectors;
  private final int maxDocuments;
  private final Function<String, ObjectNode> resolveModel;

  public record Authority(
      String appId, long tenantId, String environment, JsonNode attributes, boolean admin) {}

  public KnowledgeService(
      Database db,
      RetrievalModels models,
      KnowledgeIndex index,
      Function<String, ObjectNode> resolveModel,
      int maxDocuments) {
    if (maxDocuments < 1)
      throw new IllegalArgumentException("IRIS_KNOWLEDGE_MAX_DOCUMENTS must be positive");
    this.maxDocuments = maxDocuments;
    this.db = db;
    this.models = models;
    this.index = index;
    this.vectors = new KnowledgeVectors(db, index);
    this.resolveModel = resolveModel;
  }

  public List<ObjectNode> list() {
    var u = Identity.current();
    return db.rows(
        "SELECT * FROM iris_knowledge_base WHERE tenant_id=? AND environment=? ORDER BY created_at"
            + " DESC",
        u.tenant(),
        u.environment());
  }

  public ObjectNode get(String id) {
    var kb = db.one("SELECT * FROM iris_knowledge_base WHERE id=?", id);
    Identity.bound()
        .ifPresent(u -> u.owns(kb.path("tenant_id").asLong(), kb.path("environment").asText()));
    return kb;
  }

  public void deleteBase(String id, long version) {
    db.tx(
        () -> {
          var owner =
              db.one("SELECT id,tenant_id FROM iris_knowledge_base WHERE id=? FOR UPDATE", id);
          if (db.count(
                  "SELECT COUNT(*) FROM iris_config c JOIN iris_config_version v ON"
                      + " v.id=c.published_version_id WHERE c.kind='agent' AND c.status='active'"
                      + " AND JSON_CONTAINS(v.document_json,JSON_QUOTE(?),'$.knowledge_bases')",
                  id)
              > 0) throw new Failure(409, "KNOWLEDGE_IN_USE", "请先从已发布Agent中解绑该知识库");
          if (db.update("DELETE FROM iris_knowledge_base WHERE id=? AND version=?", id, version)
              != 1) throw new Failure(409, "VERSION_CONFLICT", "知识库已变化，请刷新");
          long held = 0;
          for (var doc :
              db.rows(
                  "SELECT quota_bytes FROM iris_knowledge_document WHERE knowledge_id=? AND"
                      + " status='active' FOR UPDATE",
                  id)) held += doc.path("quota_bytes").asLong();
          TenantQuota.storage(db, owner.path("tenant_id").asLong(), -held);
          db.update(
              "UPDATE iris_knowledge_document SET status='deleted',quota_bytes=0,version=version+1"
                  + " WHERE knowledge_id=?",
              id);
          return null;
        });
  }

  public ObjectNode create(JsonNode body) {
    String embeddingRef = Json.required(body, "embedding_model");
    var embedding = model(embeddingRef, "embedding");
    ObjectNode rerank =
        body.hasNonNull("rerank_model") && !body.path("rerank_model").asText().isBlank()
            ? model(Json.required(body, "rerank_model"), "rerank")
            : null;
    var options = options(body.path("options"));
    long tenant = body.path("tenant_id").asLong(1);
    String environment = body.path("environment").asText(Identity.DEFAULT_ENVIRONMENT);
    if (tenant < 1 || !environment.matches("[A-Za-z0-9_-]{1,32}")) throw invalid("租户和环境无效");
    var apps = apps(body.path("app_ids"));
    String id = Json.id("kb");
    db.update(
        "INSERT INTO"
            + " iris_knowledge_base(id,name,description,tenant_id,environment,app_ids_json,embedding_model_json,rerank_model_json,options_json)"
            + " VALUES(?,?,?,?,?,?,?,?,?)",
        id,
        Json.required(body, "name"),
        description(body),
        tenant,
        environment,
        apps.toString(),
        embedding.toString(),
        rerank == null ? null : rerank.toString(),
        options.toString());
    return get(id);
  }

  public ObjectNode update(String id, JsonNode body) {
    return db.tx(
        () -> {
          // Serialize changes to application and model bindings with console deletions.
          Identity.bound()
              .ifPresent(
                  u ->
                      db.one(
                          "SELECT id FROM iris_client_app WHERE id=? FOR UPDATE", u.consoleApp()));
          var kb = db.one("SELECT * FROM iris_knowledge_base WHERE id=? FOR UPDATE", id);
          if (body.has("embedding_model") || body.has("tenant_id") || body.has("environment"))
            throw invalid("Embedding、租户和环境在创建后固定；切换Embedding请新建知识库并重新导入");
          if (body.path("expected_version").asLong(-1) != kb.path("version").asLong())
            throw new Failure(409, "VERSION_CONFLICT", "知识库已变化，请刷新");
          ObjectNode rerank =
              body.hasNonNull("rerank_model") && !body.path("rerank_model").asText().isBlank()
                  ? model(Json.required(body, "rerank_model"), "rerank")
                  : null;
          db.update(
              "UPDATE iris_knowledge_base SET"
                  + " name=?,description=?,app_ids_json=?,rerank_model_json=?,options_json=?,version=version+1,updated_at=UTC_TIMESTAMP(3)"
                  + " WHERE id=?",
              Json.required(body, "name"),
              description(body),
              apps(body.path("app_ids")).toString(),
              rerank == null ? null : rerank.toString(),
              options(body.path("options")).toString(),
              id);
          return get(id);
        });
  }

  private ObjectNode model(String ref, String kind) {
    var value = resolveModel.apply(ref);
    if (!RetrievalModels.type(value).equals(kind)) throw invalid("需要选择 " + kind + " 模型");
    RetrievalModels.validate(value);
    return value;
  }

  private static String description(JsonNode body) {
    String value = body.path("description").asText("");
    if (value.length() > 4000) throw invalid("知识库说明不能超过4000字符");
    return value;
  }

  private ArrayNode apps(JsonNode value) {
    if (value.isMissingNode()) return Json.arr();
    if (!value.isArray() || value.size() > 100) throw invalid("app_ids必须为不超过100项的应用ID数组");
    for (var app : value) {
      if (!app.isTextual() || !app.asText().matches("[A-Za-z0-9_.-]{1,64}"))
        throw invalid("应用ID无效");
      var user = Identity.current();
      if (db.count(
              "SELECT COUNT(*) FROM iris_client_app WHERE id=? AND tenant_id=? AND environment=?",
              app.asText(),
              user.tenant(),
              user.environment())
          != 1) throw invalid("请选择当前空间中的应用");
    }
    return (ArrayNode) value.deepCopy();
  }

  public static ObjectNode options(JsonNode value) {
    if (!value.isMissingNode() && !value.isObject()) throw invalid("options需要对象");
    ObjectNode result =
        Json.obj(
            "chunk_size",
            1200,
            "chunk_overlap",
            120,
            "candidates",
            40,
            "top_k",
            5,
            "mode",
            "hybrid");
    value
        .fields()
        .forEachRemaining(
            e -> {
              if (!Set.of(
                      "chunk_size",
                      "chunk_overlap",
                      "candidates",
                      "top_k",
                      "mode",
                      "min_rerank_score")
                  .contains(e.getKey())) throw invalid("未知检索选项：" + e.getKey());
              result.set(e.getKey(), e.getValue());
            });
    for (String key : List.of("chunk_size", "chunk_overlap", "candidates", "top_k"))
      if (!result.path(key).isIntegralNumber()) throw invalid(key + "必须为整数");
    int size = result.path("chunk_size").asInt(), overlap = result.path("chunk_overlap").asInt();
    if (size < 300
        || size > 4000
        || overlap < 0
        || overlap >= size / 2
        || result.path("candidates").asInt() < 1
        || result.path("candidates").asInt() > 100
        || result.path("top_k").asInt() < 1
        || result.path("top_k").asInt() > 20
        || result.path("top_k").asInt() > result.path("candidates").asInt()
        || !Set.of("keyword", "semantic", "hybrid").contains(result.path("mode").asText()))
      throw invalid("分段或检索参数范围无效");
    if (result.has("min_rerank_score")
        && (!result.path("min_rerank_score").isNumber()
            || !Double.isFinite(result.path("min_rerank_score").asDouble())))
      throw invalid("rerank阈值必须为有限数值");
    return result;
  }

  public List<ObjectNode> documents(String kb) {
    get(kb);
    var rows =
        db.rows(
            "SELECT d.*,r.filename,r.options_json AS revision_options_json,r.status AS"
                + " import_status,r.chunk_count,r.indexed_chunks,r.scope_json,r.error_json FROM"
                + " iris_knowledge_document d LEFT JOIN iris_knowledge_revision r ON"
                + " r.id=COALESCE(d.pending_revision_id,d.active_revision_id) WHERE"
                + " d.knowledge_id=? AND d.status='active' ORDER BY d.created_at DESC",
            kb);
    rows.forEach(KnowledgeService::projectGuidance);
    return rows;
  }

  // Guidance belongs to the selected revision. Never expose its internal indexing options.
  private static void projectGuidance(ObjectNode row) {
    var options = row.remove("revision_options");
    if (options != null && options.has("guidance")) row.set("guidance", options.path("guidance"));
  }

  public static ObjectNode guidance(String applicability, String limitations) {
    var result = Json.obj();
    for (var entry :
        Map.of("applicability", applicability, "limitations", limitations).entrySet()) {
      String text = entry.getValue().strip();
      if (text.length() > 500) throw invalid("适用范围和使用限制各不能超过500字符");
      if (!text.isEmpty()) result.put(entry.getKey(), text);
    }
    return result;
  }

  public ObjectNode ingest(
      String kbId,
      String documentId,
      String filename,
      byte[] bytes,
      JsonNode scope,
      ObjectNode guidance,
      Long expectedVersion) {
    if (filename == null
        || filename.length() > 256
        || filename.contains("/")
        || filename.contains("\\")
        || !filename.toLowerCase(Locale.ROOT).matches(".+\\.(txt|md|pdf|doc|docx|csv|xls|xlsx)"))
      throw invalid("文件名或格式无效");
    if (bytes.length == 0 || bytes.length > 10 * 1024 * 1024) throw invalid("文件需要为1字节至10MB");
    validateScope(scope);
    return db.tx(
        () -> {
          var kb =
              db.one(
                  "SELECT id,tenant_id,options_json FROM iris_knowledge_base WHERE id=? FOR UPDATE",
                  kbId);
          String id = documentId == null ? Json.id("doc") : documentId;
          long previous = 0, charge = bytes.length;
          if (documentId == null) {
            if (db.count(
                    "SELECT COUNT(*) FROM iris_knowledge_document WHERE knowledge_id=? AND"
                        + " status='active'",
                    kbId)
                >= maxDocuments) throw invalid("单知识库最多" + maxDocuments + "份文档");
            db.update(
                "INSERT INTO iris_knowledge_document(id,knowledge_id,title) VALUES(?,?,?)",
                id,
                kbId,
                filename.length() > 128 ? filename.substring(0, 128) : filename);
          } else {
            var doc =
                db.one(
                    "SELECT * FROM iris_knowledge_document WHERE id=? AND knowledge_id=? AND"
                        + " status='active' FOR UPDATE",
                    id,
                    kbId);
            previous = doc.path("quota_bytes").asLong();
            if (doc.hasNonNull("active_revision_id"))
              charge =
                  Math.max(
                      charge,
                      db.count(
                          "SELECT OCTET_LENGTH(source_blob) FROM iris_knowledge_revision WHERE"
                              + " id=?",
                          doc.path("active_revision_id").asText()));
            if (expectedVersion == null || expectedVersion != doc.path("version").asLong())
              throw new Failure(409, "VERSION_CONFLICT", "文档已变化，请刷新");
          }
          db.update(
              "UPDATE iris_knowledge_revision r JOIN iris_knowledge_document d ON"
                  + " d.pending_revision_id=r.id SET r.status='obsolete' WHERE d.id=? AND r.status"
                  + " IN ('failed','queued')",
              id);
          TenantQuota.storage(db, kb.path("tenant_id").asLong(), charge - previous);
          String revision = Json.id("rev");
          ObjectNode options = kb.withObject("options").deepCopy();
          if (!guidance.isEmpty()) options.set("guidance", guidance);
          db.update(
              "INSERT INTO"
                  + " iris_knowledge_revision(id,document_id,filename,source_blob,scope_json,options_json)"
                  + " VALUES(?,?,?,?,?,?)",
              revision,
              id,
              filename,
              bytes,
              scope.toString(),
              options.toString());
          db.update(
              "UPDATE iris_knowledge_document SET"
                  + " pending_revision_id=?,quota_bytes=?,version=version+1,updated_at=UTC_TIMESTAMP(3)"
                  + " WHERE id=?",
              revision,
              charge,
              id);
          return db.one(
              "SELECT id,knowledge_id,pending_revision_id,version FROM iris_knowledge_document"
                  + " WHERE id=?",
              id);
        });
  }

  public ObjectNode reindex(String kb, String id, long expectedVersion) {
    var row =
        db.one(
            "SELECT r.id,r.filename,r.scope_json,r.options_json FROM iris_knowledge_document d JOIN"
                + " iris_knowledge_revision r ON"
                + " r.id=COALESCE(d.pending_revision_id,d.active_revision_id) WHERE d.id=? AND"
                + " d.knowledge_id=? AND d.status='active'",
            id,
            kb);
    byte[] bytes =
        db.jdbc.queryForObject(
            "SELECT source_blob FROM iris_knowledge_revision WHERE id=?",
            byte[].class,
            row.path("id").asText());
    return ingest(
        kb,
        id,
        row.path("filename").asText(),
        bytes,
        row.path("scope"),
        row.withObject("options").withObject("guidance"),
        expectedVersion);
  }

  public void delete(String kb, String id, long version) {
    db.tx(
        () -> {
          var base = db.one("SELECT tenant_id FROM iris_knowledge_base WHERE id=? FOR UPDATE", kb);
          var before =
              db.one(
                  "SELECT quota_bytes FROM iris_knowledge_document WHERE id=? AND knowledge_id=?"
                      + " FOR UPDATE",
                  id,
                  kb);
          if (db.update(
                  "UPDATE iris_knowledge_document SET"
                      + " status='deleted',quota_bytes=0,version=version+1,updated_at=UTC_TIMESTAMP(3)"
                      + " WHERE id=? AND knowledge_id=? AND version=? AND status='active'",
                  id,
                  kb,
                  version)
              != 1) throw new Failure(409, "VERSION_CONFLICT", "文档已变化或删除，请刷新");
          TenantQuota.storage(
              db, base.path("tenant_id").asLong(), -before.path("quota_bytes").asLong());
          return null;
        });
  }

  public static void validateScope(JsonNode scope) {
    if (!scope.isObject() || scope.size() > 16) throw invalid("文档scope需要不超过16项的对象");
    scope
        .fields()
        .forEachRemaining(
            e -> {
              if (!e.getKey().matches("[A-Za-z0-9_.-]{1,64}")
                  || !e.getValue().isValueNode()
                  || e.getValue().isNull()
                  || e.getValue().toString().length() > 256) throw invalid("文档scope只允许短标识值");
            });
  }

  public static boolean scopeMatches(JsonNode scope, JsonNode attributes) {
    var fields = scope.fields();
    while (fields.hasNext()) {
      var field = fields.next();
      var actual = attributes.path(field.getKey());
      if (actual.isArray()) {
        boolean match = false;
        for (var value : actual) if (value.equals(field.getValue())) match = true;
        if (!match) return false;
      } else if (!field.getValue().equals(actual)) return false;
    }
    return true;
  }

  private ObjectNode authorize(String id, Authority authority) {
    var kb = get(id);
    if (authority.admin()) {
      Identity.current().owns(kb.path("tenant_id").asLong(), kb.path("environment").asText());
      return kb;
    }
    if (!kb.path("tenant_id").isIntegralNumber()
        || kb.path("tenant_id").asLong() != authority.tenantId()
        || !kb.path("environment").asText().equals(authority.environment())) throw denied();
    boolean app = kb.path("app_ids").isEmpty();
    for (var allowed : kb.path("app_ids"))
      if (allowed.asText().equals(authority.appId())) app = true;
    if (!app) throw denied();
    return kb;
  }

  private List<ObjectNode> visible(String kb, Authority authority) {
    return db
        .rows(
            "SELECT d.id AS document_id,d.title,d.knowledge_id,r.id AS"
                + " revision_id,r.filename,r.scope_json FROM"
                + " iris_knowledge_document d JOIN iris_knowledge_revision r ON"
                + " r.id=d.active_revision_id WHERE d.knowledge_id=? AND d.status='active' AND"
                + " r.status='ready'",
            kb)
        .stream()
        .filter(d -> scopeMatches(d.path("scope"), authority.attributes()))
        .toList();
  }

  public ObjectNode search(List<String> knowledgeIds, Authority authority, JsonNode request) {
    long start = System.nanoTime();
    String query = request.path("query").asText("").strip();
    if (query.isEmpty() || query.length() > 2000) throw invalid("query需要1–2000字符");
    if (knowledgeIds.isEmpty() || knowledgeIds.size() > 20) throw invalid("需要绑定1–20个知识库");
    if (request.has("top_k")
        && (!request.path("top_k").isIntegralNumber()
            || request.path("top_k").asInt() < 1
            || request.path("top_k").asInt() > 20)) throw invalid("top_k范围为1–20");
    if (request.has("rerank") && !request.path("rerank").isBoolean()) throw invalid("rerank需要布尔值");
    var matches = new ArrayList<ObjectNode>();
    var diagnostics = Json.arr();
    var rerankSpaces = new HashSet<String>();
    boolean allReranked = true;
    int finalTop = request.path("top_k").asInt(0);
    for (String id : new LinkedHashSet<>(knowledgeIds)) {
      var kb = authorize(id, authority);
      var opts = kb.path("options");
      String mode = request.path("mode").asText(opts.path("mode").asText("hybrid"));
      if (!Set.of("keyword", "semantic", "hybrid").contains(mode))
        throw invalid("mode为keyword、semantic或hybrid");
      var documents = visible(id, authority);
      var revisions = documents.stream().map(d -> d.path("revision_id").asText()).toList();
      int limit = opts.path("candidates").asInt(40);
      float[] vector =
          mode.equals("keyword") || revisions.isEmpty()
              ? null
              : KnowledgeVectors.vector(
                  models.embed(kb.path("embedding_model"), List.of(query), true).getFirst());
      var routes =
          index.search(new KnowledgeIndex.Request(id, revisions, query, vector, limit, mode));
      var candidates =
          evidence(
              id, authority, new HashSet<>(revisions), ReciprocalRankFusion.fuse(routes), limit);
      boolean rerank = request.path("rerank").asBoolean(true) && kb.path("rerank_model").isObject();
      if (rerank && !candidates.isEmpty()) {
        var scores =
            models.rerank(
                kb.path("rerank_model"),
                query,
                candidates.stream()
                    .map(c -> c.path("title").asText() + "\n" + c.path("content").asText())
                    .toList());
        for (int i = 0; i < scores.size(); i++)
          candidates.get(i).put("rerank_score", scores.get(i));
        candidates.sort(
            Comparator.comparingDouble((ObjectNode n) -> n.path("rerank_score").asDouble())
                .reversed()
                .thenComparing(n -> n.path("chunk_id").asText()));
        if (opts.has("min_rerank_score"))
          candidates.removeIf(
              c -> c.path("rerank_score").asDouble() < opts.path("min_rerank_score").asDouble());
      }
      if (!candidates.isEmpty()) {
        if (rerank) rerankSpaces.add(Json.sha256(Json.canonical(kb.path("rerank_model"))));
        else allReranked = false;
      }
      int rank = 0;
      for (var candidate : candidates) {
        candidate.put("rank_in_knowledge", ++rank);
        candidate.put("knowledge_name", kb.path("name").asText());
        matches.add(candidate);
      }
      diagnostics.add(
          Json.obj(
              "knowledge_id",
              id,
              "mode",
              mode,
              "routes",
              routes.stream()
                  .map(r -> Json.obj("name", r.name(), "hits", r.hits().size()))
                  .toList(),
              "candidates",
              candidates.size(),
              "rerank",
              rerank,
              "embedding_version",
              kb.path("embedding_model").path("_version_id"),
              "rerank_version",
              kb.path("rerank_model").path("_version_id")));
      if (!request.has("top_k")) finalTop = Math.max(finalTop, opts.path("top_k").asInt(5));
    }
    boolean comparable = allReranked && rerankSpaces.size() == 1;
    // A shared reranker scores the same query in one space; other model spaces stay separate.
    if (comparable)
      matches.sort(
          Comparator.comparingDouble((ObjectNode n) -> n.path("rerank_score").asDouble())
              .reversed()
              .thenComparing(n -> n.path("chunk_id").asText()));
    else
      matches.sort(
          Comparator.comparingInt((ObjectNode n) -> n.path("rank_in_knowledge").asInt())
              .thenComparing(n -> n.path("chunk_id").asText()));
    var output = Json.arr();
    int chars = 0;
    for (var match : matches) {
      if (output.size() >= finalTop || chars + match.path("content").asText().length() > 24000)
        break;
      chars += match.path("content").asText().length();
      output.add(match);
    }
    return Json.obj(
        "query",
        query,
        "matches",
        output,
        "matched",
        !output.isEmpty(),
        "diagnostics",
        diagnostics,
        "merge_strategy",
        comparable ? "shared_rerank_score" : "interleave_library_ranks",
        "duration_ms",
        (System.nanoTime() - start) / 1_000_000);
  }

  // Recheck authorized revisions and live scope in SQL before any text goes to a reranker.
  private List<ObjectNode> evidence(
      String id, Authority authority, Set<String> visible, List<ObjectNode> fused, int limit) {
    var candidates = new ArrayList<ObjectNode>();
    if (fused.isEmpty()) return candidates;
    var args = new ArrayList<String>();
    args.add(id);
    fused.forEach(hit -> args.add(hit.path("chunk_id").asText()));
    var chunks = new HashMap<String, ObjectNode>();
    for (var chunk :
        db.rows(
            "SELECT c.*,d.title,d.knowledge_id,r.filename,r.scope_json,r.options_json AS"
                + " revision_options_json FROM iris_knowledge_chunk c JOIN iris_knowledge_revision"
                + " r ON r.id=c.revision_id JOIN iris_knowledge_document d ON"
                + " d.active_revision_id=r.id WHERE d.knowledge_id=? AND d.status='active' AND"
                + " r.status='ready' AND c.id IN ("
                + String.join(",", Collections.nCopies(fused.size(), "?"))
                + ")",
            args.toArray())) {
      if (visible.contains(chunk.path("revision_id").asText())
          && scopeMatches(chunk.path("scope"), authority.attributes()))
        chunks.put(chunk.path("id").asText(), chunk);
    }
    for (var value : fused) {
      var chunk = chunks.get(value.path("chunk_id").asText());
      if (chunk == null) continue;
      projectGuidance(chunk);
      value.setAll(chunk);
      value.remove(List.of("scope", "id"));
      candidates.add(value);
    }
    return ReciprocalRankFusion.shortlist(candidates, limit);
  }

  public ObjectNode read(List<String> knowledgeIds, Authority authority, JsonNode request) {
    String chunkId = Json.required(request, "chunk_id");
    int before = request.path("before").asInt(1), after = request.path("after").asInt(1);
    if (before < 0
        || before > 2
        || after < 0
        || after > 2
        || (request.has("before") && !request.path("before").isIntegralNumber())
        || (request.has("after") && !request.path("after").isIntegralNumber()))
      throw invalid("相邻分段数量为0–2");
    var chunk =
        db.one(
            "SELECT c.*,d.knowledge_id,d.title,r.filename,r.scope_json,r.options_json AS"
                + " revision_options_json,r.chunk_count AS total_chunks FROM iris_knowledge_chunk c"
                + " JOIN iris_knowledge_revision r ON r.id=c.revision_id JOIN"
                + " iris_knowledge_document d ON d.active_revision_id=r.id WHERE c.id=? AND"
                + " d.status='active' AND r.status='ready'",
            chunkId);
    String kbId = chunk.path("knowledge_id").asText();
    if (!knowledgeIds.contains(kbId)) throw denied();
    authorize(kbId, authority);
    if (!scopeMatches(chunk.path("scope"), authority.attributes())) throw denied();
    var sections =
        db.rows(
            "SELECT id AS chunk_id,ordinal,content,location_json FROM iris_knowledge_chunk WHERE"
                + " revision_id=? AND ordinal BETWEEN ? AND ? ORDER BY ordinal",
            chunk.path("revision_id").asText(),
            chunk.path("ordinal").asInt() - before,
            chunk.path("ordinal").asInt() + after);
    projectGuidance(chunk);
    var result =
        Json.obj(
            "knowledge_id",
            kbId,
            "revision_id",
            chunk.path("revision_id"),
            "filename",
            chunk.path("filename"),
            "title",
            chunk.path("title"),
            "total_chunks",
            chunk.path("total_chunks"),
            "complete",
            sections.size() == chunk.path("total_chunks").asInt(),
            "returned_range",
            Json.obj(
                "from",
                Math.max(0, chunk.path("ordinal").asInt() - before),
                "to",
                Math.min(
                    chunk.path("total_chunks").asInt() - 1, chunk.path("ordinal").asInt() + after)),
            "chunks",
            sections);
    if (chunk.has("guidance")) result.set("guidance", chunk.path("guidance"));
    return result;
  }

  /** One leased import per invocation. The server schedules this outside the Agent worker. */
  public boolean processNext() {
    String token = Json.id("job");
    var job =
        db.tx(
            () -> {
              var row =
                  db.optional(
                      "SELECT r.id,r.document_id FROM iris_knowledge_revision r JOIN"
                          + " iris_knowledge_document d ON d.id=r.document_id JOIN"
                          + " iris_knowledge_base b ON b.id=d.knowledge_id JOIN iris_tenant t ON"
                          + " t.id=b.tenant_id AND BINARY t.environment=b.environment WHERE"
                          + " t.enabled=1 AND (t.id=1 OR ?=1) AND (r.status='queued' OR"
                          + " (r.status='indexing' AND r.lease_until<UTC_TIMESTAMP(3))) ORDER BY"
                          + " r.created_at LIMIT 1 FOR UPDATE",
                      Identity.multiEnabled() ? 1 : 0);
              if (row == null) return null;
              db.update(
                  "UPDATE iris_knowledge_revision SET"
                      + " status='indexing',worker_token=?,lease_until=DATE_ADD(UTC_TIMESTAMP(3),INTERVAL"
                      + " 5 MINUTE),indexed_chunks=0,error_json=NULL WHERE id=?",
                  token,
                  row.path("id").asText());
              return row;
            });
    if (job == null) return false;
    String revision = job.path("id").asText(), documentId = job.path("document_id").asText();
    try {
      var doc = db.one("SELECT * FROM iris_knowledge_document WHERE id=?", documentId);
      if (!doc.path("status").asText().equals("active")
          || !doc.path("pending_revision_id").asText().equals(revision)) {
        db.update(
            "UPDATE iris_knowledge_revision SET"
                + " status='obsolete',worker_token=NULL,lease_until=NULL WHERE id=? AND"
                + " worker_token=?",
            revision,
            token);
        return true;
      }
      var kb = get(doc.path("knowledge_id").asText());
      var r =
          db.one(
              "SELECT filename,scope_json,options_json FROM iris_knowledge_revision WHERE id=?",
              revision);
      var opts = r.path("options");
      byte[] bytes =
          db.jdbc.queryForObject(
              "SELECT source_blob FROM iris_knowledge_revision WHERE id=?", byte[].class, revision);
      var parsed =
          DocumentParser.parse(
              r.path("filename").asText(),
              bytes,
              opts.path("chunk_size").asInt(1200),
              opts.path("chunk_overlap").asInt(120));
      heartbeat(revision, token);
      db.tx(
          () -> {
            heartbeat(revision, token);
            db.update("DELETE FROM iris_knowledge_chunk WHERE revision_id=?", revision);
            int ordinal = 0;
            for (var c : parsed)
              db.update(
                  "INSERT INTO iris_knowledge_chunk(id,revision_id,ordinal,content,location_json)"
                      + " VALUES(?,?,?,?,?)",
                  "chunk_" + Json.sha256(revision + ":" + ordinal).substring(0, 32),
                  revision,
                  ordinal++,
                  c.text(),
                  c.location().toString());
            db.update(
                "UPDATE iris_knowledge_revision SET chunk_count=? WHERE id=? AND worker_token=?",
                parsed.size(),
                revision,
                token);
            return null;
          });
      var chunks =
          db.rows(
              "SELECT id,content FROM iris_knowledge_chunk WHERE revision_id=? ORDER BY ordinal",
              revision);
      int batchSize = kb.path("embedding_model").path("batch_size").asInt(10);
      for (int offset = 0; offset < chunks.size(); offset += batchSize) {
        heartbeat(revision, token);
        var batch = chunks.subList(offset, Math.min(offset + batchSize, chunks.size()));
        List<JsonNode> embeddings;
        try (var binding =
            Identity.bind(
                Identity.system(kb.path("tenant_id").asLong(), kb.path("environment").asText()))) {
          embeddings =
              models.embed(
                  kb.path("embedding_model"),
                  batch.stream().map(c -> c.path("content").asText()).toList(),
                  false);
        }
        int indexed = offset + batch.size();
        db.tx(
            () -> {
              heartbeat(revision, token);
              vectors.save(batch, embeddings);
              db.update(
                  "UPDATE iris_knowledge_revision SET indexed_chunks=? WHERE id=? AND"
                      + " worker_token=?",
                  indexed,
                  revision,
                  token);
              return null;
            });
      }
      heartbeat(revision, token);
      index.update(
          kb.path("id").asText(),
          Set.of(),
          List.of(vectors.revision(revision, doc.path("title").asText(), chunks.size())));
      db.tx(
          () -> {
            var current =
                db.one("SELECT * FROM iris_knowledge_document WHERE id=? FOR UPDATE", documentId);
            heartbeat(revision, token);
            if (!current.path("status").asText().equals("active")
                || !current.path("pending_revision_id").asText().equals(revision)) {
              db.update(
                  "UPDATE iris_knowledge_revision SET"
                      + " status='obsolete',worker_token=NULL,lease_until=NULL WHERE id=? AND"
                      + " worker_token=?",
                  revision,
                  token);
              return null;
            }
            TenantQuota.storage(
                db,
                kb.path("tenant_id").asLong(),
                bytes.length - current.path("quota_bytes").asLong());
            if (current.hasNonNull("active_revision_id"))
              db.update(
                  "UPDATE iris_knowledge_revision SET status='obsolete' WHERE id=?",
                  current.path("active_revision_id").asText());
            db.update(
                "UPDATE iris_knowledge_revision SET"
                    + " status='ready',worker_token=NULL,lease_until=NULL WHERE"
                    + " id=? AND worker_token=?",
                revision,
                token);
            db.update(
                "UPDATE iris_knowledge_document SET"
                    + " active_revision_id=?,quota_bytes=?,pending_revision_id=NULL,version=version+1,updated_at=UTC_TIMESTAMP(3)"
                    + " WHERE id=?",
                revision,
                bytes.length,
                documentId);
            return null;
          });
    } catch (Exception e) {
      String code = e instanceof Failure f ? f.code() : "KNOWLEDGE_IMPORT_FAILED";
      String message = e instanceof Failure ? e.getMessage() : "导入失败，请检查服务日志和依赖配置";
      db.update(
          "UPDATE iris_knowledge_revision r JOIN iris_knowledge_document d ON d.id=r.document_id"
              + " SET r.status=IF(d.status='active' AND"
              + " d.pending_revision_id=r.id,'failed','obsolete'),r.error_json=?,r.worker_token=NULL,r.lease_until=NULL"
              + " WHERE r.id=? AND r.worker_token=?",
          Json.obj("code", code, "message", message).toString(),
          revision,
          token);
    }
    return true;
  }

  private void heartbeat(String revision, String token) {
    if (db.update(
            "UPDATE iris_knowledge_revision SET lease_until=DATE_ADD(UTC_TIMESTAMP(3),INTERVAL 5"
                + " MINUTE) WHERE id=? AND worker_token=? AND status='indexing' AND"
                + " lease_until>UTC_TIMESTAMP(3)",
            revision,
            token)
        != 1) throw new Failure(409, "KNOWLEDGE_LEASE_LOST", "导入任务租约已失效");
  }

  /**
   * Logical deletion is immediate; this bounded sweep removes old index entries and source bytes.
   */
  public void cleanup() {
    for (var r :
        db.rows(
            "SELECT r.id,d.knowledge_id FROM iris_knowledge_revision r JOIN iris_knowledge_document"
                + " d ON d.id=r.document_id WHERE (r.status='obsolete' OR d.status='deleted') AND"
                + " (r.lease_until IS NULL OR r.lease_until<UTC_TIMESTAMP(3)) LIMIT 5")) {
      try {
        String kb = r.path("knowledge_id").asText();
        String revision = r.path("id").asText();
        if (index.revisions(kb).contains(revision)) index.update(kb, Set.of(revision), List.of());
        db.tx(
            () -> {
              db.update(
                  "DELETE FROM iris_knowledge_chunk WHERE revision_id=?", r.path("id").asText());
              db.update(
                  "DELETE FROM iris_knowledge_revision WHERE id=? AND (lease_until IS NULL OR"
                      + " lease_until<UTC_TIMESTAMP(3))",
                  r.path("id").asText());
              return null;
            });
      } catch (Failure ignored) {
        /* Visibility is already revoked in SQL; retry the index sweep later. */
      }
    }
  }

  public void syncIndex() {
    vectors.sync();
  }

  private static Failure invalid(String message) {
    return new Failure(422, "INVALID_KNOWLEDGE", message);
  }

  private static Failure denied() {
    return new Failure(403, "KNOWLEDGE_DENIED", "当前应用、Agent或受信上下文无权访问该资料");
  }
}
