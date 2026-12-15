package dev.iris.server;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import dev.iris.api.*;
import dev.iris.core.OutputContract;
import dev.iris.core.Schemas;
import dev.iris.identity.*;
import dev.iris.session.PromptTemplates;
import dev.iris.skills.SkillLoader;
import dev.iris.storagejdbc.Database;
import java.util.*;
import org.springframework.stereotype.Service;

@Service
public class ConfigService {
  private final Database db;
  private final ModelSecrets secrets;
  private final dev.iris.tools.JavaToolRegistry javaTools;
  private static final Set<String> KINDS =
      Set.of("agent", "model", "tool", "skill", "policy", "workspace");

  public ConfigService(
      Database db, dev.iris.tools.JavaToolRegistry javaTools, ModelSecrets secrets) {
    this.secrets = secrets;
    this.db = db;
    this.javaTools = javaTools;
  }

  public ObjectNode create(JsonNode body) {
    String kind = Json.required(body, "kind"), key = Json.required(body, "config_key");
    if (kind.equals("workspace") && !key.equals("default"))
      throw new Failure(422, "INVALID_WORKSPACE", "平台设置使用唯一的 default 配置");
    if (!KINDS.contains(kind) || !key.matches("[A-Za-z0-9_.-]{1,128}"))
      throw new Failure(400, "INVALID_CONFIG", "配置种类或标识无效");
    String id = Json.id("cfg");
    db.update(
        "INSERT INTO iris_config(tenant_id,environment,id,kind,config_key,name)"
            + " VALUES(?,?,?,?,?,?)",
        Identity.current().tenant(),
        Identity.current().environment(),
        id,
        kind,
        key,
        Json.required(body, "name"));
    return get(id);
  }

  public ObjectNode get(String id) {
    var cfg =
        db.one(
            "SELECT * FROM iris_config WHERE id=? AND tenant_id=? AND environment=?",
            id,
            Identity.current().tenant(),
            Identity.current().environment());
    cfg.set(
        "versions",
        Json.MAPPER.valueToTree(
            db.rows(
                "SELECT * FROM iris_config_version WHERE config_id=? ORDER BY created_at DESC,id"
                    + " DESC",
                id)));
    cfg.put("versions_token", versionsToken(cfg.path("versions")));
    return cfg;
  }

  static String versionsToken(JsonNode versions) {
    var entries = new TreeMap<String, String>();
    versions.forEach(
        v ->
            entries.put(
                v.path("id").asText(),
                v.path("version").asText() + ":" + v.path("status").asText()));
    return Json.sha256(Json.stringify(entries));
  }

  public java.util.List<String> javaExecutors() {
    return javaTools.names().stream()
        .filter(n -> !Set.of("search_knowledge", "read_knowledge").contains(n))
        .sorted()
        .toList();
  }

  public ObjectNode template(String kind) {
    try (var input = getClass().getResourceAsStream("/config-templates.json")) {
      if (input == null) throw new IllegalStateException("Missing configuration templates");
      var template = Json.MAPPER.readTree(input).path(kind);
      if (!template.isObject()) throw new Failure(404, "CONFIG_TEMPLATE_NOT_FOUND", "没有对应配置模板");
      return (ObjectNode) template;
    } catch (java.io.IOException e) {
      throw new IllegalStateException("Cannot read configuration templates", e);
    }
  }

  public List<ObjectNode> list(String kind) {
    String sql =
        "SELECT c.*,v.document_json AS published_document_json FROM iris_config c LEFT JOIN"
            + " iris_config_version v ON v.id=c.published_version_id WHERE c.tenant_id=? AND"
            + " c.environment=?";
    var user = Identity.current();
    var rows =
        kind == null
            ? db.rows(sql + " ORDER BY c.kind,c.config_key", user.tenant(), user.environment())
            : db.rows(
                sql + " AND c.kind=? ORDER BY c.config_key",
                user.tenant(),
                user.environment(),
                kind);
    for (var row : rows)
      if (row.path("kind").asText().equals("model") && row.path("published_document").isObject())
        row.put(
            "model_type",
            dev.iris.modeladapters.RetrievalModels.type(row.path("published_document")));
    return rows.stream().filter(row -> KINDS.contains(row.path("kind").asText())).toList();
  }

