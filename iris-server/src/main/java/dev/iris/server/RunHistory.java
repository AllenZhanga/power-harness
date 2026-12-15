package dev.iris.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import dev.iris.api.*;
import dev.iris.session.ContextAssembler;
import dev.iris.session.PromptTemplates;
import dev.iris.storagejdbc.Database;
import java.util.*;

/** Builds the initial model view and resolves history reads within the same run horizon. */
final class RunHistory {
  private final RunLease lease;
  private final Database db;
  private final ObjectNode config;
  private final RequestComposer composer;
  private final ToolEvidence evidence;
  private final ContextAssembler assembler = new ContextAssembler();

  RunHistory(RunLease lease, ObjectNode config, RequestComposer composer, ToolEvidence evidence) {
    this.lease = lease;
    this.db = lease.db();
    this.config = config;
    this.composer = composer;
    this.evidence = evidence;
  }

  private static ObjectNode assistant(ObjectNode source, JsonNode content) {
    return Json.obj(
        "role",
        "assistant",
        "content",
        content,
        "_source_message_id",
        source.path("id"),
        "_run_seq",
        source.path("run_seq"));
  }

  // Rows arrive newest first. Bound by actual serialized size including keys and escaping.
  private static void addRecent(ArrayNode items, ObjectNode entry, int chars) {
    if (items.size() >= 20) return;
    items.insert(0, entry);
    if (items.toString().length() > chars) items.remove(0);
  }

  private static ObjectNode recentContext(JsonNode stored, int chars) {
    ObjectNode selected = Json.obj();
    List<String> ids = new ArrayList<>();
    stored.fieldNames().forEachRemaining(ids::add);
    for (String id : ids.reversed()) {
      if (selected.size() >= 20) break;
      selected.set(id, stored.path(id));
      if (selected.toString().length() > chars - 24) selected.remove(id);
    }
    if (selected.size() < ids.size()) selected.put("omitted", ids.size() - selected.size());
    return selected;
  }

  private record Inputs(
      List<ObjectNode> messages,
      Map<Long, Integer> lastInput,
      ObjectNode participants,
      ArrayNode current,
      String query) {}

  private Inputs inputs(ObjectNode run) {
    var inputs = new ArrayList<ObjectNode>();
    boolean identify =
        RequestComposer.enabled(config, "context") || RequestComposer.enabled(config, "memory");
    var lastInput = new HashMap<Long, Integer>();
    Set<String> currentIds = new HashSet<>();
    run.path("input_message_ids").forEach(id -> currentIds.add(id.asText()));
    ObjectNode participantMap = Json.obj();
    ArrayNode currentMessages = Json.arr();
    String query = "";
    for (var message :
        db.rows(
            "SELECT m.*,r.run_seq FROM iris_message m LEFT JOIN iris_run r ON r.id=m.run_id WHERE"
                + " m.session_id=? AND m.source_reply_id IS NULL AND (m.run_id IS NULL OR"
                + " r.run_seq<=?) ORDER BY m.message_seq",
            lease.sessionId(),
            run.path("run_seq").asLong())) {
      JsonNode content = message.path("parts");
      ObjectNode source =
          Json.obj(
              "sender_id", message.path("sender_id").asText("default"),
              "message_id", message.path("id"),
              "current", currentIds.contains(message.path("id").asText()),
              "content", content);
      if (message.hasNonNull("sender_name")) source.set("sender_name", message.path("sender_name"));
      if (message.path("actor").asText().equals("user")) {
        String sender = source.path("sender_id").asText();
        var participant =
            participantMap.has(sender)
                ? (ObjectNode) participantMap.path(sender)
                : Json.obj("sender_id", sender);
        if (source.has("sender_name")) participant.set("sender_name", source.path("sender_name"));
        participantMap.set(sender, participant);
        if (source.path("current").asBoolean()) {
          currentMessages.add(Json.obj("message_id", message.path("id"), "sender_id", sender));
          if (!config.at("/agent/prefetch_knowledge_bases").isEmpty()) query = queryText(content);
        }
      }
      ObjectNode entry =
          message.path("actor").asText().equals("assistant")
              ? Json.obj("role", "assistant", "content", content)
              : assembler.userMessage(source, identify);
      entry.put("_source_message_id", message.path("id").asText());
      entry.put("_current", currentIds.contains(message.path("id").asText()));
      entry.put("_run_seq", message.path("run_seq").asLong());
      inputs.add(entry);
      if (message.hasNonNull("run_seq"))
        lastInput.put(message.path("run_seq").asLong(), inputs.size() - 1);
    }
    return new Inputs(inputs, lastInput, participantMap, currentMessages, query);
  }

