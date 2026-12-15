package dev.iris.server;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import dev.iris.api.*;
import dev.iris.core.AgentRuntime;
import dev.iris.identity.*;
import dev.iris.spi.*;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/admin/v1")
public class TestController {
  private final RunService runs;
  private final AuthService auth;
  private final ConfigService configs;
  private final PublicController api;
  private final dev.iris.tools.JavaToolRegistry javaTools;
  private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
  private final Set<String> active = ConcurrentHashMap.newKeySet();
  private final String workerId = Json.id("testworker");

  public TestController(
      RunService runs,
      AuthService auth,
      ConfigService configs,
      PublicController api,
      dev.iris.tools.JavaToolRegistry javaTools) {
    this.runs = runs;
    this.auth = auth;
    this.configs = configs;
    this.api = api;
    this.javaTools = javaTools;
  }

  @GetMapping("/test-cases")
  ObjectNode list() {
    return Json.obj(
        "items",
        runs.db.rows(
            "SELECT * FROM iris_test_case WHERE tenant_id=? AND environment=? ORDER BY updated_at"
                + " DESC,id",
            Identity.current().tenant(),
            Identity.current().environment()));
  }

  @PostMapping("/test-cases")
  ObjectNode create(@RequestBody JsonNode body) {
    return api.mutate(
        "create",
        body,
        () -> {
          TrialReport.validateCase(body);
          Json.required(body.path("fixture"), "agent");
          String id = Json.id("test");
          runs.db.update(
              "INSERT INTO iris_test_case(tenant_id,environment,id,name,fixture_json,expected_json)"
                  + " VALUES(?,?,?,?,?,?)",
              Identity.current().tenant(),
              Identity.current().environment(),
              id,
              Json.required(body, "name"),
              body.path("fixture").toString(),
              body.path("expected").toString());
          return runs.db.one("SELECT * FROM iris_test_case WHERE id=?", id);
        });
  }

  @PatchMapping("/test-cases/{id}")
  ObjectNode edit(@PathVariable String id, @RequestBody JsonNode body) {
    return api.mutate(
        "edit",
        body,
        () -> {
          TrialReport.validateCase(body);
          Json.required(body.path("fixture"), "agent");
          runs.db.update(
              "UPDATE iris_test_case SET"
                  + " name=?,fixture_json=?,expected_json=?,revision=revision+1,updated_at=UTC_TIMESTAMP(3)"
                  + " WHERE id=?",
              Json.required(body, "name"),
              body.path("fixture").toString(),
              body.path("expected").toString(),
              id);
          return runs.db.one("SELECT * FROM iris_test_case WHERE id=?", id);
        });
  }

  private ObjectNode skillCase(JsonNode body, String mode) {
    if (!mode.equals("simulation") || body.has("test_case_ref") || body.has("compare_agent"))
      throw new Failure(422, "INVALID_TEST_MODE", "Skill 用例只能以模拟模式单独运行");
    var spec = body.path("skill_case");
    var skill = configs.published("skill", Json.required(spec, "skill"));
    var tc = TrialReport.skillCase(skill, Json.required(spec, "case"));
    tc.withObject("fixture").put("agent", Json.required(spec, "agent"));
    tc.set("skill_version_id", skill.path("_version_id"));
    return tc;
  }

  private ObjectNode trial(String ref, JsonNode fixture, String mode) {
    var snapshot = configs.snapshot(ref);
    dev.iris.authorization.Policy.checkAgent(
        Identity.current(), snapshot.at("/agent/_config_key").asText(), snapshot);
    if (mode.equals("simulation")) {
      if (!fixture.path("simulation").isObject())
        throw new Failure(422, "INVALID_SIMULATION", "请配置 simulation 模拟规则");
      snapshot.set("_simulation", fixture.path("simulation"));
      snapshot.put("_materials", materials(snapshot));
    } else if (fixture.has("simulation"))
      throw new Failure(422, "INVALID_SIMULATION", "含模拟规则的用例必须选择模拟工具模式");
    return snapshot;
  }

