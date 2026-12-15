package dev.iris.server;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import dev.iris.api.*;
import dev.iris.identity.*;
import dev.iris.modeladapters.*;
import dev.iris.spi.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.util.*;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/admin/v1")
public class AdminController {
  private final AuthService auth;
  private final ConfigService configs;
  private final RunService runs;
  private final MediaService media;
  private final PublicController api;
  private final Secrets secrets;
  private final RetrievalModels retrieval;

  public AdminController(
      RetrievalModels retrieval,
      AuthService auth,
      ConfigService configs,
      RunService runs,
      MediaService media,
      PublicController api,
      Secrets secrets) {
    this.retrieval = retrieval;
    this.auth = auth;
    this.configs = configs;
    this.runs = runs;
    this.media = media;
    this.api = api;
    this.secrets = secrets;
  }

  @PostMapping("/auth/login")
  ObjectNode login(@RequestBody JsonNode body, HttpServletRequest req, HttpServletResponse res) {
    return auth.login(body, req, res);
  }

  @GetMapping("/auth/oidc/options")
  ObjectNode oidcOptions() {
    return Json.obj("enabled", false, "multi", false);
  }

  @GetMapping("/auth/session")
  ObjectNode session(HttpServletRequest req) {
    var s = auth.session(req);
    return auth.directory.view(Identity.current()).put("csrf_token", s.path("csrf").asText());
  }

  @PostMapping("/auth/logout")
  ObjectNode logout(HttpServletRequest req, HttpServletResponse res) {
    auth.logout(req, res);
    return Json.obj("logged_out", true);
  }

  @GetMapping("/overview")
  ObjectNode overview() {
    var id = Identity.current();
    var t = id.tenant();
    var e = id.environment();
    String live =
        " FROM iris_run r JOIN iris_session s ON s.id=r.session_id WHERE s.tenant_id=? AND"
            + " s.environment=?";
    String actions =
        " FROM iris_action a JOIN iris_session s ON s.id=a.session_id WHERE s.tenant_id=? AND"
            + " s.environment=? AND a.status IN ('requested','executing','unknown')";
    String config = " FROM iris_config WHERE tenant_id=? AND environment=? AND status='active'";
    return Json.obj(
        "sessions",
            runs.db.count(
                "SELECT COUNT(*) FROM iris_session WHERE tenant_id=? AND environment=?", t, e),
        "runs", runs.db.count("SELECT COUNT(*)" + live, t, e),
        "active_runs",
            runs.db.count(
                "SELECT COUNT(*)" + live + " AND r.status IN ('queued','running','needs_action')",
                t,
                e),
        "model_calls",
            runs.db.count(
                "SELECT COUNT(*) FROM iris_model_call m JOIN iris_run r ON m.run_id=r.id JOIN"
                    + " iris_session s ON s.id=r.session_id WHERE s.tenant_id=? AND"
                    + " s.environment=?",
                t,
                e),
        "configs", runs.db.count("SELECT COUNT(*)" + config, t, e),
        "pending_actions", runs.db.count("SELECT COUNT(*)" + actions, t, e),
        "run_statuses",
            runs.db.rows("SELECT r.status,COUNT(*) AS count" + live + " GROUP BY r.status", t, e),
        "config_statuses",
            runs.db.rows(
                "SELECT kind,COUNT(*) AS total,SUM(published_version_id IS NOT NULL) AS published"
                    + config
                    + " GROUP BY kind",
                t,
                e),
        "attention",
            runs.db.rows(
                "SELECT a.id,a.run_id,a.tool_id,a.status,s.agent_key"
                    + actions
                    + " ORDER BY a.created_at DESC LIMIT 8",
                t,
                e),
        "recent_runs",
            runs.db.rows(
                "SELECT"
                    + " r.id,r.session_id,r.status,r.mode,r.model_calls,r.tool_calls,r.created_at,s.agent_key"
                    + live
                    + " ORDER BY r.created_at DESC,r.id DESC LIMIT 12",
                t,
                e));
  }

  @GetMapping("/tool-executors")
  ObjectNode toolExecutors() {
    return Json.obj("items", configs.javaExecutors());
  }

  @GetMapping("/config-templates/{kind}")
  ObjectNode configTemplate(@PathVariable String kind) {
    return configs.template(kind);
  }

