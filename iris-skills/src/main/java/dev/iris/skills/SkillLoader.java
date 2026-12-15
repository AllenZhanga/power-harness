package dev.iris.skills;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.iris.api.*;
import java.util.*;

/** Declarative imported skill bundles. Script execution is deliberately not enabled. */
public final class SkillLoader {
  public void validate(JsonNode document) {
    Json.required(document, "name");
    Json.required(document, "description");
    if (!document.path("instructions").isTextual()
        || document.path("instructions").asText().isBlank())
      throw new Failure(422, "INVALID_SKILL", "Skill instructions 必填");
    if (document.path("instructions").asText().length() > 40000)
      throw new Failure(422, "INVALID_SKILL", "Skill 指令过长");
    if (document.has("scripts"))
      throw new Failure(422, "UNSUPPORTED_SKILL_SCRIPT", "当前版本不执行 Skill 脚本");
    for (String field : List.of("when_to_use", "avoid_when"))
      if (document.has(field)
          && (!document.path(field).isTextual() || document.path(field).asText().length() > 500))
        throw new Failure(422, "INVALID_SKILL", field + " 需为 500 字以内的文本");
    if (document.has("required_tools") && !document.path("required_tools").isArray())
      throw new Failure(422, "INVALID_SKILL", "tools 需为工具引用列表");
    var keys = new HashSet<String>();
    for (var tool : document.path("required_tools"))
      if (!tool.isTextual()
          || !tool.asText().matches("[^@\\s]+(@[^@\\s]+)?")
          || !keys.add(tool.asText().split("@", 2)[0]))
        throw new Failure(422, "INVALID_SKILL", "工具引用无效或重复");
    if (document.has("tests")
        && (!document.path("tests").isObject() || document.path("tests").size() > 50))
      throw new Failure(422, "INVALID_SKILL", "tests/cases.json 应为最多 50 个具名用例的对象");
    if (document.has("resources") && !document.path("resources").isObject())
      throw new Failure(422, "INVALID_SKILL", "resources 应为对象");
    document
        .path("resources")
        .fields()
        .forEachRemaining(
            e -> {
              safePath(e.getKey());
              if (!e.getValue().isTextual()) throw new Failure(422, "INVALID_SKILL", "资料必须是文本");
            });
  }

  public String resource(JsonNode skill, String path) {
    safePath(path);
    JsonNode n = skill.path("resources").get(path);
    if (n == null || !n.isTextual())
      throw new Failure(404, "SKILL_RESOURCE_NOT_FOUND", "Skill 资源不存在");
    return n.asText();
  }

  public ObjectNode page(JsonNode skill, JsonNode args) {
    String text = resource(skill, Json.required(args, "path"));
    int offset = args.path("offset").asInt(0), limit = args.path("limit").asInt(4000);
    int total = text.codePointCount(0, text.length());
    if (offset < 0 || offset > total || limit < 1 || limit > 4000)
      throw new Failure(422, "INVALID_SKILL_RANGE", "资料分页范围无效");
    int end = Math.min(total, offset + limit);
    var page =
        Json.obj(
            "content",
            text.substring(text.offsetByCodePoints(0, offset), text.offsetByCodePoints(0, end)));
    if (end < total) page.put("next_offset", end);
    return page;
  }

  private static void safePath(String path) {
    if (path.isBlank()
        || path.startsWith("/")
        || path.startsWith("tests/")
        || path.startsWith("scripts/")
        || path.contains("..")
        || path.contains("\\")
        || path.contains(":")) throw new Failure(422, "INVALID_SKILL_PATH", "Skill 资源必须使用包内相对路径");
  }
}
