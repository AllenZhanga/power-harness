package dev.iris.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import dev.iris.api.*;
import dev.iris.core.*;
import dev.iris.identity.*;
import dev.iris.skills.SkillLoader;
import dev.iris.spi.*;
import dev.iris.storagejdbc.Database;
import dev.iris.tools.HttpToolExecutor;
import dev.iris.tools.JavaToolRegistry;
import java.util.*;

/** Handles one batch of model calls. Only the runtime port can deliver a final response. */
final class RunTools {
  private final RunLease lease;
  private final Database db;
  private final RunHistory history;
  private final ObjectNode config, checkpoint;
  private final ArrayNode definitions;
  private final ActionStore actions;
  private final JavaToolRegistry javaTools;
  private final Secrets secrets;

  RunTools(
      RunLease lease,
      RunHistory history,
      ObjectNode config,
      ObjectNode checkpoint,
      RequestComposer composer,
      ActionStore actions,
      JavaToolRegistry javaTools,
      Secrets secrets) {
    this.lease = lease;
    this.db = lease.db();
    this.history = history;
    this.config = config;
    this.checkpoint = checkpoint;
    this.definitions = composer.tools(config, memorySubjects());
    this.actions = actions;
    this.javaTools = javaTools;
    this.secrets = secrets;
  }

  ArrayNode definitions() {
    return definitions.deepCopy();
  }

  private ArrayNode memorySubjects() {
    ArrayNode values = Json.arr().add("case");
    for (var participant : checkpoint.path("participants"))
      values.add(participant.path("sender_id"));
    return values;
  }

