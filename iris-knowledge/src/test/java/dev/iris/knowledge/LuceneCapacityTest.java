package dev.iris.knowledge;

import static dev.iris.knowledge.KnowledgeIndex.*;
import static org.junit.jupiter.api.Assertions.*;

import dev.iris.api.Json;
import java.nio.file.*;
import java.util.*;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.store.FSDirectory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

/** Opt-in capacity smoke test. Measures local search, not semantic relevance or model latency. */
@EnabledIfEnvironmentVariable(named = "IRIS_LUCENE_CAPACITY", matches = "true")
class LuceneCapacityTest {
  private final int dimensions =
      Integer.parseInt(System.getenv().getOrDefault("IRIS_LUCENE_DIMENSIONS", "1024"));

  private float[] vector(int seed) {
    var random = new SplittableRandom(seed);
    var values = new float[dimensions];
    for (int i = 0; i < values.length; i++) values[i] = random.nextFloat(-1f, 1f);
    return values;
  }

  @Test
  void millionVectors(@TempDir Path root) throws Exception {
    String kb = Json.id("kb");
    System.out.printf("capacity root=%s kb=%s dimensions=%d%n", root, kb, dimensions);
    var index = new LuceneKnowledgeIndex(root);
    var revisions = new ArrayList<Revision>();
    for (int n = 0; n < 2000; n++) {
      int start = n * 500;
      revisions.add(
          new Revision(
              "rev-" + n,
              "Sample " + n,
              500,
              offset -> {
                var chunks = new ArrayList<Chunk>();
                for (int i = offset; i < Math.min(offset + 64, 500); i++) {
                  int id = start + i;
                  chunks.add(new Chunk("c-" + id, "文档分段 item-" + id, vector(id)));
                }
                return chunks;
              }));
    }
    long begin = System.nanoTime();
    for (int n = 0; n < revisions.size(); n += 200) {
      index.update(kb, Set.of(), revisions.subList(n, n + 200));
      System.out.printf(
          Locale.ROOT,
          "indexed=%d seconds=%.2f%n",
          (n + 200) * 500,
          (System.nanoTime() - begin) / 1e9);
    }
    try (var dir = FSDirectory.open(root.resolve(kb));
        var reader = DirectoryReader.open(dir)) {
      assertEquals(1_000_000, reader.numDocs());
      long bytes = 0;
      for (String file : dir.listAll()) bytes += dir.fileLength(file);
      System.out.printf("bytes=%d%n", bytes);
    }
    var scope = revisions.stream().map(Revision::id).toList();
    var ms = new double[100];
    for (int i = -10; i < ms.length; i++) {
      int sample = (i + 10) * 7919;
      var request = new Request(kb, scope, "item-" + sample, vector(sample), 40, "hybrid");
      long start = System.nanoTime();
      var hits = ReciprocalRankFusion.fuse(index.search(request));
      if (i >= 0) ms[i] = (System.nanoTime() - start) / 1e6;
      assertEquals("c-" + sample, hits.getFirst().path("chunk_id").asText());
    }
    Arrays.sort(ms);
    System.out.printf(Locale.ROOT, "hybrid p50=%.2fms p95=%.2fms%n", ms[49], ms[94]);
  }
}
