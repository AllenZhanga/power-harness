package dev.iris.knowledge;

import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.iris.api.Json;
import java.util.*;

/** Rank-based fusion keeps incompatible raw scores separate. Each route votes once per chunk. */
final class ReciprocalRankFusion {
  static List<ObjectNode> fuse(List<KnowledgeIndex.Route> routes) {
    var fused = new HashMap<String, ObjectNode>();
    var names = new HashSet<String>();
    for (var route : routes) {
      if (!names.add(route.name())) throw new IllegalArgumentException("Duplicate recall route");
      int rank = 0;
      var seen = new HashSet<String>();
      for (var hit : route.hits()) {
        if (!seen.add(hit.chunkId())) continue;
        rank++;
        var value =
            fused.computeIfAbsent(
                hit.chunkId(),
                key -> Json.obj("chunk_id", key, "fusion_score", 0d, "retrieval", Json.obj()));
        value.put("fusion_score", value.path("fusion_score").asDouble() + 1d / (60 + rank));
        value
            .withObject("retrieval")
            .set(route.name(), Json.obj("rank", rank, "score", hit.score()));
      }
    }
    return fused.values().stream()
        .sorted(
            Comparator.comparingDouble((ObjectNode n) -> n.path("fusion_score").asDouble())
                .reversed()
                .thenComparing(n -> n.path("chunk_id").asText()))
        .toList();
  }

  /** Protect the best authorized hit per route before the reranker, preserving RRF order. */
  static List<ObjectNode> shortlist(List<ObjectNode> authorized, int limit) {
    if (limit < 1) throw new IllegalArgumentException("Empty candidate budget");
    if (authorized.size() <= limit) return new ArrayList<>(authorized);
    var best = new HashMap<String, ObjectNode>();
    for (var candidate : authorized) {
      candidate
          .path("retrieval")
          .fields()
          .forEachRemaining(
              entry -> {
                String route = entry.getKey();
                var previous = best.get(route);
                if (previous == null
                    || entry.getValue().path("rank").asInt()
                        < previous.path("retrieval").path(route).path("rank").asInt())
                  best.put(route, candidate);
              });
    }
    var heads = new HashSet<String>();
    best.values().forEach(hit -> heads.add(hit.path("chunk_id").asText()));
    // If the budget is smaller than the number of distinct heads, RRF breaks the tie.
    int remaining = Math.max(0, limit - heads.size());
    var result = new ArrayList<ObjectNode>(limit);
    for (var candidate : authorized) {
      if (!heads.contains(candidate.path("chunk_id").asText())) {
        if (remaining == 0) continue;
        remaining--;
      }
      result.add(candidate);
      if (result.size() == limit) break;
    }
    return result;
  }
}
