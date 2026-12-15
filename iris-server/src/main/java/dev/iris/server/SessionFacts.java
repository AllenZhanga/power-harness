package dev.iris.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import dev.iris.api.*;
import java.time.Instant;
import java.util.*;

/** Durable per-session facts. Expiry affects the current view, not the audit trail. */
final class SessionFacts {
  static ObjectNode schema(ArrayNode subjects, boolean advanced) {
    var fields =
        Json.obj(
            "subject", Json.obj("type", "string", "enum", subjects),
            "key", Json.obj("type", "string", "pattern", "^[A-Za-z0-9_.-]{1,64}$"),
            "value", Json.obj());
    if (advanced) {
      for (String key : List.of("source_message_id", "source_call_id", "source_path"))
        fields.set(key, Json.obj("type", "string"));
      fields.set("ttl_seconds", Json.obj("type", "integer", "minimum", 1, "maximum", 31536000));
      fields.set("expected_version", Json.obj("type", "integer", "minimum", 0));
      fields.set("forget", Json.obj("type", "boolean"));
      fields.set(
          "depends_on",
          Json.obj(
              "type",
              "array",
              "maxItems",
              16,
              "uniqueItems",
              true,
              "items",
              Json.obj("type", "string", "maxLength", 64)));
    }
    var item =
        Json.obj(
            "type",
            "object",
            "additionalProperties",
            false,
            "required",
            List.of("subject", "key", "value"),
            "properties",
            fields);
    var updates = Json.obj("type", "array", "minItems", 1, "maxItems", 100, "items", item);
    return Json.obj(
        "type",
        "object",
        "additionalProperties",
        false,
        "required",
        List.of("updates"),
        "properties",
        Json.obj("updates", updates));
  }

  static ObjectNode visible(JsonNode stored, Instant now) {
    ObjectNode facts = stored.isObject() ? stored.deepCopy() : Json.obj();
    var subjects = facts.fields();
    while (subjects.hasNext()) {
      var subject = subjects.next().getValue();
      var entries = subject.fields();
      while (entries.hasNext()) {
        var fact = entries.next().getValue();
        if (fact.has("expires_at") && !Instant.parse(fact.path("expires_at").asText()).isAfter(now))
          entries.remove();
      }
      // Dependencies refer to immutable revisions, so expiration, correction and withdrawal
      // all invalidate the same transitive chain, including after a key is recreated.
      boolean removed;
      do {
        removed = false;
        var items = subject.elements();
        while (items.hasNext()) {
          var deps = items.next().path("dependencies").fields();
          while (deps.hasNext()) {
            var dep = deps.next();
            if (!subject.path(dep.getKey()).path("version").equals(dep.getValue())) {
              items.remove();
              removed = true;
              break;
            }
          }
        }
      } while (removed);
      if (subject.isEmpty()) subjects.remove();
    }
    return facts;
  }

  record Projection(ObjectNode facts, int selected, int omitted) {
    void apply(ObjectNode memory) {
      memory.set("facts", facts);
      if (omitted > 0) memory.put("omitted_facts", omitted);
      else memory.remove("omitted_facts");
    }
  }

  // Prefer the present speakers and any explicitly selected Skill fields. Never discard
  // authoritative state.
  static Projection project(JsonNode state, JsonNode config, JsonNode messages, int budget) {
    ObjectNode facts = visible(state.path("facts"), Instant.now());
    int total = 0;
    for (var group : facts) total += group.size();
    if (!RequestComposer.builtin(config, "read_memory")) return new Projection(facts, total, 0);
    Set<String> speakers = new HashSet<>();
    for (var m : messages) speakers.add(m.path("sender_id").asText());
    Map<String, Set<String>> pinned = new HashMap<>();
    for (var task : state.path("tasks")) {
      String subject = task.path("subject").asText();
      if (!speakers.contains(subject)
          || !Set.of("active", "needs_input", "paused").contains(task.path("status").asText()))
        continue;
      var keys = pinned.computeIfAbsent(subject, k -> new HashSet<>());
      for (var skill : config.path("skills"))
        if (task.has("skill") && task.path("skill").equals(skill.path("name")))
          skill.path("collection").fieldNames().forEachRemaining(keys::add);
    }
    record Entry(String subject, String key, JsonNode value, int priority) {}
    var entries = new ArrayList<Entry>();
    facts
        .fields()
        .forEachRemaining(
            group -> {
              String subject = group.getKey();
              int priority = speakers.contains(subject) ? 1 : subject.equals("case") ? 2 : 3;
              var keys = pinned.getOrDefault(subject, Set.of());
              group
                  .getValue()
                  .fields()
                  .forEachRemaining(
                      f ->
                          entries.add(
                              new Entry(
                                  subject,
                                  f.getKey(),
                                  f.getValue(),
                                  keys.contains(f.getKey()) ? 0 : priority)));
            });
    entries.sort(
        Comparator.comparingInt(Entry::priority)
            .thenComparing(
                (Entry e) -> e.value().path("recorded_at").asText(), Comparator.reverseOrder())
            .thenComparing(Entry::subject)
            .thenComparing(Entry::key));
    var selected = Json.obj();
    int count = 0;
    for (var e : entries) {
      if (count >= 40) break;
      var group = group(selected, e.subject());
      group.set(e.key(), e.value());
      if (selected.toString().length() > Math.min(12000, budget / 5)) {
        group.remove(e.key());
        if (group.isEmpty()) selected.remove(e.subject());
      } else count++;
    }
    return new Projection(selected, count, total - count);
  }