  boolean executeTools(ArrayNode calls, RuntimePort port, long started) {
    boolean pending = false;
    for (var call : calls) {
      port.checkActive();
      String name = call.path("function").path("name").asText();
      JsonNode args;
      try {
        args = Json.parseStrict(call.path("function").path("arguments").asText());
      } catch (Exception e) {
        if (name.equals("respond") && OutputContract.requiresRespond(config.path("agent")))
          throw new Failure(422, "INVALID_MODEL_OUTPUT", "respond 参数不是合法 JSON");
        appendTool(
            call,
            Json.obj(
                "status",
                "rejected",
                "error",
                Json.obj("code", "INVALID_TOOL_ARGUMENTS", "message", "工具参数必须是 JSON")));
        continue;
      }
      JsonNode cfg = null;
      for (var t : config.path("tools")) if (t.path("name").asText().equals(name)) cfg = t;
      JsonNode definition = null;
      for (var t : definitions)
        if (t.path("function").path("name").asText().equals(name))
          definition = t.path("function").path("parameters");
      if (definition == null) throw new Failure(403, "TOOL_NOT_ALLOWED", "模型请求未启用工具");
      if (checkpoint.has("correction")
          && (name.equals("update_task")
              || name.equals("write_memory")
              || (cfg != null && ToolContract.writing(cfg))))
        throw new Failure(422, "CORRECTION_READ_ONLY", "纠错只允许读取资料或重新作答");
      if (name.equals("respond")) {
        try {
          if (calls.size() != 1)
            throw new Failure(422, "INVALID_MODEL_OUTPUT", "respond 需要在工具结果返回后独立提交");
          Schemas.validate(definition, args);
          port.finish((ObjectNode) args);
          return true;
        } catch (Failure invalid) {
          rejectFinal(call, invalid);
          continue;
        }
      }
      if (cfg != null) {
        try {
          Schemas.validate(definition, args);
        } catch (Failure e) {
          appendTool(
              call,
              Json.obj(
                  "status",
                  "rejected",
                  "error",
                  Json.obj("code", e.code(), "message", e.getMessage())));
          continue;
        }
      }
      var persisted =
          cfg == null
              ? null
              : db.optional(
                  "SELECT id FROM iris_action WHERE run_id=? AND provider_tool_call_id=?",
                  lease.runId(),
                  call.path("id").asText());
      if (persisted == null) {
        String signature = Json.sha256(name + ":" + Json.canonical(args));
        if (!checkpoint.path("seen_tool_arguments").isObject())
          checkpoint.set("seen_tool_arguments", Json.obj());
        ObjectNode seen = (ObjectNode) checkpoint.path("seen_tool_arguments");
        int repeats = seen.path(signature).asInt();
        if (repeats > lease.run().path("budget").path("max_same_action_retries").asInt())
          throw new Failure(422, "NO_PROGRESS_LIMIT", "同一运行重复请求相同工具参数，未出现新的处理进展");
        seen.put(signature, repeats + 1);
        reserveTool();
        if (repeats > 0
            && cfg != null
            && !ToolContract.writing(cfg)
            && cfg.path("contract").has("matches")
            && actions.mismatched(cfg, args)) {
          appendTool(
              call,
              Json.obj(
                  "status",
                  "rejected",
                  "error",
                  Json.obj("code", "INAPPLICABLE_RESULT", "message", "本轮相同查询已返回不适用结果，未再次调用。")));
          continue;
        }
      }
      if (cfg == null) {
        try {
          Schemas.validate(definition, args);
          if (name.equals("update_task")) {
            lease.write(
                () -> {
                  var result = SessionTasks.update(lease, config, checkpoint, args);
                  appendTool(call, result);
                  return null;
                });
            continue;
          }
          if (name.equals("write_memory")) {
            writeMemory(call, args);
            continue;
          }
          JsonNode output =
              switch (name) {
                case "read_memory" -> SessionFacts.read(lease, args);
                case "read_session_history" -> history.readHistory(args);
                case "read_run_result" -> history.readRunResult(args);
                case "read_tool_result" -> history.readToolResult(args, checkpoint);
                default -> skill(name, args);
              };
          if (ReplyGuardrail.requiresEvidence(config)) {
            if (name.equals("read_tool_result"))
              checkpoint
                  .withObject("history_reads")
                  .set(args.path("action_id").asText(), output.path("source"));
            if (name.equals("activate_skill") || name.equals("read_skill_resource"))
              checkpoint.withObject("skill_reads").set(call.path("id").asText(), args);
          }
          appendTool(call, output, args);
        } catch (Failure e) {
          appendTool(
              call,
              Json.obj(
                  "status",
                  "rejected",
                  "error",
                  Json.obj("code", e.code(), "message", e.getMessage())));
        }
        continue;
      }
      if (config.path("_fork_readonly").asBoolean() && cfg.path("effect").asText().equals("write"))
        throw new Failure(403, "FORK_WRITE_DENIED", "测试分支未授予写操作权限");
      policy(cfg, args);
      if (Identity.bound().isPresent()) RunAuthority.forLease(lease);
      var action = actions.registerAction(call, cfg, args);
      if (action != null
          && Set.of("rejected", "expired").contains(action.path("status").asText())) {
        appendTool(call, action.path("result"));
        continue;
      }
      if (action == null) {
        if (!pending) throw new Failure(409, "OPERATION_PENDING", "写操作仍在等待执行或核实");
        // Keep an earlier caller/unknown action in this batch claimable and reconcilable.
        appendTool(
            call, Json.obj("status", "rejected", "error", Json.obj("code", "OPERATION_PENDING")));
        continue;
      }
      if (Set.of("awaiting_approval", "unknown", "executing")
          .contains(action.path("status").asText())) {
        pending = true;
        continue;
      }
      if (action.path("status").asText().equals("succeeded")
          || action.path("status").asText().equals("failed")) {
        appendTool(
            call,
            ToolContract.response(cfg, action.path("status").asText(), action.path("result")));
        continue;
      }
      if (!action.path("status").asText().equals("requested")
          || !action.path("run_id").asText().equals(lease.runId()))
        throw new Failure(409, "ACTION_NOT_CLAIMABLE", "动作已结束或不属于本次运行");
      if (config.path(RunMode.MANUAL).asBoolean()
          && !dev.iris.authorization.Policy.knowledgeTool(cfg)
          && !"caller".equals(action.path("execution_mode").asText()))
        throw new Failure(409, "INVALID_TOOL_MODE", "模拟会话不能执行外部工具");
      if (!config.has("_simulation") && action.path("execution_mode").asText().equals("caller")) {
        pending = true;
        continue;
      }
      JsonNode output;
      boolean receivedOutput = false;
      ToolContract.recheck(action, config);
      actions.markExecuting(action);
      try {
        if (config.has("_simulation") && !dev.iris.authorization.Policy.knowledgeTool(cfg))
          output = ToolSimulation.execute(lease, config, cfg, args, action);
        else if (cfg.path("execution_mode").asText().equals("java"))
          output = invokeJava(cfg, args, action);
        else
          output =
              new HttpToolExecutor(secrets, allowedHosts())
                  .execute(
                      cfg,
                      args,
                      action.path("operation_key").asText(action.path("id").asText()),
                      action.path("execution_context"));
        receivedOutput = true;
        if (cfg.has("output_schema")) Schemas.validate(cfg.path("output_schema"), output);
        ToolContract.applicable(cfg, args, output);
        String status = ToolContract.status(cfg, output);
        actions.finishAction(action, status, output);
        if (status.equals("unknown")) pending = true;
        else appendTool(call, ToolContract.response(cfg, status, output));
      } catch (Failure e) {
        String status =
            (e.code().equals("TOOL_RESULT_UNKNOWN") || receivedOutput)
                    && cfg.path("effect").asText().equals("write")
                ? "unknown"
                : "failed";
        actions.finishAction(
            action,
            status,
            Json.obj("error", Json.obj("code", e.code(), "message", e.getMessage())));
        if (status.equals("unknown")) {
          pending = true;
        } else
          appendTool(
              call, Json.obj("status", status, "error", e.code(), "message", e.getMessage()));
      }
    }
    if (pending) {
      lease.write(
          () -> {
            boolean approval =
                db.count(
                        "SELECT COUNT(*) FROM iris_action WHERE run_id=? AND"
                            + " status='awaiting_approval'",
                        lease.runId())
                    > 0;
            String reason =
                approval
                    ? "approval_required"
                    : db.count(
                                "SELECT COUNT(*) FROM iris_action WHERE run_id=? AND"
                                    + " status='unknown'",
                                lease.runId())
                            > 0
                        ? "execution_unknown"
                        : "caller_execution_required";
            db.update(
                "UPDATE iris_run SET"
                    + " status='needs_action',updated_at=UTC_TIMESTAMP(3),stop_reason=?,checkpoint_json=?,active_elapsed_ms=active_elapsed_ms+?,lease_until=NULL"
                    + " WHERE id=?",
                reason,
                checkpoint.toString(),
                (System.nanoTime() - started) / 1_000_000,
                lease.runId());
            if (approval)
              db.update(
                  "UPDATE iris_session SET active_run_id=NULL WHERE id=? AND active_run_id=?",
                  lease.sessionId(),
                  lease.runId());
            db.event(lease.sessionId(), lease.runId(), "run.paused", Json.obj("reason", reason));
            return null;
          });
      return true;
    }
    return false;
  }