  private String materials(JsonNode snapshot) {
    var versions = Json.arr();
    for (var kb : snapshot.at("/agent/knowledge_bases"))
      versions.add(
          Json.MAPPER.valueToTree(
              runs.db.rows(
                  "SELECT id,active_revision_id,status FROM iris_knowledge_document WHERE"
                      + " knowledge_id=? ORDER BY id",
                  kb.asText())));
    return Json.sha256(Json.canonical(versions));
  }

  static String factor(JsonNode a, JsonNode b) {
    for (String key :
        List.of("tools", "skills", "policies", "workspace", "_materials", "_simulation"))
      if (!a.path(key).equals(b.path(key)))
        throw new Failure(422, "UNCONTROLLED_COMPARISON", "工具、Skill、策略和资料须保持一致");
    var keys = new TreeSet<String>();
    a.path("agent").fieldNames().forEachRemaining(keys::add);
    b.path("agent").fieldNames().forEachRemaining(keys::add);
    keys.removeAll(Set.of("_config_key", "_version_id"));
    keys.removeIf(k -> a.path("agent").path(k).equals(b.path("agent").path(k)));
    if (!a.path("model").equals(b.path("model")) && !keys.contains("output_format"))
      keys.add("model");
    if (keys.size() != 1)
      throw new Failure(422, "UNCONTROLLED_COMPARISON", "请仅改变一个 Agent 配置字段，当前差异 " + keys);
    return keys.first();
  }

  @GetMapping("/test-executions")
  ObjectNode executions(@RequestParam(defaultValue = "0") int cursor) {
    if (cursor < 0) throw new Failure(400, "INVALID_CURSOR", "无效页码");
    return Json.obj(
        "items",
        runs.db.rows(
            "SELECT * FROM iris_test_execution WHERE tenant_id=? AND environment=? ORDER BY"
                + " created_at DESC,id DESC LIMIT 50 OFFSET ?",
            Identity.current().tenant(),
            Identity.current().environment(),
            cursor));
  }

  @GetMapping("/test-executions/{id}")
  ObjectNode execution(@PathVariable String id) {
    return runs.db.one("SELECT * FROM iris_test_execution WHERE id=?", id);
  }

  @PostMapping("/test-executions")
  ObjectNode execute(@RequestBody JsonNode body) {
    return api.mutate(
        "execute",
        body,
        () -> {
          String mode = Json.text(body, "mode", "mock");
          if (!Set.of("mock", "sandbox", "simulation").contains(mode))
            throw new Failure(
                400, "INVALID_TEST_MODE", "用例执行模式为 mock、simulation 或 sandbox；记录回放从 Run 发起");
          var tc =
              body.has("skill_case")
                  ? skillCase(body, mode)
                  : runs.db.one(
                      "SELECT * FROM iris_test_case WHERE tenant_id=? AND environment=? AND id=?",
                      Identity.current().tenant(),
                      Identity.current().environment(),
                      Json.required(body, "test_case_ref"));
          var fixture = tc.path("fixture");
          String agent = Json.required(fixture, "agent");
          var snapshot = trial(agent, fixture, mode);
          if (tc.has("skill_version_id")) {
            boolean bound = false;
            for (var skill : snapshot.path("skills"))
              if (skill.path("_version_id").equals(tc.path("skill_version_id"))) bound = true;
            if (!bound) throw new Failure(422, "SKILL_NOT_BOUND", "请选择已绑定相同 Skill 版本的 Agent");
          }
          var plan =
              Json.obj(
                  "case",
                  tc,
                  "resolved_config",
                  snapshot,
                  "principal",
                  RunAuthority.reference(runs.db, Identity.current()));
          if (body.hasNonNull("compare_agent")) {
            if (!mode.equals("simulation"))
              throw new Failure(422, "INVALID_TEST_MODE", "同题对比需要模拟工具模式");
            var candidate = trial(Json.required(body, "compare_agent"), fixture, mode);
            plan.put("factor", factor(snapshot, candidate));
            plan.set("candidate", candidate);
          }
          if (mode.equals("mock")
              && !snapshot.path("model").path("provider").asText().equals("mock"))
            throw new Failure(422, "MOCK_MODEL_REQUIRED", "Mock 模式需选择 mock 模型 Agent");
          if (!mode.equals("simulation"))
            for (var tool : snapshot.path("tools"))
              if (tool.path("effect").asText().equals("write")
                  && !(tool.path("execution_mode").asText().equals("caller")
                      || (tool.path("execution_mode").asText().equals("java")
                          && javaTools.get(tool.path("handler").asText()).sandboxSafe())))
                throw new Failure(422, "SANDBOX_WRITE_DENIED", "限制写入的用例只允许隔离的模拟写工具");
          String id = Json.id("eval");
          runs.db.update(
              "INSERT INTO"
                  + " iris_test_execution(tenant_id,environment,id,test_case_id,mode,config_snapshot_json)"
                  + " VALUES(?,?,?,?,?,?)",
              Identity.current().tenant(),
              Identity.current().environment(),
              id,
              tc.path("id").asText(null),
              mode,
              plan.toString());
          return execution(id);
        });
  }