  private static boolean isChat(JsonNode model) {
    return dev.iris.modeladapters.RetrievalModels.type(model).equals("chat");
  }

  private static boolean isAsr(JsonNode model) {
    return model.path("provider").asText().endsWith("-asr");
  }

  public ObjectNode version(String id, String version) {
    return db.one(
        "SELECT * FROM iris_config_version WHERE config_id=? AND (id=? OR version_key=?)",
        id,
        version,
        version);
  }

  public ObjectNode draft(String id, JsonNode body) {
    return db.tx(
        () -> {
          String key = Json.required(body, "version_key");
          if (key.length() > 32) throw new Failure(400, "INVALID_VERSION_KEY", "版本标记最多 32 字符");
          var doc = draftDocument(id, body);
          String vid = Json.id("ver");
          db.update(
              "INSERT INTO iris_config_version(id,config_id,version_key,document_json,digest)"
                  + " VALUES(?,?,?,?,?)",
              vid,
              id,
              key,
              doc.toString(),
              Json.sha256(Json.canonical(doc)));
          return version(id, vid);
        });
  }

  private ObjectNode draftDocument(String id, JsonNode body) {
    var user = Identity.current();
    var cfg =
        db.one(
            "SELECT kind FROM iris_config WHERE id=? AND tenant_id=? AND environment=? FOR UPDATE",
            id,
            user.tenant(),
            user.environment());
    if (!(body.path("document") instanceof ObjectNode input))
      throw new Failure(400, "INVALID_CONFIG", "document 必须是对象");
    rejectSecrets(input);
    var doc = input.deepCopy();
    if ("model".equals(cfg.path("kind").asText())) secrets.prepare(id, doc, body.path("api_key"));
    else if (body.has("api_key"))
      throw new Failure(422, "INLINE_SECRET_DENIED", "只有模型服务支持填写 API Key");
    return doc;
  }

  public ObjectNode editDraft(String id, String vid, JsonNode body) {
    return db.tx(
        () -> {
          var v =
              db.one(
                  "SELECT * FROM iris_config_version WHERE config_id=? AND (id=? OR version_key=?)"
                      + " FOR UPDATE",
                  id,
                  vid,
                  vid);
          if (!v.path("status").asText().equals("draft"))
            throw new Failure(409, "IMMUTABLE_VERSION", "已发布版本不可修改，请新建草稿");
          if (body.path("expected_version").asLong(-1) != v.path("version").asLong())
            throw new Failure(409, "VERSION_CONFLICT", "草稿版本已变化，请刷新");
          var doc = draftDocument(id, body);
          db.update(
              "UPDATE iris_config_version SET"
                  + " document_json=?,digest=?,validation_json=NULL,capability_report_json=NULL,version=version+1,updated_at=UTC_TIMESTAMP(3)"
                  + " WHERE id=?",
              doc.toString(),
              Json.sha256(Json.canonical(doc)),
              v.path("id").asText());
          secrets.discardUnused(id, v.path("document"), doc);
          return version(id, v.path("id").asText());
        });
  }

  public ObjectNode validate(String id, String vid) {
    return db.tx(
        () -> {
          var v =
              db.one(
                  "SELECT * FROM iris_config_version WHERE config_id=? AND (id=? OR version_key=?)"
                      + " FOR UPDATE",
                  id,
                  vid,
                  vid);
          var cfg =
              db.one(
                  "SELECT * FROM iris_config WHERE id=? AND tenant_id=? AND environment=?",
                  id,
                  Identity.current().tenant(),
                  Identity.current().environment());
          ArrayNode errors = Json.arr();
          try {
            validateDocument(cfg.path("kind").asText(), v.path("document"));
          } catch (Failure e) {
            errors.add(Json.obj("path", "document", "code", e.code(), "message", e.getMessage()));
          }
          ObjectNode result =
              Json.obj(
                  "valid", errors.isEmpty(), "digest", v.path("digest").asText(), "errors", errors);
          if (errors.isEmpty() && cfg.path("kind").asText().equals("agent")) {
            var agent = v.path("document");
            var model = chatModel(agent, published("workspace", "default"));
            result.set("warnings", warnings(agent, model));
          }
          db.update(
              "UPDATE iris_config_version SET validation_json=? WHERE id=?",
              result.toString(),
              v.path("id").asText());
          return result;
        });
  }

