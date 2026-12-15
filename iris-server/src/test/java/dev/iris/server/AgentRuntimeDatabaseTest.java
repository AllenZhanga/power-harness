package dev.iris.server;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.node.*;
import dev.iris.api.*;
import dev.iris.core.AgentRuntime;
import dev.iris.identity.Identity;
import dev.iris.modeladapters.MockModelClient;
import dev.iris.runtimeredis.RedisSupport;
import dev.iris.storagejdbc.Database;
import dev.iris.storagejdbc.TenantQuota;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.*;
import org.springframework.transaction.support.*;

// Run only via scripts/test-agent-runtime.sh against a fresh tmpfs MySQL container.
@EnabledIfEnvironmentVariable(named = "IRIS_RUNTIME_TEST_PORT", matches = "[0-9]+")
class AgentRuntimeDatabaseTest {
  private static Database db;
  private static DataSourceTransactionManager tm;
  private TransactionStatus transaction;
  private RuntimeWorker worker;
  private final RunStreams streams = mock(RunStreams.class);
  private RunService runs;
  private PublicController api;
  private final Access access = new Access("runtime-test", 1, "test", true, null, Json.obj());
  private final ObjectNode snapshot =
      Json.obj(
          "agent",
          Json.obj("_version_id", "agent-test"),
          "model",
          Json.obj("provider", "mock", "_version_id", "model-test"),
          "tools",
          Json.arr(),
          "effective",
          Json.obj(
              "budget",
              Json.obj(
                  "max_input_chars",
                  128000,
                  "max_model_calls",
                  8,
                  "max_tool_calls",
                  10,
                  "max_active_duration_ms",
                  60000,
                  "max_output_tokens_per_call",
                  4096)));

  @BeforeAll
  static void connect() {
    var data =
        new DriverManagerDataSource(
            "jdbc:mysql://127.0.0.1:"
                + System.getenv("IRIS_RUNTIME_TEST_PORT")
                + "/iris_runtime_test?useSSL=false&serverTimezone=UTC&characterEncoding=UTF-8",
            "runtime_test",
            System.getenv("IRIS_RUNTIME_TEST_PASSWORD"));
    Flyway.configure().dataSource(data).load().migrate();
    tm = new DataSourceTransactionManager(data);
    db = new Database(new JdbcTemplate(data), new TransactionTemplate(tm));
  }

  @BeforeEach
  void setup() {
    transaction = tm.getTransaction(new DefaultTransactionDefinition());
    db.update(
        "INSERT INTO iris_client_app(id,app_key,name,allowed_agents_json,scopes_json,quota_json)"
            + " VALUES(?,?,?,'[]','[]','{}')",
        access.appId(),
        "fixture",
        "fixture");
    var redis = mock(RedisSupport.class);
    var configs = new ConfigService(db, null, new ModelSecrets(db, key -> "test-only"));
    var media = mock(MediaService.class);
    when(media.traceSnapshot(any())).thenAnswer(i -> i.getArgument(0));
    runs = new RunService(db, configs, redis, key -> "test-only");
    api = new PublicController(runs, media, null, 0);
    worker =
        new RuntimeWorker(
            db,
            redis,
            null,
            media,
            new SessionSnapshots(db, redis),
            new dev.iris.tools.JavaToolRegistry(List.of(new ExampleJavaTools().echoTool())),
            streams,
            configs);
  }

  @Test
  void publicEmbeddingKeyReplacesFileReferenceAndRemainsBoundToItsAddress() {
    var secrets = new ModelSecrets(db, key -> "test-only");
    var configs = new ConfigService(db, null, secrets);
    try (var scope =
        dev.iris.identity.Identity.bind(dev.iris.identity.Identity.system(1, "test"))) {
      String id =
          configs
              .create(
                  Json.obj("kind", "model", "config_key", "public-embedding", "name", "fixture"))
              .path("id")
              .asText();
      var doc =
          Json.obj(
              "provider",
              "openai-compatible-embedding",
              "model_id",
              "text-embedding-v4",
              "base_url",
              "https://llm-workspace.cn-beijing.maas.aliyuncs.com/compatible-mode/v1",
              "secret_ref",
              "file-key");
      var draft =
          configs.draft(id, Json.obj("version_key", "1", "document", doc, "api_key", "sk-fixture"));
      var stored = (ObjectNode) draft.path("document");
      assertTrue(configs.validate(id, draft.path("id").asText()).path("valid").asBoolean());
      assertEquals("sk-fixture", secrets.resolveModel(stored));
      assertThrows(
          Failure.class,
          () ->
              secrets.resolveModel(stored.deepCopy().put("base_url", "https://other.example/v1")));
    }
  }

  @Test
  void defaultEnvironmentUpgradeKeepsCredentialBoundToTenantAndEndpoint() {
    var secrets = new ModelSecrets(db, key -> "fixture");
    var configs = new ConfigService(db, null, secrets);
    ObjectNode stored;
    db.update("UPDATE iris_tenant SET environment='test' WHERE id=1");
    db.update("UPDATE iris_client_app SET environment='test' WHERE id=?", access.appId());
    db.update(
        "INSERT INTO iris_tenant(id,code,name,environment) VALUES(23,'other','other','prod')");
    try (var scope = Identity.bind(Identity.system(1, "test"))) {
      var id =
          configs
              .create(Json.obj("kind", "model", "config_key", "upgrade-key", "name", "upgrade"))
              .path("id")
              .asText();
      var doc =
          Json.obj(
              "provider", "deepseek", "model_id", "chat", "base_url", "https://api.deepseek.com");
      stored =
          (ObjectNode)
              configs
                  .draft(id, Json.obj("version_key", "1", "document", doc, "api_key", "sk-fixture"))
                  .path("document");
      configs.draft(id, Json.obj("version_key", "2", "document", stored));
    }
    String ref = stored.path("secret_ref").asText();
    String query = "SELECT ciphertext FROM iris_model_credential WHERE id=?";
    var before = db.one(query, ref);
    DefaultEnvironmentUpgrade.apply(db, secrets);
    var after = db.one(query, ref);
    assertNotEquals(before, after);
    DefaultEnvironmentUpgrade.apply(db, secrets);
    assertEquals(after, db.one(query, ref));
    assertEquals(
        "default",
        db.one("SELECT environment FROM iris_client_app WHERE id=?", access.appId())
            .path("environment")
            .asText());
    assertEquals(
        "prod",
        db.one("SELECT environment FROM iris_tenant WHERE id=23").path("environment").asText());
    try (var scope = Identity.bind(Identity.system(1, "default"))) {
      assertEquals("sk-fixture", secrets.resolveModel(stored));
      assertThrows(
          Failure.class,
          () ->
              secrets.resolveModel(stored.deepCopy().put("base_url", "https://other.example/v1")));
    }
    for (var scopeId :
        List.of(
            Identity.system(1, "test"),
            Identity.system(23, "prod"),
            Identity.system(23, "default"))) {
      try (var scope = Identity.bind(scopeId)) {
        assertThrows(Failure.class, () -> secrets.resolveModel(stored));
      }
    }
  }

  @Test
  void modelCredentialsAreScopedEncryptedAndVersioned() {
    var secrets = new ModelSecrets(db, key -> "file-" + key);
    var configs = new ConfigService(db, null, secrets);
    try (var scope =
        dev.iris.identity.Identity.bind(dev.iris.identity.Identity.system(1, "test"))) {
      var id =
          configs
              .create(Json.obj("kind", "model", "config_key", "key-test", "name", "fixture"))
              .path("id")
              .asText();
      var doc =
          Json.obj("provider", "deepseek", "model_id", "test", "secret_ref", "deepseek-api-key");
      assertEquals("file-deepseek-api-key", secrets.resolveModel(doc));
      var first =
          configs.draft(
              id, Json.obj("version_key", "1", "document", doc, "api_key", "sk-fixture-a"));
      var saved = (ObjectNode) first.path("document");
      String ref = saved.path("secret_ref").asText();
      assertFalse(configs.get(id).toString().contains("sk-fixture-a"));
      assertFalse(
          db.one("SELECT * FROM iris_model_credential WHERE id=?", ref)
              .toString()
              .contains("sk-fixture-a"));
      assertEquals("sk-fixture-a", secrets.resolveModel(saved));
      assertThrows(Failure.class, () -> secrets.resolve(ref));
      assertThrows(
          Failure.class,
          () ->
              secrets.resolveModel(
                  saved.deepCopy().put("base_url", "https://api.deepseek.com/v1")));
      assertThrows(
          Failure.class, () -> new ModelSecrets(db, key -> "different").resolveModel(saved));
      try (var other =
          dev.iris.identity.Identity.bind(dev.iris.identity.Identity.system(2, "test"))) {
        assertThrows(Failure.class, () -> secrets.resolveModel(saved));
        assertThrows(
            Failure.class,
            () ->
                configs.editDraft(
                    id,
                    first.path("id").asText(),
                    Json.obj("expected_version", 1, "document", doc, "api_key", "sk-other")));
      }
      var otherId =
          configs
              .create(Json.obj("kind", "model", "config_key", "other", "name", "fixture"))
              .path("id")
              .asText();
      assertThrows(
          Failure.class,
          () -> configs.draft(otherId, Json.obj("version_key", "1", "document", saved)));
      assertThrows(
          Failure.class,
          () ->
              configs.draft(
                  id,
                  Json.obj(
                      "version_key", "2", "document", doc.deepCopy().put("api_key", "sk-inline"))));
      var next = configs.draft(id, Json.obj("version_key", "2", "document", saved));
      assertEquals("sk-fixture-a", secrets.resolveModel(next.path("document")));
      String vid = next.path("id").asText();
      var replaced =
          configs.editDraft(
              id,
              vid,
              Json.obj("expected_version", 1, "document", saved, "api_key", "sk-fixture-b"));
      assertEquals("sk-fixture-b", secrets.resolveModel(replaced.path("document")));
      assertEquals("sk-fixture-a", secrets.resolveModel(saved));
      configs.editDraft(id, vid, Json.obj("expected_version", 2, "document", doc));
      assertEquals(1, db.count("SELECT COUNT(*) FROM iris_model_credential WHERE config_id=?", id));
      assertThrows(Failure.class, () -> secrets.resolveModel(replaced.path("document")));
    }
  }

  @AfterEach
  void rollback() {
    tm.rollback(transaction);
    for (String table :
        List.of(
            "iris_knowledge_chunk",
            "iris_knowledge_revision",
            "iris_knowledge_document",
            "iris_knowledge_base",
            "iris_client_app",
            "iris_config_version",
            "iris_session",
            "iris_run",
            "iris_message",
            "iris_action",
            "iris_action_attempt",
            "iris_reply",
            "iris_model_call",
            "iris_quota_call",
            "iris_quota_month",
            "iris_session_event",
            "iris_delivery_receipt",
            "iris_outbox",
            "iris_request_dedup"))
      assertEquals(0, db.count("SELECT COUNT(*) FROM " + table), table);
  }

