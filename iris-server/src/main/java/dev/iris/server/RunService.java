package dev.iris.server;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import dev.iris.api.*;
import dev.iris.core.Schemas;
import dev.iris.identity.*;
import dev.iris.runtimeredis.RedisSupport;
import dev.iris.spi.Secrets;
import dev.iris.storagejdbc.Database;
import dev.iris.storagejdbc.TenantQuota;
import java.nio.charset.StandardCharsets;
import java.util.*;
import javax.crypto.*;
import javax.crypto.spec.*;
import org.springframework.stereotype.Service;

@Service
public class RunService {
  final Database db;
  private final ConfigService configs;
  private final RedisSupport redis;
  private final Secrets secrets;

  public RunService(Database db, ConfigService configs, RedisSupport redis, Secrets secrets) {
    this.db = db;
    this.configs = configs;
    this.redis = redis;
    this.secrets = secrets;
  }

  public String key(String key) {
    if (key == null || !key.matches("[A-Za-z0-9_.:-]{1,128}"))
      throw new Failure(400, "IDEMPOTENCY_KEY_REQUIRED", "需要 1–128 字符的 Idempotency-Key 请求头");
    return key;
  }

  private String idempotencyKey(Access a, String key) {
    return Identity.bound()
        .filter(Identity::member)
        .map(i -> Json.sha256(i.actor() + ":" + RunAuthority.owner(i) + ":" + key))
        .orElse(key);
  }

  ObjectNode dedup(Access a, String scope, String key, JsonNode body) {
    var row =
        db.optional(
            "SELECT * FROM iris_request_dedup WHERE app_id=? AND operation_scope=? AND"
                + " idempotency_key=?",
            a.appId(),
            scope,
            idempotencyKey(a, key));
    if (row != null && !row.path("payload_hash").asText().equals(Json.sha256(Json.canonical(body))))
      throw new Failure(409, "IDEMPOTENCY_CONFLICT", "幂等键已用于不同内容");
    if (row != null && row.at("/response/_deleted").asBoolean())
      throw new Failure(410, "RESOURCE_DELETED", "原请求的资源已删除");
    return row;
  }

  void remember(
      Access a,
      String scope,
      String key,
      JsonNode body,
      String id,
      JsonNode response,
      String cipher) {
    db.update(
        "INSERT INTO"
            + " iris_request_dedup(id,app_id,operation_scope,idempotency_key,payload_hash,resource_id,response_json,response_ciphertext)"
            + " VALUES(?,?,?,?,?,?,?,?)",
        Json.id("ded"),
        a.appId(),
        scope,
        idempotencyKey(a, key),
        Json.sha256(Json.canonical(body)),
        id,
        response == null ? null : response.toString(),
        cipher);
  }

  void lockApp(Access a) {
    var app = db.one("SELECT status FROM iris_client_app WHERE id=? FOR UPDATE", a.appId());
    if (!a.admin() && !"active".equals(app.path("status").asText())) throw Identity.denied();
  }

  private boolean console(Access a) {
    return a.admin() && !a.app().has("private_owner");
  }

  public ObjectNode session(Access a, String id) {
    var session =
        db.one(
            "SELECT * FROM iris_session WHERE id=? AND app_id=? AND tenant_id=? AND environment=?"
                + " AND (owner_id IS NULL OR ?=1 OR owner_id=?)",
            id,
            a.appId(),
            a.tenantId(),
            a.environment(),
            a.admin() && a.app().path("private_owner").isMissingNode() ? 1 : 0,
            a.app().path("private_owner").asText(""));
    if (!console(a) && RunMode.session(session.path("config_snapshot")) != RunMode.LIVE)
      throw Identity.denied();
    return session;
  }

  public ObjectNode raw(Access a, String id) {
    var run =
        db.one(
            "SELECT r.* FROM iris_run r JOIN iris_session s ON s.id=r.session_id WHERE r.id=? AND"
                + " s.app_id=? AND s.tenant_id=? AND s.environment=? AND (s.owner_id IS NULL OR ?=1"
                + " OR s.owner_id=?)",
            id,
            a.appId(),
            a.tenantId(),
            a.environment(),
            a.admin() && a.app().path("private_owner").isMissingNode() ? 1 : 0,
            a.app().path("private_owner").asText(""));
    if (!console(a) && RunMode.internal(run)) throw Identity.denied();
    return run;
  }

