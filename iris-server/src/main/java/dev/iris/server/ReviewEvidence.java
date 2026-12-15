package dev.iris.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.iris.api.*;
import dev.iris.identity.Identity;
import dev.iris.knowledge.KnowledgeService;
import java.util.*;

/** Rebuild the evidence set from authorized records, including opt-in historical facts. */
final class ReviewEvidence {
  private static Failure stale() {
    return new Failure(403, "EVIDENCE_REVOKED", "引用资料已失效或权限已变化，未交付回复");
  }

  static ObjectNode context(RunLease lease, ObjectNode checkpoint, JsonNode config) {
    var observations = Json.arr();
    for (var row :
        lease
            .db()
            .rows(
                "SELECT tool_id,result_json FROM iris_action WHERE run_id=? AND status='failed' AND"
                    + " effect='read' ORDER BY id",
                lease.runId())) {
      String code = row.at("/result/error/code").asText("QUERY_FAILED");
      observations.add(Json.obj("tool", row.path("tool_id"), "code", code));
    }
    var context = Json.obj("observations", observations);
    if (RequestComposer.enabled(config, "memory")
        || RequestComposer.builtin(config, "update_task")) {
      var state = SessionState.state(lease);
      if (RequestComposer.builtin(config, "update_task"))
        context.set("tasks", SessionTasks.view(state, checkpoint, config));
      if (RequestComposer.enabled(config, "memory"))
        context.set(
            "facts",
            SessionFacts.project(
                    state,
                    config,
                    checkpoint.path("current_messages"),
                    lease.run().at("/budget/max_input_chars").asInt())
                .facts());
    }
    return context;
  }

  static ObjectNode collect(RunLease lease, JsonNode config) {
    return collect(lease, config, lease.run().path("checkpoint"));
  }

  static ObjectNode collect(RunLease lease, JsonNode config, JsonNode checkpoint) {
    if (Identity.bound().isPresent()) RunAuthority.forLease(lease);
    var db = lease.db();
    var run = lease.run();
    var sources = Json.obj();
    Set<String> libraries = new HashSet<>();
    config.path("agent").path("knowledge_bases").forEach(k -> libraries.add(k.asText()));
    var chunks = new TreeMap<String, JsonNode>();
    for (var a :
        db.rows(
            "SELECT id,tool_id,tool_version_id,arguments_json,effect,status,result_json FROM"
                + " iris_action WHERE session_id=? AND run_id=? AND (status='succeeded' OR"
                + " (effect='write' AND status='failed')) ORDER BY created_at,id",
            lease.sessionId(),
            lease.runId())) {
      String tool = a.path("tool_id").asText();
      var result = a.path("result");
      if (result.isNull()
          || result.isMissingNode()
          || (result.isContainerNode() && result.isEmpty())
          || (result.isTextual() && result.asText().isBlank())) continue;
      if (!Set.of("search_knowledge", "read_knowledge").contains(tool)) {
        ObjectNode source =
            Json.obj(
                "tool",
                tool,
                "effect",
                a.path("effect"),
                "status",
                a.path("status"),
                "result",
                result,
                "arguments",
                a.path("arguments"));
        for (var cfg : config.path("tools"))
          if (cfg.path("_version_id").equals(a.path("tool_version_id"))
              && cfg.path("contract").has("outcome"))
            source.set("business", ToolContract.outcome(cfg, result));
        // Only a contract-confirmed rejection can support a negative fact. Never expose
        // transport errors, failed payloads or rejected identifiers as successful receipts.
        if (a.path("status").asText().equals("failed")) {
          if (!source.at("/business/state").asText().equals("rejected")) continue;
          source.remove("result");
        }
        sources.set(a.path("id").asText(), source);
        continue;
      }
      // Only candidates actually shown to the model can substantiate its reply.
      int remaining =
          a.path("id").equals(checkpoint.at("/prefetch/action_id"))
              ? checkpoint.at("/prefetch/visible").asInt()
              : Integer.MAX_VALUE;
      for (var part : result.path(tool.equals("search_knowledge") ? "matches" : "chunks")) {
        if (remaining-- <= 0) break;
        String id = part.path("chunk_id").asText();
        if (id.isBlank() || !part.path("content").isTextual()) throw stale();
        var prior = chunks.put(id, part.path("content"));
        if (prior != null && !prior.equals(part.path("content"))) throw stale();
      }
    }
    checkpoint
        .path("skill_reads")
        .fields()
        .forEachRemaining(
            entry -> {
              var args = entry.getValue();
              for (var skill : config.path("skills")) {
                String name = args.path("name").asText();
                if (!name.equals(skill.path("name").asText())
                    && !name.equals(skill.path("_config_key").asText())) continue;
                JsonNode content =
                    args.has("path")
                        ? new dev.iris.skills.SkillLoader().page(skill, args).path("content")
                        : skill.path("instructions");
                sources.set(
                    "skill_" + Json.sha256(entry.getKey()).substring(0, 24),
                    Json.obj(
                        "effect",
                        "read",
                        "skill",
                        name,
                        "revision",
                        skill.path("_version_id"),
                        "content",
                        content));
              }
            });
    for (var read : checkpoint.path("history_reads")) {
      var source = historical(lease, config, checkpoint, read);
      if (source != null) sources.set(read.path("action_id").asText(), source);
    }
    if (chunks.isEmpty()) return sources;
    var params = new ArrayList<String>();
    params.add(lease.sessionId());
    params.add(lease.appId());
    params.addAll(chunks.keySet());
    // During delivery hold the current document and library grants through commit.
    var rows =
        db.rows(
            """
            SELECT c.id,c.content,r.scope_json,r.id AS revision_id,d.knowledge_id,d.title,b.app_ids_json
            FROM iris_knowledge_chunk c JOIN iris_knowledge_revision r ON c.revision_id=r.id
            JOIN iris_knowledge_document d ON d.active_revision_id=r.id AND d.id=r.document_id
            JOIN iris_knowledge_base b ON b.id=d.knowledge_id
            JOIN iris_session s ON s.tenant_id=b.tenant_id AND BINARY s.environment=b.environment
            WHERE s.id=? AND s.app_id=? AND d.status='active' AND r.status='ready' AND c.id IN (
            """
                + String.join(",", Collections.nCopies(chunks.size(), "?"))
                + ") LOCK IN SHARE MODE",
            params.toArray());
    if (rows.size() != chunks.size()) throw stale();
    for (var row : rows) {
      String id = row.path("id").asText();
      if (!libraries.contains(row.path("knowledge_id").asText())
          || !KnowledgeService.scopeMatches(row.path("scope"), run.path("execution_context"))
          || !row.path("content").equals(chunks.get(id))) throw stale();
      boolean allowed = row.path("app_ids").isArray() && row.path("app_ids").isEmpty();
      for (var app : row.path("app_ids")) if (app.asText().equals(lease.appId())) allowed = true;
      if (!allowed) throw stale();
      sources.set(
          id,
          Json.obj(
              "effect",
              "read",
              "title",
              row.path("title"),
              "revision",
              row.path("revision_id"),
              "content",
              row.path("content")));
    }
    return sources;
  }

