package dev.iris.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import dev.iris.api.*;
import dev.iris.core.OutputContract;
import dev.iris.session.PromptTemplates;
import java.util.*;

/**
 * Shared by configuration preview and the actual provider request. No model calls or side effects.
 */
public final class RequestComposer {
  public static boolean builtin(JsonNode config, String name) {
    for (var tool : config.path("agent").path("builtin_tools"))
      if (tool.asText().equals(name)) return true;
    return name.equals("respond")
        && (OutputContract.requiresRespond(config.path("agent"))
            || config.path("agent").path("output_format").asText("text").equals("json"));
  }

  public static boolean enabled(JsonNode config, String capability) {
    JsonNode agent = config.path("agent");
    return switch (capability) {
      case "memory" ->
          builtin(config, "write_memory")
              || builtin(config, "read_memory")
              || PromptTemplates.references(agent, "memory");
      case "history" ->
          builtin(config, "read_session_history")
              || builtin(config, "read_run_result")
              || builtin(config, "read_tool_result")
              || PromptTemplates.references(agent, "tool_evidence")
              || PromptTemplates.references(agent, "prior_results");
      case "context" ->
          builtin(config, "update_task")
              || PromptTemplates.references(agent, "participants")
              || PromptTemplates.references(agent, "current_messages")
              || PromptTemplates.references(agent, "context");
      default -> false;
    };
  }

  static String instruction(JsonNode config, String key) {
    return config.path("workspace").path("runtime_instructions").path(key).asText("");
  }

  static boolean resident(JsonNode agent, JsonNode skill) {
    for (var key : agent.path("resident_skills"))
      if (key.asText().equals(skill.path("_config_key").asText())) return true;
    return false;
  }

  static ObjectNode activation(JsonNode skill) {
    ArrayNode resources = Json.arr();
    skill.path("resources").fieldNames().forEachRemaining(resources::add);
    var activation = Json.obj("instructions", skill.path("instructions"), "resources", resources);
    if (skill.has("collection")) activation.set("collection", skill.path("collection"));
    return activation;
  }

  public ArrayNode prefix(JsonNode config, JsonNode context, JsonNode budget) {
    JsonNode agent = config.path("agent");
    Map<String, JsonNode> values = new HashMap<>();
    for (String name : PromptTemplates.VARIABLES)
      values.put(name, context.path(name).isMissingNode() ? Json.obj() : context.path(name));
    values.put(
        "context",
        Json.obj(
            "current", context.path("supplemental"), "prior", context.path("prior_supplemental")));
    values.put("budget", budget);
    values.put("model_parameters", parameters(config, budget));
    JsonNode variables = agent.path("variables").isObject() ? agent.path("variables") : Json.obj();
    values.put("variables", variables);
    variables.fields().forEachRemaining(e -> values.put("variables." + e.getKey(), e.getValue()));
    ArrayNode messages = Json.arr();
    for (String field : List.of("persona", "reply_instructions", "instructions"))
      PromptTemplates.append(messages, agent.path(field).asText(""), values);
    for (var skill : config.path("skills")) {
      if (resident(agent, skill))
        messages.add(
            Json.obj(
                "role",
                "user",
                "content",
                Json.obj(
                        "resident_skill",
                        activation(skill).put("name", skill.path("name").asText()))
                    .toString()));
    }
    if (builtin(config, "read_tool_result")
        && !PromptTemplates.references(agent, "tool_evidence")) {
      JsonNode index = context.path("tool_evidence");
      if (!ReplyGuardrail.requiresEvidence(config)) {
        // Only project references, never implicit output.
        var refs = Json.arr();
        for (var entry : index.path("entries")) {
          refs.add(
              Json.obj(
                  "action_id",
                  entry.path("action_id"),
                  "tool",
                  entry.path("tool_key"),
                  "status",
                  entry.path("status"),
                  "run_seq",
                  entry.path("run_seq")));
        }
        index = Json.obj("entries", refs, "omitted", index.path("omitted"));
      }
      if (!index.path("entries").isEmpty() || ReplyGuardrail.requiresEvidence(config))
        messages.add(
            Json.obj("role", "user", "content", Json.obj("tool_evidence", index).toString()));
    }
    if (builtin(config, "update_task")
        || builtin(config, "read_memory") && !PromptTemplates.references(agent, "memory")) {
      var summary = Json.obj();
      if (builtin(config, "update_task"))
        summary.set("tasks", context.path("tasks").isObject() ? context.path("tasks") : Json.obj());
      if (!PromptTemplates.references(agent, "current_messages"))
        summary.set("current_messages", context.path("current_messages"));
      if (builtin(config, "read_memory") && !PromptTemplates.references(agent, "memory")) {
        summary.set("facts", context.at("/memory/facts"));
        if (context.at("/memory/omitted_facts").asInt() > 0)
          summary.set("omitted_facts", context.at("/memory/omitted_facts"));
      }
      messages.add(Json.obj("role", "user", "content", summary.toString()));
    }
    if (agent.path("output_format").asText("text").equals("json")
        && !config.path("workspace").path("json_output_instructions").asText("").isBlank())
      messages.add(
          Json.obj(
              "role",
              "system",
              "content",
              config.path("workspace").path("json_output_instructions")));
    return messages;
  }