  public ObjectNode submit(Access a, String idem, JsonNode body) {
    return submit(a, idem, body, null);
  }

  ObjectNode submit(Access a, String idem, JsonNode body, ObjectNode frozenSnapshot) {
    RunMode mode = frozenSnapshot == null ? RunMode.LIVE : RunMode.session(frozenSnapshot);
    return submit(a, idem, body, frozenSnapshot, mode);
  }

  ObjectNode playground(Access a, String idem, JsonNode body) {
    if (!body.has("simulate_tools")) return submit(a, idem, body);
    if (!body.path("simulate_tools").isBoolean())
      throw new Failure(400, "INVALID_TOOL_MODE", "simulate_tools 必须是布尔值");
    if (!body.path("simulate_tools").asBoolean()) {
      return submit(a, idem, ((ObjectNode) body).deepCopy().without("simulate_tools"));
    }
    if (!console(a) || !a.appId().equals(Identity.current().consoleApp())) throw Identity.denied();
    return submit(a, idem, body, null, RunMode.TOOL_SIMULATION);
  }

  private ObjectNode submit(
      Access a, String idem, JsonNode body, ObjectNode frozenSnapshot, RunMode mode) {
    a.scope("runs:write");
    key(idem);
    if (!body.isObject() || body.toString().length() > 200000)
      throw new Failure(400, "INPUT_LIMIT", "请求必须是大小受限的 JSON 对象");
    body.fieldNames()
        .forEachRemaining(
            f -> {
              if (mode == RunMode.TOOL_SIMULATION && f.equals("simulate_tools")) return;
              if (!Set.of("agent", "session_id", "messages", "context", "execution_context")
                  .contains(f)) throw new Failure(400, "UNKNOWN_FIELD", "运行请求不支持字段：" + f);
            });
    var principal =
        Identity.bound().orElseGet(() -> Identity.system(a.tenantId(), a.environment()));
    principal.owns(a.tenantId(), a.environment());
    ObjectNode executionContext =
        principal.member()
            ? principal.attributes().deepCopy()
            : ToolContexts.input(body.path("execution_context"));
    var messages = body.path("messages");
    if (!messages.isArray() || messages.isEmpty() || messages.size() > 20)
      throw new Failure(400, "INVALID_MESSAGES", "messages 需要 1–20 条新消息");
    if (body.has("context") && !body.path("context").isObject())
      throw new Failure(400, "INVALID_CONTEXT", "context 必须是对象");
    redis.admission(a.appId(), a.app().path("quota").path("requests_per_minute").asInt(120));
    return db.tx(
        () -> {
          lockApp(a);
          var prior = dedup(a, "runs", idem, body);
          if (prior != null) return result(a, prior.path("resource_id").asText());
          TenantQuota.preflight(db, a.tenantId());
          if (principal.rpm() > 0) redis.admission("tenant:" + principal.tenant(), principal.rpm());
          String sid = Json.text(body, "session_id", null);
          ObjectNode session;
          if (sid == null) {
            String agent = Json.text(body, "agent", a.app().path("default_agent").asText(""));
            if (agent.isBlank()) throw new Failure(400, "AGENT_REQUIRED", "首次运行需要 agent");
            boolean allowed = a.admin();
            for (var x : a.app().path("allowed_agents"))
              if (x.asText().equals(agent) || x.asText().equals("*")) allowed = true;
            if (!allowed) throw new Failure(403, "AGENT_DENIED", "应用没有使用该 Agent 的权限");
            var snap = frozenSnapshot == null ? configs.snapshot(agent) : frozenSnapshot.deepCopy();
            if (mode == RunMode.TOOL_SIMULATION) snap.put(RunMode.MANUAL, true);
            sid = Json.id("sess");
            db.update(
                "INSERT INTO"
                    + " iris_session(id,app_id,tenant_id,environment,agent_key,profile_version_id,config_snapshot_json,context_json,working_state_json,summary_json,owner_id)"
                    + " VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                sid,
                a.appId(),
                a.tenantId(),
                a.environment(),
                agent,
                snap.path("agent").path("_version_id").asText(),
                snap.toString(),
                "{}",
                "{\"facts\":{}}",
                "{}",
                a.app()
                    .path("private_owner")
                    .asText(principal.member() ? RunAuthority.owner(principal) : null));
            session = session(a, sid);
          } else {
            session = session(a, sid);
            db.one("SELECT id FROM iris_session WHERE id=? FOR UPDATE", sid);
            if (body.hasNonNull("agent")
                && !body.path("agent").asText().equals(session.path("agent_key").asText()))
              throw new Failure(409, "AGENT_MISMATCH", "Agent 与现有会话不一致");
          }
          var saved = session.path("config_snapshot");
          if (RunMode.session(saved) != mode
              || (mode == RunMode.TEST
                  && !saved
                      .path("_trial_execution_id")
                      .equals(frozenSnapshot.path("_trial_execution_id"))))
            throw new Failure(409, "SESSION_MODE_CONFLICT", "会话的工具执行方式已固定，请新建会话后切换");
          if (a.app().has("private_owner")
              && !session.path("owner_id").asText().equals(a.app().path("private_owner").asText()))
            throw Identity.denied();
          RunAuthority.check(
              principal, a, session.path("agent_key").asText(), session.path("config_snapshot"));
          RunAuthority.checkLibraries(db, principal, a.appId(), session.path("config_snapshot"));
          if (!session.path("status").asText().equals("open"))
            throw new Failure(409, "SESSION_CLOSED", "会话已关闭");
          boolean currentlyAllowed = a.admin();
          for (var entry : a.app().path("allowed_agents"))
            if (entry.asText().equals("*")
                || entry.asText().equals(session.path("agent_key").asText()))
              currentlyAllowed = true;
          if (!currentlyAllowed) throw new Failure(403, "AGENT_DENIED", "应用已不再被授权使用该会话的 Agent");
          if (db.count("SELECT COUNT(*) FROM iris_run WHERE session_id=? AND status='queued'", sid)
              >= a.app().path("quota").path("max_queue").asInt(50))
            throw new Failure(429, "QUEUE_LIMIT", "会话队列达到上限");
          ArrayNode normalized = Json.arr();
          Set<String> clientIds = new HashSet<>();
          List<ObjectNode> duplicates = new ArrayList<>();
          for (JsonNode m : messages) {
            ObjectNode n =
                normalizeMessage(m, session.path("default_sender_id").asText("default"), a);
            if (n.hasNonNull("client_message_id")) {
              String cid = Json.required(n, "client_message_id");
              if (!clientIds.add(cid)) throw new Failure(400, "DUPLICATE_INPUT", "同一请求不能重复消息 ID");
              var old =
                  db.optional(
                      "SELECT * FROM iris_message WHERE session_id=? AND client_message_id=?",
                      sid,
                      cid);
              if (old != null) {
                if (!old.path("content_hash").asText().equals(Json.sha256(Json.canonical(n))))
                  throw new Failure(409, "MESSAGE_CONFLICT", "消息 ID 对应不同内容");
                duplicates.add(old);
              }
            }
            normalized.add(n);
          }
          if (!duplicates.isEmpty()) {
            String rid = duplicates.getFirst().path("run_id").asText();
            boolean same =
                duplicates.size() == messages.size()
                    && duplicates.stream().allMatch(x -> x.path("run_id").asText().equals(rid));
            if (same) {
              var old = raw(a, rid);
              same =
                  Json.canonical(old.path("execution_context"))
                          .equals(Json.canonical(executionContext))
                      && old.path("input_message_ids").size() == messages.size()
                      && Json.canonical(old.path("input_context"))
                          .equals(
                              Json.canonical(
                                  body.path("context").isObject()
                                      ? body.path("context")
                                      : Json.obj()));
            }
            if (!same) throw new Failure(409, "DUPLICATE_INPUT", "请仅提交新的消息，不混合旧输入");
            remember(a, "runs", idem, body, rid, null, null);
            return result(a, rid);
          }
          String rid = Json.id("run");
          long seq = session.path("next_run_seq").asLong();
          ArrayNode ids = Json.arr();
          for (JsonNode n : normalized) {
            String mid = Json.id("msg");
            ids.add(mid);
            long messageSeq =
                db.one("SELECT next_event_seq FROM iris_session WHERE id=?", sid)
                    .path("next_event_seq")
                    .asLong();
            db.update(
                "INSERT INTO"
                    + " iris_message(id,session_id,run_id,client_message_id,sender_id,sender_name,parts_json,content_hash,message_seq)"
                    + " VALUES(?,?,?,?,?,?,?,?,?)",
                mid,
                sid,
                rid,
                Json.text(n, "client_message_id", null),
                n.path("sender_id").asText(),
                Json.text(n, "sender_name", null),
                n.path("content").toString(),
                Json.sha256(Json.canonical(n)),
                messageSeq);
            db.event(
                sid,
                rid,
                "message.received",
                Json.obj("message_id", mid, "sender_id", n.path("sender_id").asText()));
          }
          JsonNode budget =
              configs.effectiveSettings(session.path("config_snapshot")).path("budget");
          var authority = RunAuthority.reference(db, principal);
          if (frozenSnapshot != null && frozenSnapshot.has("_trial_execution_id"))
            authority.put("trial", frozenSnapshot.path("_trial_execution_id").asText());
          if (a.admin() && !a.app().has("private_owner")) authority.put("console_debug", true);
          db.update(
              "INSERT INTO"
                  + " iris_run(id,session_id,run_seq,input_message_ids_json,input_context_json,execution_context_json,budget_json,mode,principal_json,expires_at)"
                  + " VALUES(?,?,?,?,?,?,?,?,?,DATE_ADD(UTC_TIMESTAMP(3),INTERVAL 1 DAY))",
              rid,
              sid,
              seq,
              ids.toString(),
              body.path("context").isObject() ? body.path("context").toString() : "{}",
              executionContext.toString(),
              budget.toString(),
              mode.value,
              authority.toString());
          db.update(
              "UPDATE iris_session SET next_run_seq=next_run_seq+1,version=version+1 WHERE id=?",
              sid);
          db.event(sid, rid, "run.accepted", Json.obj("run_id", rid));
          db.wake(rid);
          remember(a, "runs", idem, body, rid, null, null);
          return result(a, rid);
        });
  }