  @Test
  void fairDispatchFindsNewTenantBeyondOneFullQueue() {
    for (int i = 0; i < 24; i++) submit(null, "busy");
    var newcomer = submit(null, "new");
    db.update("UPDATE iris_session SET tenant_id=2 WHERE id=?", session(newcomer));
    assertEquals(newcomer, worker.fairCandidates(1).getFirst().path("id").asText());
    assertEquals(newcomer, worker.fairCandidates(2).get(1).path("id").asText());
  }

  @Test
  void retrievalAndProbeUseTheSameAccountAndRefuseBeforeDispatch() {
    var meter = new ModelQuota(db);
    var model = Json.obj("provider", "openai-compatible-embedding");
    var body = Json.obj("input", List.of("sample"));
    var provider = new java.util.concurrent.atomic.AtomicInteger();
    try (var binding =
        dev.iris.identity.Identity.bind(dev.iris.identity.Identity.system(1, "test"))) {
      db.update("UPDATE iris_tenant SET monthly_token_limit=1 WHERE id=1");
      assertEquals(
          "TENANT_TOKEN_LIMIT",
          assertThrows(
                  Failure.class,
                  () ->
                      meter.invoke(
                          model,
                          body,
                          () -> {
                            provider.incrementAndGet();
                            return Json.obj();
                          }))
              .code());
      assertEquals(0, provider.get());
      db.update("UPDATE iris_tenant SET monthly_token_limit=100 WHERE id=1");
      var result = meter.invoke(model, body, () -> Json.obj("usage", Json.obj("total_tokens", 4)));
      assertEquals(4, result.at("/usage/total_tokens").asInt());
      ModelQuota.probe(
          db,
          new MockModelClient(),
          new dev.iris.spi.ModelClient.Request(
              Json.obj("provider", "mock"), Json.arr(), Json.arr(), 32));
      assertEquals(6, TenantQuota.usage(db, 1).path("used_tokens").asLong());
      var rerank = Json.obj("provider", "openai-compatible-rerank");
      assertThrows(
          Failure.class,
          () ->
              meter.invoke(
                  rerank,
                  body,
                  () -> {
                    throw new Failure(502, "FAILED", "no response");
                  }));
      assertEquals(0, TenantQuota.usage(db, 1).path("reserved_tokens").asLong());
      assertEquals(6, TenantQuota.usage(db, 1).path("used_tokens").asLong());
    }
  }

  @Test
  void budgetUsesReportedTokensAndFreezesRate() {
    db.update(
        "UPDATE iris_tenant SET"
            + " monthly_token_limit=10,price_per_million=2.75,monthly_cost_limit=0.000027 WHERE"
            + " id=1");
    var model = snapshot.path("model");
    TenantQuota.reserve(db, 1, "one", "chat", model, 9);
    assertEquals(
        "TENANT_COST_LIMIT",
        assertThrows(Failure.class, () -> TenantQuota.reserve(db, 1, "two", "chat", model, 1))
            .code());
    assertEquals(
        "TENANT_TOKEN_LIMIT",
        assertThrows(Failure.class, () -> TenantQuota.reserve(db, 1, "three", "chat", model, 2))
            .code());
    db.update("UPDATE iris_tenant SET price_per_million=1 WHERE id=1");
    TenantQuota.settle(
        db, "one", Json.obj("total_tokens", 5, "prompt_tokens", 3, "completion_tokens", 2));
    TenantQuota.settle(db, "one", Json.obj("total_tokens", 99));
    TenantQuota.release(db, "one");
    var usage = TenantQuota.usage(db, 1);
    assertEquals(5, usage.path("used_tokens").asLong());
    assertEquals(0, usage.path("reserved_tokens").asLong());
    assertEquals(
        0,
        new java.math.BigDecimal("0.00001375").compareTo(usage.path("used_cost").decimalValue()));
    assertEquals(0, db.count("SELECT COUNT(*) FROM iris_quota_call WHERE state='held'"));
  }

  @Test
  void unknownUsageExplicitAndLostWorkersRecoveredOnce() {
    TenantQuota.reserve(db, 1, "pending", "rerank", Json.obj(), 20);
    TenantQuota.reserve(db, 1, "failure", "probe", Json.obj(), 10);
    TenantQuota.reserve(db, 1, "unknown", "embedding", Json.obj(), 12);
    TenantQuota.release(db, "failure");
    TenantQuota.settle(db, "unknown", Json.obj());
    db.update("UPDATE iris_quota_call SET created_at=UTC_TIMESTAMP()-INTERVAL 20 MINUTE");
    TenantQuota.recover(db);
    TenantQuota.recover(db);
    var usage = TenantQuota.usage(db, 1);
    assertEquals(32, usage.path("estimated_tokens").asLong());
    assertEquals(0, usage.path("reserved_tokens").asLong());
    TenantQuota.settle(db, "pending", Json.obj("input_tokens", 3, "output_tokens", 1));
    usage = TenantQuota.usage(db, 1);
    assertEquals(16, usage.path("used_tokens").asLong());
    assertEquals(12, usage.path("estimated_tokens").asLong());
    assertEquals(16, usage.path("unpriced_tokens").asLong());
  }

  @Test
  void lateSettlementBelongsToOriginalMonth() {
    TenantQuota.reserve(db, 1, "jan", "chat", Json.obj(), 70);
    db.update("UPDATE iris_quota_month SET period='2000-01'");
    db.update("UPDATE iris_quota_call SET period='2000-01'");
    TenantQuota.settle(db, "jan", Json.obj("total_tokens", 13));
    assertEquals(13, db.count("SELECT used_tokens FROM iris_quota_month WHERE period='2000-01'"));
    assertEquals(0, TenantQuota.usage(db, 1).path("used_tokens").asLong());
  }

  String submit(String sid, String content) {
    var request = Json.obj("messages", Json.arr().add(Json.obj("content", content)));
    if (sid == null) request.put("agent", "fixture");
    else request.put("session_id", sid);
    return runs.submit(access, Json.id("req"), request, snapshot).path("run_id").asText();
  }

  String session(String id) {
    return runs.raw(access, id).path("session_id").asText();
  }

  ObjectNode execute(String id) {
    var lease = worker.claim(id);
    assertNotNull(lease);
    new AgentRuntime(new MockModelClient()).run(worker.open(lease));
    return runs.result(access, id);
  }

  @Test
  void delayedEditedReceiptBelongsToOriginalTurn() {
    var first = submit(null, "old");
    String sid = session(first);
    var second = submit(sid, "new");
    var old = execute(first);
    api.receipt(
        access,
        sid,
        Json.obj(
            "reply_id", old.path("reply_id"), "status", "edited", "content", "edited old answer"),
        "receipt");
    var answer = execute(second);
    assertEquals("Mock 已收到：new", answer.path("reply").asText(), answer.toString());
    assertEquals(1, runs.raw(access, second).path("model_calls").asInt());
    var messages = runs.raw(access, second).at("/checkpoint/transcript");
    assertEquals("edited old answer", messages.get(1).path("content").asText());
    assertEquals("new", messages.get(2).path("content").asText());
  }

  List<String> candidates() {
    return worker.candidates().stream().map(r -> r.path("id").asText()).toList();
  }

  @Test
  void waitingSessionCannotStarveOtherSessionsOrLostLeases() {
    var first = submit(null, "waiting");
    var sid = session(first);
    assertNotNull(worker.claim(first));
    db.update("UPDATE iris_run SET status='needs_action' WHERE id=?", first);
    String next = submit(sid, "next");
    for (int i = 0; i < 22; i++) submit(sid, "blocked" + i);
    db.update("UPDATE iris_run SET created_at='2025-01-01' WHERE session_id=?", sid);
    var independent = submit(null, "ready");
    submit(session(independent), "later");
    assertEquals(List.of(independent), candidates());
    assertNotNull(worker.claim(independent));
    assertTrue(candidates().isEmpty());
    db.update("UPDATE iris_run SET lease_until='2025-01-01' WHERE id=?", independent);
    assertEquals(List.of(independent), candidates());
    runs.cancel(access, first, "cancel");
    assertEquals(List.of(next, independent), candidates());
  }

  void caller() {
    snapshot
        .withArray("tools")
        .add(
            Json.obj(
                "_config_key",
                "ticket.create",
                "_version_id",
                "ticket-v1",
                "name",
                "ticket_create",
                "execution_mode",
                "caller",
                "effect",
                "write",
                "input_schema",
                Json.obj("type", "object")));
    snapshot
        .withObject("model")
        .withArray("script")
        .add(
            Json.obj(
                "role",
                "assistant",
                "tool_calls",
                Json.arr()
                    .add(
                        Json.obj(
                            "type",
                            "function",
                            "function",
                            Json.obj("name", "ticket_create", "arguments", "{}")))));
  }

  @Test
  void cancelledUnclaimedWriteCanBeRequestedAgainButUnknownIsProtected() {
    caller();
    String first = submit(null, "create");
    String sid = session(first);
    String old = execute(first).at("/actions/0/action_id").asText();
    assertFalse(old.isBlank());
    runs.cancel(access, first, "cancel-first");
    var second = submit(sid, "try again");
    var action = execute(second).at("/actions/0");
    var id = action.path("action_id").asText();
    assertFalse(id.isBlank());
    assertNotEquals(old, id);
    assertEquals("requested", action.path("state").asText());
    var claim = runs.claim(access, second, id, "claim");
    assertEquals(id, claim.path("idempotency_key").asText());
    runs.toolResults(
        access,
        second,
        "unknown",
        Json.obj(
            "results",
            Json.arr()
                .add(
                    Json.obj(
                        "action_id",
                        id,
                        "execution_token",
                        claim.path("execution_token"),
                        "status",
                        "unknown"))));
    runs.cancel(access, second, "cancel-second");
    var third = submit(sid, "again");
    assertEquals("OPERATION_PENDING", execute(third).path("stop_reason").asText());
    assertEquals(2, db.count("SELECT COUNT(*) FROM iris_action"));
  }

