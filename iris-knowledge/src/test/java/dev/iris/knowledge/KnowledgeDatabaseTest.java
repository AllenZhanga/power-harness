package dev.iris.knowledge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.iris.api.*;
import dev.iris.modeladapters.RetrievalModels;
import dev.iris.storagejdbc.Database;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.*;
import org.springframework.transaction.support.*;

@EnabledIfEnvironmentVariable(named = "IRIS_RUNTIME_TEST_PORT", matches = "[0-9]+")
class KnowledgeDatabaseTest {
  @TempDir Path root;
  private static Database db;
  private static DataSourceTransactionManager tm;
  private TransactionStatus tx;
  private final String kb = Json.id("kb");
  private final RetrievalModels models = mock(RetrievalModels.class);
  private KnowledgeService service;
  private final KnowledgeService.Authority user =
      new KnowledgeService.Authority("fixture", 1, "test", Json.obj(), false);
  private final ObjectNode query = Json.obj("query", "银河 Z-9");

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
    tx = tm.getTransaction(new DefaultTransactionDefinition());
    db.update(
        "INSERT INTO iris_knowledge_base(id,name,description,tenant_id,environment,"
            + "app_ids_json,embedding_model_json,rerank_model_json,options_json)"
            + " VALUES(?,'kb','',1,'test','[]','{}','{}','{}')",
        kb);
    service = instance("primary");
    when(models.embed(any(), anyList(), anyBoolean()))
        .thenAnswer(
            i -> Collections.nCopies(((List<?>) i.getArgument(1)).size(), Json.parse("[0.6,0.8]")));
    when(models.rerank(any(), anyString(), anyList()))
        .thenAnswer(i -> Collections.nCopies(((List<?>) i.getArgument(2)).size(), 0.75));
  }

  private KnowledgeService instance(String node) {
    return new KnowledgeService(
        db, models, new LuceneKnowledgeIndex(root.resolve(node)), ref -> null, 2000);
  }

  @AfterEach
  void rollback() {
    tm.rollback(tx);
    for (String table : List.of("base", "document", "revision", "chunk", "embedding"))
      assertEquals(0, db.count("SELECT COUNT(*) FROM iris_knowledge_" + table));
  }

  private ObjectNode ingest(String text, ObjectNode scope) {
    var doc =
        service.ingest(
            kb, null, "text.txt", text.getBytes(StandardCharsets.UTF_8), scope, Json.obj(), null);
    assertTrue(service.processNext());
    return service.documents(kb).stream()
        .filter(d -> d.path("id").equals(doc.path("id")))
        .findFirst()
        .orElseThrow();
  }

  private JsonNode hit(KnowledgeService node) {
    return node.search(List.of(kb), user, query).path("matches").get(0);
  }

  @Test
  void guidanceFollowsOnlyTheAuthorizedRevisionAcrossSearchReadAndReindex() {
    var guidance = KnowledgeService.guidance(" 银河 ", "仅观察");
    assertEquals("银河", guidance.path("applicability").asText());
    assertThrows(Failure.class, () -> KnowledgeService.guidance("", "x".repeat(501)));
    var text = "银河 Z-9".getBytes(StandardCharsets.UTF_8);
    var doc = service.ingest(kb, null, "scope.txt", text, Json.obj(), guidance, null);
    String id = doc.path("id").asText();
    assertTrue(service.processNext());
    var current = service.documents(kb).getFirst();
    assertEquals(guidance, current.path("guidance"));
    service.reindex(kb, id, current.path("version").asLong());
    assertTrue(service.processNext());
    var match = hit(service);
    assertEquals(guidance, match.path("guidance"));
    assertFalse(match.has("revision_options"));
    var read = Json.obj("chunk_id", match.path("chunk_id"));
    assertEquals(guidance, service.read(List.of(kb), user, read).path("guidance"));
    service.ingest(
        kb,
        id,
        "new.txt",
        text,
        Json.obj(),
        Json.obj(),
        service.documents(kb).getFirst().path("version").asLong());
    assertEquals(guidance, hit(service).path("guidance"));
    assertTrue(service.processNext());
    assertFalse(hit(service).has("guidance"));
    assertThrows(Failure.class, () -> service.read(List.of(kb), user, read));
  }

  @Test
  void alternateBackendCannotSupplyRestrictedEvidenceOrBypassQuota() {
    ingest("银河 Z-9", Json.obj("group", "restricted"));
    var hidden = db.one("SELECT id FROM iris_knowledge_chunk").path("id").asText();
    var backend = mock(KnowledgeIndex.class);
    var other = new KnowledgeService(db, models, backend, ref -> null, 1);
    assertThrows(
        Failure.class,
        () -> other.ingest(kb, null, "a.txt", new byte[] {1}, Json.obj(), Json.obj(), null));
    var publicDoc = ingest("银河", Json.obj());
    var allowed = publicDoc.path("active_revision_id").asText();
    var visible =
        db.one("SELECT id FROM iris_knowledge_chunk WHERE revision_id=?", allowed)
            .path("id")
            .asText();
    when(backend.search(any()))
        .thenReturn(
            List.of(
                new KnowledgeIndex.Route(
                    "additional",
                    List.of(
                        new KnowledgeIndex.Hit(hidden, 1), new KnowledgeIndex.Hit(visible, 0.1)))));
    assertEquals(visible, hit(other).path("chunk_id").asText());
    verify(backend).search(argThat(request -> request.visibleRevisions().equals(List.of(allowed))));
    verify(models).rerank(any(), anyString(), eq(List.of("text.txt\n银河")));
  }

  @Test
  void storageTracksReplacementAndDeletion() {
    db.update("UPDATE iris_tenant SET storage_limit_bytes=12 WHERE id=1");
    var doc = ingest("hello world", Json.obj());
    assertEquals(11, db.count("SELECT storage_used_bytes FROM iris_tenant WHERE id=1"));
    assertEquals(
        "TENANT_STORAGE_LIMIT",
        assertThrows(Failure.class, () -> ingest("hello", Json.obj())).code());
    service.ingest(
        kb,
        doc.path("id").asText(),
        "demo.txt",
        new byte[] {65, 66, 67},
        Json.obj(),
        Json.obj(),
        doc.path("version").asLong());
    assertEquals(11, db.count("SELECT storage_used_bytes FROM iris_tenant WHERE id=1"));
    assertTrue(service.processNext());
    assertEquals(3, db.count("SELECT storage_used_bytes FROM iris_tenant WHERE id=1"));
    service.deleteBase(kb, 1);
    assertEquals(0, db.count("SELECT storage_used_bytes FROM iris_tenant WHERE id=1"));
  }

  @Test
  void directoryAttributesConstrainSearchAndRead() {
    ingest("银河 Z-9", Json.obj("departments", "west", "groups", "research"));
    var staff =
        new KnowledgeService.Authority(
            "app",
            1,
            "test",
            Json.obj("departments", List.of("lab", "west"), "groups", List.of("research")),
            false);
    var matches = service.search(List.of(kb), staff, query).path("matches");
    assertEquals(1, matches.size());
    var request = Json.obj("chunk_id", matches.get(0).path("chunk_id"));
    service.read(List.of(kb), staff, request);
    var contractor =
        new KnowledgeService.Authority(
            "app",
            1,
            "test",
            Json.obj("departments", List.of("west"), "groups", List.of("guest")),
            false);
    assertTrue(service.search(List.of(kb), contractor, query).path("matches").isEmpty());
    assertThrows(Failure.class, () -> service.read(List.of(kb), contractor, request));
    try (var binding =
        dev.iris.identity.Identity.bind(dev.iris.identity.Identity.system(2, "test"))) {
      assertTrue(service.list().isEmpty());
      assertThrows(Failure.class, () -> service.get(kb));
    }
  }

  @Test
  void restartReplicaScopeAndDeletion() {
    var doc = ingest("银河 Z-9", Json.obj());
    assertEquals("ready", doc.path("import_status").asText(), doc.toString());
    ingest("银河 Z-9 secret", Json.obj("group", "other"));
    var hit = hit(service);
    assertEquals(3, hit.path("retrieval").size());
    assertEquals(0.75, hit.path("rerank_score").asDouble());
    verify(models).rerank(any(), anyString(), eq(List.of("text.txt\n银河 Z-9")));
    assertEquals(2, db.count("SELECT COUNT(*) FROM iris_knowledge_embedding"));
    var replica = instance("replica");
    assertEquals("KNOWLEDGE_INDEX_SYNCING", assertThrows(Failure.class, () -> hit(replica)).code());
    clearInvocations(models);
    replica.syncIndex();
    verifyNoInteractions(models);
    assertEquals(hit, hit(replica));
    assertEquals(hit, hit(instance("primary")));
    service.delete(kb, doc.path("id").asText(), doc.path("version").asLong());
    assertNull(hit(replica));
    service.cleanup();
    assertEquals(1, db.count("SELECT COUNT(*) FROM iris_knowledge_embedding"));
    replica.syncIndex();
    assertEquals(1, new LuceneKnowledgeIndex(root.resolve("replica")).revisions(kb).size());
    service.deleteBase(kb, 1);
    service.cleanup();
    replica.syncIndex();
    assertTrue(new LuceneKnowledgeIndex(root.resolve("replica")).revisions(kb).isEmpty());
    assertEquals(0, db.count("SELECT COUNT(*) FROM iris_knowledge_embedding"));
  }

  @Test
  void archivedSourcesCannotBeReadOrReindexedAndDoNotBlockNewUploads() {
    var doc = ingest("银河 Z-9", Json.obj());
    var chunk = hit(service).path("chunk_id");
    db.update("DELETE FROM iris_knowledge_embedding");
    db.update("UPDATE iris_knowledge_document SET status='archived'");
    clearInvocations(models);
    service.syncIndex();
    assertTrue(service.documents(kb).isEmpty());
    assertNull(hit(service));
    assertThrows(Failure.class, () -> service.read(List.of(kb), user, Json.obj("chunk_id", chunk)));
    assertThrows(
        Failure.class,
        () -> service.reindex(kb, doc.path("id").asText(), doc.path("version").asLong()));
    verifyNoInteractions(models);

    var fresh = ingest("银河 Z-9", Json.obj());
    assertNotEquals(chunk, hit(service).path("chunk_id"));
    assertEquals(fresh.path("active_revision_id"), hit(service).path("revision_id"));
    assertEquals(1, service.documents(kb).size());
  }

  @Test
  void failedReplacementLeavesPreviousEvidenceAndKeywordNeedsNoModels() {
    var doc = ingest("银河 Z-9", Json.obj());
    var previous = hit(service);
    when(models.embed(any(), anyList(), eq(false))).thenThrow(new Failure(502, "FAILED", "test"));
    service.reindex(kb, doc.path("id").asText(), doc.path("version").asLong());
    assertTrue(service.processNext());
    assertEquals("failed", service.documents(kb).getFirst().path("import_status").asText());
    assertEquals(previous, hit(service));
    clearInvocations(models);
    query.put("mode", "keyword").put("rerank", false);
    assertEquals(1, hit(service).path("retrieval").size());
    verifyNoInteractions(models);
  }
}
