package dev.iris.identity;

import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.iris.api.*;
import java.util.*;

/** Lexically scoped server identity. Pooled workers must bind their own persisted tenant. */
public record Identity(
    long tenant,
    String environment,
    String actor,
    String username,
    Set<String> grants,
    ObjectNode attributes,
    int rpm) {
  public static final String DEFAULT_ENVIRONMENT = "default";

  public static String normalizeEnvironment(String environment) {
    return "test".equals(environment) ? DEFAULT_ENVIRONMENT : environment;
  }

  private static final ThreadLocal<Identity> CURRENT = new ThreadLocal<>();

  public static boolean multiEnabled() {
    return Edition.multiTenantEnabled();
  }

  public static Identity system(long tenant, String environment) {
    return new Identity(tenant, environment, "system", "system", Set.of("*"), Json.obj(), 0);
  }

  public static Identity current() {
    var id = CURRENT.get();
    if (id == null) throw new Failure(403, "IDENTITY_REQUIRED", "缺少服务端身份");
    return id;
  }

  public static Optional<Identity> bound() {
    return Optional.ofNullable(CURRENT.get());
  }

  public static Binding bind(Identity id) {
    var prior = CURRENT.get();
    CURRENT.set(Objects.requireNonNull(id));
    return () -> {
      if (prior == null) CURRENT.remove();
      else CURRENT.set(prior);
    };
  }

  public interface Binding extends AutoCloseable {
    void close();
  }

  public String consoleApp() {
    return tenant == 1 ? "app_bootstrap" : "app_tenant_" + tenant;
  }

  public boolean member() {
    return actor.startsWith("member_");
  }

  public boolean allows(String grant) {
    return grants.contains("*") || grants.contains(grant);
  }

  public boolean allows(String grant, String resource) {
    return allows(grant) || grants.contains(grant + ":" + resource);
  }

  public void require(String grant) {
    if (!allows(grant)) throw denied();
  }

  public void require(String grant, String resource) {
    if (!allows(grant, resource)) throw denied();
  }

  public void owns(long id, String env) {
    if (tenant != id || !environment.equals(env))
      throw new Failure(404, "NOT_FOUND", "找不到当前范围内的资源");
  }

  public static Failure denied() {
    return new Failure(403, "ACCESS_DENIED", "当前身份无权执行此操作");
  }
}
