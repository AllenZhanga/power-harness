package dev.iris.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import dev.iris.api.*;
import dev.iris.authorization.Policy;
import dev.iris.identity.*;
import dev.iris.storagejdbc.Database;
import java.util.*;
import org.springframework.stereotype.Service;

@Service
public final class TenantDirectory {
  final Database db;
  final String edition;
  final boolean multi;
  final boolean organization;
  static final String MEMBER_FIELDS =
      "id,username,display_name,department,roles_json,groups_json,attributes_json,enabled,version,oidc_subject";

  static boolean organizationEnabled() {
    return Edition.organizationEnabled();
  }

  TenantDirectory(Database db) {
    this.db = db;
    edition = Edition.current().code();
    multi = Edition.multiTenantEnabled();
    organization = organizationEnabled();
  }

  static int rpm(JsonNode row) {
    return row.path("rpm").asInt();
  }

  static Failure invalid(String msg) {
    return new Failure(422, "INVALID_DIRECTORY", msg);
  }

  static String code(String s) {
    if (!s.matches("[a-zA-Z0-9_.-]{1,64}")) throw invalid("标识需为 1–64 个字母、数字、点、横线或下划线");
    return s;
  }

  ObjectNode tenant(long tenant) {
    if (!multi && tenant != 1) throw Identity.denied();
    var t = db.optional("SELECT * FROM iris_tenant WHERE id=? AND enabled=1", tenant);
    if (t == null) throw Identity.denied();
    return t;
  }

  Identity app(Access a) {
    var t = tenant(a.tenantId());
    if (!a.environment().equals(t.path("environment").asText())) throw Identity.denied();
    return new Identity(
        a.tenantId(), a.environment(), "key:" + a.keyId(), a.appId(), Set.of(), Json.obj(), rpm(t));
  }

  static Identity worker(Database db, String app) {
    var t =
        db.one(
            "SELECT t.id,t.environment,t.rpm FROM iris_tenant t JOIN iris_client_app a ON"
                + " a.tenant_id=t.id AND a.environment=t.environment WHERE a.id=? AND t.enabled=1"
                + " AND a.status='active'",
            app);
    long tid = t.path("id").asLong();
    if (!Identity.multiEnabled() && tid != 1) throw Identity.denied();
    return new Identity(
        tid, t.path("environment").asText(), "system", "system", Set.of("*"), Json.obj(), rpm(t));
  }

  Identity resolve(JsonNode session) {
    if ("root".equals(session.path("actor").asText())) {
      var t = tenant(1);
      return new Identity(
          1, t.path("environment").asText(), "root", "admin", Set.of("*"), Json.obj(), rpm(t));
    }
    return member(
        db, session.path("actor").asText(), session.path("version").asLong(), organization);
  }

  static Identity member(Database db, String id, long version, boolean org) {
    var u =
        db.optional(
            "SELECT u.*,t.environment,t.rpm FROM iris_member u JOIN iris_tenant t ON"
                + " u.tenant_id=t.id WHERE u.id=? AND t.enabled=1 AND u.enabled=1 AND u.version=?",
            id,
            version);
    if (u == null) throw new Failure(401, "SESSION_CHANGED", "身份已变化，请重新登录");
    long tid = u.path("tenant_id").asLong();
    if (!Identity.multiEnabled() && tid != 1) throw Identity.denied();
    var roles = new HashSet<String>();
    u.path("roles").forEach(r -> roles.add(r.asText()));
    var attributes = (ObjectNode) u.path("attributes").deepCopy();
    attributes.put("user_id", id);
    var grants = new TreeSet<String>();
    var entries = new HashMap<String, ObjectNode>();
    for (var entry : db.rows("SELECT * FROM iris_directory WHERE tenant_id=?", tid))
      entries.put(entry.path("kind").asText() + ":" + entry.path("code").asText(), entry);
    for (var role : roles) {
      if (Policy.ROLES.containsKey(role)) grants.addAll(Policy.ROLES.get(role));
      else if (entries.containsKey("role:" + role))
        entries.get("role:" + role).path("grants").forEach(g -> grants.add(g.asText()));
    }
    return new Identity(
        tid,
        u.path("environment").asText(),
        id,
        u.path("username").asText(),
        Set.copyOf(grants),
        attributes,
        rpm(u));
  }

  ObjectNode login(String tenant, String field, String value) {
    if (!multi && !tenant.equals("default")) return null;
    if (!Set.of("username", "oidc_subject").contains(field)) throw Identity.denied();
    return db.optional(
        "SELECT u.* FROM iris_member u JOIN iris_tenant t ON t.id=u.tenant_id WHERE t.enabled=1 AND"
            + " u.enabled=1 AND t.code=? AND u."
            + field
            + "=?",
        tenant,
        value);
  }

  ObjectNode view(Identity id) {
    var t = tenant(id.tenant());
    return Json.obj(
        "username",
        id.username(),
        "actor",
        id.actor(),
        "tenant_id",
        id.tenant(),
        "tenant",
        t.path("code"),
        "tenant_name",
        t.path("name"),
        "environment",
        id.environment(),
        "grants",
        id.grants(),
        "edition",
        edition,
        "multi",
        multi,
        "organization",
        organization,
        "rpm",
        id.rpm(),
        "features",
        Edition.features());
  }

