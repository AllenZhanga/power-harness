package dev.iris.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import dev.iris.api.*;
import java.time.Instant;
import java.util.*;

/** Optional planning notes, scoped to the current speakers. */
final class SessionTasks {
  private static final Set<String> CLOSED = Set.of("completed", "cancelled");
  private static final List<String> STATUSES =
      List.of("active", "needs_input", "paused", "completed", "cancelled");
  private static final int MAX_TASKS = 16;

  static ObjectNode schema(ArrayNode subjects) {
    var text = Json.obj("type", "string", "maxLength", 320);
    return Json.obj(
        "type",
        "object",
        "additionalProperties",
        false,
        "required",
        List.of("subject", "expected_version", "status"),
        "properties",
        Json.obj(
            "task_id",
            Json.obj("type", "string", "pattern", "^task_[a-f0-9]{32}$"),
            "subject",
            Json.obj("type", "string", "enum", subjects),
            "status",
            Json.obj("type", "string", "enum", STATUSES),
            "expected_version",
            Json.obj("type", "integer", "minimum", 0),
            "skill",
            text,
            "goal",
            text,
            "constraints",
            text,
            "next_step",
            text,
            "missing",
            text));
  }

  private static Failure invalid(String message) {
    return new Failure(422, "INVALID_TASK", message);
  }

  static ObjectNode view(JsonNode state, JsonNode context, JsonNode config) {
    var out = Json.obj();

    for (var task : state.path("tasks")) {
      if (!SessionState.current(context, task.path("subject").asText())) continue;
      ObjectNode visible = task.deepCopy();
      if (config.has("skills")) TaskGuidance.enrich(config, state, visible);
      if (RequestComposer.builtin(config, "read_memory") && visible.path("known").isObject()) {
        var fields = visible.path("known").fields();
        while (fields.hasNext()) {
          var field = fields.next();
          if (field.getValue().toString().length() > 512) {
            visible.withArray("read_memory_keys").add(field.getKey());
            fields.remove();
          }
        }
      }
      out.set(task.path("task_id").asText(), visible);
    }
    return out;
  }

  // Caller holds the session lock. The task mutation and tool response share one checkpoint.
  static ObjectNode update(RunLease lease, JsonNode config, ObjectNode checkpoint, JsonNode args) {
    String subject = Json.required(args, "subject"), status = Json.required(args, "status");
    if (!SessionState.current(checkpoint, subject)) throw invalid("只能更新本轮发言人的任务");
    var state = SessionState.state(lease);
    var tasks = state.withObject("tasks");
    boolean creating = !args.has("task_id");
    String id = creating ? Json.id("task") : Json.required(args, "task_id");
    JsonNode prior = tasks.path(id);
    if (!creating && (!prior.isObject() || !prior.path("subject").asText().equals(subject)))
      throw invalid("任务不可用");
    long version = prior.path("version").asLong();
    if (!args.path("expected_version").canConvertToLong()
        || args.path("expected_version").asLong() != version)
      throw new Failure(409, "TASK_CONFLICT", "任务版本已更新，请按当前版本重试");
    if (CLOSED.contains(prior.path("status").asText()) || (creating && CLOSED.contains(status)))
      throw invalid("不能创建已结束的任务或修改已结束的任务");
    ObjectNode task = creating ? Json.obj("task_id", id, "subject", subject) : prior.deepCopy();
    if (args.has("skill")) task.put("skill", Json.required(args, "skill"));
    for (String field : List.of("goal", "constraints", "next_step", "missing"))
      if (args.has(field)) task.put(field, args.path(field).asText().strip());
    if (task.path("goal").asText().isBlank()) throw invalid("任务目标不能为空");
    if (creating && tasks.size() >= MAX_TASKS) {
      String oldest = null;
      for (var t : tasks)
        if (CLOSED.contains(t.path("status").asText())
            && (oldest == null
                || t.path("updated_at")
                        .asText()
                        .compareTo(tasks.path(oldest).path("updated_at").asText())
                    < 0)) oldest = t.path("task_id").asText();
      if (oldest == null) throw invalid("并行任务已达上限");
      tasks.remove(oldest);
    }
    task.put("version", version + 1)
        .put("status", status)
        .put("source_run_id", lease.runId())
        .put("updated_at", Instant.now().toString());
    var view = task.deepCopy();
    TaskGuidance.enrich(config, state, view);
    tasks.set(id, task);
    SessionState.save(lease, state);
    lease
        .db()
        .event(
            lease.sessionId(),
            lease.runId(),
            "task.updated",
            Json.obj("task_id", id, "status", status, "version", version + 1, "subject", subject));
    return Json.obj("status", "succeeded", "task", view);
  }
}