  // Candidate data never takes the place of actual history, current inputs or tool results.
  static void addCandidates(
      ArrayNode messages,
      int position,
      JsonNode prepared,
      String instruction,
      int limit,
      ObjectNode metrics) {
    if (!prepared.has("status")) return;
    var data = Json.obj("status", prepared.path("status"), "query", prepared.path("query"));
    if (prepared.has("error")) data.set("error", prepared.path("error"));
    var matches = data.withArray("matches");
    int available = limit - messages.toString().length() - 1;
    var guidance = Json.obj("role", "system", "content", instruction);
    boolean guide = !instruction.isBlank() && !prepared.path("matches").isEmpty();
    if (guide) available -= guidance.toString().length() + 1;
    var message = Json.obj("role", "user");
    for (var part : prepared.path("matches")) {
      var excerpt = matches.addObject();
      for (String key :
          List.of(
              "chunk_id",
              "knowledge_id",
              "knowledge_name",
              "revision_id",
              "title",
              "location",
              "content")) if (part.has(key)) excerpt.set(key, part.get(key));
      message.put("content", Json.obj("knowledge_prefetch", data).toString());
      if (message.toString().length() > available) {
        matches.remove(matches.size() - 1);
        break;
      }
    }
    message.put("content", Json.obj("knowledge_prefetch", data).toString());
    if (message.toString().length() <= available
        && (!matches.isEmpty() || prepared.path("matches").isEmpty())) {
      messages.insert(position, message);
      if (guide) messages.insert(position, guidance);
    }
    metrics.set(
        "prefetch",
        Json.obj(
            "status",
            prepared.path("status"),
            "action_id",
            prepared.path("action_id"),
            "returned",
            prepared.path("matches").size(),
            "included",
            matches.size()));
  }

