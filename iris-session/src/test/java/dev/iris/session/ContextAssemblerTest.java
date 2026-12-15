package dev.iris.session;

import static org.junit.jupiter.api.Assertions.*;

import dev.iris.api.*;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ContextAssemblerTest {
  static com.fasterxml.jackson.databind.node.ObjectNode prompt() {
    var descriptions = Json.obj();
    for (String name : PromptTemplates.TOOLS) descriptions.put(name, "description");
    return Json.obj(
        "system_template",
        "{{agent_instructions}} {{reply_instructions}} {{context_json}}",
        "history_template",
        "{{summary_json}}",
        "tool_descriptions",
        descriptions);
  }

  static Map<String, String> variables(String context) {
    return Map.of(
        "agent_instructions",
        "instructions",
        "reply_instructions",
        "reply",
        "context_json",
        context);
  }

  @Test
  void preservesSenderAndSavedMemoryAlongsideCurrentSupplement() {
    var assembler = new ContextAssembler();
    var history =
        Json.arr()
            .add(
                assembler.userMessage(
                    Json.obj(
                        "sender_id",
                        "alice",
                        "sender_name",
                        "张三",
                        "current",
                        true,
                        "content",
                        "X200"),
                    true))
            .add(assembler.userMessage(Json.obj("sender_id", "bob", "content", "X300"), true));
    var messages =
        assembler
            .assembleView(
                Json.arr()
                    .add(
                        Json.obj(
                            "role",
                            "system",
                            "content",
                            Json.obj("known_model", "X200", "warranty", "valid").toString())),
                "{{summary_json}}",
                true,
                history,
                10000)
            .messages();
    assertTrue(messages.get(0).path("content").asText().contains("known_model"));
    assertTrue(messages.get(0).path("content").asText().contains("warranty"));
    assertTrue(messages.get(1).path("content").asText().contains("alice"));
    assertTrue(messages.get(1).path("content").asText().contains("张三"));
    assertTrue(messages.get(1).path("content").asText().contains("\"current\":true"));
    assertTrue(messages.get(2).path("content").asText().contains("bob"));
  }

  @Test
  void baseMessagesHaveNoAddedSystemOrIdentityText() {
    var assembler = new ContextAssembler();
    var message = assembler.userMessage(Json.obj("sender_id", "alice", "content", "你好"), false);
    var view = assembler.assembleView(Json.arr(), "", false, Json.arr().add(message), 10000);
    assertEquals(1, view.messages().size());
    assertEquals("你好", view.messages().get(0).path("content").asText());
  }

  @Test
  void failsClearlyInsteadOfSilentlyDroppingOverBudgetHistory() {
    assertThrows(
        Failure.class,
        () ->
            new ContextAssembler()
                .assembleView(
                    Json.arr(),
                    "",
                    true,
                    Json.arr().add(Json.obj("role", "user", "content", "x".repeat(10000))),
                    100));
  }

  @Test
  void compactsOlderHistoryWithSourceReferencesAndRetainsCorrections() {
    var history = Json.arr();
    for (int i = 0; i < 30; i++)
      history.add(
          Json.obj(
              "role",
              "user",
              "content",
              i == 1 ? "更正：型号实际是 X300" : "message-" + i + " " + "x".repeat(800),
              "_source_message_id",
              "msg_" + i));
    var view =
        new ContextAssembler()
            .assembleView(
                Json.arr().add(Json.obj("role", "system", "content", "X300")),
                "{{summary_json}}",
                true,
                history,
                16000);
    assertEquals("extractive", view.summary().path("strategy").asText());
    assertEquals(22, view.summary().path("source_message_ids").size());
    assertTrue(view.messages().toString().contains("更正：型号实际是 X300"));
    assertTrue(view.messages().toString().length() < 16000);
    assertFalse(view.messages().get(view.messages().size() - 1).has("_source_message_id"));
  }

  @Test
  void currentBatchCannotBeSilentlyCompactedIntoOlderHistory() {
    var history = Json.arr();
    for (int i = 0; i < 20; i++)
      history.add(
          Json.obj(
              "role",
              "user",
              "content",
              "x".repeat(600),
              "_source_message_id",
              "m" + i,
              "_current",
              i >= 16));
    assertThrows(
        Failure.class,
        () -> new ContextAssembler().assembleView(Json.arr(), "", true, history, 2000));
  }

  @Test
  void veryLongHistoryKeepsRecentSourcesAndDisclosesOmissions() {
    var history = Json.arr();
    for (int i = 0; i < 2000; i++)
      history.add(
          Json.obj(
              "role",
              "user",
              "content",
              "question" + i,
              "_source_message_id",
              "msg_" + i,
              "_current",
              i >= 1998));
    var view = new ContextAssembler().assembleView(Json.arr(), "", true, history, 4500);
    var summary = view.summary();
    assertTrue(summary.path("omitted_count").asInt() > 0);
    assertTrue(summary.path("source_message_ids").toString().contains("msg_1991"));
    assertEquals(
        1992, summary.path("omitted_count").asInt() + summary.path("source_message_ids").size());
    assertTrue(view.messages().toString().length() <= 4500);
    assertEquals(
        "question1999", view.messages().get(view.messages().size() - 1).path("content").asText());
  }

  @Test
  void oneLargeOldReplyCanBeCompactedEvenInShortSessions() {
    var history =
        Json.arr()
            .add(
                Json.obj(
                    "role", "assistant", "content", "x".repeat(5000), "_source_message_id", "old"))
            .add(Json.obj("role", "user", "content", "new", "_current", true));
    var view = new ContextAssembler().assembleView(Json.arr(), "", true, history, 1200);
    assertEquals("old", view.summary().at("/source_message_ids/0").asText());
    assertEquals("new", view.messages().get(1).path("content").asText());
    assertThrows(
        Failure.class,
        () -> new ContextAssembler().assembleView(Json.arr(), "", false, history, 1200));
  }
}