  private JsonNode invokeJava(JsonNode cfg, JsonNode args, JsonNode action) {
    return javaTools
        .get(cfg.path("handler").asText())
        .execute(
            args,
            new ToolExecutor.Context(
                lease.runId(),
                lease.sessionId(),
                action.path("id").asText(),
                action.path("operation_key").asText(action.path("id").asText()),
                cfg,
                action.path("execution_context")));
  }

  // An optional read uses the same executor, authorization, durable ledger and budget as model
  // calls.
  void prepareKnowledge() {
    if (!checkpoint.has("prefetch_query") || checkpoint.has("prefetch")) return;
    var args = Json.obj("query", checkpoint.path("prefetch_query"));
    var cfg = Json.obj();
    for (var tool : config.path("tools"))
      if (tool.path("name").asText().equals("search_knowledge")
          && dev.iris.authorization.Policy.knowledgeTool(tool))
        cfg.setAll((ObjectNode) tool.deepCopy());
    if (cfg.isEmpty()) throw new Failure(403, "TOOL_NOT_ALLOWED", "未绑定知识库");
    cfg.withObject("parameters").set("knowledge_ids", config.at("/agent/prefetch_knowledge_bases"));
    Schemas.validate(cfg.path("input_schema"), args);
    policy(cfg, args);
    RunAuthority.forLease(lease);
    String callId = "prefetch_" + lease.runId();
    var action =
        lease.write(
            () -> {
              var run = lease.run();
              var existing =
                  db.optional(
                      "SELECT * FROM iris_action WHERE run_id=? AND provider_tool_call_id=?",
                      lease.runId(),
                      callId);
              if (existing != null) return existing;
              if (run.path("tool_calls").asInt() >= run.at("/budget/max_tool_calls").asInt())
                return null;
              reserveTool();
              return actions.registerAction(Json.obj("id", callId), cfg, args);
            });
    ObjectNode result = Json.obj("status", "skipped", "query", args.path("query"));
    if (action != null) {
      if ("requested".equals(action.path("status").asText())) {
        actions.markExecuting(action);
        JsonNode output;
        String status;
        try {
          output = invokeJava(cfg, args, action);
          status = "succeeded";
        } catch (Failure e) {
          output = Json.obj("error", Json.obj("code", e.code()));
          status = "failed";
        }
        actions.finishAction(action, status, output);
        action = db.one("SELECT * FROM iris_action WHERE id=?", action.path("id").asText());
      }
      if ("failed".equals(action.path("status").asText()))
        result.set("error", action.at("/result/error/code"));
      result.set("action_id", action.path("id"));
      result.set("status", action.path("status"));
      if ("succeeded".equals(action.path("status").asText())) {
        result.set("matches", action.at("/result/matches"));
      }
    }
    checkpoint.set("prefetch", result);
    lease.write(
        () -> {
          lease.saveCheckpoint(checkpoint);
          db.event(
              lease.sessionId(),
              lease.runId(),
              "knowledge.prefetched",
              Json.obj(
                  "action_id",
                  result.path("action_id"),
                  "status",
                  result.path("status"),
                  "matches",
                  result.path("matches").size(),
                  "knowledge_bases",
                  config.at("/agent/prefetch_knowledge_bases")));
          return null;
        });
  }

