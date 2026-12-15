package dev.iris.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.networknt.schema.*;
import dev.iris.api.Failure;
import java.util.List;

public final class Schemas {
  private static final JsonSchemaFactory FACTORY =
      JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012);

  private Schemas() {}

  public static List<String> errors(JsonNode schema, JsonNode value) {
    try {
      return FACTORY.getSchema(schema).validate(value).stream()
          .map(ValidationMessage::getMessage)
          .sorted()
          .toList();
    } catch (Exception e) {
      throw new Failure(422, "INVALID_SCHEMA", "JSON Schema 无效");
    }
  }

  public static void validate(JsonNode schema, JsonNode value) {
    var e = errors(schema, value);
    if (!e.isEmpty()) throw new Failure(422, "SCHEMA_VALIDATION", String.join("; ", e));
  }
}
