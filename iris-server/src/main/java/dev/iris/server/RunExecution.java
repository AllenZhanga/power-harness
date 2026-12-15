package dev.iris.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import dev.iris.api.*;
import dev.iris.core.*;
import dev.iris.modeladapters.*;
import dev.iris.spi.*;
import dev.iris.storagejdbc.Database;
import dev.iris.storagejdbc.TenantQuota;
import dev.iris.tools.JavaToolRegistry;
import java.util.*;

/** Per-lease runtime port. Owns model attempts, streaming, review and terminal delivery. */
final class RunExecution implements RuntimePort {
  static final int CHECKPOINT_VERSION = 5;
  private final RunLease lease;
  private final long tenant;
  private final Database db;
  private final Secrets secrets;
  private final MediaService media;
  private final RunStreams streams;
  private final RequestComposer composer = new RequestComposer();
  private final ToolEvidence evidence;
  private final RunTools tools;
  private final boolean requireRespond;
  final ObjectNode config;
  private final ObjectNode checkpoint;
  private ObjectNode contextUsage;
  private final long started = System.nanoTime();

  RunExecution(
      RunLease lease,
      ObjectNode session,
      ConfigService configs,
      Secrets secrets,
      MediaService media,
      JavaToolRegistry javaTools,
      RunStreams streams) {
    this.lease = lease;
    this.tenant = session.path("tenant_id").asLong();
    this.db = lease.db();
    this.secrets = secrets;
    this.media = media;
    this.streams = streams;
    this.evidence = new ToolEvidence(db);
    config = (ObjectNode) session.path("config_snapshot");
    requireRespond = OutputContract.requiresRespond(config.path("agent"));
    dev.iris.session.PromptTemplates.validateAgent(config.path("agent"));
    config.path("tools").forEach(ToolContract::validate);
    if (!config.path("effective").isObject())
      config.set("effective", configs.effectiveSettings(config));
    RunHistory history = new RunHistory(lease, config, composer, evidence);
    var run = lease.run();
    if (run.path("checkpoint").isObject()) {
      if (run.path("checkpoint").path("engine_version").asInt() != CHECKPOINT_VERSION)
        throw new Failure(409, "CHECKPOINT_ENGINE_CHANGED", "运行检查点属于旧引擎，请新建运行；历史记录仍可查看");
      checkpoint = (ObjectNode) run.path("checkpoint").deepCopy();
    } else checkpoint = history.initial(session, run);

    tools =
        new RunTools(
            lease,
            history,
            config,
            checkpoint,
            composer,
            new ActionStore(lease, streams),
            javaTools,
            secrets);
  }

  @Override
  public boolean executeTools(ArrayNode calls) {
    // Validate the entire batch before dispatch. A mixed response must not execute side effects.
    if (requireRespond) {
      for (var call : calls) {
        boolean respond = call.at("/function/name").asText().equals("respond");
        if (respond && calls.size() != 1)
          throw new Failure(422, "MIXED_RESPONSE", "respond 必须单独提交，混合调用未执行");
        if (!respond && checkpoint.has("correction"))
          throw new Failure(422, "INVALID_MODEL_OUTPUT", "纠正时只能单独调用 respond");
      }
    }
    return tools.executeTools(calls, this, started);
  }

  @Override
  public ObjectNode pendingResponse() {
    return PendingResponse.from(
        (ArrayNode) checkpoint.path("transcript"), checkpoint.path("turn_start").asInt());
  }

  @Override
  public void checkActive() {
    lease.guard();
    var run = lease.run();
    long elapsed =
        run.path("active_elapsed_ms").asLong() + (System.nanoTime() - started) / 1_000_000;
    if (elapsed > run.path("budget").path("max_active_duration_ms").asLong())
      throw new Failure(422, "TIME_LIMIT", "达到运行时间上限");
    if (db.count(
            "SELECT COUNT(*) FROM iris_run WHERE id=? AND expires_at<UTC_TIMESTAMP(3)",
            lease.runId())
        > 0) throw new Failure(422, "TIME_LIMIT", "运行已到期");
  }

  private final Map<Integer, String> streamNames = new HashMap<>();
  private final Map<Integer, ReplyStreamDecoder> replyDecoders = new HashMap<>();
  private String streamCall = "";

