package dev.iris.knowledge;

import static dev.iris.knowledge.KnowledgeIndex.*;
import static org.junit.jupiter.api.Assertions.*;

import dev.iris.api.*;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

class LuceneKnowledgeIndexTest {
  @TempDir Path dir;
  private final String kb = Json.id("kb");
  private final float[] vector = {1, 0};

  private Revision revision(String id, String text, float[] embedding) {
    return new Revision(
        id, "title", 1, offset -> List.of(new Chunk("chunk-" + id, text, embedding)));
  }

  @Test
  void eachRouteFiltersBeforeRankingAndPreservesWholeIdentifiers() {
    var index = new LuceneKnowledgeIndex(dir);
    index.update(
        kb,
        Set.of(),
        List.of(
            revision("hidden", "海洋 Ｕｎｉ-１２.７", vector),
            revision("phrase", "海洋沉积物 Uni-12.7", new float[] {0, 1}),
            revision("other", "uni-12.70", new float[] {0.99f, 0.1f})));
    var scope = List.of("phrase", "other");
    var routes = index.search(new Request(kb, scope, "海洋ＵＮＩ-１２.７", vector, 1, "hybrid"));
    var hits = new HashMap<String, String>();
    for (var route : routes) hits.put(route.name(), route.hits().getFirst().chunkId());
    assertEquals(
        Map.of("exact", "chunk-phrase", "keyword", "chunk-phrase", "semantic", "chunk-other"),
        hits);
    assertEquals(
        "chunk-phrase", ReciprocalRankFusion.fuse(routes).getFirst().path("chunk_id").asText());
    assertTrue(index.search(new Request(kb, List.of(), "海洋", vector, 3, "hybrid")).isEmpty());
    var text = index.search(new Request(kb, scope, "海洋", null, 5, "keyword"));
    assertEquals(List.of("keyword"), text.stream().map(Route::name).toList());
    assertEquals(1, text.getFirst().hits().size());
    assertEquals(
        "chunk-other",
        index
            .search(new Request(kb, scope, "", vector, 1, "semantic"))
            .getFirst()
            .hits()
            .getFirst()
            .chunkId());
    assertEquals(2, index.search(new Request(kb, scope, "海洋", vector, 3, "hybrid")).size());
  }

  @Test
  void revisionCommitIsAtomicIdempotentAndDurable() {
    var index = new LuceneKnowledgeIndex(dir);
    var first = revision("v1", "一段文字", vector);
    index.update(kb, Set.of(), List.of(first));
    index.update(kb, Set.of(), List.of(first));
    var query = new Request(kb, List.of("v1"), "文字", null, 5, "keyword");
    var broken =
        new Revision(
            "v2",
            "title",
            2,
            offset -> offset == 0 ? List.of(new Chunk("second", "文字", vector)) : List.of());
    assertThrows(Failure.class, () -> index.update(kb, Set.of("v1"), List.of(broken)));
    var next = new LuceneKnowledgeIndex(dir);
    assertEquals(Set.of("v1"), next.revisions(kb));
    assertEquals(1, next.search(query).getFirst().hits().size());
    assertEquals(Set.of(kb), next.libraries());
    next.update(kb, Set.of("v1"), List.of());
    assertEquals(Set.of(), next.revisions(kb));
    assertEquals(
        "KNOWLEDGE_INDEX_SYNCING", assertThrows(Failure.class, () -> next.search(query)).code());
    assertThrows(IllegalArgumentException.class, () -> index.revisions("../bad"));
  }

  @Test
  void higherDimensionsAndLargeFiltersWorkAfterReopening() {
    float[] embedding = new float[1536];
    embedding[1535] = 1;
    var idx = new LuceneKnowledgeIndex(dir);
    var revisions = new ArrayList<Revision>();
    for (int n = 0; n < 1100; n++) revisions.add(revision("r" + n, "α" + n, embedding));
    idx.update(kb, Set.of(), revisions);
    var match =
        new LuceneKnowledgeIndex(dir)
            .search(
                new Request(
                    kb,
                    revisions.stream().map(Revision::id).toList(),
                    "q",
                    embedding,
                    3,
                    "semantic"));
    assertEquals(3, match.getFirst().hits().size());
  }

