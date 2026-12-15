package dev.iris.session;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import dev.iris.api.*;
import java.util.Map;

public final class ContextAssembler {
  public record View(ArrayNode messages, ObjectNode summary) {}

  public View assembleView(
      ArrayNode prefix, String historyTemplate, boolean compact, ArrayNode history, int maxChars) {
    ArrayNode messages = prefix.deepCopy();
    int chars = messages.toString().length();
    for (JsonNode item : history) {
      ObjectNode message = providerMessage(item);
      chars += message.toString().length() + (messages.isEmpty() ? 0 : 1);
      if (chars > maxChars) break;
      messages.add(message);
    }
    if (chars <= maxChars) return new View(messages, Json.obj("strategy", "none"));
    if (compact) {
      int required = 1;
      for (int i = 0; i < history.size(); i++)
        if (history.get(i).path("_current").asBoolean()) {
          required = history.size() - i;
          break;
        }
      int recent = Math.min(history.size() - 1, Math.max(required, 8));
      for (int retained = recent; retained >= required; retained--) {
        int split = history.size() - retained;
        var tail = Json.arr();
        for (int i = split; i < history.size(); i++) tail.add(providerMessage(history.get(i)));
        if (prefix.toString().length() + tail.toString().length() > maxChars) continue;
        // Even source IDs alone can overflow the budget. Prefer all sources, then a
        // clearly labelled window of the most recent ones. Never compact current input.
        int count = Math.min(split, maxChars / 50);
        while (true) {
          for (int limit : new int[] {320, 160, 64, 0}) {
            var summary = summarize(history, split - count, split, limit);
            String text =
                historyTemplate.isBlank()
                    ? summary.toString()
                    : PromptTemplates.render(
                        historyTemplate, Map.of("summary_json", summary.toString()));
            messages =
                prefix.deepCopy().add(Json.obj("role", "user", "content", text)).addAll(tail);
            if (messages.toString().length() <= maxChars) return new View(messages, summary);
            if (count == 0) break;
          }
          if (count == 0) break;
          count /= 2;
        }
      }
    }
    throw new Failure(422, "CONTEXT_LIMIT", "相关事实与近期消息仍超出上下文上限，请缩小补充内容或创建新会话");
  }

  private ObjectNode summarize(ArrayNode history, int from, int to, int limit) {
    ArrayNode older = Json.arr(), ids = Json.arr();
    for (int i = from; i < to; i++) {
      JsonNode m = history.get(i);
      String content =
          m.path("content").isTextual() ? m.path("content").asText() : m.path("content").toString();
      String excerpt =
          content.length() <= limit
              ? content
              : limit == 0
                  ? ""
                  : content.substring(0, limit / 2)
                      + " … "
                      + content.substring(content.length() - limit / 2);
      older.add(
          Json.obj(
              "message_id",
              m.path("_source_message_id"),
              "role",
              m.path("role"),
              "excerpt",
              excerpt,
              "complete",
              content.length() <= limit));
      if (m.hasNonNull("_source_message_id")) ids.add(m.path("_source_message_id"));
    }
    var summary =
        Json.obj("strategy", "extractive", "source_message_ids", ids, "older_messages", older);
    if (from > 0) summary.put("omitted_count", from);
    return summary;
  }

  private ObjectNode providerMessage(JsonNode message) {
    ObjectNode out = (ObjectNode) message.deepCopy();
    out.remove(java.util.List.of("_source_message_id", "_current", "_run_seq"));
    return out;
  }

  public ObjectNode userMessage(JsonNode source, boolean identify) {
    JsonNode content = source.get("content");
    if (!identify) return Json.obj("role", "user", "content", content);
    String sender = source.path("sender_id").asText("default");
    ObjectNode metadata = Json.obj("sender_id", sender);
    for (String key : new String[] {"sender_name", "message_id", "current"})
      if (source.hasNonNull(key)) metadata.set(key, source.path(key));
    String prefix = "[sender_id=" + sender + "] " + metadata + " ";
    if (content.isTextual()) return Json.obj("role", "user", "content", prefix + content.asText());
    ArrayNode parts = Json.arr();
    parts.add(Json.obj("type", "text", "text", prefix));
    content.forEach(parts::add);
    return Json.obj("role", "user", "content", parts);
  }
}