  void roles(long tid, JsonNode list) {
    if (!list.isArray() || list.size() > 32) throw invalid("角色列表无效");
    for (var r : list) if (!Policy.ROLES.containsKey(r.asText())) exists(tid, "role", r.asText());
  }

  void exists(long tid, String kind, String code) {
    if (db.count(
            "SELECT COUNT(*) FROM iris_directory WHERE tenant_id=? AND kind=? AND code=?",
            tid,
            kind,
            code(code))
        == 0) throw invalid("请先建立引用的角色、部门或用户组");
  }

  ObjectNode saveUser(long tid, JsonNode b) {
    tenant(tid);
    String username = code(Json.required(b, "username"));
    if (username.equals("admin")) throw invalid("admin 为保留账号");
    var old =
        db.optional(
            "SELECT * FROM iris_member WHERE tenant_id=? AND username=? FOR UPDATE", tid, username);
    var roles = b.path("roles");
    roles(tid, roles);
    String dept = b.path("department").asText("");
    JsonNode groups = b.has("groups") ? b.path("groups") : Json.arr();
    if (!groups.isArray() || groups.size() > 32) throw invalid("组织选项无效");
    if (!dept.isEmpty() || !groups.isEmpty())
      throw new Failure(
          403,
          "ENTERPRISE_FEATURE_REQUIRED",
          "Organization RBAC requires PowerHarness Enterprise");
    JsonNode attrs = b.has("attributes") ? b.path("attributes") : Json.obj();
    dev.iris.knowledge.KnowledgeService.validateScope(attrs);
    ToolContexts.input(attrs);
    for (String key : List.of("user_id", "department_id", "departments", "groups"))
      if (attrs.has(key)) throw invalid("系统身份字段不可覆盖");
    String hash = old == null ? null : old.path("password_hash").asText(null);
    if (!b.path("password").asText("").isEmpty())
      hash = Passwords.hash(b.path("password").asText());
    String sub = b.path("oidc_subject").asText("").strip();
    if (!sub.isEmpty() || b.path("sso_only").asBoolean())
      throw new Failure(
          403, "ENTERPRISE_FEATURE_REQUIRED", "OIDC SSO requires PowerHarness Enterprise");
    if (hash == null) throw invalid("需要有效的本地密码");
    String name = Json.required(b, "display_name");
    int enabled = b.path("enabled").asBoolean(true) ? 1 : 0;
    if (old == null) {
      if (b.hasNonNull("version")) throw invalid("用户不存在");
      db.update(
          "INSERT INTO"
              + " iris_member(id,tenant_id,username,display_name,password_hash,oidc_subject,issuer_hash,enabled,department,roles_json,groups_json,attributes_json)"
              + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
          Json.id("member"),
          tid,
          username,
          name,
          hash,
          null,
          null,
          enabled,
          "",
          roles.toString(),
          "[]",
          attrs.toString());
    } else {
      if (old.path("id").asText().equals(Identity.current().actor())
          && (!roles.toString().contains("\"tenant_admin\"") || enabled == 0))
        throw invalid("不能移除自己的管理权");
      if (db.update(
              "UPDATE iris_member SET"
                  + " display_name=?,password_hash=?,enabled=?,roles_json=?,attributes_json=?,version=version+1"
                  + " WHERE tenant_id=? AND username=? AND version=?",
              name,
              hash,
              enabled,
              roles.toString(),
              attrs.toString(),
              tid,
              username,
              b.path("version").asLong(-1))
          != 1) throw new Failure(409, "VERSION_CONFLICT", "用户已变化，请刷新");
    }
    return db.one(
        "SELECT " + MEMBER_FIELDS + " FROM iris_member WHERE tenant_id=? AND username=?",
        tid,
        username);
  }

  void saveEntry(long tid, JsonNode b) {
    String kind = b.path("kind").asText(),
        key = code(Json.required(b, "code")),
        parent = b.path("parent").asText("");
    var grants = b.path("grants");
    if (Set.of("group", "department").contains(kind))
      throw new Failure(
          403,
          "ENTERPRISE_FEATURE_REQUIRED",
          "Organization directory requires PowerHarness Enterprise");
    if (!"role".equals(kind) || !grants.isArray() || grants.size() > 256 || !parent.isEmpty())
      throw invalid("目录项无效");
    if (Policy.ROLES.containsKey(key)) throw invalid("预置角色不可覆盖");
    for (var g : grants) if (!Policy.valid(g.asText())) throw invalid("不支持的权限项 " + g.asText());
    db.update(
        "INSERT INTO iris_directory(tenant_id,kind,code,name,parent_code,grants_json)"
            + " VALUES(?,?,?,?,?,?) ON DUPLICATE KEY UPDATE"
            + " name=VALUES(name),parent_code=VALUES(parent_code),grants_json=VALUES(grants_json)",
        tid,
        kind,
        key,
        Json.required(b, "name"),
        "",
        grants.toString());
  }
}
