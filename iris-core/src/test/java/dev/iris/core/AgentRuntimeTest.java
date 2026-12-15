package dev.iris.core;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.*;
import dev.iris.api.*;
import dev.iris.spi.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class AgentRuntimeTest {
  static class Port implements RuntimePort {
    List<String> calls = new ArrayList<>();
    ObjectNode result;
    String failure;
    int tools;

    public ModelClient.Request request() {
      return new ModelClient.Request(Json.obj(), Json.arr(), Json.arr(), 10);
    }

    public void checkActive() {
      calls.add("check");
    }

    public String reserveModel(ModelClient.Request r) {
      calls.add("reserve");
      return "call";
    }

    public void recordModel(String id, ModelClient.Response r) {
      calls.add("record");
    }

    public void modelFailed(String id, String code) {
      calls.add("model_failed");
    }

    public boolean executeTools(ArrayNode c) {
      calls.add("tool");
      tools++;
      return tools == 2;
    }

    public void finish(ObjectNode r) {
      calls.add("finish");
      result = r;
    }

    public void fail(String code, String message) {
      failure = code;
    }
  }

  @Test
  void reservesAndPersistsEachActualCall() {
    Port p = new Port();
    ModelClient model =
        r -> {
          p.calls.add("network");
          return new ModelClient.Response(
              Json.obj("role", "assistant", "content", "hello"), Json.obj(), 1);
        };
    new AgentRuntime(model).run(p);
    assertEquals(
        List.of("check", "check", "reserve", "network", "record", "check", "finish"), p.calls);
    assertEquals("hello", p.result.path("reply").asText());
  }

  @Test
  void enginePassesAllToolCallsToTheExecutionBoundary() {
    Port p = new Port();
    var calls =
        Json.arr()
            .add(
                Json.obj(
                    "function",
                    Json.obj(
                        "name",
                        "respond",
                        "arguments",
                        "{\"status\":\"completed\",\"reply\":\"done\"}")))
            .add(Json.obj("function", Json.obj("name", "create_ticket", "arguments", "{}")));
    new AgentRuntime(r -> new ModelClient.Response(Json.obj("tool_calls", calls), Json.obj(), 1))
        .run(p);
    assertNull(p.failure);
    assertEquals(2, p.tools);
    assertNull(p.result);
  }

  @Test
  void nativeTextFinishesInOneCallWithoutAProtocolPrompt() {
    var count = new java.util.concurrent.atomic.AtomicInteger();
    Port p = new Port();
    new AgentRuntime(
            r -> {
              count.incrementAndGet();
              return new ModelClient.Response(Json.obj("content", "请补充一下信息"), Json.obj(), 1);
            })
        .run(p);
    assertEquals(1, count.get());
    assertEquals("请补充一下信息", p.result.path("reply").asText());
    assertEquals("completed", p.result.path("status").asText());
    assertEquals(0, p.tools);
  }

  @Test
  void stopsWithoutReinvokingModelWhenCallerActionIsPending() {
    Port p =
        new Port() {
          @Override
          public boolean executeTools(ArrayNode c) {
            tools++;
            return true;
          }
        };
    new AgentRuntime(
            r ->
                new ModelClient.Response(
                    Json.obj(
                        "tool_calls",
                        Json.arr()
                            .add(
                                Json.obj(
                                    "function", Json.obj("name", "external", "arguments", "{}")))),
                    Json.obj(),
                    1))
        .run(p);
    assertEquals(1, p.tools);
    assertEquals(1, p.calls.stream().filter("reserve"::equals).count());
    assertNull(p.result);
  }

  @Test
  void providerFailureIsRecordedWithoutAutomaticRetry() {
    Port p = new Port();
    new AgentRuntime(
            r -> {
              throw new Failure(502, "PROVIDER_TIMEOUT", "timeout");
            })
        .run(p);
    assertEquals(List.of("check", "check", "reserve", "model_failed"), p.calls);
    assertEquals("PROVIDER_TIMEOUT", p.failure);
  }

  @Test
  void persistedResponseIsHandledWithoutCallingProviderAgain() {
    Port p =
        new Port() {
          public ObjectNode pendingResponse() {
            return Json.obj("content", "persisted");
          }
        };
    new AgentRuntime(
            r -> {
              throw new AssertionError("must not resend");
            })
        .run(p);
    assertEquals("persisted", p.result.path("reply").asText());
    assertFalse(p.calls.contains("reserve"));
  }

  @Test
  void lateResponseIsRecordedButCannotCompleteOrExecuteTools() {
    Port p =
        new Port() {
          @Override
          public void checkActive() {
            super.checkActive();
            if (calls.contains("record")) throw new Failure(422, "TIME_LIMIT", "expired");
          }
        };
    new AgentRuntime(
            r -> new ModelClient.Response(Json.obj("content", "late reply"), Json.obj(), 1))
        .run(p);
    assertEquals("TIME_LIMIT", p.failure);
    assertNull(p.result);
    assertEquals(0, p.tools);
    assertTrue(p.calls.contains("record"));
  }

  @Test
  void expiredRequestPreparationNeverReservesOrSendsChat() {
    Port p =
        new Port() {
          @Override
          public ModelClient.Request request() {
            calls.add("prepared");
            return super.request();
          }

          @Override
          public void checkActive() {
            if (calls.contains("prepared")) throw new Failure(422, "TIME_LIMIT", "expired");
          }
        };
    new AgentRuntime(
            r -> {
              throw new AssertionError("must not send");
            })
        .run(p);
    assertEquals("TIME_LIMIT", p.failure);
    assertFalse(p.calls.contains("reserve"));
    assertNull(p.result);
  }
}