  @Test
  void longHistoryDoesNotDuplicateAllGeneratedAnswersInMemory() {
    snapshot
        .withObject("agent")
        .put("instructions", "{{memory}}\n{{context}}")
        .withArray("builtin_tools")
        .add("read_session_history");
    var first = submit(null, "first");
    var sid = session(first);
    for (int i = 0; i < 42; i++) {
      String id = i == 0 ? first : submit(sid, "question" + i);
      db.update("UPDATE iris_run SET status='completed' WHERE id=?", id);
      db.update(
          "INSERT INTO iris_reply(id,session_id,run_id,parts_json) VALUES(?,?,?,?)",
          "prior" + i,
          sid,
          id,
          Json.stringify("A".repeat(3000)));
    }
    String last = submit(sid, "latest");
    var result = execute(last);
    assertEquals("completed", result.path("status").asText());
    var raw = runs.raw(access, last);
    assertEquals("extractive", raw.at("/snapshot/history_summary/strategy").asText());
    assertTrue(raw.at("/snapshot/memory/prior_replies").size() <= 20);
    assertEquals(
        "prior41",
        raw.at("/snapshot/memory/prior_replies")
            .get(raw.at("/snapshot/memory/prior_replies").size() - 1)
            .path("reply_id")
            .asText());
    assertTrue(result.path("reply").asText().endsWith("latest"));
    assertEquals(
        3000,
        db.one("SELECT parts_json FROM iris_reply WHERE id='prior0'")
            .path("parts")
            .asText()
            .length());
  }

  @Test
  void committedResponseSurvivesLeaseRecoveryWithoutModelReplay() {
    var id = submit(null, "recover");
    var port = worker.open(worker.claim(id));
    var request = port.request();
    var call = port.reserveModel(request);
    port.recordModel(call, new MockModelClient().generate(request));
    db.update("UPDATE iris_run SET lease_until='2025-01-01' WHERE id=?", id);
    var recovered = execute(id);
    assertEquals("Mock 已收到：recover", recovered.path("reply").asText());
    assertEquals(1, runs.raw(access, id).path("model_calls").asInt());
    assertEquals("LEASE_LOST", assertThrows(Failure.class, port::checkActive).code());
  }

  @Test
  void callerResultResumesOriginalRunOnce() {
    caller();
    snapshot
        .withObject("model")
        .withArray("script")
        .add(Json.obj("role", "assistant", "content", "finished"));
    db.update(
        "INSERT INTO iris_config_version(id,config_id,version_key,document_json,digest)"
            + " VALUES('ticket-v1','fixture','v1','{}','fixture')");
    var id = submit(null, "start");
    var action = execute(id).at("/actions/0/action_id").asText();
    var claim = runs.claim(access, id, action, "first");
    var results =
        Json.obj(
            "results",
            Json.arr()
                .add(
                    Json.obj(
                        "action_id",
                        action,
                        "execution_token",
                        claim.path("execution_token"),
                        "status",
                        "succeeded",
                        "output",
                        Json.obj("ticket_id", "fixture"))));
    runs.toolResults(access, id, "result", results);
    assertEquals(List.of(id), candidates());
    assertEquals("finished", execute(id).path("reply").asText());
    assertEquals(
        "completed", runs.toolResults(access, id, "result", results).path("status").asText());
    assertEquals(1, db.count("SELECT COUNT(*) FROM iris_action"));
    assertEquals(1, db.count("SELECT COUNT(*) FROM iris_action_attempt"));
    assertEquals(2, runs.raw(access, id).path("model_calls").asInt());
  }

  @Test
  void capsSupplementalHistoryWithoutChangingFactsOrTheCurrentContext() {
    snapshot.withObject("agent").put("instructions", "{{memory}} {{context}} {{prior_results}}");
    var previous = submit(null, "previous");
    var sid = session(previous);
    execute(previous);
    var stored = Json.obj();
    for (int i = 0; i < 45; i++)
      stored.set(
          "r" + i,
          Json.obj(
              "context",
              Json.obj("detail", "a".repeat(1600), "value", i),
              "source_run_id",
              "r" + i));
    db.update(
        "UPDATE iris_session SET context_json=?,working_state_json=? WHERE id=?",
        stored.toString(),
        Json.obj("facts", Json.obj("default", Json.obj("model", Json.obj("value", "X300"))))
            .toString(),
        sid);
    var req =
        Json.obj(
            "session_id",
            sid,
            "context",
            Json.obj("important", "now"),
            "messages",
            Json.arr().add(Json.obj("content", "go")));
    var id = runs.submit(access, "current", req, snapshot).path("run_id").asText();
    assertEquals("completed", execute(id).path("status").asText());
    var ctx = runs.raw(access, id).at("/snapshot/context");
    assertTrue(ctx.path("prior_supplemental").toString().length() <= 12000);
    assertEquals(44, ctx.at("/prior_supplemental/r44/context/value").asInt());
    assertTrue(ctx.at("/prior_supplemental/omitted").asInt() > 0);
    assertFalse(ctx.path("memory").has("supplemental"));
    assertFalse(ctx.path("memory").has("prior_results"));
    assertEquals("X300", ctx.at("/memory/facts/default/model/value").asText());
    assertEquals("now", ctx.at("/supplemental/important").asText());
    assertEquals(46, runs.session(access, sid).path("context").size());
  }

  @Test
  void largeJavaToolResultCanDisplaceHistoryButNeverCurrentInputs() {
    snapshot.withObject("agent").put("instructions", "{{memory}}");
    snapshot.withObject("effective").withObject("budget").put("max_input_chars", 6500);
    snapshot
        .withArray("tools")
        .add(
            Json.obj(
                "name",
                "echo",
                "handler",
                "echo",
                "_version_id",
                "echo-v1",
                "_config_key",
                "echo",
                "effect",
                "read",
                "execution_mode",
                "java",
                "input_schema",
                Json.obj("type", "object")));
    var call =
        Json.obj(
            "role",
            "assistant",
            "tool_calls",
            Json.arr()
                .add(
                    Json.obj(
                        "type",
                        "function",
                        "function",
                        Json.obj(
                            "name",
                            "echo",
                            "arguments",
                            Json.obj("data", "A".repeat(1500)).toString()))));
    snapshot
        .withObject("model")
        .withArray("script")
        .add(Json.obj("role", "assistant", "content", "z".repeat(4000)))
        .add(call);
    String previous = submit(null, "old");
    String sid = session(previous);
    execute(previous);
    var request =
        Json.obj(
            "session_id",
            sid,
            "messages",
            Json.arr()
                .add(Json.obj("content", "current-first"))
                .add(Json.obj("content", "current-last")));
    var id = runs.submit(access, "tools", request, snapshot).path("run_id").asText();
    var port = worker.open(worker.claim(id));
    var firstRequest = port.request();
    assertTrue(firstRequest.messages().toString().contains("z".repeat(4000)));
    var callId = port.reserveModel(firstRequest);
    var answer = new MockModelClient().generate(firstRequest);
    port.recordModel(callId, answer);
    assertFalse(port.executeTools((ArrayNode) answer.message().path("tool_calls")));
    var followup = port.request();
    var messages = followup.messages();
    assertTrue(messages.toString().length() + followup.tools().toString().length() <= 6500);
    assertTrue(messages.toString().contains("source_message_ids"));
    assertTrue(messages.toString().contains("current-first"));
    assertTrue(messages.toString().contains("current-last"));
    assertEquals("assistant", messages.get(messages.size() - 2).path("role").asText());
    assertEquals("tool", messages.get(messages.size() - 1).path("role").asText());
    assertTrue(
        messages.get(messages.size() - 1).path("content").asText().contains("A".repeat(1500)));
    assertTrue(
        runs.raw(access, id).at("/checkpoint/transcript").toString().contains("z".repeat(4000)));
    assertEquals(1, db.count("SELECT COUNT(*) FROM iris_action WHERE status='succeeded'"));
  }

  @Test
  void memoryWriteAndGuardrailUseDistinctModelRounds() {
    var update =
        Json.obj(
            "updates",
            Json.arr().add(Json.obj("subject", "default", "key", "model", "value", "X300")));
    snapshot
        .withObject("agent")
        .put("instructions", "{{memory}}")
        .withArray("builtin_tools")
        .add("write_memory");
    snapshot
        .withObject("agent")
        .set("guardrail", Json.obj("enabled", true, "instructions", "review"));
    snapshot
        .withObject("model")
        .withArray("script")
        .add(
            Json.obj(
                "role",
                "assistant",
                "tool_calls",
                Json.arr()
                    .add(
                        Json.obj(
                            "type",
                            "function",
                            "function",
                            Json.obj("name", "write_memory", "arguments", update.toString())))))
        .add(Json.obj("role", "assistant", "content", "answer"));
    snapshot.set(
        "guard_model",
        Json.obj(
            "_version_id",
            "guard",
            "provider",
            "mock",
            "script",
            Json.arr()
                .add(
                    Json.obj(
                        "role",
                        "assistant",
                        "content",
                        Json.obj("decision", "block").toString()))));
    var id = submit(null, "my device is X300");
    var result = execute(id);
    assertEquals("OUTPUT_BLOCKED", result.path("stop_reason").asText(), result.toString());
    assertFalse(result.has("reply"));
    assertEquals(0, db.count("SELECT COUNT(*) FROM iris_reply"));
    assertEquals(3, runs.raw(access, id).path("model_calls").asInt());
    assertEquals(6, TenantQuota.usage(db, 1).path("used_tokens").asLong());
    assertEquals(
        1,
        db.count(
            "SELECT COUNT(*) FROM iris_quota_call WHERE kind='guardrail' AND state='reported'"));
    assertEquals(1, db.count("SELECT COUNT(*) FROM iris_model_call WHERE call_type='guardrail'"));
    assertEquals(
        "X300",
        runs.session(access, session(id)).at("/working_state/facts/default/model/value").asText());
  }

  private static ObjectNode toolCall(String name, ObjectNode args) {
    return Json.obj(
        "id",
        Json.id("call"),
        "type",
        "function",
        "function",
        Json.obj("name", name, "arguments", args.toString()));
  }

  @Test
  void taskPausesAndResumesForItsOwnerWithOptimisticVersion() {
    snapshot.withObject("agent").withArray("builtin_tools").add("update_task");
    String id = submit(null, "start");
    var lease = worker.claim(id);
    var port = worker.open(lease);
    var create =
        Json.obj(
            "subject",
            "default",
            "goal",
            "compare",
            "constraints",
            "verified",
            "status",
            "paused",
            "expected_version",
            0);
    port.executeTools(Json.arr().add(toolCall("update_task", create)));
    var task = SessionState.state(lease).path("tasks").elements().next();
    String taskId = task.path("task_id").asText();
    assertEquals(1, task.path("version").asInt());
    port.finishText("paused");
    var next = submit(session(id), "continue");
    var second = worker.open(worker.claim(next));
    assertTrue(second.request().messages().toString().contains(taskId));
    var update =
        Json.obj(
            "task_id",
            taskId,
            "subject",
            "default",
            "expected_version",
            1,
            "status",
            "active",
            "next_step",
            "confirm");
    second.executeTools(Json.arr().add(toolCall("update_task", update)));
    assertEquals(
        "confirm", SessionState.state(lease).path("tasks").path(taskId).path("next_step").asText());
    second.executeTools(Json.arr().add(toolCall("update_task", update.put("status", "cancelled"))));
    assertTrue(second.request().messages().toString().contains("TASK_CONFLICT"));
    assertEquals(
        "active", SessionState.state(lease).path("tasks").path(taskId).path("status").asText());
    assertThrows(
        Failure.class,
        () ->
            SessionTasks.update(
                lease,
                snapshot,
                Json.obj("current_messages", List.of(Json.obj("sender_id", "other"))),
                update));
    assertEquals(
        2, db.count("SELECT COUNT(*) FROM iris_session_event WHERE event_type='task.updated'"));
  }

