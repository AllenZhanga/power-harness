package dev.iris.knowledge;

import java.util.*;
import java.util.function.IntFunction;

/** A derived, replaceable index. SQL owns visibility and the original evidence. */
public interface KnowledgeIndex {
  record Chunk(String id, String content, float[] vector) {}

  /** Load bounded pages starting at the supplied zero-based ordinal. */
  record Revision(String id, String title, int size, IntFunction<List<Chunk>> load) {}

  record Hit(String chunkId, double score) {}

  record Route(String name, List<Hit> hits) {}

  record Request(
      String knowledgeId,
      List<String> visibleRevisions,
      String query,
      float[] vector,
      int limit,
      String mode) {}

  Set<String> libraries();

  Set<String> revisions(String knowledgeId);

  /** A revision becomes searchable only after all its pages have been indexed. */
  void update(String knowledgeId, Set<String> removed, List<Revision> added);

  /** Apply the visibility filter before selecting the top candidates on every route. */
  List<Route> search(Request request);
}