  @Override
  public void modelDelta(String callId, ObjectNode delta) {
    lease.guard();
    if (!streamCall.equals(callId)) {
      streamCall = callId;
      streamNames.clear();
      replyDecoders.clear();
      streams.publish(
          lease.runId(), "reply.reset", Json.obj("run_id", lease.runId(), "call_id", callId));
    }
    if (requireRespond) return;
    // Stream public reply prefixes only; business results await final schema validation.
    if (delta.path("content").isTextual()
        && !config.path("agent").path("output_format").asText("text").equals("json"))
      streamReply(callId, delta.path("content").asText());
    for (var call : delta.path("tool_calls")) {
      int index = call.path("index").asInt();
      if (call.path("function").hasNonNull("name"))
        streamNames.merge(index, call.path("function").path("name").asText(), String::concat);
      if (streamNames.getOrDefault(index, "").equals("respond")
          && RequestComposer.builtin(config, "respond")) {
        String piece =
            replyDecoders
                .computeIfAbsent(index, i -> new ReplyStreamDecoder())
                .accept(call.path("function").path("arguments").asText(""));
        if (!piece.isEmpty()) streamReply(callId, piece);
      }
    }
  }

  void streamReply(String callId, String piece) {
    if (piece.isEmpty() || ReplyGuardrail.enabled(config)) return;
    streams.publish(
        lease.runId(),
        "reply.delta",
        Json.obj("run_id", lease.runId(), "call_id", callId, "delta", piece));
  }

  @Override
  public ModelClient.Request request() {
    tools.prepareKnowledge();
    var r = lease.run();
    ArrayNode definitions = tools.definitions();
    if (checkpoint.has("correction") && requireRespond) {
      for (int i = definitions.size() - 1; i >= 0; i--)
        if (!definitions.get(i).at("/function/name").asText().equals("respond"))
          definitions.remove(i);
    } else if (checkpoint.has("correction")) {
      var blocked = new HashSet<>(List.of("update_task", "write_memory"));
      for (var t : config.path("tools"))
        if (ToolContract.writing(t)) blocked.add(t.path("name").asText());
      for (int i = definitions.size() - 1; i >= 0; i--)
        if (blocked.contains(definitions.get(i).at("/function/name").asText()))
          definitions.remove(i);
    }
    ObjectNode context = (ObjectNode) checkpoint.path("context").deepCopy();
    contextUsage =
        Json.obj(
            "history",
            checkpoint.path("history_strategy").asText("none"),
            "budget",
            r.at("/budget/max_input_chars"));
    if (context.has("memory") || context.has("tasks")) {
      var state = SessionState.state(lease);
      if (context.has("memory")) {
        ObjectNode memory = (ObjectNode) context.path("memory");
        var projection =
            SessionFacts.project(
                state,
                config,
                checkpoint.path("current_messages"),
                r.at("/budget/max_input_chars").asInt());
        projection.apply(memory);
        contextUsage
            .put("selected_facts", projection.selected())
            .put("omitted_facts", projection.omitted());
      }
      if (context.has("tasks")) context.set("tasks", SessionTasks.view(state, checkpoint, config));
    }
    if (RequestComposer.enabled(config, "history"))
      context.set(
          "tool_evidence",
          evidence.index(
              lease.sessionId(),
              r.path("run_seq").asLong(),
              r.path("budget").path("max_input_chars").asInt(),
              ReplyGuardrail.requiresEvidence(config)));
    ObjectNode budget = (ObjectNode) r.path("budget").deepCopy();
    budget.put(
        "remaining_model_calls",
        Math.max(0, budget.path("max_model_calls").asInt() - r.path("model_calls").asInt()));
    budget.put(
        "remaining_tool_calls",
        Math.max(0, budget.path("max_tool_calls").asInt() - r.path("tool_calls").asInt()));
    int toolChars = definitions.toString().length();
    ArrayNode prefix = composer.prefix(config, context, budget);
    ArrayNode messages =
        RunHistory.requestMessages(
            prefix, checkpoint, budget.path("max_input_chars").asInt() - toolChars, contextUsage);
    RequestComposer.addCandidates(
        messages,
        prefix.size(),
        checkpoint.path("prefetch"),
        RequestComposer.instruction(config, "prefetch"),
        budget.path("max_input_chars").asInt() - toolChars,
        contextUsage);
    if (checkpoint.has("prefetch")) {
      var prepared = checkpoint.withObject("prefetch");
      prepared.put(
          "visible",
          Math.max(
              prepared.path("visible").asInt(), contextUsage.at("/prefetch/included").asInt()));
    }
    contextUsage.put("message_chars", messages.toString().length()).put("tool_chars", toolChars);
    media.resolveTranscript(messages, lease.appId(), config, lease.runId());
    return new ModelClient.Request(
        (ObjectNode) config.path("model"),
        messages,
        definitions,
        r.path("budget").path("max_output_tokens_per_call").asInt());
  }