  @PostMapping("/config-previews/agent")
  ObjectNode previewAgent(@RequestBody JsonNode body) {
    if (!body.path("document").isObject() || body.toString().length() > 200000)
      throw new Failure(400, "INVALID_CONFIG", "预览需要 Agent 配置对象");
    if (body.has("context") && !body.path("context").isObject())
      throw new Failure(400, "INVALID_CONTEXT", "补充 context 必须是对象");
    return configs.previewAgent(
        (ObjectNode) body.path("document"),
        body.path("input").asText("你好"),
        body.path("context").isObject() ? body.path("context") : Json.obj());
  }

  @PostMapping("/sessions/{id}/delivery-receipts")
  ObjectNode deliveryReceipt(
      @PathVariable String id,
      @RequestBody JsonNode body,
      @RequestHeader("Idempotency-Key") String idem) {
    var session = runs.db.one("SELECT app_id FROM iris_session WHERE id=?", id);
    return api.receipt(auth.console(session.path("app_id").asText()), id, body, idem);
  }

  @GetMapping("/configs")
  ObjectNode configs(@RequestParam(required = false) String kind) {
    return Json.obj("items", configs.list(kind));
  }

  @PostMapping("/configs")
  ObjectNode create(
      @RequestAttribute Access access,
      @RequestHeader("Idempotency-Key") String idem,
      @RequestBody JsonNode body) {
    return api.generic(access, "config-create", idem, body, () -> configs.create(body));
  }

  @GetMapping("/configs/{id}")
  ObjectNode config(@PathVariable String id) {
    return configs.get(id);
  }

  @PatchMapping("/configs/{id}")
  ObjectNode configStatus(@PathVariable String id, @RequestBody JsonNode body) {
    return api.mutate(
        "configStatus",
        body,
        () -> {
          return runs.db.tx(
              () -> {
                var cfg = runs.db.one("SELECT * FROM iris_config WHERE id=? FOR UPDATE", id);
                if (cfg.path("version").asLong() != body.path("expected_version").asLong(-1))
                  throw new Failure(409, "VERSION_CONFLICT", "配置已变化，请刷新");
                String status = Json.text(body, "status", cfg.path("status").asText());
                if (!Set.of("active", "inactive").contains(status))
                  throw new Failure(400, "INVALID_CONFIG_STATUS", "状态应为 active 或 inactive");
                if (cfg.path("kind").asText().equals("workspace") && !status.equals("active"))
                  throw new Failure(422, "WORKSPACE_REQUIRED", "平台默认设置不能停用，请发布新版本修改");
                if (status.equals("inactive")) RemovalGuard.dependencies(runs.db, cfg, null, true);
                runs.db.update(
                    "UPDATE iris_config SET status=?,version=version+1,updated_at=UTC_TIMESTAMP(3)"
                        + " WHERE id=?",
                    status,
                    id);
                return configs.get(id);
              });
        });
  }

  @PostMapping("/configs/{id}/versions")
  ObjectNode draft(
      @RequestAttribute Access access,
      @PathVariable String id,
      @RequestHeader("Idempotency-Key") String idem,
      @RequestBody JsonNode body) {
    return api.generic(access, "draft:" + id, idem, body, () -> configs.draft(id, body));
  }

  @PatchMapping("/configs/{id}/versions/{vid}")
  ObjectNode edit(@PathVariable String id, @PathVariable String vid, @RequestBody JsonNode body) {
    return api.mutate(
        "edit",
        body,
        () -> {
          return configs.editDraft(id, vid, body);
        });
  }

  @PostMapping("/configs/{id}/versions/{vid}/validate")
  ObjectNode validate(@PathVariable String id, @PathVariable String vid) {
    return configs.validate(id, vid);
  }

  @PostMapping("/configs/{id}/versions/{vid}/publish")
  ObjectNode publish(
      @PathVariable String id, @PathVariable String vid, @RequestBody JsonNode body) {
    return api.mutate(
        "publish",
        body,
        () -> {
          return configs.publish(id, vid, body);
        });
  }