  @Test
  void taskVersionIsIndependentOfCallerRecovery() {
    caller();
    snapshot.withObject("agent").withArray("builtin_tools").add("update_task");
    db.update(
        "INSERT INTO iris_config_version(id,config_id,version_key,document_json,digest)"
            + " VALUES('ticket-v1','fixture','v1','{}','fixture')");
    String id = submit(null, "apply");
    var lease = worker.claim(id);
    var port = worker.open(lease);
    var create =
        Json.obj("subject", "default", "goal", "apply", "status", "active", "expected_version", 0);
    port.executeTools(Json.arr().add(toolCall("update_task", create)));
    var task = SessionState.state(lease).path("tasks").elements().next();
    String taskId = task.path("task_id").asText();
    var close =
        Json.obj(
            "task_id", taskId, "subject", "default", "expected_version", 1, "status", "completed");
    db.update("UPDATE iris_run SET lease_until='2025-01-01' WHERE id=?", id);
    var resumed = worker.open(worker.claim(id));
    assertTrue(resumed.executeTools(Json.arr().add(toolCall("ticket_create", Json.obj()))));
    assertEquals(task, SessionState.state(lease).path("tasks").path(taskId));
    var action = db.one("SELECT id FROM iris_action WHERE run_id=?", id).path("id").asText();
    var claim = runs.claim(access, id, action, "claim");
    var results =
        Json.obj(
            "results",
            Json.arr()
                .add(
                    Json.obj(
                        "action_id",
                        action,
                        "execution_token",
                        claim.path("execution_token"),
                        "status",
                        "succeeded",
                        "output",
                        Json.obj("reference", "R1"))));
    runs.toolResults(access, id, "answer", results);
    var finished = worker.open(worker.claim(id));
    assertTrue(finished.request().messages().toString().contains("succeeded"));
    finished.executeTools(Json.arr().add(toolCall("update_task", close)));
    finished.finishText("done");
    assertEquals(
        "completed", SessionState.state(lease).path("tasks").path(taskId).path("status").asText());
    assertEquals(1, db.count("SELECT COUNT(*) FROM iris_action"));
    assertEquals(1, db.count("SELECT COUNT(*) FROM iris_action_attempt"));
  }

  @Test
  void evidenceGuardCannotApproveAnInventedOperation() {
    snapshot
        .withObject("agent")
        .set(
            "guardrail",
            Json.obj("enabled", true, "require_evidence", true, "instructions", "review"));
    snapshot.set(
        "guard_model",
        Json.obj(
            "_version_id",
            "guard",
            "provider",
            "mock",
            "script",
            List.of(
                Json.obj(
                    "role",
                    "assistant",
                    "content",
                    Json.obj(
                            "decision",
                            "allow",
                            "claim",
                            "operation",
                            "references",
                            List.of("fake"))
                        .toString()))));
    var id = submit(null, "submit");
    assertEquals("OUTPUT_UNGROUNDED", execute(id).path("stop_reason").asText());
    assertEquals(0, db.count("SELECT COUNT(*) FROM iris_reply"));
  }

  @Test
  void basicMemoryRejectsHiddenParametersAndPersistsOnlyAcceptedUpdates() {
    snapshot.withObject("agent").withArray("builtin_tools").add("write_memory");
    var lease = worker.claim(submit(null, "remember"));
    var port = worker.open(lease);
    var fact = Json.obj("subject", "default", "key", "choice", "value", "one");
    var fields =
        SessionFacts.schema(Json.arr().add("default"), false)
            .at("/properties/updates/items/properties");
    assertEquals(3, fields.size());
    var invalid = fact.deepCopy().put("source_message_id", "invalid");
    port.executeTools(
        Json.arr().add(toolCall("write_memory", Json.obj("updates", List.of(fact, invalid)))));
    assertEquals(
        0, db.count("SELECT COUNT(*) FROM iris_session_event WHERE event_type='memory.updated'"));
    port.executeTools(Json.arr().add(toolCall("write_memory", Json.obj("updates", List.of(fact)))));
    var saved = SessionState.state(lease).at("/facts/default/choice");
    assertEquals("derived", saved.path("source").asText());
    assertEquals(lease.runId(), saved.path("source_run_id").asText());
    assertEquals("one", saved.path("value").asText());
  }

  @Test
  void memoryCanBeCorrectedRecalledAndWithdrawnWithoutOldValues() {
    var agent = snapshot.withObject("agent");
    agent.put("instructions", "{{memory}}");
    agent.put("advanced_memory", true);
    agent.withArray("builtin_tools").add("write_memory").add("read_memory");
    var id = submit(null, "facts");
    var lease = worker.claim(id);
    var port = worker.open(lease);
    var fact =
        Json.obj("subject", "default", "key", "choice", "value", "FIRST", "ttl_seconds", 3600);
    port.executeTools(Json.arr().add(toolCall("write_memory", Json.obj("updates", List.of(fact)))));
    fact.put("value", "SECOND").put("expected_version", 1);
    port.executeTools(Json.arr().add(toolCall("write_memory", Json.obj("updates", List.of(fact)))));
    var read = SessionFacts.read(lease, Json.obj("subject", "default", "prefix", "cho"));
    assertEquals("SECOND", read.at("/facts/choice/value").asText());
    assertEquals(2, read.at("/facts/choice/version").asInt());
    assertTrue(
        SessionFacts.visible(
                SessionState.state(lease).path("facts"), java.time.Instant.now().plusSeconds(4000))
            .isEmpty());
    assertFalse(port.request().messages().toString().contains("FIRST"));
    fact.remove("ttl_seconds");
    fact.putNull("value").put("forget", true).put("expected_version", 2);
    port.executeTools(Json.arr().add(toolCall("write_memory", Json.obj("updates", List.of(fact)))));
    assertTrue(SessionState.state(lease).path("facts").isEmpty());
    assertEquals(
        3, db.count("SELECT COUNT(*) FROM iris_session_event WHERE event_type='memory.updated'"));
  }

  @Test
  void knowledgeEvidenceRequiresLiveLibraryScopeContentAndRevision() {
    var lease = worker.claim(submit(null, "check"));
    worker.open(lease);
    snapshot.withObject("agent").withArray("knowledge_bases").add("kb");
    db.update(
        "INSERT INTO"
            + " iris_knowledge_base(id,name,description,tenant_id,environment,app_ids_json,embedding_model_json,options_json)"
            + " VALUES('kb','fixture','fixture',1,'test','[]','{}','{}')");
    db.update(
        "INSERT INTO iris_knowledge_document(id,knowledge_id,title,active_revision_id)"
            + " VALUES('doc','kb','title','rev')");
    db.update(
        "INSERT INTO"
            + " iris_knowledge_revision(id,document_id,filename,source_blob,scope_json,options_json,status)"
            + " VALUES('rev','doc','fixture','fixture','{}','{}','ready')");
    db.update(
        "INSERT INTO iris_knowledge_chunk(id,revision_id,ordinal,content,location_json)"
            + " VALUES('chunk','rev',0,'visible','{}')");
    var action =
        new ActionStore(lease, mock(RunStreams.class))
            .registerAction(
                toolCall("search_knowledge", Json.obj()),
                Json.obj(
                    "_config_key",
                    "search_knowledge",
                    "_version_id",
                    "fixture",
                    "effect",
                    "read",
                    "execution_mode",
                    "java",
                    "name",
                    "search_knowledge"),
                Json.obj());
    var result = Json.obj("matches", List.of(Json.obj("chunk_id", "chunk", "content", "visible")));
    db.update(
        "UPDATE iris_action SET status='succeeded',result_json=? WHERE id=?",
        result.toString(),
        action.path("id").asText());
    var evidence = ReviewEvidence.collect(lease, snapshot);
    assertEquals("visible", evidence.at("/chunk/content").asText());
    assertFalse(evidence.toString().contains("execution_context"));
    db.update(
        "UPDATE iris_knowledge_revision SET scope_json=? WHERE id='rev'",
        Json.obj("team", "restricted").toString());
    assertEquals(
        "EVIDENCE_REVOKED",
        assertThrows(Failure.class, () -> ReviewEvidence.collect(lease, snapshot)).code());
    db.update("UPDATE iris_knowledge_revision SET scope_json='{}' WHERE id='rev'");
    db.update(
        "UPDATE iris_knowledge_base SET app_ids_json=? WHERE id='kb'",
        Json.arr().add("other").toString());
    assertThrows(Failure.class, () -> ReviewEvidence.collect(lease, snapshot));
    db.update("UPDATE iris_knowledge_base SET app_ids_json='[]' WHERE id='kb'");
    db.update("UPDATE iris_knowledge_chunk SET content='changed' WHERE id='chunk'");
    assertThrows(Failure.class, () -> ReviewEvidence.collect(lease, snapshot));
    db.update("UPDATE iris_knowledge_chunk SET content='visible' WHERE id='chunk'");
    db.update("UPDATE iris_knowledge_document SET active_revision_id=NULL WHERE id='doc'");
    assertThrows(Failure.class, () -> ReviewEvidence.collect(lease, snapshot));
  }

  @Test
  void projectedMemoryIsBoundedAndOlderFactsRemainPageableOnlyInTheirSession() {
    snapshot.withObject("agent").withArray("builtin_tools").add("read_memory");
    var lease = worker.claim(submit(null, "page"));
    worker.open(lease);
    var group = Json.obj();
    for (int i = 0; i < 45; i++)
      group.set(
          "k" + (100 + i),
          Json.obj("value", "v" + i, "recorded_at", java.time.Instant.ofEpochSecond(i).toString()));
    group.set("k000", Json.obj("expires_at", "2000-01-01T00:00:00Z", "value", "gone"));
    var facts = Json.obj("default", group);
    SessionState.save(lease, Json.obj("facts", facts));
    var projected =
        SessionFacts.project(Json.obj("facts", facts), snapshot, Json.arr(), 128000)
            .facts()
            .path("default");
    assertEquals(40, projected.size());
    assertFalse(projected.has("k100"));
    var query = Json.obj("subject", "default", "prefix", "k");
    var page = SessionFacts.read(lease, query);
    assertEquals(20, page.path("facts").size());
    assertEquals("v0", page.at("/facts/k100/value").asText());
    assertEquals("k119", page.path("next_after").asText());
    assertEquals(
        "v20",
        SessionFacts.read(lease, query.deepCopy().put("after", "k119"))
            .at("/facts/k120/value")
            .asText());
    var another = worker.claim(submit(null, "other"));
    assertTrue(SessionFacts.read(another, query).path("facts").isEmpty());
  }

