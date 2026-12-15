package dev.iris.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import dev.iris.api.*;
import dev.iris.storagejdbc.Database;
import java.util.*;

/** Capture each turn before the next one can mutate session state. */
final class TrialReport {
  static final Set<String> KEYS =
      Set.of(
          "status",
          "statuses",
          "reply_contains",
          "forbid",
          "forbid_tools",
          "skill_reads",
          "actions",
          "task",
          "claim",
          "facts",
          "absent",
          "evidence",
          "applied",
          "state_checks");
  final ArrayNode turns = Json.arr(), checks = Json.arr();
  private final Database db;
  private int firstFailure;
  private long tokens, elapsed;
  private boolean measured = true;

  TrialReport(Database db) {
    this.db = db;
  }

  static void validateCase(JsonNode body) {
    Json.required(body, "name");
    if (!body.path("fixture").path("steps").isArray()
        || body.path("fixture").path("steps").isEmpty()
        || body.path("fixture").path("steps").size() > 100
        || !body.path("expected").isObject())
      throw new Failure(400, "INVALID_TEST_CASE", "用例需要 1–100 个输入步骤和预期条件对象");
    TrialReport.validate(body.path("expected"));
    var fixture = body.path("fixture");
    for (var step : fixture.path("steps"))
      if (step.has("expected")) TrialReport.validate(step.path("expected"));
    if (fixture.has("simulation")) {
      if (!fixture.path("simulation").isObject())
        throw new Failure(400, "INVALID_SIMULATION", "simulation 应按工具名分组");
      fixture.path("simulation").forEach(ToolSimulation::validate);
    }
  }

  static ObjectNode skillCase(JsonNode skill, String name) {
    var entry = skill.path("tests").path(name);
    if (!entry.isObject() || name.isBlank() || name.length() > 100)
      throw new Failure(422, "INVALID_SKILL_CASE", "需要有效的具名 Skill 用例");
    var fixture =
        Json.obj(
            "steps",
            entry.path("steps"),
            "simulation",
            entry.has("simulation") ? entry.path("simulation") : Json.obj());
    var tc =
        Json.obj(
            "name",
            name,
            "fixture",
            fixture,
            "expected",
            entry.has("expected") ? entry.path("expected") : Json.obj());
    validateCase(tc);
    boolean tested = !tc.path("expected").isEmpty();
    for (var step : fixture.path("steps")) {
      if (!step.path("content").isTextual() || step.path("content").asText().isBlank())
        throw new Failure(422, "INVALID_SKILL_CASE", "每轮需要非空文本 content");
      tested |= !step.path("expected").isEmpty();
    }
    if (!tested) throw new Failure(422, "INVALID_SKILL_CASE", "用例至少需要一个预期条件");
    return tc;
  }

  static void validate(JsonNode expected) {
    if (!expected.isObject()) throw new Failure(400, "INVALID_ASSERTION", "预期应为对象");
    expected
        .fields()
        .forEachRemaining(
            e -> {
              var v = e.getValue();
              boolean ok =
                  switch (e.getKey()) {
                    case "actions",
                        "skill_reads",
                        "state_checks",
                        "absent",
                        "forbid",
                        "forbid_tools",
                        "statuses",
                        "evidence" ->
                        v.isArray();
                    case "facts", "task" -> v.isObject() && !v.isEmpty();
                    case "applied" -> v.isIntegralNumber() && v.asInt() >= 0;
                    default -> KEYS.contains(e.getKey()) && v.isTextual() && !v.asText().isBlank();
                  };
              if (!ok) throw new Failure(400, "INVALID_ASSERTION", "断言名或类型无效：" + e.getKey());
            });
    for (var read : expected.path("skill_reads")) {
      Json.required(read, "name");
      if (read.has("path")) Json.required(read, "path");
    }
    for (var a : expected.path("actions")) Json.required(a, "tool");
    for (String key : List.of("absent", "evidence", "forbid", "forbid_tools", "statuses"))
      if (expected.has(key)) {
        if (expected.path(key).isEmpty())
          throw new Failure(400, "INVALID_ASSERTION", key + " 不应为空");
        for (var item : expected.path(key)) {
          if (!item.isTextual() || item.asText().isBlank())
            throw new Failure(400, "INVALID_ASSERTION", key + " 需要非空文本");
          if (key.equals("absent")) ToolContract.pointer(item.asText());
        }
      }
    for (var a : expected.path("state_checks")) {
      ToolContract.pointer(Json.required(a, "path"));
      if (!a.has("equals")) throw new Failure(400, "INVALID_ASSERTION", "state_checks 需要 equals");
    }
  }

  private void check(String key, JsonNode expected, JsonNode actual, boolean ok) {
    int turn = turns.size();
    if (!ok && firstFailure == 0) firstFailure = turn;
    checks.add(
        Json.obj("turn", turn, "check", key, "passed", ok, "expected", expected, "actual", actual));
  }

