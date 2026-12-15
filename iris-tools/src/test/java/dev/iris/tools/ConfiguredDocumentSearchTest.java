package dev.iris.tools;

import static org.junit.jupiter.api.Assertions.*;

import dev.iris.api.Json;
import dev.iris.spi.ToolExecutor;
import org.junit.jupiter.api.Test;

class ConfiguredDocumentSearchTest {
  @Test
  void queryMatchesConfiguredVocabularyAndDoesNotSubstituteUnrelatedDocuments() {
    var parameters =
        Json.obj(
            "filter_fields",
            Json.arr().add("category"),
            "documents",
            Json.arr()
                .add(
                    Json.obj(
                        "category",
                        "books",
                        "search_terms",
                        Json.arr().add("delivery"),
                        "content",
                        "book shipment"))
                .add(
                    Json.obj(
                        "category",
                        "books",
                        "search_terms",
                        Json.arr().add("refund"),
                        "content",
                        "book refund"))
                .add(
                    Json.obj(
                        "category",
                        "music",
                        "search_terms",
                        Json.arr().add("refund"),
                        "content",
                        "music refund")));
    var context =
        new ToolExecutor.Context(
            "r", "s", "a", "i", Json.obj("parameters", parameters), Json.obj());
    var search = new ConfiguredDocumentSearch();
    var match = search.execute(Json.obj("query", "REFUND request", "category", "books"), context);
    assertEquals(1, match.path("documents").size());
    assertEquals("book refund", match.path("documents").get(0).path("content").asText());
    assertFalse(match.path("documents").get(0).has("search_terms"));
    assertTrue(parameters.path("documents").get(1).has("search_terms"));
    assertFalse(
        search
            .execute(Json.obj("query", "unknown policy", "category", "books"), context)
            .path("matched")
            .asBoolean());
  }

  @Test
  void unscopedDocumentsCanMatchWithoutGuessingAFilterValue() {
    var context =
        new ToolExecutor.Context(
            "r",
            "s",
            "a",
            "i",
            Json.obj(
                "parameters",
                Json.obj(
                    "filter_fields",
                    Json.arr().add("category"),
                    "documents",
                    Json.arr()
                        .add(
                            Json.obj(
                                "search_terms", Json.arr().add("help"), "content", "general help"))
                        .add(
                            Json.obj(
                                "category",
                                "books",
                                "search_terms",
                                Json.arr().add("help"),
                                "content",
                                "book help")))),
            Json.obj());
    var search = new ConfiguredDocumentSearch();
    var unknown = search.execute(Json.obj("query", "help"), context);
    assertEquals(1, unknown.path("documents").size());
    assertEquals("general help", unknown.path("documents").get(0).path("content").asText());
    assertEquals(
        2,
        search
            .execute(Json.obj("query", "help", "category", "books"), context)
            .path("documents")
            .size());
  }
}
