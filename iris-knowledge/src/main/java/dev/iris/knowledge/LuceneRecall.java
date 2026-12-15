package dev.iris.knowledge;

import static dev.iris.knowledge.KnowledgeIndex.*;

import java.io.IOException;
import java.text.Normalizer;
import java.util.*;
import java.util.regex.Pattern;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.*;
import org.apache.lucene.util.BytesRef;

/**
 * Plain text only. No query syntax, business dictionaries, entity lists or model-generated rules.
 */
final class LuceneRecall {
  // Keep joined identifiers intact, including when surrounded by CJK prose.
  private static final String PART =
      "[\\p{L}\\p{N}&&[^\\p{IsHan}\\p{IsHiragana}\\p{IsKatakana}\\p{IsHangul}]]++";
  private static final Pattern TOKEN = Pattern.compile(PART + "(?:[._:/+@-]" + PART + ")*+");

  static Set<String> literals(String text) {
    var matcher =
        TOKEN.matcher(Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT));
    var tokens = new LinkedHashSet<String>();
    while (matcher.find()) {
      var token = matcher.group();
      if (token.length() <= 256 && token.codePoints().anyMatch(c -> !Character.isLetter(c)))
        tokens.add(token);
    }
    return tokens;
  }

  private static Query lexical(Analyzer analyzer, String query) throws IOException {
    // Bound expansion independently of the global Lucene clause limit.
    var terms = new LinkedHashSet<String>();
    try (var stream = analyzer.tokenStream("body", query)) {
      var term = stream.addAttribute(CharTermAttribute.class);
      stream.reset();
      while (stream.incrementToken() && terms.size() < 256) terms.add(term.toString());
      stream.end();
    }
    var text = new BooleanQuery.Builder();
    for (var term : terms) {
      text.add(new TermQuery(new Term("body", term)), BooleanClause.Occur.SHOULD);
      text.add(
          new BoostQuery(new TermQuery(new Term("title", term)), 2f), BooleanClause.Occur.SHOULD);
    }
    return text.build();
  }

  static List<Route> run(IndexSearcher searcher, Analyzer analyzer, Request request)
      throws IOException {
    var allowed =
        new TermInSetQuery(
            "revision", request.visibleRevisions().stream().map(BytesRef::new).toList());
    var routes = new ArrayList<Route>();
    if (!request.mode().equals("semantic")) {
      routes.add(
          run(
              searcher,
              "keyword",
              filtered(lexical(analyzer, request.query()), allowed),
              request.limit()));
    }
    if (request.mode().equals("hybrid")) {
      var literals = literals(request.query());
      if (!literals.isEmpty()) {
        var exact = new BooleanQuery.Builder();
        literals.stream()
            .limit(128)
            .forEach(
                t -> exact.add(new TermQuery(new Term("literal", t)), BooleanClause.Occur.SHOULD));
        routes.add(run(searcher, "exact", filtered(exact.build(), allowed), request.limit()));
      }
    }
    if (!request.mode().equals("keyword")) {
      routes.add(
          run(
              searcher,
              "semantic",
              new KnnFloatVectorQuery("vector", request.vector(), request.limit(), allowed),
              request.limit()));
    }
    return routes;
  }

  private static Query filtered(Query query, Query allowed) {
    return new BooleanQuery.Builder()
        .add(query, BooleanClause.Occur.MUST)
        .add(allowed, BooleanClause.Occur.FILTER)
        .build();
  }

  private static Route run(IndexSearcher searcher, String name, Query query, int limit)
      throws IOException {
    var fields = searcher.storedFields();
    var hits = new ArrayList<Hit>();
    for (var hit : searcher.search(query, limit).scoreDocs)
      hits.add(new Hit(fields.document(hit.doc).get("chunk"), hit.score));
    return new Route(name, hits);
  }
}