  static ObjectNode historical(
      RunLease lease, JsonNode config, JsonNode checkpoint, JsonNode read) {
    for (var tool : config.path("tools")) {
      int age = tool.at("/contract/history_seconds").asInt();
      if (age <= 0
          || !tool.path("_version_id").equals(read.path("tool_version_id"))
          || !ToolContract.writing(tool)) continue;
      var action =
          lease
              .db()
              .optional(
                  """
                  SELECT a.arguments_json,a.result_json,a.execution_context_json,a.id FROM iris_action a JOIN iris_run r ON r.id=a.run_id
                  WHERE a.id=? AND a.session_id=? AND a.tool_version_id=? AND a.version=? AND a.status='succeeded'
                  AND a.effect='write' AND r.run_seq<? AND a.updated_at>=DATE_SUB(UTC_TIMESTAMP(3),INTERVAL ? SECOND) LOCK IN SHARE MODE
                  """,
                  read.path("action_id").asText(),
                  lease.sessionId(),
                  tool.path("_version_id").asText(),
                  read.path("action_version").asLong(),
                  lease.run().path("run_seq").asLong(),
                  age);
      if (action == null
          || !action
              .at("/execution_context/attributes")
              .equals(lease.run().path("execution_context"))) return null;
      var senders = action.at("/execution_context/sender_ids");
      String subject = senders.size() == 1 ? senders.path(0).textValue() : null;
      if (subject == null || !SessionState.current(checkpoint, subject)) return null;
      var outcome = ToolContract.outcome(tool, action.path("result"));
      if (!outcome.has("receipt")) return null;
      return Json.obj(
          "effect",
          "read",
          "historical",
          true,
          "subject",
          subject,
          "tool",
          tool.path("name"),
          "business",
          outcome,
          "arguments",
          action.path("arguments"));
    }
    return null;
  }

  static void verify(JsonNode decision, JsonNode sources) {
    if (!"allow".equals(decision.path("decision").asText())) return;
    String claim = decision.path("claim").asText();
    boolean write = false, evidence = false;
    for (var ref : decision.path("references")) {
      var source = sources.path(ref.asText());
      if (!source.isObject()) throw blocked();
      evidence = true;
      if ("write".equals(source.path("effect").asText())
          && "succeeded".equals(source.path("status").asText())) write = true;
    }
    boolean valid =
        switch (claim) {
          case "none" -> !evidence;
          case "fact" -> evidence;
          case "operation" -> write;
          default -> false;
        };
    if (!valid) throw blocked();
  }

  static Failure blocked() {
    return new Failure(422, "OUTPUT_UNGROUNDED", "回复缺少有效依据或包含未经核实的承诺，未交付");
  }
}