  static ObjectNode read(RunLease lease, JsonNode args) {
    var facts =
        visible(SessionState.state(lease).path("facts"), Instant.now())
            .path(args.path("subject").asText());
    String after = args.path("after").asText(""), prefix = args.path("prefix").asText("");
    int limit = Math.min(8000, lease.run().path("budget").path("max_input_chars").asInt() / 5);
    if (args.has("offset") && (!args.has("key") || !args.has("version")))
      throw new Failure(422, "INVALID_MEMORY_RANGE", "续读需提供 key 和 version");
    if (args.has("key")) {
      String key = Json.required(args, "key");
      if (!facts.has(key)) throw new Failure(404, "MEMORY_NOT_FOUND", "事实已不存在");
      var fact = facts.path(key);
      if (args.has("version") && args.path("version").asLong() != fact.path("version").asLong())
        throw new Failure(409, "MEMORY_CONFLICT", "事实版本已变化");
      String data = fact.toString();
      int offset = args.path("offset").asInt();
      int total = data.codePointCount(0, data.length());
      if (offset < 0 || offset >= total) throw new Failure(422, "INVALID_MEMORY_RANGE", "事实分页范围无效");
      int end = Math.min(total, offset + Math.max(1, limit / 3));
      var page =
          Json.obj(
              "key",
              key,
              "version",
              fact.path("version").asLong(),
              "json_fragment",
              data.substring(data.offsetByCodePoints(0, offset), data.offsetByCodePoints(0, end)));
      if (end < total) page.put("next_offset", end);
      return page;
    }
    var keys = new TreeSet<String>();
    facts
        .fieldNames()
        .forEachRemaining(
            k -> {
              if (k.startsWith(prefix) && k.compareTo(after) > 0) keys.add(k);
            });
    var items = Json.obj();
    String last = "";
    for (String key : keys) {
      items.set(key, facts.path(key));
      if (items.size() > 20 || items.toString().length() > limit) {
        items.remove(key);
        if (last.isEmpty())
          return Json.obj(
              "subject",
              args.path("subject"),
              "large_key",
              key,
              "version",
              facts.path(key).path("version"),
              "next_after",
              key,
              "hint",
              "使用 key 单独回读该事实");
        break;
      }
      last = key;
    }
    var result = Json.obj("subject", args.path("subject"), "facts", items);
    if (items.size() < keys.size()) result.put("next_after", last);
    return result;
  }

  static ObjectNode group(ObjectNode facts, String subject) {
    if (!facts.path(subject).isObject()) facts.set(subject, Json.obj());
    return (ObjectNode) facts.path(subject);
  }

  // A source is an exact value reference, not a claim that the entire message is reliable.
  static void verifySources(RunLease lease, JsonNode checkpoint, JsonNode updates) {
    for (var u : updates) {
      boolean message = u.has("source_message_id"), tool = u.has("source_call_id");
      if (tool != u.has("source_path")) throw invalidSource(u);
      if (!tool && !message) continue;
      if (message && tool
          || u.path("forget").asBoolean()
          || !SessionState.current(checkpoint, u.path("subject").asText())) throw invalidSource(u);
      var value = u.path("value");
      if (message) {
        boolean owned = false;
        for (var m : checkpoint.path("current_messages"))
          if (m.path("message_id").equals(u.path("source_message_id"))
              && m.path("sender_id").equals(u.path("subject"))) owned = true;
        if (!owned || !value.isTextual() || value.asText().isBlank()) throw invalidSource(u);
        var parts =
            lease
                .db()
                .one(
                    "SELECT parts_json FROM iris_message WHERE id=? AND run_id=?",
                    u.path("source_message_id").asText(),
                    lease.runId())
                .path("parts");
        boolean literal = parts.isTextual() && parts.asText().contains(value.asText());
        for (var part : parts)
          if (part.path("type").asText().equals("text")
              && part.path("text").asText().contains(value.asText())) literal = true;
        if (!literal)
          throw new Failure(
              422,
              "INVALID_MEMORY_SOURCE",
              "本批未写入。" + u.path("key").asText() + " 的值不在所引消息中。仅摘取连续原文，不重存历史值或拼接其他来源。");
      } else {
        String path = Json.required(u, "source_path");
        ToolContract.pointer(path);
        var action =
            lease
                .db()
                .optional(
                    "SELECT result_json FROM iris_action WHERE run_id=? AND provider_tool_call_id=?"
                        + " AND status='succeeded' AND effect='read'",
                    lease.runId(),
                    u.path("source_call_id").asText());
        if (action == null || !value.equals(action.path("result").at(path))) throw invalidSource(u);
      }
    }
  }

