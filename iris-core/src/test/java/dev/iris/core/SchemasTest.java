package dev.iris.core;

import static org.junit.jupiter.api.Assertions.*;

import dev.iris.api.*;
import org.junit.jupiter.api.Test;

class SchemasTest {
  @Test
  void validatesRequiredFieldsTypesAndAdditionalProperties() {
    var schema =
        Json.parse(
            "{\"type\":\"object\",\"properties\":{\"phone\":{\"type\":\"string\",\"pattern\":\"^[0-9]{11}$\"}},\"required\":[\"phone\"],\"additionalProperties\":false}");
    assertFalse(Schemas.errors(schema, Json.obj()).isEmpty());
    assertFalse(Schemas.errors(schema, Json.obj("phone", 123)).isEmpty());
    assertFalse(Schemas.errors(schema, Json.obj("phone", "13800000000", "other", true)).isEmpty());
    assertTrue(Schemas.errors(schema, Json.obj("phone", "13800000000")).isEmpty());
  }
}
