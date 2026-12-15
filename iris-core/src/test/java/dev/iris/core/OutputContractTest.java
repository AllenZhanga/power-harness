package dev.iris.core;

import static org.junit.jupiter.api.Assertions.*;

import dev.iris.api.*;
import org.junit.jupiter.api.Test;

class OutputContractTest {
  @Test
  void replyAndResultAreIndependentAndNeverDeleted() {
    var output =
        Json.obj("status", "completed", "reply", "工单已创建", "result", Json.obj("ticket_id", "T1"));
    assertEquals(output, OutputContract.normalize(Json.obj("output_format", "json"), output));
  }

  @Test
  void backgroundResultsAndTextOnlyRepliesBothWork() {
    for (var out :
        new com.fasterxml.jackson.databind.node.ObjectNode[] {
          Json.obj("status", "completed", "result", Json.arr().add(1)),
          Json.obj("status", "completed", "reply", "您好")
        })
      assertEquals(
          out,
          OutputContract.normalize(
              out.has("result") ? Json.obj("output_format", "json") : Json.obj(), out));
  }

  @Test
  void configuredSchemaRequiresResultOnlyOnCompletion() {
    assertThrows(
        Failure.class,
        () ->
            OutputContract.normalize(
                Json.obj("output_format", "json", "output_schema", Json.obj("type", "object")),
                Json.obj("status", "completed", "reply", "done")));
    assertDoesNotThrow(
        () ->
            OutputContract.normalize(
                Json.obj("output_format", "json", "output_schema", Json.obj("type", "object")),
                Json.obj("status", "needs_input", "reply", "请提供型号")));
  }

  @Test
  void explicitResponseIsOptInAndRequiresConsistentStatus() {
    var agent = Json.obj("require_respond", true);
    assertEquals(
        "completed", OutputContract.nativeOutput(Json.obj(), "answer").path("status").asText());
    assertEquals(
        "RESPOND_REQUIRED",
        assertThrows(Failure.class, () -> OutputContract.nativeOutput(agent, "answer")).code());
    for (var invalid :
        java.util.List.of(
            Json.obj("require_respond", "true"), agent.deepCopy().put("output_format", "json")))
      assertThrows(Failure.class, () -> OutputContract.validateConfiguration(invalid));
    for (var output :
        java.util.List.of(
            Json.obj("reply", "answer"),
            Json.obj("status", "completed", "reply", " "),
            Json.obj(
                "status",
                "needs_input",
                "reply",
                Json.arr().add(Json.obj("type", "text", "text", " "))),
            Json.obj("status", "handoff", "reply", "review"),
            Json.obj("status", "handoff", "reply", "review", "handoff", Json.obj()),
            Json.obj(
                "status", "completed", "reply", "ok", "handoff", Json.obj("reason", "review"))))
      assertThrows(Failure.class, () -> OutputContract.normalize(agent, output));
    var valid =
        Json.obj("status", "handoff", "reply", "review", "handoff", Json.obj("reason", "review"));
    assertEquals(valid, OutputContract.normalize(agent, valid));
  }

  @Test
  void unknownOutputFormatIsRejected() {
    assertThrows(
        Failure.class,
        () -> OutputContract.validateConfiguration(Json.obj("output_format", "xml")));
  }

  @Test
  void malformedReplyPartsAreRejectedInsteadOfBreakingTheNextTurn() {
    for (var parts :
        new com.fasterxml.jackson.databind.JsonNode[] {
          Json.arr().add("text"), Json.arr().add(Json.obj("type", "text")),
          Json.arr().add(Json.obj("type", "image")), Json.arr().add(Json.obj("type", "unknown"))
        })
      assertThrows(
          Failure.class,
          () ->
              OutputContract.normalize(
                  Json.obj(), Json.obj("status", "completed", "reply", parts)));
    assertDoesNotThrow(
        () ->
            OutputContract.normalize(
                Json.obj(),
                Json.obj(
                    "status",
                    "completed",
                    "reply",
                    Json.arr().add(Json.obj("type", "text", "text", "valid")))));
  }

  @Test
  void businessResultMustBeStructured() {
    assertThrows(
        Failure.class,
        () ->
            OutputContract.normalize(
                Json.obj("output_format", "json"),
                Json.obj("status", "completed", "result", "{}")));
  }

  @Test
  void nativeJsonIsParsedWithoutRepairAndDoesNotBecomeReplyText() {
    var agent = Json.obj("output_format", "json");
    var result = OutputContract.nativeOutput(agent, "{\"answer\":\"hello\"}");
    assertFalse(result.has("reply"));
    assertEquals("hello", result.path("result").path("answer").asText());
    for (String bad : new String[] {"```json\n{}\n```", "{bad}", "true", "{} {}", "{} trailing"})
      assertThrows(Failure.class, () -> OutputContract.nativeOutput(agent, bad));
  }
}
