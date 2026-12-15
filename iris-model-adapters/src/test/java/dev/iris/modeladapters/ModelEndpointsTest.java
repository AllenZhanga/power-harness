package dev.iris.modeladapters;

import static org.junit.jupiter.api.Assertions.*;

import dev.iris.api.*;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ModelEndpointsTest {
  @Test
  void directApiKeyPermitsPublicHttpsWithoutDeploymentChanges() {
    for (String provider :
        Set.of(
            "openai-compatible",
            "openai-compatible-embedding",
            "openai-compatible-rerank",
            "openai-compatible-asr")) {
      String base = "https://llm-workspace.cn-beijing.maas.aliyuncs.com/compatible-mode/v1";
      var model = Json.obj("provider", provider, "base_url", base + "/", "model_id", "fixture");
      assertEquals(base, ModelEndpoints.base(model, Set.of()));
      model.put("secret_ref", "model-key:fixture");
      assertEquals(base, ModelEndpoints.base(model, Set.of("https://unrelated.example/v1")));
      model.put("secret_ref", "deployment-key");
      assertThrows(Failure.class, () -> ModelEndpoints.base(model, Set.of()));
      assertEquals(base, ModelEndpoints.base(model, Set.of(base)));
    }
  }

  @Test
  void unsafeDestinationsNeedExplicitApproval() {
    for (String host :
        Set.of(
            "localhost",
            "inference",
            "service.cluster.local",
            "127.0.0.1",
            "127.1",
            "2130706433",
            "10.0.0.1",
            "172.16.0.1",
            "192.168.0.1",
            "100.100.100.200",
            "169.254.169.254",
            "[::1]",
            "[fc00::1]",
            "[::ffff:127.0.0.1]",
            "[fe80::1]",
            "[2002:7f00:1::]",
            "0.0.0.0",
            "224.0.0.1")) {
      var model = Json.obj("provider", "openai-compatible", "base_url", "https://" + host + "/v1");
      assertThrows(Failure.class, () -> ModelEndpoints.base(model, Set.of()), host);
    }
    for (String base :
        Set.of("http://api.example/v1", "https://api.example:0", "https://api.example:65536"))
      assertThrows(
          Failure.class,
          () ->
              ModelEndpoints.base(
                  Json.obj("provider", "openai-compatible", "base_url", base), Set.of()));
  }

  @Test
  void connectionChecksIpv4AndIpv6Answers() throws Exception {
    for (String ip :
        Set.of(
            "10.0.0.1",
            "100.64.0.1",
            "169.254.169.254",
            "fd00::1",
            "fe80::1",
            "::1",
            "2001:db8::1",
            "198.18.0.1"))
      assertThrows(
          Failure.class,
          () -> ModelEndpoints.requirePublic(java.net.InetAddress.getByName(ip)),
          ip);
    for (String ip : Set.of("1.1.1.1", "2606:4700:4700::1111"))
      ModelEndpoints.requirePublic(java.net.InetAddress.getByName(ip));
  }

  @Test
  void privateBaseMustMatchOperatorApprovedSchemeHostPortAndPath() {
    var model =
        Json.obj("provider", "openai-compatible", "base_url", "https://inference.internal/v1/");
    assertEquals(
        "https://inference.internal/v1",
        ModelEndpoints.base(model, Set.of("https://inference.internal/v1")));
    for (String denied :
        new String[] {
          "https://inference.internal/other",
          "http://inference.internal/v1",
          "https://inference.internal:8443/v1",
          "https://other.internal/v1"
        }) {
      model.put("base_url", denied);
      assertThrows(
          Failure.class, () -> ModelEndpoints.base(model, Set.of("https://inference.internal/v1")));
    }
  }

  @Test
  void endpointCredentialsQueriesFragmentsTraversalAndMissingAddressesAreRejected() {
    for (String invalid :
        new String[] {
          "",
          "file:///etc/passwd",
          "https://user:pass@inference.internal/v1",
          "https://inference.internal/v1?token=x",
          "https://inference.internal/v1#x",
          "https://inference.internal/a/../v1",
          "https://inference.internal/%2e%2e/v1"
        })
      assertThrows(
          Failure.class,
          () ->
              ModelEndpoints.base(
                  Json.obj("provider", "openai-compatible", "base_url", invalid), Set.of()));
  }

  @Test
  void privateHttpRequiresExactOperatorApprovalAndDeepSeekRemainsOfficialOnly() {
    var model =
        Json.obj("provider", "openai-compatible", "base_url", "http://inference.internal:8000/v1");
    assertEquals(
        "http://inference.internal:8000/v1",
        ModelEndpoints.base(model, Set.of("http://inference.internal:8000/v1")));
    model.put("provider", "deepseek");
    assertThrows(
        Failure.class,
        () -> ModelEndpoints.base(model, Set.of("http://inference.internal:8000/v1")));
  }

  @Test
  void vendorParametersCannotOverrideRuntimeProtocolOrOutputBudget() {
    for (String reserved :
        new String[] {
          "messages",
          "tools",
          "model",
          "stream",
          "max_tokens",
          "max_completion_tokens",
          "response_format",
          "headers",
          "n",
          "tool_choice"
        })
      assertThrows(
          Failure.class,
          () ->
              ModelClients.validate(
                  Json.obj(
                      "provider",
                      "deepseek",
                      "model_id",
                      "test",
                      "request_options",
                      Json.obj(reserved, 1))));
  }
}