  @PostMapping("/runs/{id}/replays")
  ObjectNode replay(@PathVariable String id) {
    return api.mutate(
        "replay",
        Json.obj(),
        () -> {
          var run = runs.db.one("SELECT * FROM iris_run WHERE id=?", id);
          if (Set.of("queued", "running", "needs_action").contains(run.path("status").asText()))
            throw new Failure(409, "RUN_NOT_STOPPED", "先完成或停止原运行");
          if (runs.db.count(
                  "SELECT COUNT(*) FROM iris_model_call WHERE run_id=? AND status<>'succeeded'", id)
              > 0) throw new Failure(422, "INCOMPLETE_RECORDING", "原运行包含未知或失败的模型请求，无法完整回放");
          String eid = Json.id("replay");
          runs.db.update(
              "INSERT INTO"
                  + " iris_test_execution(tenant_id,environment,id,source_run_id,session_id,mode,config_snapshot_json)"
                  + " VALUES(?,?,?,?,?,'recorded',?)",
              Identity.current().tenant(),
              Identity.current().environment(),
              eid,
              id,
              run.path("session_id").asText(),
              run.path("snapshot").toString());
          return execution(eid);
        });
  }

  @PostMapping("/sessions/{id}/fork")
  ObjectNode fork(@PathVariable String id, @RequestBody JsonNode body) {
    return api.mutate(
        "fork",
        body,
        () -> {
          return runs.db.tx(
              () -> {
                var source = runs.db.one("SELECT * FROM iris_session WHERE id=? FOR UPDATE", id);
                if (source.hasNonNull("active_run_id"))
                  throw new Failure(409, "RUN_IN_PROGRESS", "请先完成源会话的运行");
                ObjectNode config =
                    body.hasNonNull("agent")
                        ? configs.snapshot(body.path("agent").asText())
                        : (ObjectNode) source.path("config_snapshot").deepCopy();
                dev.iris.authorization.Policy.checkAgent(
                    Identity.current(),
                    Json.text(body, "agent", source.path("agent_key").asText()),
                    config);
                config.put("_fork_readonly", true);
                if (RunMode.session(source.path("config_snapshot")) != RunMode.LIVE) {
                  config.remove(List.of("_simulation", "_trial_execution_id", "_materials"));
                  config.put(RunMode.MANUAL, true);
                }
                String sid = Json.id("sess");
                runs.db.update(
                    "INSERT INTO"
                        + " iris_session(id,app_id,tenant_id,environment,agent_key,profile_version_id,config_snapshot_json,parent_session_id,context_json,working_state_json,summary_json)"
                        + " VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                    sid,
                    source.path("app_id").asText(),
                    source.path("tenant_id").asLong(),
                    source.path("environment").asText(),
                    Json.text(body, "agent", source.path("agent_key").asText()),
                    config.path("agent").path("_version_id").asText(),
                    config.toString(),
                    id,
                    source.path("context").toString(),
                    source.path("working_state").toString(),
                    source.path("summary").toString());
                long seq = 1;
                for (var m :
                    runs.db.rows(
                        "SELECT * FROM iris_message WHERE session_id=? ORDER BY message_seq", id)) {
                  runs.db.update(
                      "INSERT INTO"
                          + " iris_message(id,session_id,sender_id,actor,parts_json,content_hash,message_seq)"
                          + " VALUES(?,?,?,?,?,?,?)",
                      Json.id("msg"),
                      sid,
                      Json.text(m, "sender_id", null),
                      m.path("actor").asText(),
                      m.path("parts").toString(),
                      m.path("content_hash").asText(),
                      seq++);
                }
                runs.db.update("UPDATE iris_session SET next_event_seq=? WHERE id=?", seq, sid);
                return Json.obj(
                    "session_id", sid, "parent_session_id", id, "write_tools_enabled", false);
              });
        });
  }