  void reserveTool() {
    lease.write(
        () -> {
          var r = lease.run();
          if (r.path("tool_calls").asInt() >= r.path("budget").path("max_tool_calls").asInt())
            throw new Failure(422, "TOOL_CALL_LIMIT", "达到工具调用次数上限");
          db.update("UPDATE iris_run SET tool_calls=tool_calls+1 WHERE id=?", lease.runId());
          return null;
        });
  }

  JsonNode skill(String name, JsonNode args) {
    String wanted = Json.required(args, "name");
    for (var s : config.path("skills"))
      if (s.path("name").asText().equals(wanted) || s.path("_config_key").asText().equals(wanted)) {
        if (name.equals("activate_skill")) return RequestComposer.activation(s);
        return new SkillLoader().page(s, args);
      }
    throw new Failure(403, "SKILL_NOT_ALLOWED", "Skill 未启用");
  }

  void appendTool(JsonNode call, JsonNode output) {
    appendTool(call, output, null);
  }

  private void appendTool(JsonNode call, JsonNode output, JsonNode read) {
    lease.write(
        () -> {
          String name = call.at("/function/name").asText();
          if (read != null) {
            if (name.equals("activate_skill") || name.equals("read_skill_resource")) {
              ObjectNode detail = read.deepCopy();
              for (var skill : config.path("skills"))
                if (read.path("name").equals(skill.path("name"))
                    || read.path("name").equals(skill.path("_config_key"))) {
                  detail.set("name", skill.path("name"));
                  detail.set("version_id", skill.path("_version_id"));
                  break;
                }
              if (output.has("next_offset")) detail.set("next_offset", output.path("next_offset"));
              db.event(lease.sessionId(), lease.runId(), "skill.loaded", detail);
            } else
              db.event(lease.sessionId(), lease.runId(), "context.read", Json.obj("tool", name));
          } else if (output.path("status").asText().equals("rejected"))
            db.event(
                lease.sessionId(),
                lease.runId(),
                "tool.rejected",
                Json.obj("tool", name, "code", output.at("/error/code")));
          ((ArrayNode) checkpoint.path("transcript"))
              .add(
                  Json.obj(
                      "role",
                      "tool",
                      "tool_call_id",
                      call.path("id").asText(),
                      "content",
                      output.toString()));
          ((ArrayNode) checkpoint.path("tool_results")).add(output);
          lease.saveCheckpoint(checkpoint);
          return null;
        });
  }