  // Never send other speakers, hidden attributes or attachment references to retrieval models.
  static String queryText(JsonNode content) {
    var text = new StringJoiner("\n");
    if (content.isTextual()) text.add(content.asText());
    else
      for (var part : content)
        if ("text".equals(part.path("type").asText())) text.add(part.path("text").asText(""));
    String query = text.toString().strip();
    return query.length() <= 2000 ? query : "";
  }

  ObjectNode initial(ObjectNode session, ObjectNode run) {
    int maxChars = run.path("budget").path("max_input_chars").asInt();
    long seq = run.path("run_seq").asLong();
    var input = inputs(run);
    var answers = new HashMap<Integer, ObjectNode>();
    var lastInput = input.lastInput();
    var inputs = input.messages();
    var currentMessages = input.current();
    var participantMap = input.participants();
    // Anchor replies to their last input, never to the time a delivery receipt arrived.
    // Imported messages without a run retain their original relative order.
    ArrayNode priorReplies = Json.arr();
    int unconfirmed = 0;
    for (var reply :
        db.rows(
            """
            SELECT COALESCE(m.id,p.id) AS id, COALESCE(m.parts_json,p.parts_json) AS parts_json,
                   p.delivery_status,r.run_seq,p.id AS reply_id
            FROM iris_reply p JOIN iris_run r ON r.id=p.run_id
            LEFT JOIN iris_message m ON m.run_id=p.run_id AND m.source_reply_id=p.id
            WHERE p.session_id=? AND r.run_seq<? ORDER BY r.run_seq DESC
            """,
            lease.sessionId(),
            seq)) {
      var pos = lastInput.get(reply.path("run_seq").asLong());
      if (pos != null) answers.put(pos, assistant(reply, reply.path("parts")));
      if (Set.of("generated", "failed").contains(reply.path("delivery_status").asText())) {
        unconfirmed++;
        addRecent(
            priorReplies,
            Json.obj(
                "reply_id",
                reply.path("reply_id"),
                "delivery_status",
                reply.path("delivery_status")),
            Math.min(3000, maxChars / 20));
      }
    }

    ArrayNode priorResults = Json.arr();
    int results = 0;
    for (var previous :
        db.rows(
            """
            SELECT id,run_seq,result_json FROM iris_run WHERE session_id=? AND run_seq<?
              AND status='completed' AND result_json IS NOT NULL ORDER BY run_seq DESC
            """,
            lease.sessionId(),
            seq)) {
      if (!previous.path("result").has("result")) continue;
      results++;
      String text = previous.at("/result/result").toString();
      ObjectNode excerpt =
          Json.obj(
              "source_run_id",
              previous.path("id"),
              "result_excerpt",
              text.substring(0, Math.min(text.length(), 800)),
              "complete",
              text.length() <= 800);
      addRecent(
          priorResults,
          excerpt.deepCopy().put("delivery_status", "generated"),
          Math.min(8000, maxChars / 8));
      var pos = lastInput.get(previous.path("run_seq").asLong());
      if (pos != null && !previous.path("result").has("reply"))
        answers.put(
            pos,
            assistant(
                previous, TextNode.valueOf(text.length() <= 800 ? text : excerpt.toString())));
    }
    ArrayNode history = Json.arr();
    for (int i = 0; i < inputs.size(); i++) {
      history.add(inputs.get(i));
      if (answers.containsKey(i)) history.add(answers.get(i));
    }

    // Keep authoritative state intact. Only the prompt projection is bounded.
    ObjectNode memory = (ObjectNode) session.path("working_state").deepCopy();
    memory.remove(List.of("tasks", "fact_revision"));
    SessionFacts.project(session.path("working_state"), config, currentMessages, maxChars)
        .apply(memory);
    memory.set("prior_replies", priorReplies);
    if (unconfirmed > priorReplies.size())
      memory.put("prior_replies_omitted", unconfirmed - priorReplies.size());
    JsonNode agent = config.path("agent");
    if (!PromptTemplates.references(agent, "prior_results")) {
      memory.set("prior_results", priorResults);
      if (results > priorResults.size())
        memory.put("prior_results_omitted", results - priorResults.size());
    }
    ObjectNode priorSupplemental =
        recentContext(session.path("context"), Math.min(12000, maxChars / 8));
    if (!PromptTemplates.references(agent, "context"))
      memory.set("supplemental", priorSupplemental);

    ArrayNode participants = Json.arr(), subjects = Json.arr().add("case");
    participantMap
        .elements()
        .forEachRemaining(
            p -> {
              participants.add(p);
              subjects.add(p.path("sender_id"));
            });
    ObjectNode context =
        Json.obj(
            "memory",
            memory,
            "supplemental",
            run.path("input_context"),
            "participants",
            participants,
            "current_messages",
            currentMessages,
            "allowed_memory_subjects",
            subjects);
    if (RequestComposer.builtin(config, "update_task"))
      context.set("tasks", SessionTasks.view(session.path("working_state"), context, config));
    if (!RequestComposer.enabled(config, "memory")) context.remove("memory");
    if (!priorSupplemental.isEmpty()) context.set("prior_supplemental", priorSupplemental);
    if (!priorResults.isEmpty()) context.set("prior_results", priorResults);
    if (RequestComposer.enabled(config, "history"))
      context.set(
          "tool_evidence",
          evidence.index(
              lease.sessionId(),
              run.path("run_seq").asLong(),
              run.path("budget").path("max_input_chars").asInt(),
              ReplyGuardrail.requiresEvidence(config)));
    context.set("budget", run.path("budget"));
    context.set(
        "variables",
        config.path("agent").path("variables").isObject()
            ? config.path("agent").path("variables")
            : Json.obj());
    ObjectNode initialBudget = (ObjectNode) run.path("budget").deepCopy();
    initialBudget.put(
        "remaining_model_calls",
        initialBudget.path("max_model_calls").asInt() - run.path("model_calls").asInt());
    initialBudget.put(
        "remaining_tool_calls",
        initialBudget.path("max_tool_calls").asInt() - run.path("tool_calls").asInt());
    ArrayNode prefix = composer.prefix(config, context, initialBudget);
    boolean compact =
        RequestComposer.enabled(config, "history")
            || RequestComposer.builtin(config, "update_task")
            || RequestComposer.builtin(config, "read_memory")
            || PromptTemplates.references(agent, "memory");
    var view =
        assembler.assembleView(
            prefix,
            "",
            compact,
            history,
            run.path("budget").path("max_input_chars").asInt()
                - Json.stringify(composer.tools(config, subjects)).length());
    ArrayNode transcript = view.messages();
    ObjectNode cp =
        Json.obj(
            "engine_version",
            RunExecution.CHECKPOINT_VERSION,
            "history_strategy",
            view.summary().path("strategy"),
            "turn_start",
            transcript.size(),
            "prefix_count",
            prefix.size(),
            "context",
            context,
            "transcript",
            transcript,
            "tool_results",
            Json.arr(),
            "participants",
            participants,
            "current_messages",
            currentMessages);
    if (compact) {
      // A later tool result may require more room. Pin the start of the entire input batch.
      for (int i = 0; i < history.size(); i++) {
        if (!history.get(i).path("_current").asBoolean()) continue;
        if (i > 0) {
          ArrayNode ids = Json.arr();
          for (int j = Math.max(0, i - 20); j < i; j++)
            ids.add(history.get(j).path("_source_message_id"));
          cp.set(
              "prior_window",
              Json.obj(
                  "input_start",
                  transcript.size() - (history.size() - i),
                  "prior_count",
                  i,
                  "source_ids",
                  ids));
        }
        break;
      }
    }
    if (!input.query().isBlank()) cp.put("prefetch_query", input.query());
    for (var skill : config.path("skills"))
      if (RequestComposer.resident(agent, skill))
        cp.withObject("skill_reads")
            .set(
                "resident:" + skill.path("_version_id").asText(),
                Json.obj("name", skill.path("_config_key"), "resident", true));
    saveInitial(session, run, cp, memory, context, view.summary());
    return cp;
  }

