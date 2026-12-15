package dev.iris.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import dev.iris.api.Json;
import java.util.HashSet;
import java.util.Set;

/**
 * Find the persisted response whose actions still need handling; never resend it to the provider.
 */
public final class PendingResponse {
  private PendingResponse() {}

  public static ObjectNode from(ArrayNode transcript) {
    return from(transcript, 0);
  }

  /** Only entries appended by this run can represent an outstanding response. */
  public static ObjectNode from(ArrayNode transcript, int turnStart) {
    if (turnStart < 0 || turnStart > transcript.size())
      throw new IllegalArgumentException("Invalid turn boundary");
    Set<String> answered = new HashSet<>();
    for (int i = transcript.size() - 1; i >= turnStart; i--) {
      JsonNode message = transcript.get(i);
      String role = message.path("role").asText();
      if (role.equals("tool")) answered.add(message.path("tool_call_id").asText());
      else if (role.equals("assistant")) {
        if (!message.path("tool_calls").isArray() || message.path("tool_calls").isEmpty())
          return i == transcript.size() - 1 ? (ObjectNode) message.deepCopy() : null;
        ArrayNode remaining = Json.arr();
        for (JsonNode call : message.path("tool_calls"))
          if (!answered.contains(call.path("id").asText())) remaining.add(call.deepCopy());
        if (remaining.isEmpty()) return null;
        ObjectNode response = (ObjectNode) message.deepCopy();
        response.set("tool_calls", remaining);
        return response;
      } else return null;
    }
    return null;
  }
}