  @Scheduled(fixedDelay = 500)
  public void tick() {
    if (active.size() >= 2) return;
    for (var e :
        runs.db.rows(
            "SELECT * FROM iris_test_execution WHERE status='queued' ORDER BY created_at,id"
                + " LIMIT 3")) {
      String id = e.path("id").asText();
      if (!active.add(id)) continue;
      executor.submit(
          () -> {
            try {
              if (runs.db.update(
                      "UPDATE iris_test_execution SET"
                          + " status='running',worker_id=?,lease_until=DATE_ADD(UTC_TIMESTAMP(3),INTERVAL"
                          + " 180 SECOND) WHERE id=? AND status='queued'",
                      workerId,
                      id)
                  != 1) return;
              try (var binding =
                  Identity.bind(
                      TenantDirectory.worker(
                          runs.db,
                          Identity.system(
                                  e.path("tenant_id").asLong(), e.path("environment").asText())
                              .consoleApp()))) {
                if (e.path("mode").asText().equals("recorded")) recorded(e);
                else test(e);
              }
            } catch (Exception ex) {
              runs.db.update(
                  "UPDATE iris_test_execution SET"
                      + " status='failed',assertions_json=?,lease_until=NULL WHERE id=?",
                  Json.obj(
                          "error",
                          ex instanceof Failure f ? f.code() : "TEST_ERROR",
                          "message",
                          ex.getMessage() == null ? "执行失败" : ex.getMessage())
                      .toString(),
                  id);
            } finally {
              active.remove(id);
            }
          });
    }
  }

  @Scheduled(fixedDelay = 15000)
  public void recoverExecutions() {
    for (String id : active)
      runs.db.update(
          "UPDATE iris_test_execution SET lease_until=DATE_ADD(UTC_TIMESTAMP(3),INTERVAL 180"
              + " SECOND) WHERE id=? AND worker_id=? AND status='running'",
          id,
          workerId);
    runs.db.update(
        "UPDATE iris_test_execution SET"
            + " status='failed',assertions_json='{\"error\":\"EXECUTION_INTERRUPTED\",\"message\":\"测试执行中断，相关会话与运行记录已保留\"}',lease_until=NULL"
            + " WHERE status='running' AND (lease_until IS NULL OR lease_until<UTC_TIMESTAMP(3))");
  }

  private void test(ObjectNode execution) throws InterruptedException {
    var plan = execution.path("config_snapshot");
    ObjectNode result = trialRun(execution, (ObjectNode) plan.path("resolved_config"));
    if (plan.has("candidate")) {
      var other = trialRun(execution, (ObjectNode) plan.path("candidate"));
      result = TrialReport.compare(result, other).put("factor", plan.path("factor").asText());
    }
    runs.db.update(
        "UPDATE iris_test_execution SET status=?,assertions_json=?,updated_at=UTC_TIMESTAMP(3)"
            + " WHERE id=? AND status='running' AND worker_id=?",
        result.path("passed").asBoolean() ? "completed" : "failed",
        result.toString(),
        execution.path("id").asText(),
        workerId);
  }