  public ObjectNode publish(String id, String vid, JsonNode body) {
    return db.tx(
        () -> {
          var v =
              db.one(
                  "SELECT * FROM iris_config_version WHERE config_id=? AND (id=? OR version_key=?)"
                      + " FOR UPDATE",
                  id,
                  vid,
                  vid);
          String kind = db.one("SELECT kind FROM iris_config WHERE id=?", id).path("kind").asText();
          if (v.path("status").asText().equals("published")) {
            if (body.path("expected_version").asLong(-1) != v.path("version").asLong())
              throw new Failure(409, "VERSION_CONFLICT", "配置版本已变化");
            if (kind.equals("workspace") || kind.equals("agent"))
              validateDocument(kind, v.path("document"));
            db.update(
                "UPDATE iris_config SET"
                    + " published_version_id=?,version=version+1,updated_at=UTC_TIMESTAMP(3) WHERE"
                    + " id=?",
                v.path("id").asText(),
                id);
            return v;
          }
          if (body.path("expected_version").asLong(-1) != v.path("version").asLong())
            throw new Failure(409, "VERSION_CONFLICT", "草稿已变化");
          if (!v.path("validation").path("valid").asBoolean()
              || !v.path("digest").asText().equals(body.path("validated_digest").asText())
              || !v.path("digest").asText().equals(v.path("validation").path("digest").asText()))
            throw new Failure(422, "VALIDATION_REQUIRED", "请先校验当前草稿，再发布相同内容");
          // Recheck references in the publish transaction, not merely the previous probe result.
          validateDocument(kind, v.path("document"));
          db.update(
              "UPDATE iris_config_version SET"
                  + " status='published',published_at=UTC_TIMESTAMP(3),version=version+1 WHERE"
                  + " id=?",
              v.path("id").asText());
          db.update(
              "UPDATE iris_config SET"
                  + " published_version_id=?,version=version+1,updated_at=UTC_TIMESTAMP(3) WHERE"
                  + " id=?",
              v.path("id").asText(),
              id);
          return version(id, v.path("id").asText());
        });
  }

  public ObjectNode published(String kind, String reference) {
    String[] parts = reference.split("@", 2);
    var cfg =
        db.optional(
            "SELECT * FROM iris_config WHERE tenant_id=? AND environment=? AND kind=? AND"
                + " config_key=? AND status='active'",
            Identity.current().tenant(),
            Identity.current().environment(),
            kind,
            parts[0]);
    if (cfg == null) throw new Failure(422, "CONFIG_NOT_FOUND", "未找到已注册的 " + kind + "：" + parts[0]);
    ObjectNode v =
        parts.length == 2
            ? db.optional(
                "SELECT * FROM iris_config_version WHERE config_id=? AND version_key=? AND"
                    + " status='published'",
                cfg.path("id").asText(),
                parts[1])
            : db.optional(
                "SELECT * FROM iris_config_version WHERE id=? AND status='published'",
                cfg.path("published_version_id").asText());
    if (v == null) throw new Failure(422, "CONFIG_NOT_PUBLISHED", "配置尚未发布：" + reference);
    var doc = (ObjectNode) v.path("document").deepCopy();
    doc.put("_version_id", v.path("id").asText());
    doc.put("_config_key", cfg.path("config_key").asText());
    return doc;
  }

  private void checkDependencies(JsonNode skill, Map<String, String> versions) {
    for (var required : skill.path("required_tools")) {
      String ref = required.asText();
      String version = versions.get(ref.split("@", 2)[0]);
      if (version == null
          || ref.contains("@")
              && !version.equals(published("tool", ref).path("_version_id").asText()))
        throw new Failure(422, "SKILL_TOOL_DEPENDENCY", "Agent 未启用 Skill 所需工具版本：" + ref);
    }
  }

