package dev.iris.identity;

import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.iris.api.Json;
import java.util.Set;

/**
 * Runtime edition boundary for PowerHarness Community Edition (Apache-2.0).
 *
 * <p>Community Edition supports single-tenant {@code lite} mode only. Multi-tenant provisioning,
 * organization RBAC, OIDC SSO, and SaaS quota billing belong to PowerHarness Enterprise.
 */
public enum Edition {
  LITE("lite");

  private final String code;

  Edition(String code) {
    this.code = code;
  }

  public String code() {
    return code;
  }

  public boolean isCommunity() {
    return true;
  }

  public static Edition parse(String raw) {
    String normalized = raw == null || raw.isBlank() ? "lite" : raw;
    if ("lite".equals(normalized)) return LITE;
    throw new IllegalArgumentException(
        "IRIS_EDITION: PowerHarness Community Edition only supports 'lite';"
            + " Enterprise/SaaS features require PowerHarness Enterprise.");
  }

  public static Edition current() {
    return parse(System.getenv().getOrDefault("IRIS_EDITION", "lite"));
  }

  public static boolean multiTenantEnabled() {
    return false;
  }

  public static boolean organizationEnabled() {
    return false;
  }

  public static ObjectNode features() {
    return Json.obj(
        "edition",
        LITE.code(),
        "community",
        true,
        "multi_tenant",
        false,
        "organization",
        false,
        "oidc",
        false,
        "tiers",
        Set.of("lite"));
  }
}