  public ArrayNode tools(JsonNode config, ArrayNode subjects) {
    ArrayNode tools = Json.arr();
    if (builtin(config, "respond"))
      tools.add(
          tool(
              "respond",
              description(config, "respond", Json.arr()),
              Json.obj(
                  "type",
                  "object",
                  "properties",
                  Json.obj(
                      "status",
                      Json.obj(
                          "type",
                          "string",
                          "enum",
                          new String[] {"completed", "needs_input", "handoff"}),
                      "reply",
                      Json.obj(
                          "type",
                          new String[] {"string", "array"},
                          "minItems",
                          1,
                          "maxItems",
                          100,
                          "items",
                          Json.obj(
                              "type",
                              "object",
                              "required",
                              new String[] {"type"},
                              "properties",
                              Json.obj(
                                  "type",
                                      Json.obj(
                                          "type",
                                          "string",
                                          "enum",
                                          new String[] {"text", "image", "audio"}),
                                  "text", Json.obj("type", "string"),
                                  "resource_ref", Json.obj("type", "string")))),
                      "result",
                      config.hasNonNull("output_schema")
                          ? config.path("output_schema")
                          : Json.obj("type", new String[] {"object", "array"}),
                      "handoff",
                      Json.obj("type", "object")),
                  "additionalProperties",
                  false)));
    if (!tools.isEmpty()) {
      var parameters = (ObjectNode) tools.get(0).at("/function/parameters");
      var fields = parameters.withObject("properties");
      if (!config.path("agent").path("output_format").asText("text").equals("json"))
        fields.remove("result");
      if (OutputContract.requiresRespond(config.path("agent"))) {
        parameters.withArray("required").add("status").add("reply");
        fields.set("reply", Json.obj("type", "string", "minLength", 1));
        fields.withObject("handoff").put("minProperties", 1);
      }
    }
    if (builtin(config, "write_memory")) {
      boolean advanced = config.at("/agent/advanced_memory").asBoolean();
      String text = description(config, "write_memory", Json.arr());
      if (advanced)
        text = (text + "\n" + description(config, "write_memory_advanced", Json.arr())).strip();
      tools.add(tool("write_memory", text, SessionFacts.schema(subjects, advanced)));
    }
    if (builtin(config, "update_task"))
      tools.add(
          tool(
              "update_task",
              description(config, "update_task", Json.arr()),
              SessionTasks.schema(subjects)));
    if (builtin(config, "read_memory"))
      tools.add(
          tool(
              "read_memory",
              description(config, "read_memory", Json.arr()),
              Json.obj(
                  "type",
                  "object",
                  "additionalProperties",
                  false,
                  "required",
                  List.of("subject"),
                  "properties",
                  Json.obj(
                      "subject",
                      Json.obj("type", "string", "enum", subjects),
                      "key",
                      Json.obj("type", "string", "maxLength", 64),
                      "offset",
                      Json.obj("type", "integer", "minimum", 0, "maximum", 2147483647),
                      "version",
                      Json.obj("type", "integer", "minimum", 0),
                      "prefix",
                      Json.obj("type", "string", "maxLength", 64),
                      "after",
                      Json.obj("type", "string", "maxLength", 64)))));
    for (var t : config.path("tools"))
      tools.add(tool(t.path("name").asText(), ToolContract.description(t), t.path("input_schema")));
    if (builtin(config, "read_session_history"))
      tools.add(
          tool(
              "read_session_history",
              description(config, "read_session_history", Json.arr()),
              Json.obj(
                  "type",
                  "object",
                  "properties",
                  Json.obj(
                      "message_ids",
                      Json.obj(
                          "type",
                          "array",
                          "minItems",
                          1,
                          "maxItems",
                          5,
                          "items",
                          Json.obj("type", "string"))),
                  "required",
                  new String[] {"message_ids"})));
    if (builtin(config, "read_run_result"))
      tools.add(
          tool(
              "read_run_result",
              description(config, "read_run_result", Json.arr()),
              Json.obj(
                  "type",
                  "object",
                  "properties",
                  Json.obj(
                      "run_id", Json.obj("type", "string"), "path", Json.obj("type", "string")),
                  "required",
                  new String[] {"run_id"})));
    if (builtin(config, "read_tool_result"))
      tools.add(
          tool(
              "read_tool_result",
              description(config, "read_tool_result", Json.arr()),
              Json.obj(
                  "type",
                  "object",
                  "additionalProperties",
                  false,
                  "properties",
                  Json.obj(
                      "action_id", Json.obj("type", "string"), "path", Json.obj("type", "string")),
                  "required",
                  new String[] {"action_id"})));
    if (!config.path("skills").isEmpty()) {
      ArrayNode skillIndex = Json.arr();
      for (var s : config.path("skills")) {
        var item = Json.obj("name", s.path("name"), "description", s.path("description"));
        for (String key : List.of("when_to_use", "avoid_when"))
          if (s.has(key)) item.set(key, s.path(key));
        if (resident(config.path("agent"), s)) item.put("resident", true);
        skillIndex.add(item);
      }
      tools.add(
          tool(
              "activate_skill",
              description(config, "activate_skill", skillIndex),
              Json.obj(
                  "type",
                  "object",
                  "properties",
                  Json.obj("name", Json.obj("type", "string")),
                  "additionalProperties",
                  false,
                  "required",
                  new String[] {"name"})));
      tools.add(
          tool(
              "read_skill_resource",
              description(config, "read_skill_resource", skillIndex),
              Json.obj(
                  "type",
                  "object",
                  "properties",
                  Json.obj(
                      "name",
                      Json.obj("type", "string"),
                      "path",
                      Json.obj("type", "string"),
                      "offset",
                      Json.obj("type", "integer", "minimum", 0, "maximum", 2147483647),
                      "limit",
                      Json.obj("type", "integer", "minimum", 1, "maximum", 4000)),
                  "additionalProperties",
                  false,
                  "required",
                  new String[] {"name", "path"})));
    }
    return tools;
  }