  private ObjectNode normalizeMessage(JsonNode m, String fallback, Access a) {
    if (!m.isObject()) throw new Failure(400, "INVALID_MESSAGE", "消息必须为对象");
    m.fieldNames()
        .forEachRemaining(
            f -> {
              if (!Set.of("content", "sender_id", "sender_name", "client_message_id").contains(f))
                throw new Failure(400, "UNKNOWN_FIELD", "消息不支持字段：" + f);
            });
    ObjectNode n = (ObjectNode) m.deepCopy();
    String sender =
        Identity.bound()
            .filter(Identity::member)
            .map(Identity::actor)
            .orElseGet(() -> Json.text(m, "sender_id", fallback));
    if (!sender.matches("[A-Za-z0-9_.:@-]{1,128}"))
      throw new Failure(400, "INVALID_SENDER", "sender_id 无效");
    if (m.has("sender_name")
        && (!m.path("sender_name").isTextual() || m.path("sender_name").asText().length() > 128))
      throw new Failure(400, "INVALID_SENDER", "sender_name 必须为 128 字符以内的文本");
    n.put("sender_id", sender);
    JsonNode content = m.path("content");
    if (content.isTextual()) {
      if (content.asText().isBlank() || content.asText().length() > 20000)
        throw new Failure(400, "INVALID_CONTENT", "文本内容为空或过长");
    } else if (content.isArray() && !content.isEmpty() && content.size() <= 10) {
      for (var part : content) {
        String type = part.path("type").asText();
        if (type.equals("text")) {
          if (!part.path("text").isTextual())
            throw new Failure(400, "INVALID_CONTENT", "text 片段需要文本");
        } else if (type.equals("video")) {
          throw new Failure(422, "UNSUPPORTED_VIDEO", "Iris 不处理原始视频，请在平台侧处理后提交文本或图片");
        } else if (Set.of("image", "audio", "file").contains(type)) {
          String ref = Json.required(part, "resource_ref");
          var media =
              db.one("SELECT * FROM iris_media_ref WHERE id=? AND app_id=?", ref, a.appId());
          if (!type.equals("file") && !media.path("mime_type").asText().startsWith(type + "/"))
            throw new Failure(422, "MEDIA_TYPE_MISMATCH", "媒体内容类型与消息片段类型不符");
          if (!media.path("status").asText().equals("ready"))
            throw new Failure(422, "MEDIA_NOT_READY", "媒体尚未就绪");
        } else throw new Failure(422, "UNSUPPORTED_MODALITY", "不支持的消息片段类型");
      }
    } else throw new Failure(400, "INVALID_CONTENT", "content 必须为文本或内容片段数组");
    return n;
  }

