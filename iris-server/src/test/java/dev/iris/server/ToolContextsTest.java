package dev.iris.server;

import static org.junit.jupiter.api.Assertions.*;

import dev.iris.api.*;
import dev.iris.spi.*;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.jupiter.api.Test;

class ToolContextsTest {
  @Test
  void missingIsEmptyAndCallerCannotReplaceServerIdentityOrSendCredentials() {
    assertTrue(ToolContexts.input(Json.obj().path("missing")).isEmpty());
    for (String key :
        new String[] {
          "app_id",
          "tenant_id",
          "session_id",
          "sender_ids",
          "action_id",
          "authorization",
          "access_token"
        }) assertThrows(Failure.class, () -> ToolContexts.input(Json.obj(key, "spoof")));
    assertThrows(
        Failure.class, () -> ToolContexts.input(Json.obj("nested", Json.obj("password", "x"))));
    assertThrows(Failure.class, () -> ToolContexts.input(Json.obj("x", "字".repeat(800))));
  }

  @Test
  void unicodeEnvelopeSurvivesHeaderTransportSeparateFromModelArguments() {
    var value = Json.obj("app_id", "server-app", "attributes", Json.obj("subject_id", "用户甲"));
    String header = ToolExecutionContext.header(value);
    assertFalse(header.contains("用户甲"));
    assertEquals(
        value,
        Json.parseStrict(
            new String(Base64.getUrlDecoder().decode(header), StandardCharsets.UTF_8)));
    var context = new ToolExecutor.Context("r", "s", "a", "i", Json.obj(), value);
    value.put("app_id", "changed");
    assertEquals("server-app", context.executionContext().path("app_id").asText());
  }
}
