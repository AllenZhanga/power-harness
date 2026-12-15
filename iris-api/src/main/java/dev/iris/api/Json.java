package dev.iris.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;

public final class Json {
  public static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();

  private Json() {}

  public static JsonNode parse(String value) {
    try {
      return MAPPER.readTree(value);
    } catch (JsonProcessingException e) {
      throw new IllegalArgumentException("Invalid JSON", e);
    }
  }

  public static JsonNode parseStrict(String value) {
    try {
      return MAPPER.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(value);
    } catch (JsonProcessingException e) {
      throw new IllegalArgumentException("Invalid complete JSON", e);
    }
  }

  /** Partial object match. Array order, value type and explicit nulls remain significant. */
  public static boolean subset(JsonNode expected, JsonNode actual) {
    if (!expected.isObject()) return expected.equals(actual);
    if (!actual.isObject()) return false;
    var fields = expected.fields();
    while (fields.hasNext()) {
      var f = fields.next();
      if (!subset(f.getValue(), actual.path(f.getKey()))) return false;
    }
    return true;
  }

  public static String stringify(Object value) {
    try {
      return MAPPER.writeValueAsString(value);
    } catch (JsonProcessingException e) {
      throw new IllegalArgumentException("Cannot serialize JSON", e);
    }
  }

  public static ObjectNode obj(Object... pairs) {
    ObjectNode n = MAPPER.createObjectNode();
    for (int i = 0; i < pairs.length; i += 2)
      n.set(pairs[i].toString(), MAPPER.valueToTree(pairs[i + 1]));
    return n;
  }

  public static ArrayNode arr() {
    return MAPPER.createArrayNode();
  }

  public static String id(String prefix) {
    return prefix + "_" + UUID.randomUUID().toString().replace("-", "");
  }

  public static String text(JsonNode n, String key, String fallback) {
    return n.path(key).isTextual() ? n.path(key).asText() : fallback;
  }

  public static String required(JsonNode n, String key) {
    String s = text(n, key, "");
    if (s.isBlank() || s.length() > 128)
      throw new Failure(400, "INVALID_INPUT", "字段 " + key + " 必须是 1–128 字符的字符串");
    return s;
  }

  public static String sha256(String s) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  public static String canonical(JsonNode node) {
    if (node.isObject()) {
      ObjectNode sorted = obj();
      new TreeSet<String>() {
        {
          node.fieldNames().forEachRemaining(this::add);
        }
      }.forEach(k -> sorted.set(k, parse(canonical(node.get(k)))));
      return sorted.toString();
    }
    if (node.isArray()) {
      ArrayNode a = arr();
      node.forEach(x -> a.add(parse(canonical(x))));
      return a.toString();
    }
    return node.toString();
  }

  public static boolean equalSecret(String a, String b) {
    return MessageDigest.isEqual(
        a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
  }

  public static String randomSecret() {
    byte[] bytes = new byte[32];
    new SecureRandom().nextBytes(bytes);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }
}