  public ObjectNode snapshot(String agent) {
    return resolveSnapshot(published("agent", agent));
  }

  private ArrayNode warnings(JsonNode agent, JsonNode model) {
    var report =
        db.one(
                "SELECT capability_report_json FROM iris_config_version WHERE id=?",
                model.path("_version_id").asText())
            .path("capability_report");
    return ModelChecks.warnings(agent, model, report);
  }

  public ObjectNode previewAgent(ObjectNode document, String input, JsonNode context) {
    validateDocument("agent", document);
    var snapshot = resolveSnapshot(document.deepCopy());
    snapshot.set("warnings", warnings(document, snapshot.path("model")));
    snapshot.set("request_preview", new RequestComposer().preview(snapshot, input, context));
    if (ReplyGuardrail.enabled(snapshot)) {
      var request =
          ReplyGuardrail.request(
              snapshot,
              Json.obj("reply", "待审查的示例回复"),
              Json.arr(),
              snapshot.path("effective").path("budget"));
      var previewConfig = snapshot.deepCopy();
      previewConfig.set("model", snapshot.path("guard_model"));
      ObjectNode guardPreview =
          new RequestComposer()
              .explain(
                  previewConfig,
                  request.messages(),
                  request.tools(),
                  snapshot.path("effective").path("budget"));
      guardPreview.put("stage", "guardrail");
      guardPreview.withObject("parameters").put("stream", false).remove("stream_options");
      guardPreview
          .withObject("sources")
          .put(
              "model_selection",
              document.path("guardrail").hasNonNull("model")
                  ? "agent.guardrail.model"
                  : document.hasNonNull("model") ? "agent.model" : "workspace.default_model");
      guardPreview.withObject("sources").put("output_format", "guardrail_decision");
      snapshot.set("guardrail_preview", guardPreview);
    }
    return snapshot;
  }

  public ObjectNode effectiveSettings(JsonNode snapshot) {
    return snapshot.path("effective").isObject()
        ? (ObjectNode) snapshot.path("effective").deepCopy()
        : RuntimeSettings.resolve(published("workspace", "default"), snapshot.path("agent"));
  }

  private ObjectNode chatModel(JsonNode agent, JsonNode workspace) {
    String key = Json.text(agent, "model", workspace.path("default_model").asText());
    if (key.isBlank()) throw new Failure(422, "MODEL_REQUIRED", "请为 Agent 选择已发布的对话模型，或先设置工作空间默认模型");
    return published("model", key);
  }