  @Test
  void longSessionResumesTheRightTaskWithCorrectedMemoryAfterInterruption() {
    var agent = snapshot.withObject("agent");
    agent.put("instructions", "{{memory}}");
    agent.put("advanced_memory", true);
    agent.withArray("builtin_tools").add("read_memory").add("write_memory").add("update_task");
    String sid = null, taskId = null, correction = null;
    for (int round = 1; round <= 100; round++) {
      var id = submit(sid, "question" + round);
      var lease = worker.claim(id);
      sid = lease.sessionId();
      var port = worker.open(lease);
      if (round == 2 || round == 70) {
        var update =
            Json.obj(
                "subject",
                "default",
                "key",
                "ref",
                "value",
                round == 2 ? "old-choice" : "corrected-choice",
                "expected_version",
                round == 2 ? 0 : 1);
        port.executeTools(
            Json.arr().add(toolCall("write_memory", Json.obj("updates", List.of(update)))));
        if (round == 70) correction = id;
      }
      if (round == 2 || round == 40) {
        var task =
            Json.obj(
                "subject",
                "default",
                "goal",
                round == 2 ? "original" : "interruption",
                "status",
                round == 2 ? "paused" : "active",
                "expected_version",
                0);
        port.executeTools(Json.arr().add(toolCall("update_task", task)));
        if (round == 2) taskId = SessionState.state(lease).path("tasks").fieldNames().next();
      }
      if (round == 100) {
        var messages = port.request().messages().toString();
        assertTrue(messages.contains("corrected-choice"));
        assertFalse(messages.contains("old-choice"));
        assertTrue(messages.contains(taskId));
        assertEquals(
            correction,
            SessionFacts.read(lease, Json.obj("subject", "default"))
                .at("/facts/ref/source_run_id")
                .asText());
        var update =
            Json.obj(
                "subject", "default", "task_id", taskId, "expected_version", 1, "status", "active");
        port.executeTools(Json.arr().add(toolCall("update_task", update)));
        var tasks = SessionState.state(lease).path("tasks");
        assertEquals(2, tasks.size());
        assertEquals("active", tasks.path(taskId).path("status").asText());
        for (var item : tasks)
          if (!item.path("task_id").asText().equals(taskId))
            assertEquals(1, item.path("version").asInt());
      }
      port.finishText("ok");
    }
  }

  @Test
  void withdrawnAndRecreatedFactsDoNotAcceptAStaleUpdate() {
    var state = Json.obj();
    var cp = Json.obj("current_messages", List.of(Json.obj("sender_id", "a")));
    var now = java.time.Instant.now();
    var update = Json.obj("subject", "a", "key", "item", "value", "original");
    var updates = Json.arr().add(update);
    SessionFacts.apply(state, updates, cp, "first", now);
    update.put("forget", true).putNull("value");
    SessionFacts.apply(state, updates, cp, "withdraw", now);
    update.put("forget", false).put("value", "new");
    SessionFacts.apply(state, updates, cp, "recreate", now);
    update.put("expected_version", 1).put("value", "stale");
    assertEquals(
        "MEMORY_CONFLICT",
        assertThrows(Failure.class, () -> SessionFacts.apply(state, updates, cp, "late", now))
            .code());
    assertEquals("new", state.at("/facts/a/item/value").asText());
    update.remove("expected_version");
    assertThrows(
        Failure.class, () -> SessionFacts.apply(state, updates, Json.obj(), "foreign", now));
  }

  private void guard(String claim, List<String> refs) {
    snapshot
        .withObject("agent")
        .set(
            "guardrail",
            Json.obj(
                "enabled",
                true,
                "require_evidence",
                true,
                "allow_correction",
                true,
                "instructions",
                "review"));
    var review = Json.obj("decision", "allow", "claim", claim, "references", refs);
    snapshot.set(
        "guard_model",
        Json.obj(
            "_version_id",
            "guard",
            "provider",
            "mock",
            "script",
            List.of(Json.obj("role", "assistant", "content", review.toString()))));
  }

  private ObjectNode contract() {
    return Json.obj(
        "history_seconds",
        3600,
        "outcome",
        Json.obj(
            "path",
            "/state",
            "completed",
            List.of("done"),
            "accepted",
            List.of("queued"),
            "rejected",
            List.of("denied"),
            "receipt",
            "/ref"));
  }

  private String prepareWrite(String kind, String code) {
    caller();
    var tool = (ObjectNode) snapshot.at("/tools/0");
    tool.set("contract", contract());
    var rule =
        Json.obj(
            "kind",
            kind,
            "when",
            Json.obj("item", "X300"),
            "output",
            Json.obj("state", code, "ref", "T-3"),
            "receipt",
            "T-3",
            "applied",
            !code.equals("denied"));
    snapshot.set("_simulation", Json.obj("ticket_create", List.of(rule)));
    snapshot.withObject("agent").withArray("builtin_tools").add("respond").add("read_tool_result");
    return runs.submit(
            access,
            Json.id("attempt"),
            Json.obj("agent", "fixture", "messages", List.of(Json.obj("content", "X300"))),
            snapshot)
        .path("run_id")
        .asText();
  }

  private ObjectNode memory(String item) {
    return toolCall(
        "write_memory",
        Json.obj("updates", List.of(Json.obj("subject", "default", "key", "item", "value", item))));
  }

  private ObjectNode createTask() {
    return toolCall(
        "update_task",
        Json.obj("subject", "default", "status", "active", "goal", "apply", "expected_version", 0));
  }

  @Test
  void acceptedReceiptKeepsToolsAvailableAndPreservesReviewedModelReply() {
    guard("operation", List.of());
    var id = prepareWrite("success", "queued");
    var lease = worker.claim(id);
    var port = worker.open(lease);
    assertFalse(
        port.executeTools(Json.arr().add(toolCall("ticket_create", Json.obj("item", "X300")))));
    var action = db.one("SELECT * FROM iris_action WHERE run_id=?", id);
    assertEquals("succeeded", action.path("status").asText());
    assertTrue(port.request().messages().toString().contains("accepted"));
    assertTrue(SessionState.state(lease).path("tasks").isMissingNode());
    assertTrue(SessionState.state(lease).path("facts").isEmpty());
    ((ObjectNode) port.config.at("/guard_model/script/0"))
        .put(
            "content",
            Json.obj(
                    "decision",
                    "allow",
                    "claim",
                    "operation",
                    "references",
                    List.of(action.path("id")))
                .toString());
    assertTrue(port.request().tools().toString().contains("read_tool_result"));
    String reply = "登记编号 T-3，正在等待处理。";
    port.finishText(reply);
    assertEquals(reply, runs.result(access, id).path("reply").asText());
  }

  private String approvalRun() {
    caller();
    ((ObjectNode) snapshot.at("/tools/0"))
        .set("approval", Json.obj("required", true, "timeout_seconds", 60));
    snapshot
        .withObject("model")
        .withArray("script")
        .add(Json.obj("role", "assistant", "content", "finished"));
    return submit(null, "request");
  }

  @Test
  void approvalReleasesSessionResumesOriginalActionAndCannotBeRewritten() {
    String id = approvalRun();
    var paused = execute(id);
    assertEquals("approval_required", paused.path("stop_reason").asText());
    var action = paused.at("/actions/0");
    assertEquals("awaiting_approval", action.path("state").asText());
    assertTrue(action.path("expires_at").asText().endsWith("Z"));
    assertEquals("default", action.at("/sender_ids/0").asText());
    String aid = action.path("action_id").asText();
    assertThrows(Failure.class, () -> runs.claim(access, id, aid, "early"));
    assertEquals(0, db.count("SELECT COUNT(*) FROM iris_action_attempt"));
    var decision = Json.obj("decision", "approve", "operator_id", "reviewer");
    var noScope =
        new Access(
            access.appId(),
            1,
            "test",
            false,
            "test",
            Json.obj("scopes", List.of("runs:read", "tools:execute")));
    assertEquals(
        "SCOPE_DENIED",
        assertThrows(Failure.class, () -> runs.decision(noScope, id, aid, "wrong", decision))
            .code());
    assertThrows(
        Failure.class,
        () ->
            runs.decision(
                access, id, aid, "modify", decision.deepCopy().put("arguments", "other")));
    String other = submit(session(id), "second speaker");
    assertEquals(List.of(other), candidates());
    var lease = worker.claim(other);
    assertNotNull(lease);
    assertEquals("queued", runs.decision(access, id, aid, "ok", decision).path("status").asText());
    runs.decision(access, id, aid, "ok", decision);
    assertThrows(
        Failure.class,
        () -> runs.decision(access, id, aid, "ok", decision.deepCopy().put("decision", "reject")));
    assertThrows(Failure.class, () -> runs.decision(access, id, aid, "again", decision));
    assertNull(worker.claim(id));
    worker.open(lease).finishText("second reply");
    assertEquals(List.of(id), candidates());
    var ready = execute(id);
    assertEquals("caller_execution_required", ready.path("stop_reason").asText());
    assertEquals(aid, ready.at("/actions/0/action_id").asText());
    assertEquals(1, runs.raw(access, id).path("model_calls").asInt());
    var claim = runs.claim(access, id, aid, "now");
    assertEquals("default", claim.at("/execution_context/sender_ids/0").asText());
    assertEquals(1, db.count("SELECT COUNT(*) FROM iris_action_attempt"));
    assertEquals(
        "reviewer",
        db.one("SELECT approval_json FROM iris_action").at("/approval/operator_id").asText());
  }

  @Test
  void approvalRejectExpiryAndCancellationNeverDispatch() {
    String id = approvalRun();
    var body =
        Json.obj("decision", "reject", "operator_id", "reviewer", "reason", "private comment");
    String aid = execute(id).at("/actions/0/action_id").asText();
    runs.decision(access, id, aid, "reject", body);
    assertEquals("finished", execute(id).path("reply").asText());
    var transcript = runs.raw(access, id).at("/checkpoint/transcript").toString();
    assertTrue(transcript.contains("APPROVAL_REJECTED"));
    assertFalse(transcript.contains("private comment"));
    String next = submit(null, "new request");
    String second = execute(next).at("/actions/0/action_id").asText();
    db.update("UPDATE iris_action SET approval_expires_at='2020-01-01' WHERE id=?", second);
    assertEquals(
        "APPROVAL_EXPIRED",
        assertThrows(Failure.class, () -> runs.decision(access, next, second, "late", body))
            .code());
    worker.expireApprovals();
    assertEquals("finished", execute(next).path("reply").asText());
    assertTrue(
        runs.raw(access, next)
            .at("/checkpoint/transcript")
            .toString()
            .contains("APPROVAL_EXPIRED"));
    String last = submit(null, "last request");
    String finalAction = execute(last).at("/actions/0/action_id").asText();
    runs.cancel(access, last, "cancel");
    assertThrows(Failure.class, () -> runs.decision(access, last, finalAction, "late", body));
    assertEquals(0, db.count("SELECT COUNT(*) FROM iris_action_attempt"));
    assertTrue(candidates().isEmpty());
  }

