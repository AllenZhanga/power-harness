package dev.iris.knowledge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.iris.api.Failure;
import dev.iris.storagejdbc.Database;
import java.nio.ByteBuffer;
import java.util.*;
import org.slf4j.LoggerFactory;

/** Durable float32 vectors. Only complete immutable revisions are replayed on another replica. */
final class KnowledgeVectors {
  private final Database db;
  private final KnowledgeIndex index;

  KnowledgeVectors(Database db, KnowledgeIndex index) {
    this.db = db;
    this.index = index;
  }

  static float[] vector(JsonNode values) {
    var result = new float[values.size()];
    double norm = 0;
    for (int i = 0; i < result.length; i++) {
      result[i] = (float) values.get(i).asDouble();
      norm += (double) result[i] * result[i];
    }
    if (norm == 0 || !Double.isFinite(norm))
      throw new Failure(502, "INVALID_EMBEDDING", "向量无法转换为有效的浮点数");
    return result;
  }

  void save(List<ObjectNode> chunks, List<JsonNode> embeddings) {
    var batch = new ArrayList<Object[]>();
    for (int i = 0; i < chunks.size(); i++) {
      var vector = vector(embeddings.get(i));
      var bytes = ByteBuffer.allocate(vector.length * Float.BYTES);
      bytes.asFloatBuffer().put(vector);
      batch.add(new Object[] {chunks.get(i).path("id").asText(), bytes.array()});
    }
    db.jdbc.batchUpdate(
        "INSERT INTO iris_knowledge_embedding(chunk_id,vector_bytes) VALUES(?,?)", batch);
  }

  KnowledgeIndex.Revision revision(String id, String title, int size) {
    return new KnowledgeIndex.Revision(
        id,
        title,
        size,
        offset ->
            db.jdbc.query(
                "SELECT c.id,c.content,e.vector_bytes FROM iris_knowledge_chunk c JOIN"
                    + " iris_knowledge_embedding e ON e.chunk_id=c.id WHERE c.revision_id=?"
                    + " AND c.ordinal>=? ORDER BY c.ordinal LIMIT 64",
                (rs, n) -> {
                  byte[] bytes = rs.getBytes(3);
                  float[] vector = new float[bytes.length / Float.BYTES];
                  ByteBuffer.wrap(bytes).asFloatBuffer().get(vector);
                  return new KnowledgeIndex.Chunk(rs.getString(1), rs.getString(2), vector);
                },
                id,
                offset));
  }

  /** Reconcile each replica with SQL, including deletions already swept by another replica. */
  void sync() {
    var ids = new TreeSet<>(index.libraries());
    db.rows("SELECT id FROM iris_knowledge_base").forEach(row -> ids.add(row.path("id").asText()));
    for (String kb : ids) {
      try {
        sync(kb);
      } catch (RuntimeException e) {
        LoggerFactory.getLogger(getClass()).warn("knowledge_sync_error kb={}", kb, e);
      }
    }
  }

  private void sync(String kb) {
    var removed = new HashSet<>(index.revisions(kb));
    var missing = new ArrayList<KnowledgeIndex.Revision>();
    int count = 0;
    for (var row :
        db.rows(
            "SELECT d.title,r.id,r.chunk_count FROM iris_knowledge_document d"
                + " JOIN iris_knowledge_revision r ON d.active_revision_id=r.id"
                + " WHERE d.knowledge_id=? AND d.status='active' AND r.status='ready'"
                + " ORDER BY r.id",
            kb)) {
      String id = row.path("id").asText();
      if (removed.remove(id)) continue;
      if (count >= DocumentParser.MAX_CHUNKS) continue;
      int size = row.path("chunk_count").asInt();
      missing.add(revision(id, row.path("title").asText(), size));
      count += size;
    }
    if (!removed.isEmpty() || !missing.isEmpty()) index.update(kb, removed, missing);
  }
}
