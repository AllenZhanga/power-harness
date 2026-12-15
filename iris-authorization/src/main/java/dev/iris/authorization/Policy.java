package dev.iris.authorization;

import com.fasterxml.jackson.databind.JsonNode;
import dev.iris.identity.*;
import java.util.*;

public final class Policy {
  private Policy() {}

  public static final Map<String, Set<String>> ROLES =
      Map.of(
          "tenant_admin", Set.of("*"),
          "developer",
              Set.of(
                  "config.read",
                  "config.write",
                  "agent.execute",
                  "tool.execute",
                  "knowledge.read",
                  "media.manage"),
          "knowledge_manager",
              Set.of("knowledge.manage", "knowledge.read", "config.read", "app.read"),
          "operator", Set.of("history.read", "overview.read", "config.read"),
          "auditor", Set.of("audit.read", "overview.read"),
          "member", Set.of("agent.execute", "knowledge.read"));
  public static final Set<String> PERMISSIONS =
      Set.of(
          "overview.read",
          "history.read",
          "history.manage",
          "config.read",
          "config.write",
          "config.publish",
          "app.read",
          "app.manage",
          "knowledge.manage",
          "knowledge.read",
          "agent.execute",
          "tool.execute",
          "media.manage",
          "test.manage",
          "audit.read");

  public static boolean valid(String grant) {
    var parts = grant.split(":", 2);
    return PERMISSIONS.contains(parts[0])
        && (parts.length == 1
            || Set.of("agent.execute", "tool.execute", "knowledge.read").contains(parts[0])
                && parts[1].matches("[a-zA-Z0-9_.-]{1,128}"));
  }

  public static void checkAgent(Identity user, String agent, JsonNode snapshot) {
    user.require("agent.execute", agent);
    for (var tool : snapshot.path("tools")) checkTool(user, tool);
  }

  public static boolean knowledgeTool(JsonNode tool) {
    return tool.path("_version_id").asText().startsWith("kt_")
        && Set.of("read_knowledge", "search_knowledge").contains(tool.path("name").asText());
  }

  public static void checkTool(Identity user, JsonNode tool) {
    var name = tool.path("name").asText();
    if (knowledgeTool(tool)) {
      for (var id : tool.path("parameters").path("knowledge_ids"))
        user.require("knowledge.read", id.asText());
    } else user.require("tool.execute", tool.path("_config_key").asText(name));
  }
}