  // Re-budget old messages only. Never rewrite the durable transcript or split a tool exchange.
  static ArrayNode requestMessages(
      ArrayNode prefix, ObjectNode checkpoint, int maxChars, ObjectNode metrics) {
    var transcript = (ArrayNode) checkpoint.path("transcript");
    int start = checkpoint.path("prefix_count").asInt();
    ArrayNode messages = prefix.deepCopy();
    for (int i = start; i < transcript.size(); i++) messages.add(transcript.get(i).deepCopy());
    if (messages.toString().length() <= maxChars) return messages;
    JsonNode window = checkpoint.path("prior_window");
    if (window.isObject()) {
      int current = window.path("input_start").asInt();
      var sources = window.path("source_ids");
      // Retain recent complete exchanges before falling back to references only.
      int prior = window.path("prior_count").asInt();
      int first = Math.max(start, current - Math.min(prior, 8));
      if (checkpoint.path("history_strategy").asText().equals("extractive"))
        first = Math.max(first, start + 1);
      for (int from = first; from <= current; from++) {
        if (from < current && !transcript.path(from).path("role").asText().equals("user")) continue;
        int retained = current - from;
        var ids = Json.arr();
        for (int i = 0; i < sources.size() - retained; i++) ids.add(sources.get(i));
        var tail = Json.arr();
        for (int i = from; i < transcript.size(); i++) tail.add(transcript.get(i));
        while (true) {
          var refs =
              Json.obj(
                  "strategy",
                  "references",
                  "source_message_ids",
                  ids,
                  "omitted_count",
                  prior - retained - ids.size());
          messages =
              prefix
                  .deepCopy()
                  .add(Json.obj("role", "user", "content", refs.toString()))
                  .addAll(tail);
          if (messages.toString().length() <= maxChars) {
            metrics
                .put("history", "references")
                .put("retained_history", retained)
                .put("compacted_history", prior - retained);
            return messages.deepCopy();
          }
          if (ids.isEmpty()) break;
          ids.remove(0);
        }
      }
    }
    throw new Failure(422, "CONTEXT_LIMIT", "模型消息与工具定义超出已配置输入预算");
  }

