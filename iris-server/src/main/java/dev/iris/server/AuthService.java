package dev.iris.server;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import dev.iris.api.*;
import dev.iris.identity.*;
import dev.iris.runtimeredis.RedisSupport;
import dev.iris.spi.Secrets;
import dev.iris.storagejdbc.Database;
import jakarta.servlet.http.*;
import java.time.Duration;
import java.util.*;
import org.springframework.stereotype.Service;

@Service
public class AuthService {
  private final Database db;
  private final RedisSupport redis;
  private final Secrets secrets;

  final TenantDirectory directory;

  public AuthService(Database db, RedisSupport redis, Secrets secrets, TenantDirectory directory) {
    this.directory = directory;
    this.db = db;
    this.redis = redis;
    this.secrets = secrets;
  }

  public Access api(String bearer) {
    if (bearer == null || !bearer.startsWith("Bearer iris_"))
      throw new Failure(401, "INVALID_API_KEY", "需要有效 API Key");
    String raw = bearer.substring(7);
    String[] parts = raw.split("_", 3);
    if (parts.length != 3) throw new Failure(401, "INVALID_API_KEY", "API Key 无效");
    ObjectNode key =
        db.optional(
            "SELECT * FROM iris_api_key WHERE id=? AND status='active' AND (expires_at IS NULL OR"
                + " expires_at>UTC_TIMESTAMP(3))",
            parts[1]);
    if (key == null || !Json.equalSecret(key.path("secret_hash").asText(), Json.sha256(raw)))
      throw new Failure(401, "INVALID_API_KEY", "API Key 无效、已撤销或过期");
    var access = application(db, key);
    db.update(
        "UPDATE iris_api_key SET last_used_at=UTC_TIMESTAMP(3) WHERE id=?",
        key.path("id").asText());
    return access;
  }

  /** Recheck long-lived subscriptions without retaining the API credential. */
  public Access refresh(Access access) {
    if (access.admin()) {
      String state = redis.get(access.keyId());
      if (state == null) throw Identity.denied();
      var user = directory.resolve(Json.parse(state));
      user.owns(access.tenantId(), access.environment());
      user.require("history.read");
      return access;
    }
    var key =
        db.optional(
            "SELECT * FROM iris_api_key WHERE id=? AND app_id=? AND status='active'"
                + " AND (expires_at IS NULL OR expires_at>UTC_TIMESTAMP(3))",
            access.keyId(),
            access.appId());
    if (key == null) throw new Failure(401, "INVALID_API_KEY", "API Key 已撤销或过期");
    var updated = application(db, key);
    directory.app(updated);
    return updated;
  }

  static Access application(Database db, ObjectNode key) {
    ObjectNode app =
        db.optional(
            "SELECT * FROM iris_client_app WHERE id=? AND status='active'",
            key.path("app_id").asText());
    if (app == null) throw new Failure(401, "APP_DISABLED", "接入应用已停用");
    ArrayNode allowed = Json.arr();
    for (JsonNode scope : app.path("scopes"))
      for (JsonNode ks : key.path("scopes"))
        if (scope.asText().equals(ks.asText()) || ks.asText().equals("*")) allowed.add(scope);
    app.set("scopes", allowed);
    return new Access(
        app.path("id").asText(),
        app.path("tenant_id").asLong(),
        app.path("environment").asText(),
        false,
        key.path("id").asText(),
        app);
  }

  Access stream(String appId, HttpServletRequest request) {
    var a = console(appId);
    return new Access(
        a.appId(),
        a.tenantId(),
        a.environment(),
        true,
        "admin:" + Json.sha256(cookie(request)),
        a.app());
  }

  public Access console(String appId) {
    ObjectNode app =
        db.one(
            "SELECT * FROM iris_client_app WHERE id=? AND tenant_id=? AND environment=?",
            appId == null ? Identity.current().consoleApp() : appId,
            Identity.current().tenant(),
            Identity.current().environment());
    return new Access(
        app.path("id").asText(),
        app.path("tenant_id").asLong(),
        app.path("environment").asText(),
        true,
        "console",
        app);
  }

  public ObjectNode login(JsonNode body, HttpServletRequest req, HttpServletResponse res) {
    redis.admission("admin-login-" + req.getRemoteAddr(), 10);
    String username = body.path("username").asText(),
        password = body.path("password").asText(),
        tenant = body.path("tenant").asText("default");
    if (username.equals("admin")
        && tenant.equals("default")
        && Json.equalSecret(Json.sha256(password), Json.sha256(secrets.resolve("admin-password"))))
      return issueSession("root", 1, res);
    var user = directory.login(tenant, "username", username);
    if (user == null || !Passwords.verify(password, user.path("password_hash").asText(null))) {
      db.update(
          "INSERT INTO iris_audit(tenant_id,environment,actor,operation,resource,status,trace_id)"
              + " SELECT id,environment,'anonymous','login','',401,? FROM iris_tenant WHERE code=?"
              + " AND enabled=1 AND (id=1 OR ?=1)",
          req.getAttribute("trace_id"),
          tenant,
          directory.multi ? 1 : 0);
      throw new Failure(401, "LOGIN_FAILED", "租户、用户名或密码不正确");
    }
    return issueSession(user.path("id").asText(), user.path("version").asLong(), res);
  }