  private ObjectNode trialRun(ObjectNode execution, ObjectNode snapshot)
      throws InterruptedException {
    snapshot.put("_trial_execution_id", execution.path("id").asText());
    var tc = execution.path("config_snapshot").path("case");
    var fixture = tc.path("fixture");
    var system = Identity.current();
    var ref = execution.path("config_snapshot").path("principal");
    String sid = null;
    var report = new TrialReport(runs.db);
    boolean simulation = snapshot.has("_simulation");
    int index = 0;
    ObjectNode last = null;
    for (var step : fixture.path("steps")) {
      long started = System.nanoTime();
      if (simulation && !materials(snapshot).equals(snapshot.path("_materials").asText()))
        throw new Failure(409, "MATERIALS_CHANGED", "测试期间资料版本已变更");
      index++;
      ObjectNode input =
          Json.obj(
              "messages",
              Json.arr()
                  .add(
                      Json.obj(
                          "sender_id",
                          step.path("sender_id").asText("user_test"),
                          "content",
                          step.path("content"))));
      if (step.hasNonNull("sender_name"))
        ((ObjectNode) input.path("messages").get(0)).set("sender_name", step.path("sender_name"));
      if (step.has("context")) input.set("context", step.path("context"));
      if (simulation && step.has("execution_context"))
        input.set("execution_context", step.path("execution_context"));
      if (sid == null) input.put("agent", snapshot.at("/agent/_config_key").asText());
      else input.put("session_id", sid);
      Identity user = system;
      if (ref.path("actor").asText().startsWith("member_")) {
        user =
            TenantDirectory.member(
                runs.db,
                ref.path("actor").asText(),
                ref.path("version").asLong(),
                TenantDirectory.organizationEnabled());
        system.owns(user.tenant(), user.environment());
        user.require("test.manage");
        if (!RunAuthority.owner(user).equals(ref.path("owner").asText())) throw Identity.denied();
      }
      try (var binding = Identity.bind(user)) {
        last = runs.submit(auth.console(null), Json.id("testinput"), input, snapshot);
      }
      sid = last.path("session_id").asText();
      String rid = last.path("run_id").asText();
      runs.db.update(
          "UPDATE iris_test_execution SET session_id=? WHERE id=?",
          sid,
          execution.path("id").asText());
      long deadline = System.nanoTime() + 150_000_000_000L;
      while (Set.of("queued", "running", "needs_action").contains(last.path("status").asText())
          && System.nanoTime() < deadline) {
        if (last.path("status").asText().equals("needs_action")) {
          if ("approval_required".equals(last.path("stop_reason").asText())) {
            if (simulation) break;
            runs.cancel(auth.console(null), rid, Json.id("cancel"));
            throw new Failure(422, "TEST_APPROVAL_REQUIRED", "用例不可审批真实操作，请使用模拟业务工具或 API 调试");
          }
          if (simulation) {
            if (!reconcileSimulation(rid, snapshot, step.path("reconcile"))) break;
            last = runs.result(auth.console(null), rid);
            continue;
          }
          for (var action : last.path("actions")) {
            var expectedResult = fixture.path("tool_results").path(action.path("tool").asText());
            if (expectedResult.isMissingNode())
              throw new Failure(422, "TEST_TOOL_RESULT_REQUIRED", "用例需配置 tool_results 模拟调用方结果");
            var claim =
                runs.claim(
                    auth.console(null), rid, action.path("action_id").asText(), Json.id("claim"));
            runs.toolResults(
                auth.console(null),
                rid,
                Json.id("callback"),
                Json.obj(
                    "results",
                    Json.arr()
                        .add(
                            Json.obj(
                                "action_id",
                                action.path("action_id"),
                                "execution_token",
                                claim.path("execution_token"),
                                "status",
                                "succeeded",
                                "output",
                                expectedResult))));
          }
        }
        Thread.sleep(100);
        last = runs.result(auth.console(null), rid);
      }
      if (Set.of("running", "queued").contains(last.path("status").asText())) {
        runs.cancel(auth.console(null), rid, Json.id("cancel"));
        throw new Failure(504, "TEST_TIMEOUT", "测试轮次超时，已请求取消");
      }
      if (simulation && !materials(snapshot).equals(snapshot.path("_materials").asText()))
        throw new Failure(409, "MATERIALS_CHANGED", "测试期间资料版本已变更");
      report.record(
          step,
          last,
          index == fixture.path("steps").size() ? tc.path("expected") : Json.obj(),
          started,
          simulation);
      if (last.hasNonNull("reply_id"))
        api.receipt(
            auth.console(null),
            sid,
            Json.obj("reply_id", last.path("reply_id"), "status", "delivered"),
            "test-delivery:" + execution.path("id").asText() + ":" + rid);
      if (last.path("status").asText().equals("needs_action")) {
        if (simulation) runs.cancel(auth.console(null), rid, Json.id("cancel"));
        if (!simulation || index < fixture.path("steps").size())
          throw new Failure(422, "TEST_EXTERNAL_ACTION_PENDING", "待核实动作须作为最后一轮或配置模拟核实结果");
      }
    }
    return report.finish(sid);
  }