  private void saveInitial(
      ObjectNode session,
      ObjectNode run,
      ObjectNode cp,
      ObjectNode memory,
      ObjectNode context,
      ObjectNode summary) {
    lease.write(
        () -> {
          db.update(
              "UPDATE iris_run SET snapshot_json=?,checkpoint_json=? WHERE id=?",
              Json.obj(
                      "config",
                      config,
                      "memory",
                      memory,
                      "context",
                      context,
                      "input_context",
                      run.path("input_context"),
                      "history_summary",
                      summary)
                  .toString(),
              cp.toString(),
              lease.runId());
          db.update(
              "UPDATE iris_session SET summary_json=? WHERE id=?",
              summary.toString(),
              lease.sessionId());
          if (!run.path("input_context").isEmpty()) {
            ObjectNode ctx = (ObjectNode) session.path("context").deepCopy();
            ctx.set(
                lease.runId(),
                Json.obj("context", run.path("input_context"), "source_run_id", lease.runId()));
            db.update(
                "UPDATE iris_session SET context_json=? WHERE id=?",
                ctx.toString(),
                lease.sessionId());
          }
          return null;
        });
  }

  JsonNode readToolResult(JsonNode args, JsonNode checkpoint) {
    var run = lease.run();
    var output =
        evidence.read(
            lease.sessionId(),
            run.path("run_seq").asLong(),
            args,
            run.path("budget").path("max_input_chars").asInt());
    var source = output.path("source");
    if (ReplyGuardrail.requiresEvidence(config)
        && source.path("run_seq").asLong() < run.path("run_seq").asLong()) {
      if (Set.of("search_knowledge", "read_knowledge").contains(source.path("tool_key").asText()))
        throw new Failure(403, "EVIDENCE_REVOKED", "请按本轮权限重新查询知识库");
      if (ToolContract.writing(source)
          && ReviewEvidence.historical(lease, config, checkpoint, source) == null)
        throw new Failure(403, "EVIDENCE_REVOKED", "历史回执的主体、范围、时效或对象不匹配");
    }
    return output;
  }