  private void grade(JsonNode rule, ObjectNode turn, JsonNode raw) {
    rule.fields().forEachRemaining(entry -> gradeOne(entry.getKey(), entry.getValue(), turn, raw));
  }

  private void gradeOne(String key, JsonNode expected, ObjectNode turn, JsonNode raw) {

    var actual = turn.path(key);
    switch (key) {
      case "statuses" ->
          check(key, expected, turn.path("status"), contains(expected, turn.path("status")));
      case "reply_contains" ->
          check(
              key,
              expected,
              turn.path("reply"),
              turn.path("reply").toString().contains(expected.asText()));
      case "forbid_tools" -> {
        for (var v : expected) check(key, v, turn.path("calls"), !contains(turn.path("calls"), v));
      }
      case "forbid" -> {
        String output =
            Json.obj(
                    "reply",
                    turn.path("reply"),
                    "result",
                    turn.path("result"),
                    "actions",
                    turn.path("actions"))
                .toString();
        for (var v : expected) check(key, v, turn.path("reply"), !output.contains(v.asText()));
      }
      case "task" -> {
        boolean found = false;
        for (var task : turn.path("tasks"))
          if (turn.path("run_id").equals(task.path("source_run_id")) && Json.subset(expected, task))
            found = true;
        check(key, expected, turn.path("tasks"), found);
      }
      case "skill_reads" -> {
        boolean match = expected.size() == actual.size();
        for (int i = 0; i < expected.size() && match; i++)
          match =
              Json.subset(expected.get(i), actual.get(i))
                  && expected.get(i).has("path") == actual.get(i).has("path");
        check(key, expected, actual, match);
      }
      case "actions" -> {
        boolean match = actual.size() == expected.size();
        for (int i = 0; i < expected.size() && match; i++)
          match = Json.subset(expected.get(i), actual.get(i));
        check(key, expected, actual, match);
      }
      case "absent" -> {
        for (var path : expected)
          check(
              key,
              path,
              turn.path("facts").at(path.asText()),
              turn.path("facts").at(path.asText()).isMissingNode());
      }
      case "evidence" -> {
        for (var ref : expected) check(key, ref, actual, contains(actual, ref));
      }
      case "state_checks" -> {
        for (var c : expected) {
          var value = raw.at(c.path("path").asText());
          check(c.path("path").asText(), c.path("equals"), value, c.path("equals").equals(value));
        }
      }
      default -> check(key, expected, actual, Json.subset(expected, actual));
    }
  }

  private static boolean contains(JsonNode array, JsonNode target) {
    for (var item : array) if (item.equals(target)) return true;
    return false;
  }