  private ObjectNode resolveSnapshot(ObjectNode document) {
    ObjectNode profile = document.deepCopy(),
        workspace = published("workspace", "default"),
        model = chatModel(profile, workspace);
    if (!isChat(model)) throw new Failure(422, "UNSUPPORTED_MODEL_CAPABILITY", "对话模型必须选择 Chat 模型");
    ReplyGuardrail.validate(profile);
    PromptTemplates.validateAgent(profile);
    // Resolve inherited text once, before freezing a session. An explicit empty string opts out.
    var defaults = template("workspace");
    for (String key : List.of("runtime_instructions", "tool_descriptions")) {
      var target = workspace.withObject(key);
      defaults
          .path(key)
          .fields()
          .forEachRemaining(
              e -> {
                if (key.equals("runtime_instructions")
                    || Set.of("read_memory", "update_task", "write_memory_advanced")
                        .contains(e.getKey())) target.putIfAbsent(e.getKey(), e.getValue());
              });
    }
    OutputContract.validateConfiguration(profile);
    if (profile.path("output_format").asText("text").equals("json"))
      model.set("response_format", Json.obj("type", "json_object"));
    ArrayNode tools = Json.arr(), skills = Json.arr();
    profile
        .path("tools")
        .forEach(
            r -> {
              var tool = published("tool", r.asText());

              if (Set.of("search_knowledge", "read_knowledge").contains(tool.path("name").asText())
                  || Set.of("search_knowledge", "read_knowledge")
                      .contains(tool.path("handler").asText()))
                throw new Failure(422, "DUPLICATE_TOOL_NAME", "知识工具名称已保留");
              ToolContract.validate(tool);
              tools.add(tool);
            });

    var knowledgeIds = knowledgeBindings(profile);
    if (!knowledgeIds.isEmpty()) {
      StringBuilder catalog = new StringBuilder();
      for (String id : knowledgeIds) {
        var kb =
            db.one(
                "SELECT name,description FROM iris_knowledge_base WHERE id=? AND tenant_id=? AND"
                    + " environment=?",
                id,
                Identity.current().tenant(),
                Identity.current().environment());
        catalog
            .append(kb.path("name").asText())
            .append(": ")
            .append(kb.path("description").asText())
            .append("\n");
      }
      var descriptions = new HashMap<String, String>();
      for (String name : List.of("search_knowledge", "read_knowledge"))
        descriptions.put(name, PromptTemplates.tool(workspace, name, Json.arr()));
      tools.addAll(
          dev.iris.knowledge.KnowledgeTools.descriptors(
              knowledgeIds, catalog.toString(), descriptions));
    }
    var versions = new HashMap<String, String>();
    for (var tool : tools)
      versions.put(
          tool.path("_config_key").asText(tool.path("name").asText()),
          tool.path("_version_id").asText());
    for (var ref : profile.path("skills")) {
      var skill = published("skill", ref.asText());
      checkDependencies(skill, versions);
      skill.remove("tests");
      skills.add(skill);
    }
    var names = new HashSet<String>();
    for (var tool : tools)
      if (!names.add(tool.path("name").asText())
          || Set.of(
                  "respond",
                  "write_memory",
                  "read_memory",
                  "update_task",
                  "activate_skill",
                  "read_skill_resource",
                  "read_session_history",
                  "read_run_result",
                  "read_tool_result")
              .contains(tool.path("name").asText()))
        throw new Failure(422, "DUPLICATE_TOOL_NAME", "工具名重复或与内置能力冲突");
    ArrayNode policies = Json.arr();
    profile.path("policies").forEach(r -> policies.add(published("policy", r.asText())));
    JsonNode resultSchema =
        profile.hasNonNull("output_schema")
            ? profile.path("output_schema")
            : Json.obj("type", new String[] {"object", "array"});
    ObjectNode snapshot =
        Json.obj(
            "agent",
            profile,
            "model",
            model,
            "tools",
            tools,
            "skills",
            skills,
            "policies",
            policies,
            "output_schema",
            resultSchema);
    if (profile.path("guardrail").path("enabled").asBoolean()) {
      ObjectNode guardModel =
          profile.path("guardrail").hasNonNull("model")
              ? published("model", profile.path("guardrail").path("model").asText())
              : model.deepCopy();
      guardModel.remove("response_format");
      snapshot.set("guard_model", guardModel);
    }
    snapshot.set("workspace", workspace);
    snapshot.set("effective", RuntimeSettings.resolve(workspace, profile));
    if (profile.hasNonNull("asr_model") && !profile.path("asr_model").asText().isBlank()) {
      var asr = published("model", profile.path("asr_model").asText());
      if (!isAsr(asr)) throw new Failure(422, "UNSUPPORTED_MODEL_CAPABILITY", "语音转写必须选择 ASR 模型");
      snapshot.set("asr", asr);
    }
    return snapshot;
  }