  @Override
  public String reserveModel(ModelClient.Request request) {
    return reserveAttempt(request, "chat");
  }

  private String reserveAttempt(ModelClient.Request request, String type) {
    return lease.write(
        () -> {
          var r = lease.run();
          int calls = r.path("model_calls").asInt();
          if (calls >= r.path("budget").path("max_model_calls").asInt())
            throw new Failure(422, "MODEL_CALL_LIMIT", "达到模型调用次数上限");
          String id = Json.id("call");
          TenantQuota.reserve(db, tenant, id, type, request.model(), ModelQuota.estimate(request));
          db.update("UPDATE iris_run SET model_calls=model_calls+1 WHERE id=?", lease.runId());
          // Store references/digests instead of inlining image/audio bytes in trace records.
          ObjectNode attemptConfig = config.deepCopy();
          attemptConfig.set("model", request.model());
          ObjectNode explanation =
              composer.explain(
                  attemptConfig, request.messages(), request.tools(), r.path("budget"));
          explanation.put("stage", type);
          if (type.equals("chat") && contextUsage != null)
            explanation.set("context_usage", contextUsage);
          if (type.equals("guardrail")) {
            explanation
                .withObject("sources")
                .put(
                    "model_selection",
                    config.path("agent").path("guardrail").hasNonNull("model")
                        ? "agent.guardrail.model"
                        : config.path("agent").hasNonNull("model")
                            ? "agent.model"
                            : "workspace.default_model");
            explanation.withObject("sources").put("output_format", "guardrail_decision");
            explanation.withObject("parameters").put("stream", false).remove("stream_options");
          }
          JsonNode safe = media.traceSnapshot(explanation);
          db.update(
              "INSERT INTO"
                  + " iris_model_call(id,run_id,round_no,model_version_id,request_snapshot_json,call_type)"
                  + " VALUES(?,?,?,?,?,?)",
              id,
              lease.runId(),
              calls + 1,
              request.model().path("_version_id").asText(),
              safe.toString(),
              type);
          db.event(
              lease.sessionId(),
              lease.runId(),
              "model.started",
              Json.obj("call_id", id, "round", calls + 1));
          return id;
        });
  }

  @Override
  public void recordModel(String id, ModelClient.Response response) {
    recordAttempt(id, response, true);
  }

  private void recordAttempt(String id, ModelClient.Response response, boolean agentResponse) {
    // A completed provider call remains billable if the run lost its lease in transit.
    TenantQuota.settle(db, id, response.usage());
    lease.write(
        () -> {
          if (agentResponse) ((ArrayNode) checkpoint.path("transcript")).add(response.message());
          db.update(
              "UPDATE iris_model_call SET"
                  + " status='succeeded',response_snapshot_json=?,usage_json=?,duration_ms=?,finished_at=UTC_TIMESTAMP(3)"
                  + " WHERE id=?",
              response.message().toString(),
              response.usage().toString(),
              response.durationMs(),
              id);
          lease.saveCheckpoint(checkpoint);
          db.event(
              lease.sessionId(),
              lease.runId(),
              "model.completed",
              Json.obj("call_id", id, "usage", response.usage()));
          return null;
        });
  }

  @Override
  public void modelFailed(String id, String code) {
    TenantQuota.release(db, id);
    db.update(
        "UPDATE iris_model_call SET status='failed',error_json=?,finished_at=UTC_TIMESTAMP(3)"
            + " WHERE id=? AND status='started'",
        Json.obj("code", code).toString(),
        id);
  }

  @Override
  public void finishText(String text) {
    finish(OutputContract.nativeOutput(config.path("agent"), text));
  }

