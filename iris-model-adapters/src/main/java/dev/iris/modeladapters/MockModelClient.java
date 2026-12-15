package dev.iris.modeladapters;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import dev.iris.api.*;
import dev.iris.spi.*;

/** Deterministic fixtures for state-machine and recovery tests, never passed to a real provider. */
public final class MockModelClient implements ModelClient {
  @Override
  public JsonNode capabilities() {
    return Json.obj("streaming", true);
  }

  @Override
  public Response stream(Request request, java.util.function.Consumer<ObjectNode> sink) {
    for (var item : request.model().path("stream_script")) {
      try {
        Thread.sleep(item.path("delay_ms").asLong(150));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new Failure(502, "MODEL_STREAM_INTERRUPTED", "模拟流中断");
      }
      sink.accept((ObjectNode) item.path("delta").deepCopy());
    }
    return generate(request);
  }

  @Override
  public Response generate(Request r) {
    JsonNode routes = r.model().path("routes");
    if (routes.isArray() && !routes.isEmpty()) {
      ObjectNode routed = matchRoute(r.messages(), routes);
      if (routed != null) return scriptedResponse(routed, r.model().path("delay_ms").asLong());
    }
    JsonNode script = r.model().path("script");
    int previous = 0;
    for (JsonNode m : r.messages()) if (m.path("role").asText().equals("assistant")) previous++;
    if (script.isArray() && !script.isEmpty()) {
      ObjectNode response =
          (ObjectNode) script.get(Math.min(previous, script.size() - 1)).deepCopy();
      return scriptedResponse(response, r.model().path("delay_ms").asLong());
    }
    String text = "";
    for (JsonNode m : r.messages())
      if (m.path("role").asText().equals("user")) text = m.path("content").asText();
    return new Response(
        Json.obj("role", "assistant", "content", "Mock 已收到：" + text),
        Json.obj("prompt_tokens", 1, "completion_tokens", 1),
        1);
  }

  private static ObjectNode matchRoute(ArrayNode messages, JsonNode routes) {
    int lastUserIdx = -1;
    String userText = "";
    for (int i = 0; i < messages.size(); i++) {
      JsonNode m = messages.get(i);
      if (m.path("role").asText().equals("user")) {
        lastUserIdx = i;
        JsonNode content = m.path("content");
        userText = content.isTextual() ? content.asText() : content.toString();
      }
    }
    if (lastUserIdx < 0) return null;
    int withinTurn = 0;
    for (int i = lastUserIdx + 1; i < messages.size(); i++) {
      if (messages.get(i).path("role").asText().equals("assistant")) withinTurn++;
    }
    for (JsonNode route : routes) {
      String contains = route.path("contains").asText("");
      if (!contains.isEmpty() && !userText.contains(contains)) continue;
      JsonNode steps = route.path("steps");
      if (steps.isArray() && !steps.isEmpty()) {
        return (ObjectNode) steps.get(Math.min(withinTurn, steps.size() - 1)).deepCopy();
      }
    }
    return null;
  }

  private static Response scriptedResponse(ObjectNode response, long delayMs) {
    if (response.path("tool_calls").isArray())
      for (JsonNode call : response.path("tool_calls"))
        ((ObjectNode) call).put("id", Json.id("mockcall"));
    long delay = Math.min(10000, delayMs);
    if (delay > 0)
      try {
        Thread.sleep(delay);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    return new Response(response, Json.obj("prompt_tokens", 1, "completion_tokens", 1), delay);
  }
}