  public void validateDocument(String kind, JsonNode d) {
    rejectSecrets(d);
    switch (kind) {
      case "model" -> {
        String provider = Json.required(d, "provider");
        if (!Set.of(
                "deepseek",
                "openai-compatible",
                "openai-compatible-asr",
                "openai-compatible-embedding",
                "openai-compatible-rerank",
                "mock",
                "mock-asr",
                "deepseek-asr")
            .contains(provider)) throw new Failure(422, "UNSUPPORTED_PROVIDER", "不支持的模型适配器");
        if (d.has("timeout_seconds")
            && (!d.path("timeout_seconds").isIntegralNumber()
                || d.path("timeout_seconds").asInt() < 5
                || d.path("timeout_seconds").asInt() > 90))
          throw new Failure(422, "INVALID_MODEL_CONFIG", "timeout_seconds 范围为 5–90 秒");
        if (Set.of("openai-compatible-embedding", "openai-compatible-rerank").contains(provider))
          dev.iris.modeladapters.RetrievalModels.validate(d);
        if (Set.of("deepseek", "openai-compatible", "openai-compatible-asr").contains(provider))
          dev.iris.modeladapters.ModelClients.validate(d);
        if (provider.equals("deepseek") || provider.equals("deepseek-asr")) {
          if (provider.equals("deepseek")) {
            Json.required(d, "model_id");
            if (!Set.of("enabled", "disabled").contains(Json.text(d, "thinking", "disabled")))
              throw new Failure(422, "INVALID_MODEL_CONFIG", "thinking 为 enabled 或 disabled");
          }
          Json.required(d, "secret_ref");
          String base = Json.text(d, "base_url", "https://api.deepseek.com");
          if (!Set.of("https://api.deepseek.com", "https://api.deepseek.com/v1").contains(base))
            throw new Failure(422, "MODEL_ENDPOINT_DENIED", "仅允许 DeepSeek 官方端点");
        }
      }
      case "tool" -> {
        ToolContract.validate(d);
        String name = Json.required(d, "name");
        if (Set.of("search_knowledge", "read_knowledge").contains(name)
            || Set.of("search_knowledge", "read_knowledge").contains(d.path("handler").asText()))
          throw new Failure(422, "DUPLICATE_TOOL_NAME", "知识工具由知识库绑定自动生成");
        if (!name.matches("[A-Za-z_][A-Za-z0-9_]{0,63}"))
          throw new Failure(422, "INVALID_TOOL_NAME", "工具名必须为英文、数字或下划线");
        Json.required(d, "description");
        if (!d.path("input_schema").isObject())
          throw new Failure(422, "INVALID_SCHEMA", "工具 input_schema 必填");
        Schemas.errors(d.path("input_schema"), Json.obj());
        if (!Set.of("java", "http", "caller").contains(d.path("execution_mode").asText()))
          throw new Failure(422, "INVALID_EXECUTOR", "执行方式为 java、http 或 caller");
        if (d.path("execution_mode").asText().equals("java"))
          javaTools.get(Json.required(d, "handler"));
        if (d.path("execution_mode").asText().equals("http")
            && !Json.required(d, "url").startsWith("https://"))
          throw new Failure(422, "TOOL_URL_DENIED", "HTTP 工具使用已注册 HTTPS 地址");
        if (d.path("execution_mode").asText().equals("http")) {
          java.net.URI uri;
          try {
            uri = java.net.URI.create(d.path("url").asText());
          } catch (IllegalArgumentException malformed) {
            throw new Failure(422, "TOOL_URL_DENIED", "工具地址需要有效的 HTTPS URL");
          }
          if (uri.getHost() == null || uri.getUserInfo() != null || uri.getFragment() != null)
            throw new Failure(422, "TOOL_URL_DENIED", "工具地址需要有效的 HTTPS 主机");
          if (!Set.of("GET", "POST").contains(d.path("method").asText("POST")))
            throw new Failure(422, "TOOL_METHOD_DENIED", "HTTP 工具只支持 GET 或 POST");
          if (d.has("timeout_ms")
              && (d.path("timeout_ms").asInt() < 1 || d.path("timeout_ms").asInt() > 30000))
            throw new Failure(422, "TOOL_TIMEOUT_INVALID", "工具超时范围为 1–30000 毫秒");
        }
        if (d.has("output_schema")) Schemas.errors(d.path("output_schema"), Json.obj());
        if (!Set.of("read", "write").contains(d.path("effect").asText()))
          throw new Failure(422, "INVALID_EFFECT", "effect 必须为 read 或 write");
      }
      case "skill" -> {
        new SkillLoader().validate(d);
        TaskGuidance.validate(d);
        d.path("tests").fieldNames().forEachRemaining(name -> TrialReport.skillCase(d, name));
      }
      case "workspace" -> {
        RuntimeSettings.validate(d);
        PromptTemplates.validate(d);
        if (d.has("runtime_instructions")) {
          var instructions = d.path("runtime_instructions");
          var allowed = template("workspace").path("runtime_instructions");
          if (!instructions.isObject()) throw new Failure(422, "INVALID_PROMPT", "运行提示需要对象");
          instructions
              .fields()
              .forEachRemaining(
                  e -> {
                    if (!allowed.has(e.getKey())
                        || !e.getValue().isTextual()
                        || e.getValue().asText().length() > 40000)
                      throw new Failure(422, "INVALID_PROMPT", "运行提示名称或内容无效：" + e.getKey());
                  });
        }
        if (!d.has("default_model")
            && list("agent").stream()
                .anyMatch(
                    row ->
                        row.hasNonNull("published_document")
                            && !row.path("published_document").hasNonNull("model")))
          throw new Failure(422, "MODEL_REQUIRED", "已有 Agent 继承默认模型，请先为其指定对话模型");
        if (d.has("default_model") && !isChat(published("model", d.path("default_model").asText())))
          throw new Failure(422, "UNSUPPORTED_MODEL_CAPABILITY", "默认模型需要 Chat 模型");
      }
      case "agent" -> {
        knowledgeBindings(d);
        ReplyGuardrail.validate(d);
        PromptTemplates.validateAgent(d);
        if (d.has("instructions")
            && (!d.path("instructions").isTextual()
                || d.path("instructions").asText().length() > 40000))
          throw new Failure(422, "INVALID_INSTRUCTIONS", "Agent 指令必须为不超过 40000 字符的文本");
        var workspace = published("workspace", "default");
        var m = chatModel(d, workspace);
        if (!isChat(m))
          throw new Failure(
              422,
              "UNSUPPORTED_MODEL_CAPABILITY",
              "Agent 决策必须选择 Chat 模型，ASR、Embedding 和 rerank 使用独立配置");
        Set<String> toolNames = new HashSet<>();
        var toolKeys = new HashMap<String, String>();
        for (var ref : d.path("tools")) {
          var tool = published("tool", ref.asText());
          ToolContract.validate(tool);

          toolKeys.put(ref.asText().split("@", 2)[0], tool.path("_version_id").asText());
          if ((Set.of("search_knowledge", "read_knowledge").contains(tool.path("name").asText()))
              || !toolNames.add(tool.path("name").asText())
              || Set.of(
                      "respond",
                      "write_memory",
                      "read_memory",
                      "update_task",
                      "activate_skill",
                      "read_skill_resource",
                      "read_session_history",
                      "read_run_result",
                      "read_tool_result")
                  .contains(tool.path("name").asText()))
            throw new Failure(422, "DUPLICATE_TOOL_NAME", "工具名重复或与内置能力冲突");
        }
        if (!d.path("knowledge_bases").isEmpty())
          for (String name : List.of("search_knowledge", "read_knowledge"))
            if (toolKeys.put(name, "") != null)
              throw new Failure(422, "DUPLICATE_TOOL_KEY", "工具标识与知识库能力冲突：" + name);
        for (var ref : d.path("skills")) {
          var skill = published("skill", ref.asText());
          checkDependencies(skill, toolKeys);
        }
        for (var ref : d.path("policies")) published("policy", ref.asText());
        if (d.hasNonNull("asr_model") && !d.path("asr_model").asText().isBlank()) {
          var asr = published("model", d.path("asr_model").asText());
          if (!isAsr(asr)) throw new Failure(422, "UNSUPPORTED_MODEL_CAPABILITY", "转写配置需要 ASR 模型");
        }
        if (d.hasNonNull("output_schema")) {
          if (!d.path("output_schema").isObject())
            throw new Failure(422, "INVALID_OUTPUT_CONFIG", "output_schema 必须是内嵌 JSON Schema 对象");
          Schemas.errors(d.path("output_schema"), Json.obj());
        }
        OutputContract.validateConfiguration(d);
        if (d.path("output_format").asText("text").equals("json")
            && Set.of("deepseek", "openai-compatible").contains(m.path("provider").asText())
            && !m.path("json_mode").asText().equals("prompt")
            && !workspace
                .path("json_output_instructions")
                .asText("")
                .toLowerCase(java.util.Locale.ROOT)
                .contains("json"))
          throw new Failure(422, "JSON_INSTRUCTIONS_REQUIRED", "JSON 模式需要平台设置中的可管理格式说明，包含 json 字样");
        if (d.has("builtin_tools") && !d.path("builtin_tools").isArray())
          throw new Failure(422, "INVALID_TOOLS", "builtin_tools 必须为数组");
        for (var tool : d.path("builtin_tools"))
          if (!Set.of(
                  "respond",
                  "write_memory",
                  "read_memory",
                  "update_task",
                  "read_session_history",
                  "read_run_result",
                  "read_tool_result")
              .contains(tool.asText()))
            throw new Failure(422, "INVALID_TOOLS", "未知平台工具：" + tool.asText());
        if (d.path("guardrail").path("enabled").asBoolean()) {
          if (!d.path("guardrail").path("instructions").isTextual()
              || d.path("guardrail").path("instructions").asText().isBlank()
              || d.path("guardrail").path("instructions").asText().length() > 40000)
            throw new Failure(422, "INVALID_GUARDRAIL", "护栏提示词必须为文本且不超过40000字符");
          if (d.path("guardrail").hasNonNull("model")
              && !isChat(published("model", d.path("guardrail").path("model").asText())))
            throw new Failure(422, "INVALID_GUARDRAIL", "护栏需要 Chat 模型");
        }
        RuntimeSettings.resolve(workspace, d);
      }
      case "policy" -> {
        Json.required(d, "tool");
        if (!d.path("condition").isObject())
          throw new Failure(422, "INVALID_POLICY", "condition 必须为受限条件对象");
        validateCondition(d.path("condition"));
      }
      default -> throw new Failure(422, "INVALID_CONFIG_KIND", "未知配置种类");
    }
  }

