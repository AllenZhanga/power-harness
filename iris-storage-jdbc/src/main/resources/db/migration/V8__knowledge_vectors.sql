-- The embedded index starts empty. Keep pre-cutover source files and library bindings
-- without exposing their chunks, billing them, or submitting old jobs to a model.
UPDATE iris_knowledge_document SET status='archived' WHERE status='active';
UPDATE iris_knowledge_revision SET status='archived',worker_token=NULL,lease_until=NULL
  WHERE status IN ('queued','indexing');

CREATE TABLE iris_knowledge_embedding (
  chunk_id VARCHAR(64) PRIMARY KEY,
  vector_bytes MEDIUMBLOB NOT NULL,
  CONSTRAINT fk_knowledge_embedding_chunk FOREIGN KEY (chunk_id)
    REFERENCES iris_knowledge_chunk(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