  public ObjectNode result(Access a, String id) {
    a.scope("runs:read");
    var r = raw(a, id);
    ObjectNode response =
        Json.obj(
            "session_id",
            r.path("session_id").asText(),
            "run_id",
            id,
            "status",
            r.path("status").asText());
    if (r.path("result").isObject())
      r.path("result").fields().forEachRemaining(e -> response.set(e.getKey(), e.getValue()));
    if (r.hasNonNull("stop_reason")) response.set("stop_reason", r.get("stop_reason"));
    if (r.hasNonNull("error")) response.set("error", r.get("error"));
    ArrayNode actions = Json.arr();
    var status = r.path("status").asText();
    if (Set.of("needs_action", "cancelled").contains(status)) {
      boolean approval = "approval_required".equals(r.path("stop_reason").asText());
      for (var action :
          db.rows(
              """
              SELECT *,DATE_FORMAT(approval_expires_at,'%Y-%m-%dT%H:%i:%s.%fZ') AS deadline
              FROM iris_action WHERE run_id=? AND (
                (? AND status='awaiting_approval') OR
                (NOT ? AND execution_mode='caller' AND status IN ('requested','executing','unknown')) OR
                (?='cancelled' AND status='succeeded'))
              ORDER BY created_at,id
              """,
              id, approval, approval, status)) actions.add(publicAction(action));
    }
    if (!actions.isEmpty()) response.set("actions", actions);
    return response;
  }

