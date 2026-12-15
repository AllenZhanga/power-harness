package dev.iris.modeladapters;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.iris.api.Json;
import dev.iris.spi.ModelClient;
import org.junit.jupiter.api.Test;

class MockModelClientTest {
  @Test
  void routesSelectByCurrentTurnUserMessageAndWithinTurnAssistantCount() {
    ObjectNode model =
        Json.obj(
            "provider",
            "mock",
            "routes",
            Json.arr()
                .add(
                    Json.obj(
                        "contains",
                        "X200",
                        "steps",
                        Json.arr()
                            .add(
                                Json.obj(
                                    "role",
                                    "assistant",
                                    "tool_calls",
                                    Json.arr()
                                        .add(
                                            Json.obj(
                                                "type",
                                                "function",
                                                "function",
                                                Json.obj(
                                                    "name",
                                                    "demo_docs",
                                                    "arguments",
                                                    "{\"model\":\"X200\"}")))))
                            .add(Json.obj("role", "assistant", "content", "X200 排查完成"))))
                .add(
                    Json.obj(
                        "contains",
                        "X300",
                        "steps",
                        Json.arr()
                            .add(
                                Json.obj(
                                    "role",
                                    "assistant",
                                    "tool_calls",
                                    Json.arr()
                                        .add(
                                            Json.obj(
                                                "type",
                                                "function",
                                                "function",
                                                Json.obj(
                                                    "name",
                                                    "demo_docs",
                                                    "arguments",
                                                    "{\"model\":\"X300\"}")))))
                            .add(Json.obj("role", "assistant", "content", "X300 暂未匹配指南")))));
    var client = new MockModelClient();

    // Turn 1 (X200), Step 0
    var turn1Step0 =
        client.generate(
            new ModelClient.Request(
                model,
                Json.arr().add(Json.obj("role", "user", "content", "设备 X200 黑屏")),
                Json.arr(),
                1024));
    assertEquals(
        "demo_docs", turn1Step0.message().at("/tool_calls/0/function/name").asText());
    assertTrue(
        turn1Step0.message().at("/tool_calls/0/id").asText().startsWith("mockcall_"));

    // Turn 1 (X200), Step 1 (after tool call)
    var turn1Step1 =
        client.generate(
            new ModelClient.Request(
                model,
                Json.arr()
                    .add(Json.obj("role", "user", "content", "设备 X200 黑屏"))
                    .add(turn1Step0.message())
                    .add(Json.obj("role", "tool", "tool_call_id", "c1", "content", "{}")),
                Json.arr(),
                1024));
    assertEquals("X200 排查完成", turn1Step1.message().path("content").asText());

    // Turn 2 (X300) in the same session: prior assistant reply exists before Turn 2 user message
    var turn2Step0 =
        client.generate(
            new ModelClient.Request(
                model,
                Json.arr()
                    .add(Json.obj("role", "user", "content", "设备 X200 黑屏"))
                    .add(turn1Step1.message())
                    .add(Json.obj("role", "user", "content", "改查 X300")),
                Json.arr(),
                1024));
    assertEquals(
        "{\"model\":\"X300\"}",
        turn2Step0.message().at("/tool_calls/0/function/arguments").asText());

    // Turn 2 (X300), Step 1
    var turn2Step1 =
        client.generate(
            new ModelClient.Request(
                model,
                Json.arr()
                    .add(Json.obj("role", "user", "content", "设备 X200 黑屏"))
                    .add(turn1Step1.message())
                    .add(Json.obj("role", "user", "content", "改查 X300"))
                    .add(turn2Step0.message())
                    .add(Json.obj("role", "tool", "tool_call_id", "c2", "content", "{}")),
                Json.arr(),
                1024));
    assertEquals("X300 暂未匹配指南", turn2Step1.message().path("content").asText());
  }

  @Test
  void preservesLegacyScriptBehavior() {
    ObjectNode model =
        Json.obj(
            "provider",
            "mock",
            "script",
            Json.arr()
                .add(Json.obj("role", "assistant", "content", "first"))
                .add(Json.obj("role", "assistant", "content", "second")));
    var client = new MockModelClient();
    var r1 =
        client.generate(
            new ModelClient.Request(
                model, Json.arr().add(Json.obj("role", "user", "content", "hi")), Json.arr(), 512));
    assertEquals("first", r1.message().path("content").asText());
    var r2 =
        client.generate(
            new ModelClient.Request(
                model,
                Json.arr()
                    .add(Json.obj("role", "user", "content", "hi"))
                    .add(Json.obj("role", "assistant", "content", "first")),
                Json.arr(),
                512));
    assertEquals("second", r2.message().path("content").asText());
  }
}