  private boolean reconcileSimulation(String rid, JsonNode snapshot, JsonNode confirmations) {
    if (!confirmations.isObject()) return false;
    var unknown =
        runs.db.rows(
            "SELECT * FROM iris_action WHERE run_id=? AND status='unknown' AND operation_key LIKE"
                + " 'sim-%'",
            rid);
    for (var action : unknown) {
      var resolution = confirmations.path(action.path("tool_id").asText());
      if (!resolution.isObject()) return false;
      String aid = action.path("id").asText();
      var ledger =
          runs.db
              .one(
                  "SELECT payload_json FROM iris_session_event WHERE run_id=? AND"
                      + " event_type='simulation.result' AND"
                      + " JSON_UNQUOTE(JSON_EXTRACT(payload_json,'$.action_id'))=?",
                  rid,
                  aid)
              .path("payload");
      boolean applied = ledger.path("applied").asBoolean();
      if (applied) {
        var tool = Json.obj();
        for (var t : snapshot.path("tools"))
          if (t.path("_version_id").equals(action.path("tool_version_id"))) tool = t.deepCopy();
        if (!ledger.hasNonNull("receipt")
            || !ledger
                .path("receipt")
                .equals(ToolContract.outcome(tool, resolution).path("receipt")))
          throw new Failure(422, "SIMULATION_RECEIPT_MISMATCH", "核实回执与模拟记录不一致");
      }
      runs.reconcile(
          auth.console(null),
          aid,
          Json.obj(
              "status",
              applied ? "succeeded" : "failed",
              "expected_action_version",
              action.path("version"),
              "output",
              resolution,
              "evidence",
              ledger));
    }
    return !unknown.isEmpty();
  }