  private void reviewReply(ObjectNode value) {
    if (!ReplyGuardrail.enabled(config)) return;
    boolean evidenceRequired = ReplyGuardrail.requiresEvidence(config);
    var sources = evidenceRequired ? ReviewEvidence.collect(lease, config, checkpoint) : Json.obj();
    var context = evidenceRequired ? ReviewEvidence.context(lease, checkpoint, config) : Json.obj();
    String digest =
        Json.sha256(
            Json.canonical(
                evidenceRequired
                    ? Json.obj("candidate", value, "evidence", sources, "context", context)
                    : value));
    JsonNode decision = checkpoint.path("guardrail");
    if (!digest.equals(decision.path("candidate_sha256").asText())) {
      checkActive();
      var request =
          ReplyGuardrail.request(
              config,
              value,
              Json.MAPPER.valueToTree(
                  db.rows(
                      "SELECT sender_id,sender_name,parts_json FROM iris_message WHERE run_id=?"
                          + " AND actor='user' ORDER BY message_seq",
                      lease.runId())),
              lease.run().path("budget"),
              sources,
              context);
      String callId = reserveAttempt(request, "guardrail");
      streams.publish(lease.runId(), "guardrail.reviewing", Json.obj("run_id", lease.runId()));
      ModelClient.Response response;
      try {
        ModelClient client = ModelClients.chat(request.model(), secrets);
        response = client.generate(request);
      } catch (Exception unavailable) {
        modelFailed(
            callId,
            unavailable instanceof Failure failure ? failure.code() : "GUARDRAIL_UNAVAILABLE");
        throw new Failure(502, "GUARDRAIL_UNAVAILABLE", "护栏审查失败，回复未交付");
      }
      recordAttempt(callId, response, false);
      checkActive();
      ObjectNode reviewed = ReplyGuardrail.decision(response.message(), evidenceRequired);
      if (evidenceRequired) {
        var historical = Json.arr();
        sources
            .fields()
            .forEachRemaining(
                e -> {
                  if (e.getValue().path("historical").asBoolean()) historical.add(e.getKey());
                });
        reviewed.set("historical", historical);
        reviewed.put("context_sha256", Json.sha256(Json.canonical(context)));
        reviewed.put("evidence_sha256", Json.sha256(Json.canonical(sources)));
      }
      reviewed.put("candidate_sha256", digest);
      reviewed.put("call_id", callId);
      lease.write(
          () -> {
            checkpoint.set("guardrail", reviewed);
            lease.saveCheckpoint(checkpoint);
            db.event(
                lease.sessionId(),
                lease.runId(),
                "guardrail.reviewed",
                Json.obj(
                    "call_id",
                    callId,
                    "decision",
                    reviewed.path("decision"),
                    "claim",
                    reviewed.path("claim")));
            return null;
          });
      decision = reviewed;
    }
    if (evidenceRequired) ReviewEvidence.verify(decision, sources);
    if (!decision.path("decision").asText().equals("allow"))
      throw new Failure(422, "OUTPUT_BLOCKED", "回复未通过安全护栏，原文未交付");
  }

  @Override
  public void finish(ObjectNode rawValue) {
    var value = OutputContract.normalize(config.path("agent"), rawValue);
    if (value.has("result")) Schemas.validate(config.path("output_schema"), value.path("result"));
    reviewReply(value);
    lease.write(
        () -> {
          if (ReplyGuardrail.requiresEvidence(config)) {
            var current = ReviewEvidence.collect(lease, config, checkpoint);
            var review = checkpoint.path("guardrail");
            if (!Json.sha256(Json.canonical(current))
                .equals(review.path("evidence_sha256").asText())) throw ReviewEvidence.blocked();
            ReviewEvidence.verify(review, current);
            if (!Json.sha256(Json.canonical(ReviewEvidence.context(lease, checkpoint, config)))
                .equals(review.path("context_sha256").asText())) throw ReviewEvidence.blocked();
          }
          if (value.has("reply")) media.validateReply(value.path("reply"), lease.appId());
          if (value.has("result"))
            Schemas.validate(config.path("output_schema"), value.path("result"));
          var session = db.one("SELECT * FROM iris_session WHERE id=?", lease.sessionId());
          var state = (ObjectNode) session.path("working_state").deepCopy();
          var context = (ObjectNode) session.path("context").deepCopy();
          var supplemental = lease.run().path("input_context");
          if (!supplemental.isEmpty())
            context.set(
                lease.runId(), Json.obj("context", supplemental, "source_run_id", lease.runId()));
          ObjectNode result = Json.obj();
          String replyId = null;
          if (value.has("reply")) {
            replyId = Json.id("reply");
            db.update(
                "INSERT INTO iris_reply(id,session_id,run_id,parts_json) VALUES(?,?,?,?)",
                replyId,
                lease.sessionId(),
                lease.runId(),
                value.path("reply").toString());
            result.put("reply_id", replyId);
            result.set("reply", value.path("reply"));
          }
          if (value.has("result")) result.set("result", value.path("result"));
          if (value.path("status").asText().equals("handoff"))
            result.set(
                "handoff",
                value.path("handoff").isObject()
                    ? value.path("handoff")
                    : Json.obj("reason", value.path("reply")));
          db.update(
              "UPDATE iris_run SET"
                  + " status=?,stop_reason=NULL,result_json=?,active_elapsed_ms=active_elapsed_ms+?,lease_until=NULL,version=version+1"
                  + " WHERE id=?",
              value.path("status").asText(),
              result.toString(),
              (System.nanoTime() - started) / 1_000_000,
              lease.runId());
          db.update(
              "UPDATE iris_session SET"
                  + " context_json=?,working_state_json=?,active_run_id=NULL,version=version+1,updated_at=UTC_TIMESTAMP(3)"
                  + " WHERE id=?",
              context.toString(),
              state.toString(),
              lease.sessionId());
          if (replyId != null)
            db.event(
                lease.sessionId(), lease.runId(), "reply.generated", Json.obj("reply_id", replyId));
          db.event(
              lease.sessionId(),
              lease.runId(),
              "run.stopped",
              Json.obj("status", value.path("status")));
          return null;
        });
  }

