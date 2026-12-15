package dev.iris.knowledge;

import dev.iris.api.Json;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;

/** Local operator diagnostic. Never emits document text, IDs, or vectors. */
public final class KnowledgeIndexProbe {
  private static final class Counts {
    int samples, first, five, forty, headLost;

    void add(String id, List<String> ids) {
      samples++;
      int rank = ids.indexOf(id);
      if (rank < 0) return;
      if (rank == 0) first++;
      if (rank < 5) five++;
      if (rank < 40) forty++;
    }

    Object report() {
      return Json.obj(
          "samples", samples, "top1", first, "top5", five, "top40", forty, "headLost", headLost);
    }
  }

  public static void main(String[] args) throws IOException {
    var index = new LuceneKnowledgeIndex(Path.of("/index"));
    var counts = new TreeMap<String, Counts>();
    var hex = HexFormat.of();
    var inputs = new HashSet<String>();
    try (var in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
      String line;
      while ((line = in.readLine()) != null) {
        String[] row = line.split("\\t");
        if (row.length != 6) throw new IOException("Invalid sample");
        String kb = row[0], revision = row[1], id = row[2];
        var bytes = ByteBuffer.wrap(hex.parseHex(row[4])).asFloatBuffer();
        float[] vector = new float[bytes.remaining()];
        bytes.get(vector);
        if (!inputs.add(id)) throw new IOException("Duplicate chunk");
        for (int column : List.of(3, 5)) {
          String prefix = column == 3 ? "third_" : "middle_";
          String excerpt = new String(hex.parseHex(row[column]), StandardCharsets.UTF_8);
          var routes =
              index.search(
                  new KnowledgeIndex.Request(kb, List.of(revision), excerpt, vector, 40, "hybrid"));
          var ranked = ReciprocalRankFusion.fuse(routes);
          counts
              .computeIfAbsent(prefix + "before", k -> new Counts())
              .add(id, ranked.stream().map(n -> n.path("chunk_id").asText()).toList());
          var fused =
              ReciprocalRankFusion.shortlist(ranked, 40).stream()
                  .map(n -> n.path("chunk_id").asText())
                  .toList();
          counts.computeIfAbsent(prefix + "fusion", k -> new Counts()).add(id, fused);
          for (var route : routes) {
            var result = counts.computeIfAbsent(prefix + route.name(), k -> new Counts());
            var ids = route.hits().stream().map(KnowledgeIndex.Hit::chunkId).toList();
            result.add(id, ids);
            if (!ids.isEmpty() && !fused.contains(ids.getFirst())) result.headLost++;
          }
        }
      }
    }
    if (counts.isEmpty()) throw new IllegalArgumentException("No eligible sample");
    var report = Json.obj();
    counts.forEach((route, value) -> report.set(route, Json.MAPPER.valueToTree(value.report())));
    System.out.println(report);
  }
}