  private ObjectNode tool(String name, String description, JsonNode schema) {
    ObjectNode function = Json.obj("name", name, "parameters", schema);
    if (!description.isBlank()) function.put("description", description);
    return Json.obj("type", "function", "function", function);
  }

  private String description(JsonNode config, String name, JsonNode index) {
    if (name.equals("respond") && OutputContract.requiresRespond(config.path("agent")))
      return instruction(config, "respond");
    String text = PromptTemplates.tool(config.path("workspace"), name, index);
    if (name.equals("activate_skill") && !text.contains(index.toString()))
      return text + " " + index;
    return text;
  }

  private ObjectNode parameters(JsonNode config, JsonNode budget) {
    ObjectNode values =
        dev.iris.modeladapters.ModelClients.parameters(
            config.path("model"), budget.path("max_output_tokens_per_call").asInt());
    values.put("timeout_seconds", config.path("model").path("timeout_seconds").asInt(45));
    return values;
  }

  public ObjectNode explain(JsonNode config, ArrayNode messages, ArrayNode tools, JsonNode budget) {
    ObjectNode parameters = parameters(config, budget);
    return Json.obj(
        "messages",
        messages,
        "tools",
        tools,
        "parameters",
        parameters,
        "budget",
        budget,
        "budget_sources",
        config.path("effective").path("sources"),
        "budget_limits",
        config.path("effective").path("limits"),
        "sources",
        Json.obj(
            "resident_skills",
            config.at("/agent/resident_skills"),
            "prefetch_knowledge_bases",
            config.at("/agent/prefetch_knowledge_bases"),
            "agent_version",
            config.path("agent").path("_version_id"),
            "model_version",
            config.path("model").path("_version_id"),
            "model_selection",
            config.path("agent").hasNonNull("model") ? "agent.model" : "workspace.default_model",
            "output_format",
            config.path("agent").path("output_format").asText("text"),
            "workspace_version",
            config.path("workspace").path("_version_id"),
            "variables",
            config.path("agent").path("variables")));
  }

  public ObjectNode preview(JsonNode config, String input, JsonNode supplemental) {
    JsonNode budget = config.path("effective").path("budget");
    ObjectNode context =
        Json.obj(
            "supplemental",
            supplemental,
            "participants",
            Json.arr().add(Json.obj("sender_id", "preview-user")),
            "current_messages",
            Json.arr(),
            "allowed_memory_subjects",
            Json.arr().add("case").add("preview-user"));
    if (enabled(config, "memory")) context.set("memory", Json.obj("facts", Json.obj()));
    if (enabled(config, "history"))
      context.set("tool_evidence", ToolEvidence.emptyIndex(budget.path("max_input_chars").asInt()));
    ArrayNode messages = prefix(config, context, budget);
    messages.add(
        new dev.iris.session.ContextAssembler()
            .userMessage(
                Json.obj("sender_id", "preview-user", "content", input),
                enabled(config, "context") || enabled(config, "memory")));
    return explain(
        config, messages, tools(config, Json.arr().add("case").add("preview-user")), budget);
  }
}