  ObjectNode publicAction(ObjectNode x) {
    var item =
        Json.obj(
            "action_id",
            x.path("id").asText(),
            "tool",
            x.path("tool_id").asText(),
            "state",
            x.path("status").asText(),
            "arguments",
            x.path("arguments"),
            "idempotency_key",
            x.path("operation_key").asText(x.path("id").asText()));
    if ("awaiting_approval".equals(x.path("status").asText())) {
      item.set("tool_version_id", x.path("tool_version_id"));
      item.set("execution_mode", x.path("execution_mode"));
      item.set("sender_ids", x.at("/execution_context/sender_ids"));
      item.set("expires_at", x.path("deadline"));
    }
    return item;
  }

  public ObjectNode decision(Access a, String rid, String aid, String idem, JsonNode body) {
    a.scope("actions:approve");
    a.scope("runs:read");
    key(idem);
    ActionApprovals.validate(body);
    return db.tx(
        () -> {
          lockApp(a);
          var owner = raw(a, rid);
          String scope = "decision:" + aid;
          var prior = dedup(a, scope, idem, body);
          if (prior != null && !rid.equals(prior.path("resource_id").asText()))
            throw new Failure(409, "IDEMPOTENCY_CONFLICT", "审批请求不属于该运行");
          if (prior == null) {
            ActionApprovals.decide(db, owner.path("session_id").asText(), rid, aid, body);
            remember(a, scope, idem, body, rid, null, null);
          }
          return result(a, rid);
        });
  }

