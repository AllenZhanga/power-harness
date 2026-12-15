package dev.iris.modeladapters;

import com.fasterxml.jackson.databind.JsonNode;
import dev.iris.api.*;
import java.net.*;
import java.util.*;

/**
 * Public HTTPS is available directly. Operator approval permits private endpoints and file keys.
 */
public final class ModelEndpoints {
  private ModelEndpoints() {}

  public static String base(JsonNode model) {
    return base(model, allowed());
  }

  static Set<String> allowed() {
    var values = new HashSet<String>();
    for (String value : System.getenv().getOrDefault("IRIS_MODEL_ALLOWED_ENDPOINTS", "").split(","))
      if (!value.isBlank()) values.add(normalize(value.strip()));
    return Set.copyOf(values);
  }

  static String normalize(String value) {
    if (value.length() > 2048) throw denied();
    try {
      var uri = URI.create(value);
      if (uri.getScheme() == null
          || !Set.of("https", "http").contains(uri.getScheme())
          || uri.getHost() == null
          || uri.getPort() == 0
          || uri.getPort() > 65535
          || uri.getRawAuthority().endsWith(":")
          || uri.getUserInfo() != null
          || uri.getRawQuery() != null
          || uri.getFragment() != null
          || !uri.normalize().equals(uri)
          || value.contains("%")) throw denied();
      return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    } catch (IllegalArgumentException invalid) {
      throw denied();
    }
  }

  static String base(JsonNode model, Set<String> allowed) {
    String provider = model.path("provider").asText();
    String base =
        normalize(
            Json.text(
                model, "base_url", provider.equals("deepseek") ? "https://api.deepseek.com" : ""));
    if (provider.equals("deepseek")) {
      if (!Set.of("https://api.deepseek.com", "https://api.deepseek.com/v1").contains(base))
        throw denied();
    } else if (!Set.of(
            "openai-compatible",
            "openai-compatible-asr",
            "openai-compatible-embedding",
            "openai-compatible-rerank")
        .contains(provider)) throw denied();
    else if (!allowed.contains(base)) {
      URI uri = URI.create(base);
      if (!uri.getScheme().equals("https")) throw privateEndpoint();
      String host = uri.getHost().toLowerCase(Locale.ROOT);
      if (host.endsWith(".")) host = host.substring(0, host.length() - 1);
      if (host.startsWith("[") || host.matches("[0-9.]+")) {
        try {
          requirePublic(InetAddress.getByName(host));
        } catch (UnknownHostException invalid) {
          throw denied();
        }
      } else if (!host.contains(".")
          || host.endsWith(".internal")
          || host.endsWith(".local")
          || host.endsWith(".localhost")
          || host.endsWith(".svc")) throw privateEndpoint();
      if (model.hasNonNull("secret_ref")
          && !model.path("secret_ref").asText().startsWith("model-key:"))
        throw new Failure(422, "MODEL_ENDPOINT_DENIED", "此地址请直接填写 API Key。使用部署端密钥引用时需由管理员授权地址");
    }
    return base;
  }

  static void requirePublic(InetAddress address) {
    if (address.isAnyLocalAddress()
        || address.isLoopbackAddress()
        || address.isLinkLocalAddress()
        || address.isSiteLocalAddress()
        || address.isMulticastAddress()) throw privateEndpoint();
    byte[] bytes = address.getAddress();
    int a = bytes[0] & 255, b = bytes[1] & 255, c = bytes[2] & 255;
    if (bytes.length == 4) {
      if (a == 0
          || a >= 224
          || a == 100 && b >= 64 && b <= 127
          || a == 192 && (b == 0 && (c == 0 || c == 2) || b == 88 && c == 99)
          || a == 198 && (b == 18 || b == 19 || b == 51 && c == 100)
          || a == 203 && b == 0 && c == 113) throw privateEndpoint();
    } else {
      // Global unicast only. Exclude transition and documentation prefixes.
      if ((a & 0xe0) != 0x20
          || a == 0x20 && (b == 2 || b == 1 && (c < 2 || c == 0x0d && (bytes[3] & 255) == 0xb8))
          || a == 0x3f && b == 0xff && (c & 0xf0) == 0) throw privateEndpoint();
    }
  }

  private static Failure privateEndpoint() {
    return new Failure(
        422,
        "MODEL_ENDPOINT_DENIED",
        "请使用公网 HTTPS 地址。内网或 HTTP 地址需由管理员在 IRIS_MODEL_ALLOWED_ENDPOINTS 中授权");
  }

  private static Failure denied() {
    return new Failure(422, "MODEL_ENDPOINT_DENIED", "请检查模型 API 基础地址，不能包含账号、查询参数、片段或路径跳转");
  }
}