  JsonNode readRunResult(JsonNode args) {
    var row =
        db.optional(
            "SELECT id,result_json FROM iris_run WHERE id=? AND session_id=? AND run_seq<? AND"
                + " status='completed'",
            Json.required(args, "run_id"),
            lease.sessionId(),
            lease.run().path("run_seq").asLong());
    if (row == null) throw new Failure(404, "HISTORY_NOT_FOUND", "历史业务结果不在当前范围");
    JsonNode value = row.path("result").path("result");
    String path = args.path("path").asText("");
    try {
      if (!path.isEmpty()) value = value.at(path);
    } catch (IllegalArgumentException e) {
      throw new Failure(400, "INVALID_HISTORY_QUERY", "path 使用 JSON Pointer");
    }
    if (value.isMissingNode()) throw new Failure(404, "HISTORY_NOT_FOUND", "业务结果字段不存在");
    if (value.toString().length()
        > Math.min(16000, lease.run().path("budget").path("max_input_chars").asInt() / 3))
      throw new Failure(422, "RESULT_READ_LIMIT", "结果过大，请使用 path 分段读取");
    return Json.obj("source_run_id", row.path("id"), "result", value);
  }

  JsonNode readHistory(JsonNode args) {
    JsonNode ids = args.path("message_ids");
    if (!ids.isArray() || ids.isEmpty() || ids.size() > 5)
      throw new Failure(422, "INVALID_HISTORY_QUERY", "需要 1–5 个历史消息 ID");
    ArrayNode out = Json.arr();
    long seq = lease.run().path("run_seq").asLong();
    for (var id : ids) {
      var message =
          db.optional(
              "SELECT m.id,m.sender_id,m.actor,m.parts_json FROM iris_message m LEFT JOIN"
                  + " iris_run r ON r.id=m.run_id WHERE m.id=? AND m.session_id=? AND (m.run_id"
                  + " IS NULL OR r.run_seq<=?)",
              id.asText(),
              lease.sessionId(),
              seq);
      if (message == null)
        message =
            db.optional(
                "SELECT p.id,'assistant' AS actor,p.parts_json,p.delivery_status FROM iris_reply"
                    + " p JOIN iris_run r ON r.id=p.run_id WHERE p.id=? AND p.session_id=? AND"
                    + " r.run_seq<?",
                id.asText(),
                lease.sessionId(),
                seq);
      if (message == null) {
        var previous =
            db.optional(
                "SELECT id,result_json FROM iris_run WHERE id=? AND session_id=? AND run_seq<?"
                    + " AND status='completed'",
                id.asText(),
                lease.sessionId(),
                seq);
        if (previous != null
            && previous.path("result").has("result")
            && !previous.path("result").has("reply"))
          message =
              Json.obj(
                  "id",
                  previous.path("id"),
                  "actor",
                  "assistant",
                  "parts",
                  previous.path("result").path("result").toString().length() <= 800
                      ? previous.path("result").path("result").toString()
                      : Json.obj(
                              "source_run_id",
                              previous.path("id"),
                              "result_excerpt",
                              previous.path("result").path("result").toString().substring(0, 800),
                              "complete",
                              false)
                          .toString(),
                  "delivery_status",
                  "generated");
      }
      if (message == null) throw new Failure(404, "HISTORY_NOT_FOUND", "原消息不在当前可读取范围");
      out.add(message);
    }
    return Json.obj("messages", out);
  }
}