  @PostMapping("/configs/{id}/versions/{vid}/capabilities")
  ObjectNode capabilities(
      @PathVariable String id, @PathVariable String vid, @RequestBody JsonNode body) {
    var v = configs.version(id, vid);
    ObjectNode model = (ObjectNode) v.path("document");
    if (!configs.get(id).path("kind").asText().equals("model")
        || !RetrievalModels.type(model).equals("chat"))
      throw new Failure(422, "INVALID_PROBE", "请使用对话模型");
    configs.validateDocument("model", model);
    String name = Json.required(body, "check");
    var result =
        new ModelChecks(runs.db, ModelClients.chat(model, secrets), model)
            .run(name, body.path("length").asInt(8192));
    return runs.db.tx(
        () -> {
          var row =
              runs.db.one(
                  "SELECT digest,capability_report_json FROM iris_config_version WHERE id=? FOR"
                      + " UPDATE",
                  v.path("id").asText());
          if (!row.path("digest").equals(v.path("digest")))
            throw new Failure(409, "VERSION_CONFLICT", "检测期间配置已变更，请重新检测");
          ObjectNode report =
              row.path("capability_report").isObject()
                  ? (ObjectNode) row.path("capability_report")
                  : Json.obj();
          for (var key : ModelChecks.CHECKS)
            if (!report.has(key)) report.set(key, Json.obj("status", "untested"));
          report.set(name, result);
          runs.db.update(
              "UPDATE iris_config_version SET capability_report_json=? WHERE id=?",
              report.toString(),
              v.path("id").asText());
          return report;
        });
  }

  @PostMapping("/configs/{id}/versions/{vid}/simulate")
  ObjectNode simulateTool(
      @PathVariable String id, @PathVariable String vid, @RequestBody JsonNode body) {
    if (!configs.get(id).path("kind").asText().equals("tool"))
      throw new Failure(422, "INVALID_TOOL", "仅工具支持独立模拟");
    var tool = configs.version(id, vid).path("document");
    configs.validateDocument("tool", tool);
    return ToolSimulation.debug(tool, body);
  }

  @PostMapping("/configs/{id}/versions/{vid}/probe")
  ObjectNode probe(@PathVariable String id, @PathVariable String vid) {
    var cfg = configs.get(id);
    if (!cfg.path("kind").asText().equals("model"))
      throw new Failure(422, "PROBE_READ_ONLY", "连接探测仅适用于模型，不执行写工具");
    ObjectNode model = (ObjectNode) configs.version(id, vid).path("document").deepCopy();
    configs.validateDocument("model", model);
    if (model.path("provider").asText().contains("asr"))
      return Json.obj(
          "connected",
          true,
          "capabilities",
          Json.obj("asr", true, "streaming", false),
          "message",
          "ASR 配置有效；上传音频后可验证转写");
    if (RetrievalModels.type(model).equals("embedding")) {
      var vectors = retrieval.embed(model, List.of("连接测试"), false);
      return Json.obj(
          "connected",
          true,
          "dimensions",
          vectors.getFirst().size(),
          "capabilities",
          Json.obj("embedding", true));
    }
    if (RetrievalModels.type(model).equals("rerank")) {
      var scores = retrieval.rerank(model, "连接测试", List.of("连接测试", "无关文档"));
      return Json.obj(
          "connected", true, "scores", scores, "capabilities", Json.obj("rerank", true));
    }
    ModelClient client = ModelClients.chat(model, secrets);
    var response =
        ModelQuota.probe(
            runs.db,
            client,
            new ModelClient.Request(
                model,
                Json.arr()
                    .add(
                        Json.obj(
                            "role",
                            "user",
                            "content",
                            configs
                                .published("workspace", "default")
                                .path("probe_prompt")
                                .asText(""))),
                Json.arr(),
                1024));
    return Json.obj(
        "connected",
        true,
        "reply",
        response.message().path("content"),
        "usage",
        response.usage(),
        "duration_ms",
        response.durationMs());
  }

  @PostMapping("/configs/imports")
  ObjectNode imports(@RequestBody JsonNode body) {
    return api.mutate(
        "imports",
        body,
        () -> {
          JsonNode importBody = body;
          if (importBody.hasNonNull("bundle_ref")) {
            var bundle =
                new dev.iris.skills.SkillBundleImporter()
                    .read(
                        media.skillBundle(
                            auth.console(null), Json.required(importBody, "bundle_ref")));
            importBody =
                Json.obj(
                    "configs",
                    Json.arr()
                        .add(
                            Json.obj(
                                "kind",
                                "skill",
                                "config_key",
                                bundle.name(),
                                "name",
                                bundle.name(),
                                "version_key",
                                bundle.version(),
                                "document",
                                bundle.document())));
          }
          if (!importBody.path("configs").isArray())
            throw new Failure(400, "INVALID_IMPORT", "需要 configs 数组");
          JsonNode importedBody = importBody;
          return runs.db.tx(
              () -> {
                ArrayNode imported = Json.arr();
                for (var item : importedBody.path("configs")) {
                  var cfg = configs.create(item);
                  var v =
                      configs.draft(
                          cfg.path("id").asText(),
                          Json.obj(
                              "version_key",
                              Json.text(item, "version_key", "1.0.0"),
                              "document",
                              item.path("document")));
                  imported.add(
                      Json.obj(
                          "config_id",
                          cfg.path("id"),
                          "version_id",
                          v.path("id"),
                          "validation",
                          configs.validate(cfg.path("id").asText(), v.path("id").asText())));
                }
                return Json.obj("items", imported);
              });
        });
  }

