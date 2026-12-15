package dev.iris.core;

import static org.junit.jupiter.api.Assertions.*;

import dev.iris.api.Json;
import org.junit.jupiter.api.Test;

class PendingResponseTest {
  @Test
  void resumesOnlyUnansweredCallsFromPersistedBatch() {
    var first = Json.obj("id", "call_a", "function", Json.obj("name", "first", "arguments", "{}"));
    var second =
        Json.obj("id", "call_b", "function", Json.obj("name", "second", "arguments", "{}"));
    var transcript =
        Json.arr()
            .add(Json.obj("role", "assistant", "tool_calls", Json.arr().add(first).add(second)))
            .add(Json.obj("role", "tool", "tool_call_id", "call_a", "content", "done"));
    var response = PendingResponse.from(transcript);
    assertEquals(1, response.path("tool_calls").size());
    assertEquals("call_b", response.path("tool_calls").get(0).path("id").asText());
    assertEquals(2, transcript.get(0).path("tool_calls").size());
    transcript.add(Json.obj("role", "tool", "tool_call_id", "call_b", "content", "done"));
    assertNull(PendingResponse.from(transcript));
  }

  @Test
  void savedPlainResponseIsFinishedButPriorHistoryIsNotReplayed() {
    var transcript = Json.arr().add(Json.obj("role", "assistant", "content", "saved reply"));
    assertEquals("saved reply", PendingResponse.from(transcript).path("content").asText());
    transcript.add(Json.obj("role", "user", "content", "new input"));
    assertNull(PendingResponse.from(transcript));
  }

  @Test
  void neverResumesHistoryEvenWhenItEndsWithAnAssistant() {
    var t =
        Json.arr()
            .add(Json.obj("role", "user", "content", "new"))
            .add(Json.obj("role", "assistant", "content", "late receipt"));
    assertNull(PendingResponse.from(t, 2));
    t.add(Json.obj("role", "assistant", "content", "current"));
    assertEquals("current", PendingResponse.from(t, 2).path("content").asText());
    assertThrows(IllegalArgumentException.class, () -> PendingResponse.from(t, 4));
  }

  @Test
  void savedFinalToolCanBeHandledWithoutAnotherProviderRequest() {
    var response =
        Json.obj(
            "role",
            "assistant",
            "tool_calls",
            Json.arr()
                .add(
                    Json.obj(
                        "id",
                        "final",
                        "function",
                        Json.obj(
                            "name",
                            "respond",
                            "arguments",
                            "{\"status\":\"completed\",\"reply\":\"saved\"}"))));
    var port =
        new AgentRuntimeTest.Port() {
          @Override
          public com.fasterxml.jackson.databind.node.ObjectNode pendingResponse() {
            return response;
          }
        };
    new AgentRuntime(
            r -> {
              throw new AssertionError("no new provider call");
            })
        .run(port);
    assertEquals(2, port.tools);
    assertNull(port.result);
    assertFalse(port.calls.contains("reserve"));
  }
}
