package dev.iris.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import dev.iris.api.*;
import java.util.*;

/** Declarative information needs, not a workflow. The model chooses the task and next action. */
final class TaskGuidance {
  static void validate(JsonNode skill) {
    var fields = skill.path("collection");
    if (fields.isMissingNode()) return;
    if (!fields.isObject() || fields.size() > 40) throw invalid();
    fields
        .fields()
        .forEachRemaining(
            e -> {
              var item = e.getValue();
              if (!e.getKey().matches("[A-Za-z0-9_.-]{1,64}")
                  || !item.isObject()
                  || !item.path("source").isTextual()
                  || item.path("source").asText().isBlank()
                  || item.has("required") && !item.path("required").isBoolean()
                  || item.has("when")
                      && (!item.path("when").isObject() || item.path("when").isEmpty()))
                throw invalid();
            });
  }

  private static Failure invalid() {
    return new Failure(
        422, "INVALID_COLLECTION", "collection 每项需要事实键、source 和可选的 required、when 对象");
  }

  static ObjectNode collect(JsonNode fields, JsonNode facts) {
    var known = Json.obj();
    var missing = Json.obj();
    facts.fields().forEachRemaining(e -> known.set(e.getKey(), e.getValue().path("value")));
    fields
        .fields()
        .forEachRemaining(
            e -> {
              var field = e.getValue();
              if (!known.hasNonNull(e.getKey())
                  && field.path("required").asBoolean(true)
                  && (!field.has("when") || Json.subset(field.path("when"), known)))
                missing.set(e.getKey(), field.path("source"));
            });
    return Json.obj("known", known, "needed", missing);
  }

  static void enrich(JsonNode config, JsonNode state, ObjectNode task) {
    if (!task.has("skill")) return;
    for (var skill : config.path("skills"))
      if (task.path("skill").equals(skill.path("name"))) {
        if (!RequestComposer.enabled(config, "memory")) return;
        var facts =
            SessionFacts.visible(state.path("facts"), java.time.Instant.now())
                .path(task.path("subject").asText());
        var plan = collect(skill.path("collection"), facts);
        task.set("needed", plan.path("needed"));
        var known = Json.obj();
        skill
            .path("collection")
            .fieldNames()
            .forEachRemaining(
                k -> {
                  if (plan.path("known").has(k)) known.set(k, plan.path("known").path(k));
                });
        task.set("known", known);
        return;
      }
    throw new Failure(422, "INVALID_TASK", "任务只能关联已启用的 Skill 名称");
  }
}