  @GetMapping("/apps")
  ObjectNode apps() {
    return Json.obj(
        "items",
        runs.db.rows(
            "SELECT * FROM iris_client_app WHERE tenant_id=? AND environment=? ORDER BY"
                + " created_at,id",
            Identity.current().tenant(),
            Identity.current().environment()));
  }

  @PostMapping("/apps")
  ObjectNode app(
      @RequestAttribute Access access,
      @RequestHeader("Idempotency-Key") String idem,
      @RequestBody JsonNode body) {
    return api.generic(
        access,
        "app-create",
        idem,
        body,
        () -> {
          validateAppAgents(body);
          return auth.createApp(body);
        });
  }

  private void validateAppAgents(JsonNode body) {
    var allowed = body.path("allowed_agents");
    if (!allowed.isArray()
        || (body.hasNonNull("default_agent") && !body.path("default_agent").isTextual()))
      throw new Failure(400, "INVALID_APP", "请检查默认 Agent 和可调用的 Agent 格式");
    var refs = new HashSet<String>();
    for (var item : allowed) {
      if (!item.isTextual() || item.asText().isBlank())
        throw new Failure(400, "INVALID_APP", "Agent 标识必须是非空字符串");
      refs.add(item.asText());
    }
    var selected = Json.text(body, "default_agent", "");
    boolean all = refs.remove("*");
    if (!selected.isEmpty()) {
      if (selected.equals("*") || (!all && !refs.contains(selected)))
        throw new Failure(422, "DEFAULT_AGENT_DENIED", "默认 Agent 必须在可调用范围内");
      refs.add(selected);
    }
    for (var ref : refs) configs.published("agent", ref);
  }

  @PatchMapping("/apps/{id}")
  ObjectNode appEdit(@PathVariable String id, @RequestBody JsonNode body) {
    return api.mutate(
        "appEdit",
        body,
        () -> {
          return runs.db.tx(
              () -> {
                var old = runs.db.one("SELECT * FROM iris_client_app WHERE id=? FOR UPDATE", id);
                if (body.path("expected_version").asLong(-1) != old.path("version").asLong())
                  throw new Failure(409, "VERSION_CONFLICT", "应用配置已变化");
                var status = Json.text(body, "status", old.path("status").asText());
                if (!Set.of("active", "inactive").contains(status))
                  throw new Failure(422, "INVALID_APP", "无效的应用状态");
                if (status.equals("inactive") && id.equals(Identity.current().consoleApp()))
                  RemovalGuard.system("控制台应用");
                if (status.equals("inactive")
                    && old.path("status").asText().equals("active")
                    && (runs.db.count(
                                "SELECT COUNT(*) FROM iris_run r JOIN iris_session s ON"
                                    + " r.session_id=s.id WHERE s.app_id=? AND r.status IN"
                                    + " ('queued','running','needs_action')",
                                id)
                            > 0
                        || runs.db.count(
                                "SELECT COUNT(*) FROM iris_model_task WHERE app_id=? AND status IN"
                                    + " ('queued','running')",
                                id)
                            > 0)) throw RemovalGuard.used("应用仍有未完成的任务");
                if (!body.path("allowed_agents").isArray()
                    || !body.path("scopes").isArray()
                    || !body.path("quota").isObject())
                  throw new Failure(400, "INVALID_APP", "授权与配额格式无效");
                // A stale grant must never prevent revoking access to an existing application.
                if (status.equals("active")
                    || !old.path("allowed_agents").equals(body.path("allowed_agents"))
                    || !Json.text(old, "default_agent", "")
                        .equals(Json.text(body, "default_agent", ""))) validateAppAgents(body);
                runs.db.update(
                    "UPDATE iris_client_app SET"
                        + " name=?,status=?,default_agent=?,allowed_agents_json=?,scopes_json=?,quota_json=?,version=version+1,auth_version=auth_version+1"
                        + " WHERE id=?",
                    Json.required(body, "name"),
                    status,
                    Json.text(body, "default_agent", null),
                    body.path("allowed_agents").toString(),
                    body.path("scopes").toString(),
                    body.path("quota").toString(),
                    id);
                return runs.db.one("SELECT * FROM iris_client_app WHERE id=?", id);
              });
        });
  }