  @Override
  public boolean correct(Failure failure, ObjectNode message) {
    boolean reviewError =
        ReplyGuardrail.canCorrect(config)
            && Set.of("OUTPUT_BLOCKED", "OUTPUT_UNGROUNDED").contains(failure.code());
    if (checkpoint.has("correction") || !(reviewError || responseError(failure))) return false;
    var calls = message.path("tool_calls");
    if (!calls.isEmpty()
        && !failure.code().equals("MIXED_RESPONSE")
        && (calls.size() != 1 || !"respond".equals(calls.at("/0/function/name").asText())))
      return false;
    checkActive();
    var r = lease.run();
    int needed = ReplyGuardrail.enabled(config) ? 2 : 1;
    if (r.path("model_calls").asInt() + needed > r.at("/budget/max_model_calls").asInt())
      return false;
    var feedback =
        Json.obj(
            "code",
            failure.code(),
            "message",
            failure.getMessage(),
            "reason",
            checkpoint.at("/guardrail/reason"),
            "instruction",
            RequestComposer.instruction(config, "correction"));
    var entries = Json.arr();
    if (calls.isEmpty()) entries.add(Json.obj("role", "user", "content", feedback.toString()));
    for (var call : calls)
      entries.add(
          Json.obj(
              "role", "tool", "tool_call_id", call.path("id"), "content", feedback.toString()));
    return lease.write(
        () -> {
          checkpoint.set("correction", feedback);
          checkpoint.remove("guardrail");
          checkpoint.withArray("transcript").addAll(entries);
          lease.saveCheckpoint(checkpoint);
          db.event(lease.sessionId(), lease.runId(), "response.correction", feedback);
          return true;
        });
  }

  private boolean responseError(Failure failure) {
    return requireRespond
        && Set.of(
                "RESPOND_REQUIRED",
                "MIXED_RESPONSE",
                "EMPTY_MODEL_OUTPUT",
                "INVALID_MODEL_OUTPUT",
                "SCHEMA_VALIDATION")
            .contains(failure.code());
  }

  @Override
  public void fail(String code, String message) {
    if (code.equals("LEASE_LOST")) return;
    try {
      lease.write(
          () -> {
            boolean limit = code.endsWith("LIMIT");
            ActionStore.cancelUnstarted(db, lease.runId());
            db.update(
                "UPDATE iris_run SET"
                    + " status=?,stop_reason=?,error_json=?,lease_until=NULL,active_elapsed_ms=active_elapsed_ms+?,version=version+1"
                    + " WHERE id=?",
                limit ? "limit_reached" : "failed",
                code,
                Json.obj("code", code, "message", message).toString(),
                (System.nanoTime() - started) / 1_000_000,
                lease.runId());
            db.update(
                "UPDATE iris_session SET active_run_id=NULL WHERE id=? AND active_run_id=?",
                lease.sessionId(),
                lease.runId());
            db.event(lease.sessionId(), lease.runId(), "run.stopped", Json.obj("code", code));
            return null;
          });
    } catch (Failure ignored) {
    }
  }
}
