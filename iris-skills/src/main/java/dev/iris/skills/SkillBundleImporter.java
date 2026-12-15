package dev.iris.skills;

import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.iris.api.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.*;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/** Parse a standard Agent Skills ZIP in memory; never extract or execute package files. */
public final class SkillBundleImporter {
  public record Bundle(String name, String version, ObjectNode document) {}

  public Bundle read(byte[] bytes) {
    Map<String, String> entries = new LinkedHashMap<>();
    int total = 0;
    try (ZipInputStream zip =
        new ZipInputStream(new ByteArrayInputStream(bytes), StandardCharsets.UTF_8)) {
      ZipEntry entry;
      while ((entry = zip.getNextEntry()) != null) {
        if (entry.isDirectory()) continue;
        String name = entry.getName();
        if (name.startsWith("/")
            || name.contains("..")
            || name.contains("\\")
            || name.contains(":")) throw new Failure(422, "INVALID_SKILL_PATH", "包内资源路径无效");
        if (entries.size() >= 128)
          throw new Failure(422, "SKILL_BUNDLE_LIMIT", "Skill 包最多包含 128 个文件");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = zip.read(buf)) != -1) {
          total += n;
          if (total > 2 * 1024 * 1024 || out.size() + n > 256 * 1024)
            throw new Failure(422, "SKILL_BUNDLE_LIMIT", "Skill 解压后总大小上限 2MB，单文件上限 256KB");
          out.write(buf, 0, n);
        }
        String value =
            StandardCharsets.UTF_8
                .newDecoder()
                .decode(java.nio.ByteBuffer.wrap(out.toByteArray()))
                .toString();
        if (entries.put(name, value) != null)
          throw new Failure(422, "DUPLICATE_SKILL_RESOURCE", "Skill 包中存在重复文件");
      }
    } catch (Failure e) {
      throw e;
    } catch (Exception e) {
      throw new Failure(422, "INVALID_SKILL_BUNDLE", "需要有效的 UTF-8 Agent Skills ZIP 包");
    }
    String skillPath =
        entries.keySet().stream()
            .filter(s -> s.equals("SKILL.md") || s.endsWith("/SKILL.md"))
            .findFirst()
            .orElseThrow(() -> new Failure(422, "SKILL_MD_REQUIRED", "Skill 包缺少 SKILL.md"));
    long count =
        entries.keySet().stream()
            .filter(s -> s.equals("SKILL.md") || s.endsWith("/SKILL.md"))
            .count();
    if (count != 1) throw new Failure(422, "AMBIGUOUS_SKILL_BUNDLE", "一次只导入一个 Skill");
    String base = skillPath.substring(0, skillPath.length() - "SKILL.md".length());
    String skill = entries.get(skillPath).replace("\r\n", "\n");
    if (!skill.startsWith("---\n"))
      throw new Failure(
          422, "SKILL_FRONTMATTER_REQUIRED", "SKILL.md 需要 name 与 description 的 YAML 元数据");
    int end = skill.indexOf("\n---", 4);
    if (end < 0) throw new Failure(422, "INVALID_SKILL_FRONTMATTER", "SKILL.md 元数据未闭合");
    Map<String, Object> header = yaml(skill.substring(4, end));
    String name = Objects.toString(header.get("name"), ""),
        description = Objects.toString(header.get("description"), "");
    if (!name.matches("[a-z0-9]+(?:-[a-z0-9]+)*") || name.length() > 64)
      throw new Failure(422, "INVALID_SKILL_NAME", "Skill name 使用小写英文、数字与连字符，最长 64 字符");
    String version = "1.0.0";
    if (header.get("metadata") instanceof Map<?, ?> metadata)
      version = Objects.toString(metadata.get("version"), version);
    ObjectNode resources = Json.obj();
    for (var item : entries.entrySet()) {
      if (!item.getKey().startsWith(base))
        throw new Failure(422, "INVALID_SKILL_PATH", "所有资源必须位于同一个 Skill 包目录");
      String relative = item.getKey().substring(base.length());
      if (relative.startsWith("scripts/"))
        throw new Failure(422, "UNSUPPORTED_SKILL_SCRIPT", "当前版本不执行脚本，请使用已注册 Java/HTTP 工具");
      if (relative.startsWith("references/")
          || relative.startsWith("assets/")
          || relative.startsWith("examples/")) resources.put(relative, item.getValue());
    }
    ObjectNode document =
        Json.obj(
            "name",
            name,
            "description",
            description,
            "instructions",
            skill.substring(end + 4).strip(),
            "resources",
            resources,
            "metadata",
            Json.obj("version", version),
            "source_format",
            "agent-skills");
    if (entries.containsKey(base + "iris.yaml")) {
      Map<String, Object> iris = yaml(entries.get(base + "iris.yaml"));
      for (String key : List.of("tools", "when_to_use", "avoid_when", "collection"))
        if (iris.containsKey(key))
          document.set(
              key.equals("tools") ? "required_tools" : key, Json.MAPPER.valueToTree(iris.get(key)));
    }
    if (entries.containsKey(base + "tests/cases.json")) {
      try {
        document.set(
            "tests",
            Json.MAPPER
                .reader()
                .with(
                    com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                    com.fasterxml.jackson.databind.DeserializationFeature
                        .FAIL_ON_READING_DUP_TREE_KEY)
                .readTree(entries.get(base + "tests/cases.json")));
      } catch (IOException e) {
        throw new Failure(422, "INVALID_SKILL_CASE", "tests/cases.json 无效或有重复字段");
      }
    }
    new SkillLoader().validate(document);
    return new Bundle(name, version, document);
  }

  private Map<String, Object> yaml(String text) {
    try {
      LoaderOptions options = new LoaderOptions();
      options.setAllowDuplicateKeys(false);
      options.setMaxAliasesForCollections(20);
      Object value = new Yaml(new SafeConstructor(options)).load(text);
      if (!(value instanceof Map<?, ?> map)) throw new IllegalArgumentException();
      Map<String, Object> result = new LinkedHashMap<>();
      map.forEach((k, v) -> result.put(k.toString(), v));
      return result;
    } catch (Exception e) {
      throw new Failure(422, "INVALID_SKILL_FRONTMATTER", "Skill YAML 元数据无效");
    }
  }
}