  @GetMapping("/apps/{id}/api-keys")
  ObjectNode keys(@PathVariable String id) {
    return Json.obj(
        "items",
        runs.db.rows(
            "SELECT"
                + " id,app_id,key_prefix,scopes_json,status,expires_at,revoked_at,rotated_from_id,last_used_at,created_at"
                + " FROM iris_api_key WHERE app_id=? ORDER BY created_at DESC,id",
            id));
  }

  @PostMapping("/apps/{id}/api-keys")
  ObjectNode issue(@PathVariable String id, @RequestBody JsonNode body) {
    return api.mutate(
        "issue",
        body,
        () -> {
          return auth.issueKey(id, body);
        });
  }

  @PostMapping("/api-keys/{id}/revoke")
  ObjectNode revoke(@PathVariable String id) {
    return api.mutate(
        "revoke",
        Json.obj(),
        () -> {
          runs.db.update(
              "UPDATE iris_api_key SET status='revoked',revoked_at=UTC_TIMESTAMP(3) WHERE id=?",
              id);
          return Json.obj("key_id", id, "status", "revoked");
        });
  }

  @PostMapping("/api-keys/{id}/rotate")
  ObjectNode rotate(@PathVariable String id) {
    return api.mutate(
        "rotate",
        Json.obj(),
        () -> {
          return runs.db.tx(
              () -> {
                var old = runs.db.one("SELECT * FROM iris_api_key WHERE id=? FOR UPDATE", id);
                var out =
                    auth.issueKey(
                        old.path("app_id").asText(), Json.obj("scopes", old.path("scopes")));
                runs.db.update(
                    "UPDATE iris_api_key SET rotated_from_id=? WHERE id=?",
                    id,
                    out.path("key_id").asText());
                runs.db.update(
                    "UPDATE iris_api_key SET status='revoked',revoked_at=UTC_TIMESTAMP(3) WHERE"
                        + " id=?",
                    id);
                return out;
              });
        });
  }

  @PostMapping("/playground/runs")
  ResponseEntity<?> playground(
      @RequestBody JsonNode body, @RequestHeader("Idempotency-Key") String idem)
      throws InterruptedException {
    var access = auth.console(null);
    if (body.hasNonNull("session_id")) {
      var session =
          runs.db.one(
              "SELECT app_id FROM iris_session WHERE id=?", body.path("session_id").asText());
      access = auth.console(session.path("app_id").asText());
    }
    return api.waitResult(access, runs.playground(access, idem, body), 0);
  }

  @GetMapping(value = "/runs/{id}/stream", produces = "text/event-stream")
  org.springframework.web.servlet.mvc.method.annotation.SseEmitter stream(
      @PathVariable String id,
      @RequestHeader(value = "Last-Event-ID", required = false) String cursor,
      jakarta.servlet.http.HttpServletRequest request,
      HttpServletResponse response) {
    var r =
        runs.db.one(
            "SELECT s.app_id FROM iris_run r JOIN iris_session s ON s.id=r.session_id WHERE r.id=?",
            id);
    return api.stream(auth.stream(r.path("app_id").asText(), request), id, cursor, response);
  }

  @GetMapping("/runs/{id}")
  ObjectNode run(@PathVariable String id) {
    var raw =
        runs.db.one(
            "SELECT r.*,s.app_id,s.agent_key,s.working_state_json FROM iris_run r JOIN iris_session"
                + " s ON s.id=r.session_id WHERE r.id=?",
            id);
    raw.set("output", runs.result(auth.console(raw.path("app_id").asText()), id));
    var state = (ObjectNode) raw.path("working_state");
    state.set("facts", SessionFacts.visible(state.path("facts"), java.time.Instant.now()));
    for (var task : state.path("tasks")) {
      if (raw.at("/snapshot/config/skills").isArray())
        TaskGuidance.enrich(raw.at("/snapshot/config"), state, (ObjectNode) task);
    }
    raw.set(
        "actions",
        Json.MAPPER.valueToTree(
            runs.db.rows(
                "SELECT"
                    + " id,tool_id,provider_tool_call_id,arguments_json,execution_context_json,status,execution_mode,effect,result_json,error_json,version,created_at,approval_json,approval_expires_at"
                    + " FROM iris_action WHERE run_id=? ORDER BY created_at,id",
                id)));
    return raw;
  }