  private List<String> knowledgeBindings(JsonNode agent) {
    var value = agent.path("knowledge_bases");
    if (value.isMissingNode()) return List.of();
    if (!value.isArray() || value.size() > 20)
      throw new Failure(422, "INVALID_KNOWLEDGE", "knowledge_bases需要不超过20项的知识库ID数组");
    var ids = new LinkedHashSet<String>();
    for (var id : value) {
      if (!id.isTextual() || !id.asText().matches("kb_[a-f0-9]{32}") || !ids.add(id.asText()))
        throw new Failure(422, "INVALID_KNOWLEDGE", "知识库ID无效或重复");
      db.one(
          "SELECT id FROM iris_knowledge_base WHERE id=? AND tenant_id=? AND environment=?",
          id.asText(),
          Identity.current().tenant(),
          Identity.current().environment());
    }
    return List.copyOf(ids);
  }

  private void validateCondition(JsonNode n) {
    if (n.has("all") || n.has("any")) {
      JsonNode a = n.has("all") ? n.get("all") : n.get("any");
      if (!a.isArray() || a.isEmpty()) throw new Failure(422, "INVALID_POLICY", "all/any 必须为非空数组");
      a.forEach(this::validateCondition);
    } else if (!n.path("path").isTextual() || !(n.has("equals") || n.has("exists")))
      throw new Failure(422, "INVALID_POLICY", "条件需要 path 与 exists/equals");
  }

  private void rejectSecrets(JsonNode n) {
    if (n.isObject())
      n.fields()
          .forEachRemaining(
              e -> {
                if (e.getKey().equals("secret_ref")
                    && Set.of(
                            "admin-password",
                            "iris-api-key",
                            "encryption-key",
                            "oidc-client-secret")
                        .contains(e.getValue().asText())) throw Identity.denied();
                if (Set.of("api_key", "password", "authorization", "access_token", "secret")
                    .contains(e.getKey().toLowerCase()))
                  throw new Failure(
                      422, "INLINE_SECRET_DENIED", "凭据不能写入配置 JSON。模型密钥请在表单的 API Key 栏填写");
                rejectSecrets(e.getValue());
              });
    else if (n.isArray()) n.forEach(this::rejectSecrets);
  }
}