  @Test
  void approvalBatchRequiresSeparateDecisionsAndPreservesNewerMemory() {
    caller();
    ((ObjectNode) snapshot.at("/tools/0")).set("approval", Json.obj("required", true));
    ((com.fasterxml.jackson.databind.node.ArrayNode) snapshot.at("/model/script/0/tool_calls"))
        .add(toolCall("ticket_create", Json.obj("item", "second")));
    snapshot.withObject("agent").withArray("builtin_tools").add("write_memory");
    var id = submit(null, "first");
    var paused = execute(id);
    assertEquals(2, paused.path("actions").size());
    String a = paused.at("/actions/0/action_id").asText(),
        b = paused.at("/actions/1/action_id").asText();
    var body = Json.obj("decision", "approve", "operator_id", "staff");
    var partial = runs.decision(access, id, a, "allow", body);
    assertEquals("approval_required", partial.path("stop_reason").asText());
    assertEquals(1, partial.path("actions").size());
    assertThrows(Failure.class, () -> runs.claim(access, id, a, "early"));
    String sid = session(id);
    var other = worker.open(worker.claim(submit(sid, "X200")));
    other.executeTools(Json.arr().add(memory("X200")));
    other.finishText("second reply");
    runs.decision(access, id, b, "reject", body.put("decision", "reject"));
    var resumed = worker.open(worker.claim(id));
    resumed.executeTools(Json.arr().add(memory("X100")));
    assertEquals(
        "X200", runs.session(access, sid).at("/working_state/facts/default/item/value").asText());
    assertTrue(resumed.request().messages().toString().contains("MEMORY_CONFLICT"));
    assertTrue(
        resumed.executeTools(
            (com.fasterxml.jackson.databind.node.ArrayNode)
                resumed.pendingResponse().path("tool_calls")));
    var ready = runs.result(access, id);
    assertEquals(a, ready.at("/actions/0/action_id").asText());
    assertEquals(1, ready.path("actions").size());
  }

  @Test
  void approvalConfigRejectsLegacyAndInvalidRules() {
    var tool = Json.obj("effect", "write", "contract", Json.obj("confirmation", "/confirm"));
    assertThrows(Failure.class, () -> ToolContract.validate(tool));
    tool.remove("contract");
    tool.set("approval", Json.obj("required", true, "timeout_seconds", 0));
    assertThrows(Failure.class, () -> ToolContract.validate(tool));
    tool.set("approval", Json.obj("required", true));
    ToolContract.validate(tool);
    assertThrows(Failure.class, () -> ToolContract.validate(tool.put("effect", "read")));
  }

  @Test
  void rejectionOnlySupportsFacts() {
    var id = prepareWrite("rejected", "denied");
    var lease = worker.claim(id);
    var port = worker.open(lease);
    port.executeTools(Json.arr().add(toolCall("ticket_create", Json.obj("item", "X300"))));
    assertEquals(1, db.count("SELECT COUNT(*) FROM iris_action WHERE status='failed'"));
    var sources = ReviewEvidence.collect(lease, snapshot);
    var ref = sources.fieldNames().next();
    assertEquals("rejected", sources.path(ref).at("/business/state").asText());
    assertFalse(sources.path(ref).has("result"));
    var review = Json.obj("decision", "allow", "claim", "fact", "references", List.of(ref));
    ReviewEvidence.verify(review, sources);
    assertThrows(
        Failure.class, () -> ReviewEvidence.verify(review.put("claim", "operation"), sources));
    db.update("UPDATE iris_action SET result_json='{}' WHERE id=?", ref);
    assertTrue(ReviewEvidence.collect(lease, snapshot).isEmpty());
  }

  @Test
  void unknownWriteCanOnlyBeReconciledOnItsOriginalAction() {
    var id = prepareWrite("unknown", "done");
    var lease = worker.claim(id);
    var port = worker.open(lease);
    assertTrue(
        port.executeTools(Json.arr().add(toolCall("ticket_create", Json.obj("item", "X300")))));
    var a = db.one("SELECT * FROM iris_action WHERE run_id=?", id);
    assertEquals("unknown", a.path("status").asText());
    db.update(
        "INSERT INTO iris_config_version(id,config_id,version_key,document_json,digest)"
            + " VALUES('ticket-v1','fixture','v1',?,'fixture')",
        snapshot.at("/tools/0").toString());
    var evidence =
        Json.obj(
            "status",
            "succeeded",
            "expected_action_version",
            a.path("version"),
            "evidence",
            "ledger",
            "output",
            Json.obj("state", "done", "ref", "T-3"));
    runs.reconcile(access, a.path("id").asText(), evidence);
    var resumed = worker.open(worker.claim(id));
    assertEquals(
        "NO_PROGRESS_LIMIT",
        assertThrows(
                Failure.class,
                () ->
                    resumed.executeTools(
                        Json.arr().add(toolCall("ticket_create", Json.obj("item", "X300")))))
            .code());
    assertEquals(1, db.count("SELECT COUNT(*) FROM iris_action"));
    assertEquals(
        1,
        db.count("SELECT COUNT(*) FROM iris_session_event WHERE event_type='simulation.result'"));
  }

  @Test
  void explicitResponseCorrectsTextOnceAndPreservesAgentDecision() {
    snapshot
        .withObject("agent")
        .put("require_respond", true)
        .withArray("builtin_tools")
        .add("write_memory");
    snapshot.withObject("effective").withObject("budget").put("max_model_calls", 2);
    snapshot
        .withObject("model")
        .withArray("script")
        .add(Json.obj("role", "assistant", "content", "unvalidated draft"))
        .add(
            Json.obj(
                "role",
                "assistant",
                "tool_calls",
                List.of(
                    toolCall("respond", Json.obj("status", "needs_input", "reply", "question")))));
    var id = submit(null, "check");
    var out = execute(id);
    assertEquals("needs_input", out.path("status").asText(), out.toString());
    assertEquals("question", out.path("reply").asText());
    var request =
        db.one(
                "SELECT request_snapshot_json FROM iris_model_call WHERE run_id=? AND round_no=2",
                id)
            .path("request_snapshot");
    assertEquals(1, request.path("tools").size());
    assertEquals("respond", request.at("/tools/0/function/name").asText());
    assertEquals(2, request.at("/tools/0/function/parameters/required").size());
    assertEquals(
        "string", request.at("/tools/0/function/parameters/properties/reply/type").asText());
    assertEquals(1, db.count("SELECT COUNT(*) FROM iris_reply WHERE run_id=?", id));
  }

  @Test
  void explicitResponseNeverStreamsRejectedTextAndRecoversFromMalformedArguments() {
    snapshot.withObject("agent").put("require_respond", true);
    var model = snapshot.withObject("model");
    model
        .withArray("stream_script")
        .add(Json.obj("delta", Json.obj("content", "draft"), "delay_ms", 0));
    var invalid = toolCall("respond", Json.obj());
    invalid.withObject("function").put("arguments", "{bad");
    var finalCall = toolCall("respond", Json.obj("reply", "ok", "status", "completed"));
    model
        .withArray("script")
        .add(Json.obj("role", "assistant", "tool_calls", List.of(invalid)))
        .add(Json.obj("role", "assistant", "tool_calls", List.of(finalCall)));
    var id = submit(null, "check");
    assertEquals("ok", execute(id).path("reply").asText());
    verify(streams, never()).publish(eq(id), eq("reply.delta"), any());
    assertEquals(
        "INVALID_MODEL_OUTPUT", runs.raw(access, id).at("/checkpoint/correction/code").asText());
    model.remove("script");
    snapshot.withObject("agent").remove("require_respond");
    var normal = submit(null, "ordinary");
    assertEquals("completed", execute(normal).path("status").asText());
    verify(streams).publish(eq(normal), eq("reply.delta"), any());
  }

  @Test
  void explicitResponseRejectsMixedBatchBeforeFirstSideEffect() {
    snapshot
        .withObject("agent")
        .put("require_respond", true)
        .withArray("builtin_tools")
        .add("write_memory");
    var write =
        toolCall(
            "write_memory",
            Json.obj(
                "updates", List.of(Json.obj("subject", "default", "key", "bad", "value", "bad"))));
    var reply = toolCall("respond", Json.obj("status", "completed", "reply", "ok"));
    snapshot
        .withObject("model")
        .withArray("script")
        .add(Json.obj("role", "assistant", "tool_calls", List.of(write, reply)))
        .add(
            Json.obj(
                "role",
                "assistant",
                "tool_calls",
                List.of(
                    toolCall("respond", Json.obj("status", "needs_input", "reply", "question")))));
    var id = submit(null, "check");
    assertEquals("needs_input", execute(id).path("status").asText());
    var transcript = runs.raw(access, id).at("/checkpoint/transcript");
    var rejected = transcript.get(transcript.size() - 4).path("tool_calls");
    for (int i = 0; i < 2; i++)
      assertEquals(
          rejected.get(i).path("id"),
          transcript.get(transcript.size() - 3 + i).path("tool_call_id"));
    assertEquals(
        0, db.count("SELECT COUNT(*) FROM iris_session_event WHERE event_type='memory.updated'"));
    assertEquals(0, runs.raw(access, id).path("tool_calls").asInt());
  }

  @Test
  void invalidResponseFailsWithoutFabricatingHandoffOrAllowingWrites() {
    snapshot
        .withObject("agent")
        .put("require_respond", true)
        .withArray("builtin_tools")
        .add("write_memory");
    var script = snapshot.withObject("model").withArray("script");
    script
        .add(
            Json.obj(
                "role",
                "assistant",
                "tool_calls",
                List.of(toolCall("respond", Json.obj("status", "handoff", "reply", "draft")))))
        .add(
            Json.obj(
                "role",
                "assistant",
                "tool_calls",
                List.of(
                    toolCall(
                        "write_memory",
                        Json.obj(
                            "updates",
                            List.of(
                                Json.obj("subject", "default", "key", "bad", "value", "bad")))))));
    var id = submit(null, "review");
    var out = execute(id);
    assertEquals("INVALID_MODEL_OUTPUT", out.path("stop_reason").asText(), out.toString());
    assertFalse(out.hasNonNull("handoff"));
    assertEquals(0, db.count("SELECT COUNT(*) FROM iris_reply"));
    assertFalse(out.toString().contains("draft"));
    assertEquals(2, runs.raw(access, id).path("model_calls").asInt());
    assertEquals(
        0, db.count("SELECT COUNT(*) FROM iris_session_event WHERE event_type='memory.updated'"));
    script.removeAll().add(Json.obj("role", "assistant", "content", "draft"));
    snapshot.withObject("effective").withObject("budget").put("max_model_calls", 1);
    assertEquals("RESPOND_REQUIRED", execute(submit(null, "check")).path("stop_reason").asText());
  }