  public ObjectNode cancel(Access a, String id, String idem) {
    a.scope("runs:write");
    key(idem);
    return db.tx(
        () -> {
          lockApp(a);
          var r = raw(a, id);
          var d = dedup(a, "cancel:" + id, idem, Json.obj());
          if (d != null) return result(a, id);
          String sid = r.path("session_id").asText();
          db.one("SELECT id FROM iris_session WHERE id=? FOR UPDATE", sid);
          // A worker may have completed between the initial lookup and the session lock.
          var lockedRun = db.one("SELECT status FROM iris_run WHERE id=? FOR UPDATE", id);
          if (Set.of("queued", "running", "needs_action")
              .contains(lockedRun.path("status").asText())) {
            db.update(
                "UPDATE iris_run SET"
                    + " status='cancelled',stop_reason='cancel_requested',lease_until=NULL,version=version+1"
                    + " WHERE id=?",
                id);
            db.update(
                "UPDATE iris_model_call SET"
                    + " status='unknown',error_json='{\"code\":\"RUN_CANCELLED\"}' WHERE run_id=?"
                    + " AND status='started'",
                id);
            ActionStore.cancelUnstarted(db, id);
            db.update(
                "UPDATE iris_session SET active_run_id=NULL WHERE id=? AND active_run_id=?",
                sid,
                id);
            db.event(sid, id, "run.cancelled", Json.obj());
          }
          remember(a, "cancel:" + id, idem, Json.obj(), id, null, null);
          return result(a, id);
        });
  }

  public ObjectNode claim(Access a, String rid, String aid, String idem) {
    a.scope("tools:execute");
    key(idem);
    return db.tx(
        () -> {
          lockApp(a);
          var owner = raw(a, rid);
          db.one(
              "SELECT id FROM iris_session WHERE id=? FOR UPDATE",
              owner.path("session_id").asText());
          var action =
              db.one("SELECT * FROM iris_action WHERE id=? AND run_id=? FOR UPDATE", aid, rid);
          if (!action.path("execution_context").isObject())
            throw new Failure(409, "EXECUTION_CONTEXT_MISSING", "旧动作没有执行上下文，请在平台核实并发起新运行");
          var prior = dedup(a, "claim:" + aid, idem, Json.obj());
          if (prior != null)
            return (ObjectNode)
                Json.parse(crypt(prior.path("response_ciphertext").asText(), false));
          var r = raw(a, rid);
          if (!r.path("status").asText().equals("needs_action")
              || "approval_required".equals(r.path("stop_reason").asText())
              || !action.path("status").asText().equals("requested")
              || !action.path("execution_mode").asText().equals("caller"))
            throw new Failure(409, "ACTION_NOT_CLAIMABLE", "动作已被认领、取消或失效");
          if (action.path("approval").isObject()) RunAuthority.forRun(db, a.appId(), rid);
          ToolContract.recheck(action, r.at("/snapshot/config"));
          String token = Json.randomSecret();
          db.update(
              "UPDATE iris_action SET"
                  + " status='executing',claim_token_hash=?,claim_owner=?,claim_until=DATE_ADD(UTC_TIMESTAMP(3),INTERVAL"
                  + " 5 MINUTE),version=version+1 WHERE id=?",
              Json.sha256(token),
              a.appId(),
              aid);
          db.update(
              "INSERT INTO iris_action_attempt(id,action_id,attempt_no,executor_id,status)"
                  + " VALUES(?,?,1,?,'executing')",
              Json.id("attempt"),
              aid,
              a.appId());
          ObjectNode out =
              Json.obj(
                  "action_id",
                  aid,
                  "execution_token",
                  token,
                  "idempotency_key",
                  action.path("operation_key").asText(aid),
                  "execution_context",
                  action.path("execution_context"));
          remember(a, "claim:" + aid, idem, Json.obj(), aid, null, crypt(out.toString(), true));
          db.event(
              r.path("session_id").asText(), rid, "action.claimed", Json.obj("action_id", aid));
          return out;
        });
  }