  private static Failure invalidSource(JsonNode update) {
    return new Failure(
        422,
        "INVALID_MEMORY_SOURCE",
        "本批未写入。无效的事实键或来源："
            + update.path("key").asText()
            + "。"
            + (update.has("source_message_id")
                ? "source_message_id、sender_id 或原文不匹配。"
                : "source_call_id、source_path 或查询值不匹配。"));
  }

  // A run resumed after approval may predate a correction or withdrawal by a later turn.
  static void checkNewerChanges(RunLease lease, JsonNode updates) {
    for (var event :
        lease
            .db()
            .rows(
                """
                SELECT e.payload_json FROM iris_run current_run
                JOIN iris_run later ON later.session_id=current_run.session_id AND later.run_seq>current_run.run_seq
                JOIN iris_session_event e ON e.run_id=later.id AND e.event_type='memory.updated'
                WHERE current_run.id=?
                """,
                lease.runId()))
      for (var change : event.at("/payload/changes"))
        for (var update : updates)
          if (change.path("subject").equals(update.path("subject"))
              && change.path("key").equals(update.path("key")))
            throw new Failure(409, "MEMORY_CONFLICT", "后续轮次已修改该记忆");
  }

  static ObjectNode apply(
      ObjectNode state, JsonNode updates, JsonNode checkpoint, String runId, Instant now) {
    var facts = visible(state.path("facts"), now);
    var changes = Json.arr();
    for (var update : updates) {
      String subject = update.path("subject").asText(), key = update.path("key").asText();
      var group = group(facts, subject);
      JsonNode prior = group.path(key);
      long version = prior.path("version").asLong(prior.isMissingNode() ? 0 : 1);
      if (update.has("expected_version") && version != update.path("expected_version").asLong())
        throw new Failure(409, "MEMORY_CONFLICT", "事实版本已变化");
      boolean forget = update.path("forget").asBoolean();
      if ((forget || update.has("ttl_seconds") || !prior.isMissingNode())
          && !subject.equals("case")
          && !SessionState.current(checkpoint, subject))
        throw new Failure(403, "INVALID_MEMORY_SUBJECT", "只能更正、撤回或设定本轮发言人的记忆期限");
      // Recreating a withdrawn/expired key must never revive its old version.
      long next = Math.max(version, state.path("fact_revision").asLong()) + 1;
      state.put("fact_revision", next);
      if (forget) {
        if (!update.path("value").isNull() || update.has("ttl_seconds"))
          throw new Failure(422, "INVALID_MEMORY_UPDATE", "撤回时 value 为 null 且不能设置期限");
        group.remove(key);
        if (group.isEmpty()) facts.remove(subject);
      } else {
        var fact =
            Json.obj(
                "value",
                update.path("value"),
                "source_run_id",
                runId,
                "source",
                "derived",
                "recorded_at",
                now.toString(),
                "version",
                next);
        if (update.has("source_message_id"))
          fact.put("source", "message").set("source_message_id", update.path("source_message_id"));
        if (update.has("source_call_id")) {
          fact.put("source", "tool").set("source_call_id", update.path("source_call_id"));
          fact.set("source_path", update.path("source_path"));
        }
        if (update.has("ttl_seconds"))
          fact.put("expires_at", now.plusSeconds(update.path("ttl_seconds").asLong()).toString());
        else if (prior.has("expires_at")) fact.set("expires_at", prior.path("expires_at"));
        if (update.has("depends_on")) {
          var versions = Json.obj();
          for (var dep : update.path("depends_on")) {
            String name = dep.asText();
            if (key.equals(name) || !group.path(name).has("version"))
              throw new Failure(422, "INVALID_MEMORY_UPDATE", "依赖须为已记录的其他事实：" + name);
            versions.set(name, group.path(name).path("version"));
          }
          fact.set("dependencies", versions);
        }
        group.set(key, fact);
      }
      var change =
          Json.obj(
              "key",
              key,
              "subject",
              subject,
              "operation",
              forget ? "forget" : "set",
              "version",
              next);
      if (prior.has("source_run_id")) change.set("previous_run_id", prior.path("source_run_id"));
      if (!forget) {
        change.set("source", group.path(key).path("source"));
        for (String field : List.of("source_message_id", "source_call_id", "source_path"))
          if (update.has(field)) change.set(field, update.path(field));
      }
      changes.add(change);
    }
    state.set("facts", visible(facts, now));
    return Json.obj("applied_count", updates.size(), "changes", changes);
  }
}