  @GetMapping("/runs")
  ObjectNode runs(@RequestParam(defaultValue = "30") int limit) {
    return Json.obj(
        "items",
        runs.db.rows(
            "SELECT"
                + " r.id,r.session_id,r.status,r.mode,r.model_calls,r.tool_calls,r.stop_reason,r.created_at,s.agent_key"
                + " FROM iris_run r JOIN iris_session s ON s.id=r.session_id WHERE s.tenant_id=?"
                + " AND s.environment=? ORDER BY r.created_at DESC,r.id DESC LIMIT ?",
            Identity.current().tenant(),
            Identity.current().environment(),
            Math.min(100, Math.max(1, limit))));
  }

  @GetMapping("/runs/{id}/rounds")
  ObjectNode rounds(@PathVariable String id) {
    return Json.obj(
        "items",
        runs.db.rows("SELECT * FROM iris_model_call WHERE run_id=? ORDER BY started_at,id", id));
  }

  @GetMapping("/runs/{id}/context")
  ObjectNode context(@PathVariable String id, @RequestParam(defaultValue = "1") int round) {
    return runs.db.one(
        "SELECT id,round_no,request_snapshot_json FROM iris_model_call WHERE run_id=? AND"
            + " round_no=?",
        id,
        round);
  }

  @GetMapping("/runs/{id}/events")
  ObjectNode events(@PathVariable String id, @RequestParam(defaultValue = "0") long cursor) {
    var items =
        runs.db.rows(
            "SELECT * FROM iris_session_event WHERE run_id=? AND event_seq>? ORDER BY event_seq"
                + " LIMIT 100",
            id,
            cursor);
    return Json.obj(
        "items",
        items,
        "next_cursor",
        items.isEmpty() ? cursor : items.getLast().path("event_seq").asLong());
  }

  @PostMapping("/runs/{id}/cancel")
  ObjectNode cancel(@PathVariable String id, @RequestHeader("Idempotency-Key") String idem) {
    var r =
        runs.db.one(
            "SELECT s.app_id FROM iris_run r JOIN iris_session s ON s.id=r.session_id WHERE r.id=?",
            id);
    return runs.cancel(auth.console(r.path("app_id").asText()), id, idem);
  }

  @PostMapping("/runs/{id}/actions/{aid}/simulate")
  ObjectNode simulate(
      @PathVariable String id, @PathVariable String aid, @RequestBody JsonNode body) {
    return api.mutate(
        "simulate",
        body,
        () -> {
          var run = run(id);
          if (!RunMode.TOOL_SIMULATION.value.equals(run.path("mode").asText())
              || !run.at("/principal/console_debug").asBoolean()
              || !Identity.current().consoleApp().equals(run.path("app_id").asText())
              || RunMode.session(run.at("/snapshot/config")) != RunMode.TOOL_SIMULATION)
            throw new Failure(403, "TOOL_SIMULATION_REQUIRED", "只有新建时选择模拟业务工具的工作台会话才能回填模拟结果");
          Access a = auth.console(run.path("app_id").asText());
          if (body.has("decision"))
            return runs.decision(
                a,
                id,
                aid,
                Json.id("simulation"),
                Json.obj(
                    "decision", body.path("decision"), "operator_id", Identity.current().actor()));
          var claim = runs.claim(a, id, aid, Json.id("claim"));
          String status = Json.text(body, "status", "succeeded");
          return runs.toolResults(
              a,
              id,
              Json.id("result"),
              Json.obj(
                  "results",
                  Json.arr()
                      .add(
                          Json.obj(
                              "action_id",
                              aid,
                              "execution_token",
                              claim.path("execution_token"),
                              "status",
                              status,
                              "output",
                              body.has("output") ? body.path("output") : Json.obj()))));
        });
  }

  @PostMapping("/actions/{id}/reconcile")
  ObjectNode reconcile(@PathVariable String id, @RequestBody JsonNode body) {
    return api.mutate(
        "reconcile",
        body,
        () -> {
          return runs.reconcile(auth.console(null), id, body);
        });
  }

