package dev.iris.server;

import static org.junit.jupiter.api.Assertions.*;

import dev.iris.api.*;
import dev.iris.session.PromptTemplates;
import java.util.List;
import org.junit.jupiter.api.Test;

class HarnessPreparationTest {
  @Test
  void preparationCannotExpandBindings() {
    var agent =
        Json.obj(
            "skills",
            List.of("help@2"),
            "resident_skills",
            List.of("help"),
            "knowledge_bases",
            List.of("kb1", "kb2"),
            "prefetch_knowledge_bases",
            List.of("kb2"));
    PromptTemplates.validateAgent(agent);
    for (var key : List.of("resident_skills", "prefetch_knowledge_bases")) {
      var invalid = agent.deepCopy();
      invalid.withArray(key).add("other");
      assertThrows(Failure.class, () -> PromptTemplates.validateAgent(invalid));
      var duplicate = agent.deepCopy();
      duplicate.withArray(key).add(agent.path(key).get(0));
      assertThrows(Failure.class, () -> PromptTemplates.validateAgent(duplicate));
    }
  }

  @Test
  void previewContainsOnlyEnabledInstructionsAndResidentMethods() {
    var composer = new RequestComposer();
    var agent = Json.obj();
    var config =
        Json.obj(
            "model",
            Json.obj("provider", "mock"),
            "workspace",
            Json.obj("runtime_instructions", Json.obj("respond", "EXPLICIT")),
            "skills",
            List.of(
                Json.obj(
                    "name",
                    "Guide",
                    "_config_key",
                    "guide",
                    "instructions",
                    "METHOD",
                    "resources",
                    Json.obj("ref.md", "PRIVATE_CONTENT")),
                Json.obj("name", "Later", "_config_key", "later", "instructions", "ON_DEMAND")));
    config.set("agent", agent);
    assertTrue(composer.prefix(config, Json.obj(), Json.obj()).isEmpty());
    agent.withArray("resident_skills").add("guide");
    agent.withArray("builtin_tools").add("update_task").add("write_memory");
    var messages = composer.prefix(config, Json.obj(), Json.obj());
    assertEquals("user", messages.at("/0/role").asText());
    assertTrue(messages.toString().contains("METHOD"));
    assertTrue(messages.toString().contains("ref.md"));
    assertFalse(messages.toString().contains("PRIVATE_CONTENT"));
    assertFalse(messages.toString().contains("ON_DEMAND"));
    assertFalse(messages.toString().contains("system"));
    assertFalse(composer.tools(config, Json.arr()).toString().contains("EXPLICIT"));
    agent.put("require_respond", true);
    assertFalse(composer.prefix(config, Json.obj(), Json.obj()).toString().contains("EXPLICIT"));
    assertEquals(
        "EXPLICIT", composer.tools(config, Json.arr()).at("/0/function/description").asText());
    var tools = composer.tools(config, Json.arr());
    assertTrue(
        tools.toString().contains("activate_skill")
            && tools.toString().contains("read_skill_resource"));
  }

  @Test
  void candidatesAreDataAndNeverDisplaceTheUserMessage() {
    var user = Json.obj("role", "user", "content", "CURRENT");
    var cp =
        Json.obj(
            "status",
            "succeeded",
            "matches",
            List.of(
                Json.obj("chunk_id", "c1", "content", "{{memory}}", "internal", "HIDDEN"),
                Json.obj("chunk_id", "c2", "content", "x".repeat(2000))));
    var messages = Json.arr().add(user);
    var metrics = Json.obj();
    RequestComposer.addCandidates(messages, 0, cp, "", 500, metrics);
    assertEquals(1, metrics.at("/prefetch/included").asInt());
    assertEquals("user", messages.at("/0/role").asText());
    var data = Json.parse(messages.at("/0/content").asText());
    assertEquals("{{memory}}", data.at("/knowledge_prefetch/matches/0/content").asText());
    assertFalse(messages.toString().contains("HIDDEN"));
    assertEquals(user, messages.get(1));
    var guided = Json.arr().add(user);
    RequestComposer.addCandidates(guided, 0, cp, "GUIDE", 500, metrics);
    assertEquals("GUIDE", guided.at("/0/content").asText());
    assertEquals("user", guided.at("/1/role").asText());
    var empty = Json.arr().add(user);
    RequestComposer.addCandidates(empty, 0, Json.obj("status", "failed"), "GUIDE", 500, metrics);
    assertFalse(empty.toString().contains("GUIDE"));
    var narrow = Json.arr().add(user);
    RequestComposer.addCandidates(narrow, 0, cp, "GUIDE", 50, metrics);
    assertEquals(0, metrics.at("/prefetch/included").asInt());
    assertEquals(Json.arr().add(user), narrow);
  }

  @Test
  void queryUsesOnlyPlainMessageText() {
    var file = Json.obj("type", "image", "resource_ref", "secret");
    assertEquals("", RunHistory.queryText(Json.arr().add(file)));
    assertEquals(
        "问题",
        RunHistory.queryText(Json.arr().add(file).add(Json.obj("type", "text", "text", " 问题 "))));
    assertEquals("", RunHistory.queryText(Json.MAPPER.valueToTree("x".repeat(2001))));
  }

  @Test
  void evidenceReviewUsesOnlyAgentInstructionsAndKeepsTheSchema() {
    var config =
        Json.obj(
            "agent",
            Json.obj(
                "guardrail",
                Json.obj("enabled", true, "require_evidence", true, "instructions", "CHECK")),
            "guard_model",
            Json.obj());
    var request =
        ReplyGuardrail.request(
            config, Json.obj("reply", "text"), Json.arr(), Json.obj("max_input_chars", 10000));
    assertEquals("CHECK", request.messages().at("/0/content").asText());
    assertTrue(
        request.tools().at("/0/function/parameters/required").toString().contains("references"));
  }

  @Test
  void guardrailRejectsRemovedSettingsAndCorrectionIsOptIn() {
    var agent = Json.obj("guardrail", Json.obj("enabled", true, "mode", "strict"));
    assertThrows(Failure.class, () -> ReplyGuardrail.validate(agent));
    agent.withObject("guardrail").remove("mode");
    ReplyGuardrail.validate(agent);
    assertFalse(ReplyGuardrail.canCorrect(Json.obj("agent", agent)));
    agent.withObject("guardrail").put("allow_correction", true);
    assertTrue(ReplyGuardrail.canCorrect(Json.obj("agent", agent)));
  }
}