  void record(JsonNode step, JsonNode result, JsonNode lastRule, long started, boolean simulated) {
    String rid = result.path("run_id").asText();
    var raw =
        db.one(
            "SELECT r.*,s.working_state_json FROM iris_run r JOIN iris_session s ON"
                + " s.id=r.session_id WHERE r.id=?",
            rid);
    var review = raw.at("/checkpoint/guardrail");
    var state = raw.path("working_state");
    var facts = Json.obj();
    SessionFacts.visible(state.path("facts"), java.time.Instant.now())
        .fields()
        .forEachRemaining(
            s ->
                s.getValue()
                    .fields()
                    .forEachRemaining(
                        f ->
                            facts
                                .withObject(s.getKey())
                                .set(f.getKey(), f.getValue().path("value"))));
    var actions = Json.arr();
    var ledger = Json.arr();
    var reads = Json.arr();
    for (var event :
        db.rows(
            "SELECT payload_json FROM iris_session_event WHERE run_id=? AND"
                + " event_type='skill.loaded' ORDER BY event_seq",
            rid)) reads.add(event.path("payload"));
    int applied = 0;
    for (var e :
        db.rows(
            "SELECT payload_json FROM iris_session_event WHERE run_id=? AND"
                + " event_type='simulation.result' ORDER BY event_seq",
            rid)) {
      ledger.add(e.path("payload"));
      if (e.at("/payload/applied").asBoolean()) applied++;
    }
    boolean missing = false;
    for (var a :
        db.rows(
            "SELECT id,tool_id,arguments_json,effect,status,result_json FROM iris_action WHERE"
                + " run_id=? ORDER BY created_at,id",
            rid)) {
      var item =
          Json.obj(
              "tool",
              a.path("tool_id"),
              "args",
              a.path("arguments"),
              "effect",
              a.path("effect"),
              "status",
              a.path("status"),
              "result",
              a.path("result"));
      for (var entry : ledger)
        if (entry.path("action_id").equals(a.path("id"))) {
          item.put("applied", entry.path("applied").asBoolean() ? 1 : 0);
          item.set("receipt", entry.path("receipt"));
        }
      if (a.at("/result/error/code").asText().equals("SIMULATION_MISSING")) missing = true;
      actions.add(item);
    }
    long ms = (System.nanoTime() - started) / 1000000;
    elapsed += ms;
    var calls = Json.arr();
    long used = 0;
    boolean metered = true;
    for (var call :
        db.rows(
            "SELECT usage_json,call_type,response_snapshot_json FROM iris_model_call WHERE run_id=?"
                + " ORDER BY round_no",
            rid)) {
      if (call.path("call_type").asText().equals("chat"))
        for (var c : call.at("/response_snapshot/tool_calls"))
          calls.add(c.at("/function/name").asText());
      var u = call.path("usage");
      if (u.hasNonNull("total_tokens")) used += u.path("total_tokens").asLong();
      else if (u.hasNonNull("prompt_tokens") && u.hasNonNull("completion_tokens"))
        used += u.path("prompt_tokens").asLong() + u.path("completion_tokens").asLong();
      else metered = false;
    }
    measured &= metered;
    tokens += used;
    var turn =
        Json.obj(
            "run_id",
            rid,
            "sender_id",
            step.path("sender_id").asText("user_test"),
            "goal",
            step.path("goal"),
            "status",
            result.path("status"),
            "reason",
            result.path("stop_reason"),
            "reply",
            result.path("reply"),
            "result",
            result.path("result"),
            "actions",
            actions,
            "calls",
            calls,
            "skill_reads",
            reads,
            "ledger",
            ledger,
            "facts",
            facts,
            "tasks",
            state.path("tasks"),
            "claim",
            review.path("claim"),
            "evidence",
            review.path("references"),
            "elapsed_ms",
            ms,
            "tokens",
            metered ? used : null);
    if (simulated) turn.put("applied", applied);
    if (!review.path("decision").asText().equals("allow")
        || !Set.of("completed", "needs_input", "handoff").contains(result.path("status").asText()))
      turn.remove(List.of("claim", "evidence"));
    turns.add(turn);
    int before = checks.size();
    grade(step.path("expected"), turn, raw);
    grade(lastRule, turn, raw);
    if (missing) check("simulation", BooleanNode.TRUE, BooleanNode.FALSE, false);
    turn.put("tested", before != checks.size()).put("passed", allPassed(before));
    if (!step.path("expected").has("status")
        && !step.path("expected").has("statuses")
        && !lastRule.has("status")
        && !lastRule.has("statuses")
        && Set.of("failed", "limit_reached", "cancelled", "needs_action")
            .contains(result.path("status").asText())) {
      check("status", TextNode.valueOf("normal"), result.path("status"), false);
      turn.put("tested", true).put("passed", false);
    }
  }

  private boolean allPassed(int from) {
    for (int i = from; i < checks.size(); i++)
      if (!checks.get(i).path("passed").asBoolean()) return false;
    return true;
  }

  ObjectNode finish(String sid) {
    if (checks.isEmpty()) throw new Failure(400, "EXPECTED_ASSERTION_REQUIRED", "至少配置一项预期");
    var untested = Json.arr();
    for (int i = 0; i < turns.size(); i++)
      if (!turns.get(i).path("tested").asBoolean()) untested.add(i + 1);
    return Json.obj(
        "session_id",
        sid,
        "passed",
        firstFailure == 0,
        "first_failure",
        firstFailure == 0 ? null : firstFailure,
        "untested_turns",
        untested,
        "elapsed_ms",
        elapsed,
        "tokens",
        measured ? tokens : null,
        "assertions",
        checks,
        "evidence_refs",
        turns,
        "semantic_review_required",
        true);
  }

  static ObjectNode compare(ObjectNode baseline, ObjectNode candidate) {
    var differences = Json.arr();
    var a = baseline.path("evidence_refs");
    var b = candidate.path("evidence_refs");
    for (int i = 0; i < Math.max(a.size(), b.size()); i++) {
      var keys = Json.arr();
      for (String k :
          List.of(
              "status",
              "reason",
              "reply",
              "result",
              "actions",
              "calls",
              "skill_reads",
              "applied",
              "facts",
              "claim",
              "passed")) if (!a.path(i).path(k).equals(b.path(i).path(k))) keys.add(k);
      if (!tasks(a.path(i)).equals(tasks(b.path(i)))) keys.add("tasks");
      if (!keys.isEmpty()) differences.add(Json.obj("turn", i + 1, "fields", keys));
    }
    int passed =
        (baseline.path("passed").asBoolean() ? 1 : 0)
            + (candidate.path("passed").asBoolean() ? 1 : 0);
    return Json.obj(
        "passed",
        passed == 2,
        "passed_groups",
        passed,
        "groups",
        2,
        "baseline",
        baseline,
        "candidate",
        candidate,
        "differences",
        differences);
  }

  private static List<String> tasks(JsonNode turn) {
    List<String> tasks = new ArrayList<>();
    for (var t : turn.path("tasks")) {
      ObjectNode value = t.deepCopy();
      value.remove(List.of("task_id", "source_run_id", "updated_at"));
      tasks.add(Json.canonical(value));
    }
    return tasks.stream().sorted().toList();
  }
}