  @PostMapping("/sessions")
  ObjectNode createSession(@RequestBody JsonNode body) {
    return api.mutate(
        "createSession",
        body,
        () -> {
          Access access = auth.console(Json.text(body, "app_id", null));
          String agent = Json.text(body, "agent", access.app().path("default_agent").asText());
          var snapshot = configs.snapshot(agent);
          String id = Json.id("sess");
          runs.db.update(
              "INSERT INTO"
                  + " iris_session(id,app_id,tenant_id,environment,agent_key,profile_version_id,config_snapshot_json,context_json,working_state_json,summary_json)"
                  + " VALUES(?,?,?,?,?,?,?,'{}','{\"facts\":{}}','{}')",
              id,
              access.appId(),
              access.tenantId(),
              access.environment(),
              agent,
              snapshot.path("agent").path("_version_id").asText(),
              snapshot.toString());
          return Json.obj("session_id", id, "status", "open", "inference_triggered", false);
        });
  }

  @GetMapping("/sessions")
  ObjectNode sessions(
      @RequestParam(defaultValue = "30") int limit,
      @RequestParam(defaultValue = "0") int cursor,
      @RequestParam(defaultValue = "") String q) {
    if (limit < 1 || limit > 100 || cursor < 0 || q.length() > 200)
      throw new Failure(400, "INVALID_QUERY", "每页 1–100 项，游标不能为负，搜索最长 200 字符");
    var args = new ArrayList<Object>();
    String filter = " WHERE s.tenant_id=? AND s.environment=?";
    args.add(Identity.current().tenant());
    args.add(Identity.current().environment());
    if (!q.isBlank()) {
      filter +=
          " AND (CONVERT(s.id USING utf8mb4) LIKE ? OR CONVERT(s.agent_key USING utf8mb4) LIKE ?"
              + " OR c.name LIKE ? OR EXISTS (SELECT 1 FROM iris_message m WHERE m.session_id=s.id"
              + " AND m.actor='user' AND m.parts_json LIKE ?))";
      for (int i = 0; i < 4; i++) args.add("%" + q.trim() + "%");
    }
    args.add(limit + 1);
    args.add(cursor);
    var items =
        runs.db.rows(
            "SELECT s.id,s.app_id,s.agent_key,s.status,s.version,s.created_at,s.updated_at,c.name"
                + " AS agent_name,"
                + " JSON_UNQUOTE(JSON_EXTRACT(s.config_snapshot_json,'$._playground_simulation'))"
                + " AS simulated_tools, (SELECT m.parts_json FROM iris_message m WHERE"
                + " m.session_id=s.id AND m.actor='user' ORDER BY m.message_seq LIMIT 1) AS"
                + " first_message_json, (SELECT r.status FROM iris_run r WHERE r.session_id=s.id"
                + " ORDER BY r.run_seq DESC LIMIT 1) AS last_run_status, "
                + HistoryRemoval.CONSOLE_RUNS
                + " AS console_runs FROM iris_session s LEFT JOIN iris_config_version"
                + " v ON v.id=s.profile_version_id LEFT JOIN iris_config c ON c.id=v.config_id"
                + filter
                + " ORDER BY s.updated_at DESC,s.id DESC LIMIT ? OFFSET ?",
            args.toArray());
    boolean more = items.size() > limit;
    if (more) items.removeLast();
    for (var item : items) {
      item.put(
          "console_session",
          Identity.current().consoleApp().equals(item.path("app_id").asText())
              && item.path("console_runs").asInt() == 1);
      item.remove("console_runs");
      JsonNode parts = item.remove("first_message");
      var title = new StringBuilder();
      if (parts != null && parts.isTextual()) title.append(parts.asText());
      else if (parts != null && parts.isArray())
        for (var part : parts) {
          if (part.path("type").asText().equals("text")) title.append(part.path("text").asText());
          else title.append("[").append(part.path("type").asText()).append("]");
        }
      String text = title.toString().replaceAll("\\s+", " ").trim();
      item.put(
          "title",
          text.isEmpty()
              ? "尚无消息"
              : text.substring(
                  0,
                  text.offsetByCodePoints(0, Math.min(text.codePointCount(0, text.length()), 80))));
    }
    return Json.obj("items", items, "next_cursor", cursor + items.size(), "has_more", more);
  }

