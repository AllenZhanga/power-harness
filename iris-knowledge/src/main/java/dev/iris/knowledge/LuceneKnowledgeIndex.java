package dev.iris.knowledge;

import dev.iris.api.Failure;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.apache.lucene.analysis.cjk.CJKAnalyzer;
import org.apache.lucene.codecs.*;
import org.apache.lucene.codecs.lucene104.Lucene104Codec;
import org.apache.lucene.document.*;
import org.apache.lucene.index.*;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.store.FSDirectory;

/** One directory per library per replica. Only the local knowledge worker writes commits. */
public final class LuceneKnowledgeIndex implements KnowledgeIndex {
  private static final Pattern ID = Pattern.compile("kb_[a-f0-9]{32}");
  private final Path root;

  public LuceneKnowledgeIndex(Path root) {
    this.root = root;
  }

  private Path directory(String id) {
    if (!ID.matcher(id).matches()) throw new IllegalArgumentException("Invalid knowledge ID");
    return root.resolve(id);
  }

  @Override
  public Set<String> libraries() {
    if (!Files.exists(root)) return Set.of();
    try (var paths = Files.list(root)) {
      return paths
          .filter(Files::isDirectory)
          .map(p -> p.getFileName().toString())
          .filter(id -> ID.matcher(id).matches())
          .collect(Collectors.toSet());
    } catch (IOException e) {
      throw unavailable(e);
    }
  }

  @Override
  public Set<String> revisions(String kb) {
    if (!Files.exists(directory(kb))) return Set.of();
    try (var dir = FSDirectory.open(directory(kb))) {
      return DirectoryReader.indexExists(dir)
          ? Set.copyOf(SegmentInfos.readLatestCommit(dir).getUserData().keySet())
          : Set.of();
    } catch (IOException e) {
      throw unavailable(e);
    }
  }

  @Override
  public void update(String kb, Set<String> removed, List<Revision> added) {
    if (added.isEmpty() && removed.isEmpty()) return;
    try (var dir = FSDirectory.open(directory(kb));
        var analyzer = new CJKAnalyzer();
        var writer = new IndexWriter(dir, new IndexWriterConfig(analyzer).setCodec(CODEC))) {
      // A successful close lets Lucene finish background merges. Never commit a partial page.
      try {
        apply(writer, removed, added);
      } catch (Throwable failure) {
        writer.rollback();
        throw failure;
      }
    } catch (IOException | IllegalArgumentException e) {
      throw unavailable(e);
    }
  }

  private static void apply(IndexWriter writer, Set<String> removed, List<Revision> added)
      throws IOException {
    var manifest = new HashMap<String, String>();
    writer.getLiveCommitData().forEach(e -> manifest.put(e.getKey(), e.getValue()));
    for (String revision : removed) {
      writer.deleteDocuments(new Term("revision", revision));
      manifest.remove(revision);
    }
    for (var revision : added) {
      writer.deleteDocuments(new Term("revision", revision.id()));
      int offset = 0;
      while (offset < revision.size()) {
        var page = revision.load().apply(offset);
        if (page.isEmpty() || offset + page.size() > revision.size())
          throw new IOException("Incomplete revision");
        for (var chunk : page) writer.addDocument(document(revision, chunk));
        offset += page.size();
      }
      manifest.put(revision.id(), Integer.toString(offset));
    }
    if (manifest.isEmpty()) writer.deleteAll();
    writer.setLiveCommitData(manifest.entrySet());
    writer.commit();
  }

  private static Document document(Revision revision, Chunk chunk) {
    var doc = new Document();
    doc.add(new StoredField("chunk", chunk.id()));
    doc.add(new StringField("revision", revision.id(), Field.Store.NO));
    doc.add(new TextField("body", chunk.content(), Field.Store.NO));
    doc.add(new TextField("title", revision.title(), Field.Store.NO));
    for (String token : LuceneRecall.literals(revision.title() + "\n" + chunk.content()))
      doc.add(new StringField("literal", token, Field.Store.NO));
    doc.add(new KnnFloatVectorField("vector", chunk.vector(), VectorSimilarityFunction.COSINE));
    return doc;
  }

  @Override
  public List<Route> search(Request request) {
    if (request.visibleRevisions().isEmpty()) return List.of();
    try (var dir = FSDirectory.open(directory(request.knowledgeId()));
        var analyzer = new CJKAnalyzer();
        var reader = DirectoryReader.open(dir)) {
      if (!reader.getIndexCommit().getUserData().keySet().containsAll(request.visibleRevisions()))
        throw syncing();
      return LuceneRecall.run(new IndexSearcher(reader), analyzer, request);
    } catch (IndexNotFoundException e) {
      throw syncing();
    } catch (IOException | IllegalArgumentException e) {
      throw unavailable(e);
    }
  }

  private static Failure syncing() {
    return new Failure(503, "KNOWLEDGE_INDEX_SYNCING", "当前实例正在同步知识索引，请稍后重试");
  }

  private static Failure unavailable(Exception cause) {
    var failure = new Failure(503, "KNOWLEDGE_INDEX_UNAVAILABLE", "本地知识索引不可用，请检查目录权限、索引和向量维度");
    failure.initCause(cause);
    return failure;
  }

  // Preserve Iris' existing 1..16000 model contract. Use the native format name and on-disk layout.
  private static final Codec CODEC =
      new Lucene104Codec() {
        @Override
        public KnnVectorsFormat getKnnVectorsFormatForField(String field) {
          var delegate = super.getKnnVectorsFormatForField(field);
          return new KnnVectorsFormat(delegate.getName()) {
            @Override
            public int getMaxDimensions(String name) {
              return 16000;
            }

            @Override
            public KnnVectorsReader fieldsReader(SegmentReadState state) throws IOException {
              return delegate.fieldsReader(state);
            }

            @Override
            public KnnVectorsWriter fieldsWriter(SegmentWriteState state) throws IOException {
              return delegate.fieldsWriter(state);
            }
          };
        }
      };
}
