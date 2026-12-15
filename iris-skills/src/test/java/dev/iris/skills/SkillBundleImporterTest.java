package dev.iris.skills;

import static org.junit.jupiter.api.Assertions.*;

import dev.iris.api.Failure;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.*;
import org.junit.jupiter.api.Test;

class SkillBundleImporterTest {
  byte[] zip(Map<String, String> entries) throws IOException {
    var out = new ByteArrayOutputStream();
    try (var zip = new ZipOutputStream(out)) {
      for (var entry : entries.entrySet()) {
        zip.putNextEntry(new ZipEntry(entry.getKey()));
        zip.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
      }
    }
    return out.toByteArray();
  }

  String skill =
      "---\n"
          + "name: repair-demo\n"
          + "description: Repair assistant\n"
          + "metadata:\n"
          + "  version: 2.0.0\n"
          + "---\n"
          + "Read references/help.md when needed.";

  @Test
  void importsStandardPackageWithLazyResourcesAndToolDependencies() throws Exception {
    var bundle =
        new SkillBundleImporter()
            .read(
                zip(
                    Map.of(
                        "repair-demo/SKILL.md",
                        skill,
                        "repair-demo/references/help.md",
                        "Test reference",
                        "repair-demo/iris.yaml",
                        "tools:\n  - ticket.create\n")));
    assertEquals("repair-demo", bundle.name());
    assertEquals("2.0.0", bundle.version());
    assertEquals(
        "Test reference", new SkillLoader().resource(bundle.document(), "references/help.md"));
    assertEquals("ticket.create", bundle.document().path("required_tools").get(0).asText());
  }

  @Test
  void rejectsTraversalWithoutExtractingFiles() throws Exception {
    assertEquals(
        "INVALID_SKILL_PATH",
        assertThrows(
                Failure.class,
                () -> new SkillBundleImporter().read(zip(Map.of("../SKILL.md", skill))))
            .code());
  }

  @Test
  void rejectsScriptsAndMultipleSkills() throws Exception {
    assertEquals(
        "UNSUPPORTED_SKILL_SCRIPT",
        assertThrows(
                Failure.class,
                () ->
                    new SkillBundleImporter()
                        .read(zip(Map.of("SKILL.md", skill, "scripts/run.sh", "echo unsafe"))))
            .code());
    assertEquals(
        "AMBIGUOUS_SKILL_BUNDLE",
        assertThrows(
                Failure.class,
                () ->
                    new SkillBundleImporter()
                        .read(zip(Map.of("a/SKILL.md", skill, "b/SKILL.md", skill))))
            .code());
  }

  @Test
  void limitsDecompressedDataAndYamlTypes() throws Exception {
    assertEquals(
        "SKILL_BUNDLE_LIMIT",
        assertThrows(
                Failure.class,
                () ->
                    new SkillBundleImporter()
                        .read(
                            zip(
                                Map.of(
                                    "SKILL.md",
                                    skill,
                                    "references/large.txt",
                                    "a".repeat(300000)))))
            .code());
    assertEquals(
        "INVALID_SKILL_FRONTMATTER",
        assertThrows(
                Failure.class,
                () ->
                    new SkillBundleImporter()
                        .read(zip(Map.of("SKILL.md", "---\n!!java.util.Date {}\n---\nno"))))
            .code());
  }

  @Test
  void examplesPageByCodePointAndTestsAreNeverResources() throws Exception {
    var bundle =
        new SkillBundleImporter()
            .read(
                zip(
                    Map.of(
                        "SKILL.md",
                        skill,
                        "iris.yaml",
                        "tools: [check@2]\n"
                            + "when_to_use: 维修\n"
                            + "avoid_when: 退款\n"
                            + "collection:\n"
                            + "  model:\n"
                            + "    source: 用户",
                        "tests/cases.json",
                        "{\"one\":{}}",
                        "examples/output.md",
                        "甲🌱乙")));
    var doc = bundle.document();
    assertEquals("用户", doc.at("/collection/model/source").asText());
    assertEquals("退款", doc.path("avoid_when").asText());
    assertTrue(doc.path("tests").has("one"));
    assertFalse(doc.path("resources").has("tests/cases.json"));
    var loader = new SkillLoader();
    var args = dev.iris.api.Json.obj("path", "examples/output.md", "limit", 2);
    assertEquals("甲🌱", loader.page(doc, args).path("content").asText());
    assertEquals(2, loader.page(doc, args).path("next_offset").asInt());
    assertEquals("乙", loader.page(doc, args.put("offset", 2)).path("content").asText());
    assertThrows(Failure.class, () -> loader.page(doc, args.put("offset", 4)));
    assertThrows(Failure.class, () -> loader.resource(doc, "tests/cases.json"));
    for (String bad : List.of("[]", "{} garbage", "{\"a\":1,\"a\":2}"))
      assertThrows(
          Failure.class,
          () ->
              new SkillBundleImporter()
                  .read(zip(Map.of("SKILL.md", skill, "tests/cases.json", bad))));
    assertThrows(
        Failure.class,
        () ->
            new SkillBundleImporter()
                .read(zip(Map.of("SKILL.md", skill, "iris.yaml", "tools: [echo@1, echo@2]"))));
  }
}
