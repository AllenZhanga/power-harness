package dev.iris.session;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import dev.iris.api.*;
import java.util.*;
import java.util.regex.*;

/** Explicit variable references select data; untrusted values never become system instructions. */
public final class PromptTemplates {
  public static final List<String> TOOLS =
      List.of(
          "respond",
          "write_memory",
          "write_memory_advanced",
          "read_memory",
          "update_task",
          "read_session_history",
          "read_run_result",
          "read_tool_result",
          "search_knowledge",
          "read_knowledge",
          "activate_skill",
          "read_skill_resource");
  public static final Set<String> VARIABLES =
      Set.of(
          "participants",
          "current_messages",
          "memory",
          "context",
          "tool_evidence",
          "prior_results",
          "budget",
          "model_parameters",
          "variables");
  private static final Pattern VARIABLE = Pattern.compile("\\{\\{([^{}]+)}}");

  private PromptTemplates() {}

  public static boolean references(JsonNode agent, String name) {
    for (String field : List.of("persona", "instructions", "reply_instructions")) {
      var matcher = VARIABLE.matcher(agent.path(field).asText(""));
      while (matcher.find()) if (matcher.group(1).equals(name)) return true;
    }
    return false;
  }

  private static void subset(JsonNode agent, String field, String binding) {
    if (!agent.has(field)) return;
    var selected = agent.path(field);
    var available = new HashSet<String>();
    for (var ref : agent.path(binding))
      if (ref.isTextual()) available.add(ref.asText().split("@", 2)[0]);
    if (!selected.isArray()) throw new Failure(422, "INVALID_AGENT_SETTING", field + " 需要数组");
    for (var item : selected)
      if (!item.isTextual() || !available.remove(item.asText()))
        throw new Failure(422, "INVALID_AGENT_SETTING", field + " 只能选择已绑定且不重复的 " + binding);
  }

  public static void validateAgent(JsonNode agent) {
    subset(agent, "prefetch_knowledge_bases", "knowledge_bases");
    subset(agent, "resident_skills", "skills");
    if (agent.has("advanced_memory")) {
      if (!agent.path("advanced_memory").isBoolean())
        throw new Failure(422, "INVALID_AGENT_SETTING", "advanced_memory 必须为布尔值");
      if (agent.path("advanced_memory").asBoolean()
          && !agent
              .path("builtin_tools")
              .valueStream()
              .anyMatch(t -> t.asText().equals("write_memory")))
        throw new Failure(422, "INVALID_AGENT_SETTING", "高级记忆参数需要先启用保存记忆");
    }
    for (String removed : List.of("scenario", "runtime_prompt", "harness"))
      if (agent.has(removed)) throw new Failure(422, "REMOVED_AGENT_SETTING", "已移除配置：" + removed);
    for (String field : List.of("persona", "instructions", "reply_instructions")) {
      if (!agent.has(field)) continue;
      if (!agent.path(field).isTextual() || agent.path(field).asText().length() > 40000)
        throw new Failure(422, "INVALID_PROMPT", field + " 必须为不超过40000字符的文本");
      var matcher = VARIABLE.matcher(agent.path(field).asText());
      while (matcher.find()) {
        String name = matcher.group(1);
        if (!VARIABLES.contains(name)
            && !(name.startsWith("variables.") && agent.path("variables").has(name.substring(10))))
          throw new Failure(422, "INVALID_PROMPT", "未知提示词变量：" + name);
      }
    }
    if (agent.has("variables") && !agent.path("variables").isObject())
      throw new Failure(422, "INVALID_PROMPT", "variables 必须为对象");
  }

  public static void validate(JsonNode configuration) {
    if (configuration.has("tool_descriptions")
        && !configuration.path("tool_descriptions").isObject())
      throw new Failure(422, "INVALID_PROMPT", "tool_descriptions 必须为对象");
    configuration
        .path("tool_descriptions")
        .fields()
        .forEachRemaining(
            e -> {
              if (!TOOLS.contains(e.getKey()) || !e.getValue().isTextual())
                throw new Failure(422, "INVALID_PROMPT", "未知内置工具或非文本说明：" + e.getKey());
              render(e.getValue().asText(), Map.of("skill_index", "[]"));
            });
  }

  public static void append(ArrayNode messages, String template, Map<String, JsonNode> values) {
    var matcher = VARIABLE.matcher(template);
    int end = 0;
    while (matcher.find()) {
      addSystem(messages, template.substring(end, matcher.start()));
      String name = matcher.group(1);
      JsonNode value = values.get(name);
      if (value == null) throw new Failure(422, "INVALID_PROMPT", "缺少提示词变量：" + name);
      messages.add(Json.obj("role", "user", "content", Json.obj(name, value).toString()));
      end = matcher.end();
    }
    addSystem(messages, template.substring(end));
  }

  private static void addSystem(ArrayNode messages, String text) {
    if (!text.isBlank()) messages.add(Json.obj("role", "system", "content", text));
  }

  public static String render(String template, Map<String, String> values) {
    var matcher = VARIABLE.matcher(template);
    var out = new StringBuilder();
    while (matcher.find()) {
      String value = values.get(matcher.group(1));
      if (value == null) throw new Failure(422, "INVALID_PROMPT", "未知提示词变量：" + matcher.group(1));
      matcher.appendReplacement(out, Matcher.quoteReplacement(value));
    }
    matcher.appendTail(out);
    return out.toString();
  }

  public static String tool(JsonNode configuration, String name, JsonNode index) {
    return render(
        configuration.path("tool_descriptions").path(name).asText(""),
        Map.of("skill_index", index.toString()));
  }
}
