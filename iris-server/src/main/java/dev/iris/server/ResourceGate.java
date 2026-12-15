package dev.iris.server;

import dev.iris.api.*;
import dev.iris.identity.Identity;
import dev.iris.storagejdbc.Database;
import jakarta.servlet.http.*;
import java.util.*;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.*;
import org.springframework.web.servlet.config.annotation.*;

@Configuration
public class ResourceGate implements WebMvcConfigurer, HandlerInterceptor {
  private final Database db;

  public ResourceGate(Database db) {
    this.db = db;
  }

  public void addInterceptors(InterceptorRegistry registry) {
    registry.addInterceptor(this);
  }

  @Override
  public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler) {
    String path =
        Objects.toString(req.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE), "");
    if (!path.startsWith("/admin/v1/") && !path.startsWith("/api/v1/")) return true;
    if (path.equals("/admin/v1/auth/login") || path.startsWith("/admin/v1/auth/oidc/")) return true;
    Identity id = Identity.current();
    if (path.startsWith("/api/")) {
      if (!id.actor().startsWith("key:")) throw Identity.denied();
      return true;
    }
    if (id.actor().startsWith("key:")) throw Identity.denied();
    var vars = (Map<?, ?>) req.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
    String resource = vars == null ? null : (String) vars.get("id");
    String section = path.split("/")[3];
    boolean read = req.getMethod().equals("GET");
    String grant =
        switch (section) {
          case "auth", "iam", "me" ->
              null; // individual IAM operations enforce platform and tenant privileges
          case "overview" -> "overview.read";
          case "config-templates", "config-previews", "tool-executors" -> "config.write";
          case "configs" ->
              read
                  ? "config.read"
                  : path.endsWith("/publish")
                          || path.endsWith("/probe")
                          || path.endsWith("/capabilities")
                          || path.equals("/admin/v1/configs/{id}")
                      ? "config.publish"
                      : "config.write";
          case "apps" -> read && resource == null ? "app.read" : "app.manage";
          case "api-keys" -> "app.manage";
          case "knowledge" -> "knowledge.manage";
          case "sessions", "runs", "actions" -> read ? "history.read" : "history.manage";
          case "test-cases", "test-executions" -> "test.manage";
          case "playground" -> "history.manage";
          case "media", "model-tasks" -> "media.manage";
          default -> throw Identity.denied();
        };
    try {
      if (grant != null) id.require(grant);
      if (path.endsWith("/fork") || path.endsWith("/replays")) id.require("test.manage");
      if (resource != null) own(section, resource, id);
    } catch (Failure e) {
      audit(req, id, e.status());
      throw e;
    }
    return true;
  }

  private void own(String section, String key, Identity user) {
    String from =
        switch (section) {
          case "sessions" -> "iris_session s WHERE s.id=?";
          case "runs" -> "iris_session s JOIN iris_run r ON r.session_id=s.id WHERE r.id=?";
          case "actions" -> "iris_session s JOIN iris_action a ON a.session_id=s.id WHERE a.id=?";
          case "api-keys" -> "iris_client_app s JOIN iris_api_key k ON k.app_id=s.id WHERE k.id=?";
          case "apps" -> "iris_client_app s WHERE s.id=?";
          case "configs" -> "iris_config s WHERE s.id=?";
          case "knowledge" -> "iris_knowledge_base s WHERE s.id=?";
          case "test-cases" -> "iris_test_case s WHERE s.id=?";
          case "test-executions" -> "iris_test_execution s WHERE s.id=?";
          default -> null;
        };
    if (from != null)
      db.one(
          "SELECT s.id FROM " + from + " AND s.tenant_id=? AND s.environment=?",
          key,
          user.tenant(),
          user.environment());
  }

  @Override
  public void afterCompletion(
      HttpServletRequest req, HttpServletResponse res, Object handler, Exception ex) {
    Identity.bound().ifPresent(id -> audit(req, id, res.getStatus()));
  }

  private void audit(HttpServletRequest req, Identity id, int status) {
    String path =
        Objects.toString(req.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE), "");
    if (!path.startsWith("/admin/v1/") && !path.startsWith("/api/v1/")) return;
    if (path.startsWith("/admin/v1/auth/session")
        || path.endsWith("/stream")
        || path.endsWith("/audit")) return;
    var vars = (Map<?, ?>) req.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
    String ref =
        Objects.toString(req.getAttribute("audit_target"), vars == null ? "" : vars.toString());
    db.update(
        "INSERT INTO iris_audit(tenant_id,environment,actor,operation,resource,status,trace_id)"
            + " VALUES(?,?,?,?,?,?,?)",
        id.tenant(),
        id.environment(),
        id.actor(),
        req.getMethod() + " " + path,
        ref.substring(0, Math.min(ref.length(), 255)),
        status,
        req.getAttribute("trace_id"));
  }
}
