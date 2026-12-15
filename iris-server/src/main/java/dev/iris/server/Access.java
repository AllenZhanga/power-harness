package dev.iris.server;

import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.iris.api.Failure;

public record Access(
    String appId, long tenantId, String environment, boolean admin, String keyId, ObjectNode app) {
  public void scope(String name) {
    if (admin) return;
    for (var s : app.path("scopes")) if (s.asText().equals(name) || s.asText().equals("*")) return;
    throw new Failure(403, "SCOPE_DENIED", "当前应用没有所需权限");
  }
}