  ObjectNode issueSession(String actor, long version, HttpServletResponse res) {
    var state = Json.obj("actor", actor, "version", version, "csrf", Json.randomSecret());
    var user = directory.resolve(state);
    db.update(
        "INSERT INTO iris_audit(tenant_id,environment,actor,operation,resource,status,trace_id)"
            + " VALUES(?,?,?,'login','',200,?)",
        user.tenant(),
        user.environment(),
        user.actor(),
        Json.id("req"));
    String token = Json.randomSecret();
    redis.put("admin:" + Json.sha256(token), state.toString(), Duration.ofHours(8));
    res.addHeader(
        "Set-Cookie",
        "iris_admin="
            + token
            + "; Path=/; HttpOnly; SameSite=Strict; Max-Age=28800"
            + (Boolean.parseBoolean(System.getenv("IRIS_SECURE_COOKIE")) ? "; Secure" : ""));
    return directory.view(user).put("csrf_token", state.path("csrf").asText());
  }

  public ObjectNode session(HttpServletRequest req) {
    String raw = cookie(req);
    if (raw == null) throw new Failure(401, "LOGIN_REQUIRED", "请先登录管理台");
    String value = redis.get("admin:" + Json.sha256(raw));
    if (value == null) throw new Failure(401, "LOGIN_REQUIRED", "登录已过期");
    return (ObjectNode) Json.parse(value);
  }

  public void logout(HttpServletRequest req, HttpServletResponse res) {
    String raw = cookie(req);
    if (raw != null) redis.delete("admin:" + Json.sha256(raw));
    res.addHeader("Set-Cookie", "iris_admin=; Path=/; HttpOnly; SameSite=Strict; Max-Age=0");
  }

  private String cookie(HttpServletRequest req) {
    if (req.getCookies() != null)
      for (Cookie c : req.getCookies()) if (c.getName().equals("iris_admin")) return c.getValue();
    return null;
  }

  public void checkOrigin(HttpServletRequest req) {
    String origin = req.getHeader("Origin");
    String scheme =
        Boolean.parseBoolean(System.getenv("IRIS_SECURE_COOKIE")) ? "https" : req.getScheme();
    if (origin != null && !origin.equals(scheme + "://" + req.getHeader("Host")))
      throw new Failure(403, "ORIGIN_DENIED", "跨站管理请求被拒绝");
  }

  public ObjectNode createApp(JsonNode body) {
    String id = Json.id("app"),
        key = Json.required(body, "app_key"),
        name = Json.required(body, "name");
    if (!body.path("allowed_agents").isArray() || !body.path("scopes").isArray())
      throw new Failure(400, "INVALID_APP", "allowed_agents 和 scopes 必须是数组");
    db.update(
        "INSERT INTO"
            + " iris_client_app(tenant_id,environment,id,app_key,name,default_agent,allowed_agents_json,scopes_json,quota_json)"
            + " VALUES(?,?,?,?,?,?,?,?,?)",
        Identity.current().tenant(),
        Identity.current().environment(),
        id,
        key,
        name,
        Json.text(body, "default_agent", null),
        body.path("allowed_agents").toString(),
        body.path("scopes").toString(),
        body.path("quota").isObject()
            ? body.path("quota").toString()
            : "{\"requests_per_minute\":120,\"max_queue\":50}");
    return db.one("SELECT * FROM iris_client_app WHERE id=?", id);
  }

  public ObjectNode issueKey(String appId, JsonNode body) {
    var app =
        db.one(
            "SELECT * FROM iris_client_app WHERE id=? AND tenant_id=? AND environment=?",
            appId,
            Identity.current().tenant(),
            Identity.current().environment());
    if (!"active".equals(app.path("status").asText())) throw RemovalGuard.used("应用已停用，请先启用再签发密钥");
    JsonNode scopes = body.path("scopes").isArray() ? body.path("scopes") : app.path("scopes");
    Set<String> allowed = new HashSet<>();
    app.path("scopes").forEach(s -> allowed.add(s.asText()));
    for (var s : scopes)
      if (!allowed.contains(s.asText())) throw new Failure(403, "SCOPE_DENIED", "Key 权限不能超出应用权限");
    String id = UUID.randomUUID().toString().replace("-", ""),
        raw = "iris_" + id + "_" + Json.randomSecret();
    int days = Math.min(365, Math.max(1, body.path("expires_in_days").asInt(90)));
    db.update(
        "INSERT INTO iris_api_key(id,app_id,key_prefix,secret_hash,scopes_json,expires_at)"
            + " VALUES(?,?,?,?,?,DATE_ADD(UTC_TIMESTAMP(3),INTERVAL ? DAY))",
        id,
        appId,
        raw.substring(0, 18),
        Json.sha256(raw),
        scopes.toString(),
        days);
    return Json.obj(
        "key_id", id, "api_key", raw, "key_prefix", raw.substring(0, 18), "expires_in_days", days);
  }
}