  @Test
  void separateToolsCanWriteUnderOnePlanWithoutChangingItsVersion() {
    caller();
    var note = (ObjectNode) snapshot.at("/tools/0").deepCopy();
    note.put("name", "add_note").put("_version_id", "note-v1").put("_config_key", "note");
    snapshot.withArray("tools").add(note);
    snapshot.withObject("agent").withArray("builtin_tools").add("update_task");
    var rule =
        List.of(
            Json.obj(
                "kind",
                "success",
                "when",
                Json.obj(),
                "applied",
                true,
                "output",
                Json.obj("ok", true)));
    snapshot.set("_simulation", Json.obj("ticket_create", rule, "add_note", rule));
    var lease = worker.claim(submit(null, "apply"));
    var port = worker.open(lease);
    port.executeTools(Json.arr().add(createTask()));
    var state = SessionState.state(lease);
    for (var name : List.of("ticket_create", "add_note"))
      assertFalse(port.executeTools(Json.arr().add(toolCall(name, Json.obj()))));
    assertEquals(
        2, db.count("SELECT COUNT(DISTINCT tool_id) FROM iris_action WHERE status='succeeded'"));
    assertEquals(state, SessionState.state(lease));
    assertEquals(1, state.path("tasks").size());
    assertTrue(state.path("facts").isEmpty());
  }

  @Test
  void separateWritesInOneTurnCanContinueAfterSuccessfulExecution() {
    caller();
    snapshot.withObject("agent").withArray("builtin_tools").add("update_task");
    snapshot.set(
        "_simulation",
        Json.obj(
            "ticket_create",
            List.of(
                Json.obj(
                    "kind",
                    "success",
                    "when",
                    Json.obj(),
                    "applied",
                    true,
                    "output",
                    Json.obj("ok", true)))));
    var id = submit(null, "two separate requests");
    var port = worker.open(worker.claim(id));
    assertFalse(port.request().messages().toString().contains("facts"));
    assertFalse(port.request().tools().toString().contains("write_tool"));
    for (var item : List.of("X200", "X300")) {
      assertTrue(port.request().tools().toString().contains("ticket_create"));
      assertFalse(
          port.executeTools(Json.arr().add(toolCall("ticket_create", Json.obj("item", item)))));
    }
    assertEquals(
        2, db.count("SELECT COUNT(*) FROM iris_action WHERE run_id=? AND status='succeeded'", id));
    port.finishText("两个编号请见业务系统。");
    assertEquals("两个编号请见业务系统。", runs.result(access, id).path("reply").asText());
  }

  @Test
  void plainAnswerWithEvidenceReviewNeedsNoTaskOrWrite() {
    guard("none", List.of());
    var answer = "您想了解哪款设备的维修费用？";
    snapshot
        .withObject("model")
        .withArray("script")
        .add(Json.obj("role", "assistant", "content", answer));
    var out = execute(submit(null, "我只想咨询费用"));
    assertEquals("completed", out.path("status").asText(), out.toString());
    assertEquals(answer, out.path("reply").asText());
    assertEquals(0, db.count("SELECT COUNT(*) FROM iris_action"));
  }

  @Test
  void correctionCannotExecuteWritesOrLoop() {
    guard("fact", List.of("absent"));
    caller();
    var script = snapshot.withObject("model").withArray("script");
    script.insert(0, Json.obj("role", "assistant", "content", "unsupported"));
    var id = submit(null, "submit");
    assertEquals("CORRECTION_READ_ONLY", execute(id).path("stop_reason").asText());
    assertEquals(0, db.count("SELECT COUNT(*) FROM iris_action"));
    script.removeAll().add(Json.obj("role", "assistant", "content", "unsupported"));
    var other = submit(null, "repeat");
    assertEquals("OUTPUT_UNGROUNDED", execute(other).path("stop_reason").asText());
    assertEquals(
        1,
        db.count(
            "SELECT COUNT(*) FROM iris_session_event WHERE run_id=? AND"
                + " event_type='response.correction'",
            other));
    assertEquals(4, db.count("SELECT COUNT(*) FROM iris_model_call WHERE run_id=?", other));
  }

  @Test
  void conditionalRequirementsAndDependentFactsFollowCorrections() {
    var cp = Json.obj("current_messages", List.of(Json.obj("sender_id", "a")));
    var state = Json.obj();
    var fields =
        Json.obj(
            "item",
            Json.obj("source", "user"),
            "revision",
            Json.obj("source", "lookup", "when", Json.obj("item", "X300")));
    TaskGuidance.validate(Json.obj("collection", fields));
    SessionFacts.apply(
        state,
        Json.arr()
            .add(Json.obj("subject", "a", "key", "item", "value", "X200"))
            .add(Json.obj("subject", "a", "key", "fault", "value", "E7"))
            .add(
                Json.obj(
                    "subject",
                    "a",
                    "key",
                    "candidate",
                    "value",
                    "v1",
                    "depends_on",
                    List.of("item")))
            .add(
                Json.obj(
                    "subject",
                    "a",
                    "key",
                    "plan",
                    "value",
                    "p1",
                    "depends_on",
                    List.of("candidate"))),
        cp,
        "r1",
        java.time.Instant.now());
    assertTrue(TaskGuidance.collect(fields, state.at("/facts/a")).path("needed").isEmpty());
    SessionFacts.apply(
        state,
        Json.arr().add(Json.obj("subject", "a", "key", "item", "value", "X300")),
        cp,
        "r2",
        java.time.Instant.now());
    var plan = TaskGuidance.collect(fields, state.at("/facts/a"));
    assertEquals("lookup", plan.at("/needed/revision").asText());
    assertEquals("E7", plan.at("/known/fault").asText());
    assertEquals(2, plan.path("known").size());
  }

  @Test
  void scopedHistoricalReceiptOnlySupportsAFactAndExpires() {
    guard("none", List.of());
    var id = prepareWrite("success", "done");
    var lease = worker.claim(id);
    var port = worker.open(lease);
    port.executeTools(Json.arr().add(toolCall("ticket_create", Json.obj("item", "X300"))));
    var action = db.one("SELECT id FROM iris_action WHERE run_id=?", id).path("id").asText();
    port.finishText("请核实");
    var next = worker.claim(submit(session(id), "previous receipt"));
    var reader = worker.open(next);
    assertFalse(reader.request().messages().toString().contains("T-3"));
    reader.executeTools(
        Json.arr()
            .add(toolCall("read_tool_result", Json.obj("action_id", action, "path", "/result"))));
    var sources = ReviewEvidence.collect(next, reader.config);
    assertTrue(sources.path(action).path("historical").asBoolean(), sources.toString());
    var wrongSpeaker = (ObjectNode) next.run().path("checkpoint").deepCopy();
    wrongSpeaker.set("current_messages", Json.arr().add(Json.obj("sender_id", "other")));
    assertTrue(ReviewEvidence.collect(next, reader.config, wrongSpeaker).isEmpty());
    var review = Json.obj("decision", "allow", "claim", "fact", "references", List.of(action));
    ReviewEvidence.verify(review, sources);
    assertThrows(
        Failure.class, () -> ReviewEvidence.verify(review.put("claim", "operation"), sources));
    db.update("UPDATE iris_action SET updated_at='2025-01-01' WHERE id=?", action);
    assertTrue(ReviewEvidence.collect(next, reader.config).isEmpty());
  }

  @Test
  void cancellingAPlanDoesNotBlockIndependentAuthorizedWrites() {
    snapshot.withObject("agent").withArray("builtin_tools").add("update_task");
    var id = prepareWrite("success", "done");
    var lease = worker.claim(id);
    var port = worker.open(lease);
    port.executeTools(Json.arr().add(createTask()));
    var task = SessionState.state(lease).path("tasks").elements().next();
    var cancel =
        Json.obj(
            "subject",
            "default",
            "task_id",
            task.path("task_id"),
            "expected_version",
            1,
            "status",
            "cancelled");
    port.executeTools(Json.arr().add(toolCall("update_task", cancel)));
    port.executeTools(Json.arr().add(toolCall("ticket_create", Json.obj("item", "X300"))));
    assertEquals(1, db.count("SELECT COUNT(*) FROM iris_action WHERE status='succeeded'"));
    assertEquals(
        "cancelled",
        SessionState.state(lease)
            .path("tasks")
            .path(task.path("task_id").asText())
            .path("status")
            .asText());
  }

  @Test
  void separateSpeakersCannotTakeOverOrCancelEachOthersTasks() {
    snapshot.withObject("agent").withArray("builtin_tools").add("update_task").add("write_memory");
    var first = worker.claim(submit(null, "X300"));
    var original = worker.open(first);
    original.executeTools(
        Json.arr()
            .add(memory("X300"))
            .add(
                toolCall(
                    "update_task",
                    Json.obj(
                        "subject",
                        "default",
                        "expected_version",
                        0,
                        "goal",
                        "X300",
                        "status",
                        "paused"))));
    var id = SessionState.state(first).path("tasks").fieldNames().next();
    original.finishText("ok");
    var rid =
        runs.submit(
                access,
                "other",
                Json.obj(
                    "session_id",
                    first.sessionId(),
                    "messages",
                    List.of(Json.obj("sender_id", "other", "content", "Y100"))),
                snapshot)
            .path("run_id")
            .asText();
    var second = worker.claim(rid);
    var port = worker.open(second);
    assertFalse(port.request().messages().toString().contains(id));
    port.executeTools(
        Json.arr()
            .add(
                toolCall(
                    "update_task",
                    Json.obj(
                        "subject",
                        "other",
                        "task_id",
                        id,
                        "expected_version",
                        1,
                        "status",
                        "cancelled")))
            .add(
                toolCall(
                    "update_task",
                    Json.obj(
                        "subject",
                        "other",
                        "expected_version",
                        0,
                        "goal",
                        "Y100",
                        "status",
                        "active"))));
    var tasks = SessionState.state(second).path("tasks");
    assertEquals("paused", tasks.path(id).path("status").asText());
    assertEquals(2, tasks.size());
  }

