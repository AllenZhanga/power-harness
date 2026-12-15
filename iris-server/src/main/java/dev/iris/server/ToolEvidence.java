package dev.iris.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import dev.iris.api.*;
import dev.iris.storagejdbc.Database;

/**
 * A bounded index and read-only access to original tool records in this session's input horizon.
 */
public final class ToolEvidence {
  private static final int MAX_ENTRIES = 20;
  private static final int EXCERPT_CHARS = 512;
  private final Database db;

  public ToolEvidence(Database db) {
    this.db = db;
  }

  public static ObjectNode emptyIndex(int maxInputChars) {
    return Json.obj(
        "entries",
        Json.arr(),
        "total",
        0,
        "omitted",
        0,
        "selection",
        Json.obj(
            "order",
            "newest_first",
            "max_entries",
            MAX_ENTRIES,
            "max_index_chars",
            Math.min(16000, maxInputChars / 5),
            "max_excerpt_chars",
            EXCERPT_CHARS));
  }

  public ObjectNode index(String sessionId, long beforeRunSeq, int maxInputChars) {
    return index(sessionId, beforeRunSeq, maxInputChars, false);
  }

  ObjectNode index(String sessionId, long beforeRunSeq, int maxInputChars, boolean referencesOnly) {
    ObjectNode index = emptyIndex(maxInputChars);
    long total =
        db.count(
            "SELECT COUNT(*) FROM iris_action a JOIN iris_run r ON r.id=a.run_id AND"
                + " r.session_id=a.session_id WHERE a.session_id=? AND r.run_seq<? AND a.status IN"
                + " ('succeeded','failed','unknown')",
            sessionId,
            beforeRunSeq);
    index.put("total", total);
    ArrayNode entries = (ArrayNode) index.path("entries");
    int maxChars = index.path("selection").path("max_index_chars").asInt();
    for (var row :
        db.rows(
            "SELECT a.*,r.run_seq,r.input_message_ids_json FROM iris_action a JOIN iris_run r ON"
                + " r.id=a.run_id AND r.session_id=a.session_id WHERE a.session_id=? AND"
                + " r.run_seq<? AND a.status IN ('succeeded','failed','unknown') ORDER BY r.run_seq"
                + " DESC,a.created_at DESC,a.id DESC LIMIT "
                + MAX_ENTRIES,
            sessionId,
            beforeRunSeq)) {
      ObjectNode entry = source(row);
      entry.set("input_message_ids", row.path("input_message_ids"));
      if (!referencesOnly) {
        entry.set("arguments", excerpt(row.path("arguments")));
        entry.set("result", excerpt(row.path("result")));
        if (!row.path("error").isMissingNode() && !row.path("error").isNull())
          entry.set("error", excerpt(row.path("error")));
      }
      entry.set("read_ref", Json.obj("action_id", row.path("id"), "path", "/result"));
      entries.add(entry);
      index.put("omitted", Math.max(0, total - entries.size()));
      if (index.toString().length() > maxChars) {
        entries.remove(entries.size() - 1);
        break;
      }
    }
    index.put("omitted", Math.max(0, total - entries.size()));
    // Updating omitted can add a digit after removing an overflowing entry.
    while (index.toString().length() > maxChars && !entries.isEmpty()) {
      entries.remove(entries.size() - 1);
      index.put("omitted", Math.max(0, total - entries.size()));
    }
    return index;
  }

  public ObjectNode read(
      String sessionId, long throughRunSeq, JsonNode arguments, int maxInputChars) {
    var row =
        db.optional(
            "SELECT a.*,r.run_seq,r.input_message_ids_json FROM iris_action a JOIN iris_run r ON"
                + " r.id=a.run_id AND r.session_id=a.session_id WHERE a.id=? AND a.session_id=? AND"
                + " r.run_seq<=? AND a.status IN ('succeeded','failed','unknown')",
            Json.required(arguments, "action_id"),
            sessionId,
            throughRunSeq);
    if (row == null) throw new Failure(404, "TOOL_EVIDENCE_NOT_FOUND", "工具记录不在当前会话可读取范围");
    ObjectNode record =
        Json.obj(
            "arguments",
            row.path("arguments"),
            "result",
            row.path("result"),
            "error",
            row.path("error"));
    String path = arguments.path("path").asText("");
    JsonNode value;
    try {
      value = path.isEmpty() ? record : record.at(path);
    } catch (IllegalArgumentException malformed) {
      throw new Failure(400, "INVALID_EVIDENCE_PATH", "path 使用 JSON Pointer");
    }
    if (value.isMissingNode()) throw new Failure(404, "TOOL_EVIDENCE_PATH_NOT_FOUND", "工具记录中没有该字段");
    ObjectNode output =
        Json.obj(
            "source",
            source(row),
            "input_message_ids",
            row.path("input_message_ids"),
            "path",
            path,
            "data",
            value);
    if (output.toString().length() > Math.min(16000, maxInputChars / 3))
      throw new Failure(422, "TOOL_EVIDENCE_READ_LIMIT", "工具记录过大，请用 path 读取更小的字段");
    return output;
  }

  private static ObjectNode source(JsonNode row) {
    return Json.obj(
        "action_id",
        row.path("id"),
        "source_run_id",
        row.path("run_id"),
        "run_seq",
        row.path("run_seq"),
        "tool_key",
        row.path("tool_id"),
        "tool_version_id",
        row.path("tool_version_id"),
        "action_version",
        row.path("version"),
        "status",
        row.path("status"),
        "effect",
        row.path("effect"),
        "execution_mode",
        row.path("execution_mode"),
        "recorded_at",
        row.path("updated_at"));
  }

  private static ObjectNode excerpt(JsonNode value) {
    String original = Json.stringify(value), text = original;
    if (text.length() > EXCERPT_CHARS) {
      int end = EXCERPT_CHARS;
      if (Character.isHighSurrogate(text.charAt(end - 1))) end--;
      text = text.substring(0, end);
    }
    return Json.obj(
        "excerpt",
        text,
        "truncated",
        text.length() < original.length(),
        "chars",
        original.length(),
        "sha256",
        Json.sha256(Json.canonical(value)));
  }
}