  public ObjectNode toolResults(Access a, String rid, String idem, JsonNode body) {
    a.scope("tools:execute");
    key(idem);
    if (!body.path("results").isArray() || body.path("results").isEmpty())
      throw new Failure(400, "INVALID_RESULTS", "results 不能为空");
    return db.tx(
        () -> {
          lockApp(a);
          var run = raw(a, rid);
          if (dedup(a, "results:" + rid, idem, body) != null) return result(a, rid);
          String sid = run.path("session_id").asText();
          db.one("SELECT id FROM iris_session WHERE id=? FOR UPDATE", sid);
          for (JsonNode value : body.path("results")) {
            String aid = Json.required(value, "action_id"), status = Json.required(value, "status");
            if (!Set.of("succeeded", "failed", "unknown").contains(status))
              throw new Failure(400, "INVALID_ACTION_STATUS", "结果状态无效");
            var action =
                db.one("SELECT * FROM iris_action WHERE id=? AND run_id=? FOR UPDATE", aid, rid);
            if (!Json.equalSecret(
                    action.path("claim_token_hash").asText(),
                    Json.sha256(value.path("execution_token").asText()))
                || !action.path("claim_owner").asText().equals(a.appId()))
              throw new Failure(403, "INVALID_EXECUTION_TOKEN", "执行凭据无效");
            JsonNode output =
                value.path("output").isMissingNode() ? Json.obj() : value.path("output");
            try {
              status = validateActionOutput(action, status, output);
            } catch (Failure e) {
              if (!e.code().equals("INAPPLICABLE_RESULT")) throw e;
              status = "failed";
              output = Json.obj("error", Json.obj("code", e.code(), "message", e.getMessage()));
            }
            if (Set.of("succeeded", "failed", "unknown").contains(action.path("status").asText())) {
              if (!action.path("status").asText().equals(status)
                  || !Json.canonical(action.path("result")).equals(Json.canonical(output)))
                throw new Failure(409, "ACTION_RESULT_CONFLICT", "已记录结果冲突，unknown 必须核实后更新");
              continue;
            }
            if (!action.path("status").asText().equals("executing"))
              throw new Failure(409, "ACTION_RESULT_CONFLICT", "当前动作不接受结果");

            db.update(
                "UPDATE iris_action SET"
                    + " status=?,result_json=?,version=version+1,updated_at=UTC_TIMESTAMP(3) WHERE"
                    + " id=?",
                status,
                output.toString(),
                aid);
            db.update(
                "UPDATE iris_action_attempt SET"
                    + " status=?,result_json=?,external_execution_id=?,finished_at=UTC_TIMESTAMP(3)"
                    + " WHERE action_id=?",
                status,
                output.toString(),
                Json.text(value, "external_execution_id", null),
                aid);
            db.event(sid, rid, "action." + status, Json.obj("action_id", aid, "output", output));
          }
          resumeIfReady(run);
          remember(a, "results:" + rid, idem, body, rid, null, null);
          return result(a, rid);
        });
  }

  private ObjectNode actionResponse(JsonNode run, JsonNode action) {
    for (var tool : run.at("/snapshot/config/tools"))
      if (tool.path("_version_id").equals(action.path("tool_version_id")))
        return ToolContract.response(tool, action.path("status").asText(), action.path("result"));
    return Json.obj("status", action.path("status"), "output", action.path("result"));
  }

  void resumeIfReady(ObjectNode run) {
    String rid = run.path("id").asText();
    if (!run.path("status").asText().equals("needs_action")
        || "approval_required".equals(run.path("stop_reason").asText())) return;
    if (db.count(
            "SELECT COUNT(*) FROM iris_action WHERE run_id=? AND status IN"
                + " ('requested','executing','unknown')",
            rid)
        == 0) {
      var checkpoint = (ObjectNode) run.path("checkpoint").deepCopy();
      ArrayNode transcript = (ArrayNode) checkpoint.path("transcript");
      Set<String> recordedCalls = new HashSet<>();
      for (var message : transcript)
        if (message.path("role").asText().equals("tool"))
          recordedCalls.add(message.path("tool_call_id").asText());
      for (var action :
          db.rows("SELECT * FROM iris_action WHERE run_id=? ORDER BY created_at,id", rid))
        if (recordedCalls.add(action.path("provider_tool_call_id").asText()))
          transcript.add(
              Json.obj(
                  "role",
                  "tool",
                  "tool_call_id",
                  action.path("provider_tool_call_id").asText(),
                  "content",
                  actionResponse(run, action).toString()));
      db.update(
          "UPDATE iris_run SET status='queued',stop_reason=NULL,checkpoint_json=?,version=version+1"
              + " WHERE id=?",
          checkpoint.toString(),
          rid);
      db.wake(rid);
    }
  }