  private void recorded(ObjectNode e) {
    String rid = e.path("source_run_id").asText();
    var source =
        runs.db.one(
            "SELECT snapshot_json,checkpoint_json,result_json FROM iris_run WHERE id=?", rid);
    var sourceConfig = source.path("snapshot").path("config");
    var calls =
        runs.db.rows(
            "SELECT * FROM iris_model_call WHERE run_id=? AND call_type='chat' ORDER BY round_no",
            rid);
    var actions = runs.db.rows("SELECT * FROM iris_action WHERE run_id=?", rid);
    var rejections =
        runs.db.rows(
            "SELECT * FROM iris_session_event WHERE run_id=? AND event_type='response.rejected'",
            rid);
    if (calls.isEmpty()) throw new Failure(422, "INCOMPLETE_RECORDING", "没有可回放的模型记录");
    class ReplayPort implements RuntimePort {
      int index = 0;
      ObjectNode result;
      String failed;
      ArrayNode evidence = Json.arr();

      public ModelClient.Request request() {
        if (index >= calls.size()) throw new Failure(422, "REPLAY_MISMATCH", "记录调用次数不足");
        var s = calls.get(index).path("request_snapshot");
        return new ModelClient.Request(
            Json.obj("model_id", s.path("parameters").path("model")),
            (ArrayNode) s.path("messages"),
            (ArrayNode) s.path("tools"),
            s.path("parameters").path("max_tokens").asInt());
      }

      public void checkActive() {}

      public String reserveModel(ModelClient.Request r) {
        return calls.get(index).path("id").asText();
      }

      public void recordModel(String id, ModelClient.Response r) {
        evidence.add(Json.obj("model_call_id", id));
        index++;
      }

      public void modelFailed(String id, String code) {
        failed = code;
      }

      public boolean executeTools(ArrayNode requested) {
        // The required response correction is the final chat call. Its mixed predecessor
        // was rejected atomically, so it has no action records to replay.
        if (index == calls.size() - 1
            && source.at("/checkpoint/correction/code").asText().equals("MIXED_RESPONSE"))
          return false;
        for (var call : requested) {
          String name = call.path("function").path("name").asText();
          boolean answered = false;
          if (index < calls.size())
            for (var message : calls.get(index).path("request_snapshot").path("messages"))
              if (message.path("role").asText().equals("tool")
                  && message.path("tool_call_id").asText().equals(call.path("id").asText()))
                answered = true;
          if (name.equals("respond")) {
            if (answered) {
              for (var rejection : rejections)
                if (rejection
                    .path("payload")
                    .path("call_id")
                    .asText()
                    .equals(call.path("id").asText()))
                  evidence.add(Json.obj("event_id", rejection.path("id")));
              continue;
            }
            JsonNode output = Json.parse(call.path("function").path("arguments").asText());
            if (!output.isObject()) throw new Failure(422, "REPLAY_MISMATCH", "记录中的响应不是对象");
            finish((ObjectNode) output);
            return true;
          }
          if (Set.of(
                  "write_memory",
                  "read_memory",
                  "update_task",
                  "activate_skill",
                  "read_skill_resource",
                  "read_session_history",
                  "read_run_result",
                  "read_tool_result")
              .contains(name)) {
            if (!answered) throw new Failure(422, "REPLAY_MISMATCH", "缺少内置工具结果记录");
            evidence.add(Json.obj("model_call_id", calls.get(index).path("id")));
            continue;
          }
          var action =
              actions.stream()
                  .filter(
                      a ->
                          a.path("provider_tool_call_id").asText().equals(call.path("id").asText()))
                  .findFirst()
                  .orElseThrow(() -> new Failure(422, "REPLAY_MISMATCH", "缺少工具执行记录"));
          if (!Set.of("succeeded", "failed").contains(action.path("status").asText())
              || !action
                  .path("arguments_hash")
                  .asText()
                  .equals(
                      Json.sha256(
                          Json.canonical(
                              Json.parse(call.path("function").path("arguments").asText())))))
            throw new Failure(422, "REPLAY_MISMATCH", "工具参数或结果不完整");
          evidence.add(Json.obj("action_id", action.path("id")));
        }
        return false;
      }

      public void finishText(String text) {
        if (source.at("/checkpoint/correction").isObject() && index < calls.size())
          throw new Failure(422, "RECORDED_CORRECTION", "记录的候选回复已退回");
        finish(dev.iris.core.OutputContract.nativeOutput(sourceConfig.path("agent"), text));
      }

      public void finish(ObjectNode out) {
        if (source.at("/checkpoint/correction").isObject() && index < calls.size())
          throw new Failure(422, "RECORDED_CORRECTION", "记录的候选回复已退回");
        var response = calls.get(index - 1).path("response_snapshot");
        String callId = response.path("tool_calls").path(0).path("id").asText();
        for (var rejection : rejections)
          if (rejection.path("payload").path("call_id").asText().equals(callId)
              && rejection.path("payload").path("round").asInt()
                  == calls.get(index - 1).path("round_no").asInt())
            throw new Failure(422, rejection.path("payload").path("code").asText(), "已记录的响应校验失败");
        if (ReplyGuardrail.enabled(sourceConfig)
            && !source
                .path("checkpoint")
                .path("guardrail")
                .path("decision")
                .asText()
                .equals("allow")) throw new Failure(422, "OUTPUT_BLOCKED", "回放保留原护栏的拒绝交付判断");
        result = out;
      }

      public boolean correct(Failure failure, ObjectNode message) {
        return failure.code().equals("RECORDED_CORRECTION")
            || (failure.code().equals("EMPTY_MODEL_OUTPUT")
                && source.at("/checkpoint/correction/code").asText().equals(failure.code())
                && index < calls.size());
      }

      public void fail(String code, String message) {
        failed = code;
      }
    }
    ReplayPort port = new ReplayPort();
    ModelClient client =
        r -> {
          var row = calls.get(port.index);
          return new ModelClient.Response(
              (ObjectNode) row.path("response_snapshot"),
              row.path("usage"),
              row.path("duration_ms").asLong());
        };
    new AgentRuntime(client).run(port);
    boolean passed = port.failed == null && port.result != null && port.index == calls.size();
    runs.db.update(
        "UPDATE iris_test_execution SET status=?,assertions_json=? WHERE id=?",
        passed ? "completed" : "failed",
        Json.obj(
                "passed",
                passed,
                "mode",
                "recorded",
                "external_requests",
                0,
                "result",
                port.result,
                "error",
                port.failed,
                "evidence_refs",
                port.evidence)
            .toString(),
        e.path("id").asText());
  }
}