  @Test
  void searchesSeeOnlyCommittedSnapshotsDuringRepeatedMerges() throws Exception {
    var idx = new LuceneKnowledgeIndex(dir);
    var embedding = new float[1536];
    embedding[42] = 1;
    var initial = revision("start", "一二三", embedding);
    idx.update(kb, Set.of(), List.of(initial));
    var request = new Request(kb, List.of(initial.id()), "一二三", embedding, 4, "hybrid");
    try (var executor = java.util.concurrent.Executors.newSingleThreadExecutor()) {
      var reads =
          executor.submit(
              () -> {
                for (int n = 0; n < 40; n++) {
                  var hits = ReciprocalRankFusion.fuse(idx.search(request));
                  assertEquals(1, hits.size());
                  assertEquals("chunk-start", hits.getFirst().path("chunk_id").asText());
                }
              });
      for (int n = 0; n < 25; n++)
        idx.update(kb, Set.of(), List.of(revision("extra" + n, "一二三", embedding)));
      reads.get(30, java.util.concurrent.TimeUnit.SECONDS);
    }
    assertEquals(26, idx.revisions(kb).size());
    assertEquals(
        26,
        idx.search(new Request(kb, List.copyOf(idx.revisions(kb)), "", embedding, 30, "semantic"))
            .getFirst()
            .hits()
            .size());
  }

  @Test
  void genericIdentifiersAreUnicodeAwareAndBounded() {
    assertEquals(Set.of("аб-72", "α.31", "a_b"), LuceneRecall.literals("查看АБ-７２、α.31、Ａ_Ｂ及普通文字"));
    assertTrue(LuceneRecall.literals("a-".repeat(1900) + "1").isEmpty());
  }

  @Test
  void rrfUsesOnlyRankAndIgnoresDuplicateVotes() {
    var a = new Hit("a", -1);
    var b = new Hit("b", 1000);
    var result =
        ReciprocalRankFusion.fuse(
            List.of(new Route("route-1", List.of(b, b, a)), new Route("route-2", List.of(a))));
    assertEquals("a", result.getFirst().path("chunk_id").asText());
    assertEquals(1d / 61 + 1d / 62, result.getFirst().path("fusion_score").asDouble(), 1e-9);
    assertEquals(1d / 61, result.getLast().path("fusion_score").asDouble(), 1e-9);
  }

  @Test
  void authorizedRouteHeadsSurviveBudgetEvenAfterFiltering() {
    var common = new KnowledgeIndex.Hit("shared", 1);
    var routes =
        List.of(
            new KnowledgeIndex.Route(
                "one",
                List.of(
                    new KnowledgeIndex.Hit("hidden", 1), new KnowledgeIndex.Hit("a", 1), common)),
            new KnowledgeIndex.Route("two", List.of(new KnowledgeIndex.Hit("b", 1), common)),
            new KnowledgeIndex.Route("three", List.of(new KnowledgeIndex.Hit("b", 1), common)));
    var allowed =
        ReciprocalRankFusion.fuse(routes).stream()
            .filter(n -> !n.path("chunk_id").asText().equals("hidden"))
            .toList();
    assertEquals(
        List.of("b", "a"),
        ReciprocalRankFusion.shortlist(allowed, 2).stream()
            .map(n -> n.path("chunk_id").asText())
            .toList());
    assertEquals(
        "b", ReciprocalRankFusion.shortlist(allowed, 1).getFirst().path("chunk_id").asText());
    assertEquals(allowed, ReciprocalRankFusion.shortlist(allowed, 3));
  }
}