  public ObjectNode reconcile(Access a, String aid, JsonNode body) {
    if (!a.admin()) throw new Failure(403, "ADMIN_REQUIRED", "需要核实权限");
    return db.tx(
        () -> {
          var reference = db.one("SELECT session_id FROM iris_action WHERE id=?", aid);
          db.one(
              "SELECT id FROM iris_session WHERE id=? FOR UPDATE",
              reference.path("session_id").asText());
          var action = db.one("SELECT * FROM iris_action WHERE id=? FOR UPDATE", aid);
          var currentRun =
              db.one("SELECT status FROM iris_run WHERE id=?", action.path("run_id").asText());
          if (Set.of("queued", "running").contains(currentRun.path("status").asText()))
            throw new Failure(409, "ACTION_STILL_RUNNING", "请先等待运行暂停或取消运行后再核实");
          String status = Json.required(body, "status");
          if (!Set.of("succeeded", "failed").contains(status) || !body.has("evidence"))
            throw new Failure(400, "EVIDENCE_REQUIRED", "核实需提供最终状态与证据");
          if (!Set.of("unknown", "executing").contains(action.path("status").asText())
              || action.path("version").asLong() != body.path("expected_action_version").asLong(-1))
            throw new Failure(409, "VERSION_CONFLICT", "动作状态或版本已变化");
          if (!status.equals(
              validateActionOutput(
                  action, status, body.has("output") ? body.path("output") : Json.obj())))
            throw new Failure(422, "OUTCOME_MISMATCH", "核实状态与业务回执不一致");
          db.update(
              "UPDATE iris_action SET status=?,result_json=?,version=version+1 WHERE id=?",
              status,
              body.path("output").isMissingNode() ? "{}" : body.path("output").toString(),
              aid);
          db.event(
              action.path("session_id").asText(),
              action.path("run_id").asText(),
              "action.reconciled",
              body);
          var run = db.one("SELECT * FROM iris_run WHERE id=?", action.path("run_id").asText());
          resumeIfReady(run);
          return db.one("SELECT * FROM iris_action WHERE id=?", aid);
        });
  }

  private String validateActionOutput(JsonNode action, String status, JsonNode output) {
    if (!status.equals("succeeded")) return status;
    var version =
        db.one(
            "SELECT document_json FROM iris_config_version WHERE id=?",
            action.path("tool_version_id").asText());
    var schema = version.path("document").path("output_schema");
    if (!schema.isMissingNode()) Schemas.validate(schema, output);
    ToolContract.applicable(version.path("document"), action.path("arguments"), output);
    return ToolContract.status(version.path("document"), output);
  }

  String crypt(String value, boolean encrypt) {
    try {
      byte[] key = HexFormat.of().parseHex(Json.sha256(secrets.resolve("encryption-key")));
      Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
      if (encrypt) {
        byte[] nonce = new byte[12];
        new java.security.SecureRandom().nextBytes(nonce);
        c.init(
            Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
        byte[] encoded = c.doFinal(value.getBytes(StandardCharsets.UTF_8));
        byte[] all = new byte[nonce.length + encoded.length];
        System.arraycopy(nonce, 0, all, 0, nonce.length);
        System.arraycopy(encoded, 0, all, nonce.length, encoded.length);
        return Base64.getEncoder().encodeToString(all);
      }
      byte[] all = Base64.getDecoder().decode(value);
      c.init(
          Cipher.DECRYPT_MODE,
          new SecretKeySpec(key, "AES"),
          new GCMParameterSpec(128, Arrays.copyOf(all, 12)));
      return new String(c.doFinal(Arrays.copyOfRange(all, 12, all.length)), StandardCharsets.UTF_8);
    } catch (Exception e) {
      throw new Failure(500, "TOKEN_RECOVERY_FAILED", "执行凭据恢复失败");
    }
  }
}