  @Test
  void onlyCompatibleReadResultsReachTheModelOrEvidence() {
    snapshot
        .withArray("tools")
        .add(
            Json.obj(
                "name",
                "lookup",
                "_config_key",
                "lookup",
                "_version_id",
                "v1",
                "effect",
                "read",
                "execution_mode",
                "caller",
                "input_schema",
                Json.obj("type", "object"),
                "contract",
                Json.obj("matches", Json.obj("/item", "/device/id"))));
    snapshot.set(
        "_simulation",
        Json.obj(
            "lookup",
            List.of(
                Json.obj(
                    "when",
                    Json.obj(),
                    "kind",
                    "success",
                    "output",
                    Json.obj("device", Json.obj("id", "X200"), "code", "OLD_CODE")))));
    var lease = worker.claim(submit(null, "X300"));
    var port = worker.open(lease);
    port.executeTools(Json.arr().add(toolCall("lookup", Json.obj("item", "X300"))));
    String messages = port.request().messages().toString();
    assertFalse(messages.contains("OLD_CODE"));
    assertTrue(messages.contains("INAPPLICABLE_RESULT"));
    assertTrue(ReviewEvidence.collect(lease, snapshot).isEmpty());
    port.executeTools(Json.arr().add(toolCall("lookup", Json.obj("item", "X200"))));
    assertTrue(ReviewEvidence.collect(lease, snapshot).toString().contains("OLD_CODE"));
  }

  @Test
  void noCorrectionWithoutEnoughBudgetForASecondReview() {
    guard("fact", List.of("fake"));
    snapshot.withObject("effective").withObject("budget").put("max_model_calls", 3);
    var id = submit(null, "question");
    assertEquals("OUTPUT_UNGROUNDED", execute(id).path("stop_reason").asText());
    assertEquals(
        0,
        db.count("SELECT COUNT(*) FROM iris_session_event WHERE event_type='response.correction'"));
    assertEquals(2, db.count("SELECT COUNT(*) FROM iris_model_call"));
  }

  @Test
  void speakerAndSkillFieldsWinOverRecentUnrelatedFactsAndLargeValuesAreRecoverable() {
    snapshot.withObject("agent").withArray("builtin_tools").add("update_task");
    snapshot
        .withArray("skills")
        .add(
            Json.obj(
                "name", "collect", "collection", Json.obj("pinned", Json.obj("source", "user"))));
    snapshot.withObject("agent").withArray("builtin_tools").add("read_memory");
    var lease = worker.claim(submit(null, "test"));
    worker.open(lease);
    var others = Json.obj();
    for (int i = 0; i < 45; i++) others.set("k" + i, Json.obj("value", i, "recorded_at", "2026"));
    var mine = others.deepCopy();
    mine.set("pinned", Json.obj("value", "selected", "recorded_at", "2020"));
    mine.set("large", Json.obj("value", "🟩".repeat(9000), "version", 3));
    var state =
        Json.obj(
            "tasks",
            List.of(Json.obj("subject", "default", "status", "paused", "skill", "collect")),
            "facts",
            Json.obj("z", others, "default", mine));
    var projection =
        SessionFacts.project(
            state, snapshot, Json.arr().add(Json.obj("sender_id", "default")), 128000);
    assertEquals(52, projection.omitted());
    assertFalse(projection.facts().has("z"));
    assertEquals("selected", projection.facts().at("/default/pinned/value").asText());
    SessionState.save(lease, state);
    var query = Json.obj("subject", "default", "prefix", "large");
    assertEquals("large", SessionFacts.read(lease, query).path("large_key").asText());
    var args = Json.obj("subject", "default", "key", "large");
    var full = new StringBuilder();
    while (true) {
      var page = SessionFacts.read(lease, args);
      full.append(page.path("json_fragment").asText());
      if (!page.has("next_offset")) break;
      args.put("offset", page.path("next_offset").asInt()).put("version", 3);
    }
    assertEquals(mine.path("large"), Json.parse(full.toString()));
    assertThrows(Failure.class, () -> SessionFacts.read(lease, args.put("version", 2)));
  }

  @Test
  void verifiedMemorySourcesDoNotDuplicatePromptAndRejectFalseAttribution() {
    var agent = snapshot.withObject("agent").put("instructions", "{{memory}}");
    agent.put("advanced_memory", true);
    agent.withArray("builtin_tools").add("write_memory").add("update_task").add("read_memory");
    snapshot
        .withArray("tools")
        .add(
            Json.obj(
                "name",
                "echo",
                "handler",
                "echo",
                "_version_id",
                "echo-v1",
                "_config_key",
                "echo",
                "effect",
                "read",
                "execution_mode",
                "caller",
                "input_schema",
                Json.obj("type", "object")));
    snapshot.set(
        "_simulation",
        Json.obj(
            "echo",
            List.of(
                Json.obj(
                    "when",
                    Json.obj(),
                    "kind",
                    "success",
                    "output",
                    Json.obj("status", "CURRENT")))));
    var id = submit(null, "my city");
    var lease = worker.claim(id);
    var port = worker.open(lease);
    var msg = lease.run().at("/input_message_ids/0");
    var update =
        Json.obj("subject", "default", "key", "city", "value", "my city", "source_message_id", msg);
    var call = toolCall("echo", Json.obj());
    port.executeTools(Json.arr().add(call));
    var lookup =
        Json.obj(
            "subject",
            "default",
            "key",
            "status",
            "value",
            "CURRENT",
            "source_call_id",
            call.path("id"),
            "source_path",
            "/status");
    port.executeTools(
        Json.arr().add(toolCall("write_memory", Json.obj("updates", List.of(update, lookup)))));
    var state = SessionState.state(lease);
    assertEquals("message", state.at("/facts/default/city/source").asText());
    assertEquals("tool", state.at("/facts/default/status/source").asText());
    var request = port.request();
    assertEquals(1, request.messages().toString().split("source_message_id", -1).length - 1);
    String attempt = port.reserveModel(request);
    assertEquals(
        2,
        db.one("SELECT request_snapshot_json FROM iris_model_call WHERE id=?", attempt)
            .at("/request_snapshot/context_usage/selected_facts")
            .asInt());
    for (var bad :
        List.of(
            update.deepCopy().put("source_message_id", "other"),
            update.deepCopy().put("value", "invented"),
            lookup.deepCopy().put("value", "wrong"),
            lookup.deepCopy().put("source_call_id", "different"))) {
      port.executeTools(
          Json.arr().add(toolCall("write_memory", Json.obj("updates", List.of(bad)))));
      assertEquals(state, SessionState.state(lease));
      var feedback = port.request().messages();
      var last = feedback.get(feedback.size() - 1).path("content").asText();
      assertTrue(last.contains("INVALID_MEMORY_SOURCE") && last.contains(bad.path("key").asText()));
      assertFalse(last.contains("invented"));
    }
    assertEquals(
        4, db.count("SELECT COUNT(*) FROM iris_session_event WHERE event_type='tool.rejected'"));
  }

  @Test
  void rebudgetingRetainsRecentPairsAndEveryCurrentMessage() {
    var transcript = Json.arr();
    for (String text : List.of("x".repeat(4000), "old", "recent", "answer", "one", "two"))
      transcript.add(
          Json.obj(
              "role",
              Set.of("old", "answer").contains(text) ? "assistant" : "user",
              "content",
              text));
    var cp =
        Json.obj(
            "transcript",
            transcript,
            "prior_window",
            Json.obj(
                "input_start", 4, "prior_count", 4, "source_ids", List.of("1", "2", "3", "4")));
    var metrics = Json.obj();
    var out = RunHistory.requestMessages(Json.arr(), cp, 500, metrics);
    assertEquals(2, metrics.path("retained_history").asInt());
    assertEquals("recent", out.get(1).path("content").asText());
    assertEquals("two", out.get(4).path("content").asText());
    assertThrows(Failure.class, () -> RunHistory.requestMessages(Json.arr(), cp, 5, metrics));
    assertEquals(6, transcript.size());
  }

  @Test
  void skillReadsCountOnlySuccessfulPagesAndActivationIsDistinct() {
    snapshot
        .withArray("skills")
        .add(
            Json.obj(
                "name",
                "guide",
                "description",
                "how",
                "when_to_use",
                "appropriate",
                "avoid_when",
                "excluded",
                "instructions",
                "private instruction",
                "_version_id",
                "v1",
                "resources",
                Json.obj("examples/sample", "ABCDE")));
    var id = submit(null, "question");
    var lease = worker.claim(id);
    var port = worker.open(lease);
    String defs = port.request().tools().toString();
    assertTrue(defs.contains("excluded"));
    assertFalse(defs.contains("private instruction"));
    var ref = Json.obj("name", "guide", "path", "examples/sample", "offset", 1, "limit", 2);
    port.executeTools(
        Json.arr()
            .add(toolCall("read_skill_resource", ref))
            .add(toolCall("read_skill_resource", ref.deepCopy().put("path", "missing"))));
    assertTrue(port.request().messages().toString().contains("BC"));
    port.finishText("answer");
    for (boolean resource : List.of(true, false)) {
      var report = new TrialReport(db);
      report.record(
          Json.obj(),
          runs.result(access, id),
          Json.obj("skill_reads", List.of(resource ? ref : Json.obj("name", "guide"))),
          System.nanoTime(),
          false);
      assertEquals(resource, report.finish(lease.sessionId()).path("passed").asBoolean());
    }
    assertThrows(
        Failure.class,
        () ->
            TrialReport.skillCase(
                Json.obj(
                    "tests",
                    Json.obj("case", Json.obj("steps", List.of(Json.obj("content", "hi"))))),
                "case"));
  }

  @Test
  void inapplicableReadCannotRepeatButChangedInputsAndLaterHistoryRemainAvailable() {
    snapshot.withObject("agent").withArray("builtin_tools").add("read_tool_result");
    snapshot.withObject("effective").withObject("budget").put("max_same_action_retries", 1);
    snapshot
        .withArray("tools")
        .add(
            Json.obj(
                "name",
                "check",
                "_version_id",
                "check-v1",
                "_config_key",
                "check",
                "effect",
                "read",
                "execution_mode",
                "caller",
                "contract",
                Json.obj("matches", Json.obj("/ref", "/ref")),
                "input_schema",
                Json.obj("type", "object")));
    snapshot.set(
        "_simulation",
        Json.obj(
            "check",
            List.of(
                Json.obj(
                    "when",
                    Json.obj(),
                    "kind",
                    "success",
                    "output",
                    Json.obj("ref", "valid", "data", "private-output")))));
    var id = submit(null, "check");
    var lease = worker.claim(id);
    var port = worker.open(lease);
    for (String value : List.of("wrong", "wrong", "valid"))
      port.executeTools(Json.arr().add(toolCall("check", Json.obj("ref", value))));
    assertEquals(2, db.count("SELECT COUNT(*) FROM iris_action"));
    assertEquals(
        1, db.count("SELECT COUNT(*) FROM iris_session_event WHERE event_type='tool.rejected'"));
    var success = db.one("SELECT id FROM iris_action WHERE status='succeeded'").path("id").asText();
    port.finishText("ok");
    var next = worker.open(worker.claim(submit(lease.sessionId(), "history")));
    var context = next.request().messages().toString();
    assertTrue(context.contains(success));
    assertFalse(context.contains("private-output"));
  }
}
