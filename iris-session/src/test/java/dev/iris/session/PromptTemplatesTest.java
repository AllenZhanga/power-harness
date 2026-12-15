package dev.iris.session;

import static org.junit.jupiter.api.Assertions.*;

import dev.iris.api.Failure;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PromptTemplatesTest {
  @Test
  void substitutionsAreLiteralAndUserDataCannotIntroduceNewTemplateInstructions() {
    assertEquals(
        "prefix {{agent_instructions}} $1 \\ suffix",
        PromptTemplates.render(
            "prefix {{context_json}} suffix",
            Map.of("context_json", "{{agent_instructions}} $1 \\")));
  }

  @Test
  void rejectsUnknownTemplateVariablesBeforePublishing() {
    var agent = dev.iris.api.Json.obj("instructions", "{{execute_code}}");
    assertThrows(Failure.class, () -> PromptTemplates.validateAgent(agent));
  }

  @Test
  void templatesAndAllInternalToolDescriptionsAreEditable() {
    var prompt = ContextAssemblerTest.prompt();
    assertDoesNotThrow(() -> PromptTemplates.validate(prompt));
    prompt.withObject("tool_descriptions").put("respond", "custom instruction {{skill_index}}");
    assertEquals(
        "custom instruction []", PromptTemplates.tool(prompt, "respond", dev.iris.api.Json.arr()));
  }
}