  void policy(JsonNode tool, JsonNode args) {
    for (var p : config.path("policies"))
      if (p.path("tool").asText().equals(tool.path("_config_key").asText())
          && !condition(p.path("condition"), args))
        throw new Failure(422, "POLICY_DENIED", "工具前置条件未满足");
  }

  boolean condition(JsonNode rule, JsonNode args) {
    if (rule.has("all")) {
      for (var n : rule.get("all")) if (!condition(n, args)) return false;
      return true;
    }
    if (rule.has("any")) {
      for (var n : rule.get("any")) if (condition(n, args)) return true;
      return false;
    }
    JsonNode value = args.at(rule.path("path").asText());
    return rule.has("equals")
        ? value.equals(rule.get("equals"))
        : rule.path("exists").asBoolean() == !value.isMissingNode();
  }

  Set<String> allowedHosts() {
    return Set.of(System.getenv().getOrDefault("IRIS_TOOL_ALLOWED_HOSTS", "").split(","));
  }

  JsonNode writeMemory(JsonNode call, JsonNode args) {
    if (!args.path("updates").isArray() || args.path("updates").size() > 100)
      throw new Failure(422, "INVALID_MEMORY_UPDATE", "updates 必须为最多 100 项的数组");
    Set<String> allowed = new HashSet<>();
    memorySubjects().forEach(s -> allowed.add(s.asText()));
    for (var update : args.path("updates")) {
      if (!update.isObject()
          || !update.path("subject").isTextual()
          || !update.path("key").isTextual())
        throw new Failure(422, "INVALID_MEMORY_UPDATE", "subject 与 key 必须为原样的字符串");
      if (!allowed.contains(update.path("subject").asText()))
        throw new Failure(422, "INVALID_MEMORY_SUBJECT", "updates.subject 不在合法身份枚举中");
      if (!update.path("key").asText().matches("[A-Za-z0-9_.-]{1,64}") || !update.has("value"))
        throw new Failure(422, "INVALID_MEMORY_UPDATE", "updates 的 key 或 value 无效");
    }
    return lease.write(
        () -> {
          var state = SessionState.state(lease);
          SessionFacts.verifySources(lease, checkpoint, args.path("updates"));
          SessionFacts.checkNewerChanges(lease, args.path("updates"));
          var audit =
              SessionFacts.apply(
                  state, args.path("updates"), checkpoint, lease.runId(), java.time.Instant.now());
          if (!args.path("updates").isEmpty())
            db.event(lease.sessionId(), lease.runId(), "memory.updated", audit);
          SessionState.save(lease, state);
          ObjectNode output =
              Json.obj("status", "succeeded", "applied_count", args.path("updates").size());
          appendTool(call, output);
          return output;
        });
  }

  private void rejectFinal(JsonNode call, Failure error) {
    if (checkpoint.has("correction") || OutputContract.requiresRespond(config.path("agent")))
      throw error;
    if (!Set.of("INVALID_MODEL_OUTPUT", "SCHEMA_VALIDATION").contains(error.code())) throw error;
    lease.write(
        () -> {
          db.event(
              lease.sessionId(),
              lease.runId(),
              "response.rejected",
              Json.obj(
                  "code",
                  error.code(),
                  "call_id",
                  call.path("id"),
                  "round",
                  lease.run().path("model_calls")));
          return null;
        });
    appendTool(
        call,
        Json.obj(
            "status",
            "rejected",
            "error",
            Json.obj("code", error.code(), "message", error.getMessage())));
  }
}