  @GetMapping("/sessions/{id}")
  ObjectNode session(@PathVariable String id) {
    return runs.db.one("SELECT * FROM iris_session WHERE id=?", id);
  }

  @GetMapping("/sessions/{id}/messages")
  ObjectNode messages(@PathVariable String id, @RequestParam(defaultValue = "0") long cursor) {
    var items =
        runs.db.rows(
            "SELECT * FROM iris_message WHERE session_id=? AND message_seq>? ORDER BY message_seq"
                + " LIMIT 100",
            id,
            cursor);
    return Json.obj(
        "items",
        items,
        "next_cursor",
        items.isEmpty() ? cursor : items.getLast().path("message_seq").asLong());
  }

  @GetMapping("/sessions/{id}/runs")
  ObjectNode sessionRuns(@PathVariable String id) {
    return Json.obj(
        "items",
        runs.db.rows(
            "SELECT"
                + " id,session_id,run_seq,status,mode,model_calls,tool_calls,stop_reason,result_json,error_json,created_at,updated_at"
                + " FROM iris_run WHERE session_id=? ORDER BY run_seq",
            id));
  }

  @PostMapping("/sessions/{id}/messages")
  ObjectNode importMessages(@PathVariable String id, @RequestBody JsonNode body) {
    return api.mutate(
        "importMessages",
        body,
        () -> {
          if (!body.path("messages").isArray())
            throw new Failure(400, "INVALID_MESSAGES", "需要 messages 数组");
          return runs.db.tx(
              () -> {
                var s = runs.db.one("SELECT * FROM iris_session WHERE id=? FOR UPDATE", id);
                if (s.hasNonNull("active_run_id"))
                  throw new Failure(409, "RUN_IN_PROGRESS", "活动运行期间不能导入历史");
                int count = 0;
                for (var m : body.path("messages")) {
                  String actor = Json.text(m, "actor", "user");
                  if (!Set.of("user", "human_agent", "assistant").contains(actor)
                      || !m.has("content")) throw new Failure(400, "INVALID_MESSAGE", "历史角色或内容无效");
                  long seq =
                      runs.db
                          .one("SELECT next_event_seq FROM iris_session WHERE id=?", id)
                          .path("next_event_seq")
                          .asLong();
                  runs.db.update(
                      "INSERT INTO"
                          + " iris_message(id,session_id,client_message_id,sender_id,actor,parts_json,content_hash,message_seq)"
                          + " VALUES(?,?,?,?,?,?,?,?)",
                      Json.id("msg"),
                      id,
                      Json.text(m, "client_message_id", null),
                      Json.text(m, "sender_id", "default"),
                      actor,
                      m.path("content").toString(),
                      Json.sha256(Json.canonical(m)),
                      seq);
                  runs.db.event(id, null, "history.imported", Json.obj("actor", actor));
                  count++;
                }
                return Json.obj("imported", count, "inference_triggered", false);
              });
        });
  }

  @PostMapping("/media/uploads")
  ObjectNode mediaUpload(@RequestBody JsonNode body) {
    return api.mutate(
        "mediaUpload",
        body,
        () -> {
          var upload = media.create(auth.console(null), body);
          if (body.path("temporary").asBoolean(false))
            runs.db.update(
                "UPDATE iris_media_ref SET resource_kind='console_temp' WHERE id=?",
                upload.path("resource_ref").asText());
          return upload;
        });
  }

  @PutMapping("/media/uploads/{id}/content")
  ObjectNode mediaContent(@PathVariable String id, HttpServletRequest req) throws IOException {
    return media.upload(auth.console(null), id, req.getInputStream());
  }

  @DeleteMapping("/media/uploads/{id}")
  public ObjectNode discardUpload(@RequestAttribute Access access, @PathVariable String id) {
    return media.discard(access, id);
  }

  @PostMapping("/media/uploads/{id}/complete")
  ObjectNode mediaComplete(@PathVariable String id) {
    return api.mutate(
        "mediaComplete",
        Json.obj(),
        () -> {
          return media.complete(auth.console(null), id);
        });
  }

  @PostMapping("/model-tasks")
  ObjectNode asr(@RequestBody JsonNode body) {
    return api.mutate(
        "asr",
        body,
        () -> {
          return media.createTask(auth.console(null), body, null);
        });
  }

  @GetMapping("/model-tasks/{id}")
  ObjectNode asr(@PathVariable String id) {
    return media.task(auth.console(null), id);
  }
}
