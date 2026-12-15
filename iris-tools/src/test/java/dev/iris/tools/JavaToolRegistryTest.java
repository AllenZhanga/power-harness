package dev.iris.tools;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import dev.iris.api.Json;
import dev.iris.spi.ToolExecutor;
import java.util.List;
import org.junit.jupiter.api.Test;

class JavaToolRegistryTest {
  ToolExecutor custom() {
    return new ToolExecutor() {
      public String name() {
        return "custom.business";
      }

      public JsonNode execute(JsonNode args, Context context) {
        return Json.obj("operation", context.idempotencyKey(), "value", args.path("value"));
      }
    };
  }

  @Test
  void independentBusinessImplementationIsRegisteredWithoutEditingRuntime() {
    var registry = new JavaToolRegistry(List.of(custom()));
    var context = new ToolExecutor.Context("r", "s", "a", "operation-1", Json.obj(), Json.obj());
    assertEquals(
        "operation-1",
        registry
            .get("custom.business")
            .execute(Json.obj("value", 42), context)
            .path("operation")
            .asText());
  }

  @Test
  void duplicateNamesFailDuringRegistration() {
    assertThrows(
        IllegalArgumentException.class, () -> new JavaToolRegistry(List.of(custom(), custom())));
  }
}
