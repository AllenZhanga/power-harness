package dev.iris.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.iris.api.*;
import dev.iris.authorization.Policy;
import dev.iris.identity.*;
import dev.iris.storagejdbc.Database;
import dev.iris.storagejdbc.TenantQuota;
import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/admin/v1")
public class IdentityController {
  private final TenantDirectory directory;
  private final Database db;
  private final ConfigService configs;
  private final RunService runs;
  private final AuthService auth;

  IdentityController(
      TenantDirectory directory,
      Database db,
      ConfigService configs,
      RunService runs,
      AuthService auth) {
    this.directory = directory;
    this.db = db;
    this.configs = configs;
    this.runs = runs;
    this.auth = auth;
  }

  private void platform() {
    if (!Identity.current().actor().equals("root")) throw Identity.denied();
  }

  private long management() {
    var user = Identity.current();
    user.require("*");
    return user.tenant();
  }

  @GetMapping("/iam/tenants")
  ObjectNode tenants() {
    platform();
    var tenants = TenantQuota.tenants(db, directory.multi);
    tenants.forEach(t -> t.put("rpm", TenantDirectory.rpm(t)));
    return Json.obj("items", tenants);
  }

  @GetMapping("/iam/usage")
  ObjectNode usage() {
    var actor = Identity.current();
    actor.require("audit.read");
    var totals = TenantQuota.usage(db, actor.tenant());
    totals.put("rpm", TenantDirectory.rpm(totals));
    return totals;
  }

  private static Failure enterpriseRequired() {
    return new Failure(
        403,
        "ENTERPRISE_FEATURE_REQUIRED",
        "Multi-tenant provisioning and quota billing require PowerHarness Enterprise");
  }

  @PostMapping("/iam/tenants")
  ObjectNode provision(@RequestBody JsonNode body, HttpServletRequest req) {
    platform();
    throw enterpriseRequired();
  }

  @PatchMapping("/iam/tenants/{id}")
  ObjectNode change(@PathVariable long id, @RequestBody JsonNode body) {
    platform();
    throw enterpriseRequired();
  }

  @GetMapping("/iam/directory")
  ObjectNode list() {
    long tid = management();
    return Json.obj(
        "members",
        db.rows(
            "SELECT "
                + TenantDirectory.MEMBER_FIELDS
                + " FROM iris_member WHERE tenant_id=? ORDER BY username",
            tid),
        "entries",
        db.rows("SELECT * FROM iris_directory WHERE tenant_id=? ORDER BY kind,code", tid),
        "roles",
        Policy.ROLES,
        "permissions",
        Policy.PERMISSIONS.stream().sorted().toList());
  }

  @PostMapping("/iam/members")
  ObjectNode member(@RequestBody JsonNode body, HttpServletRequest req) {
    long tid = management();
    req.setAttribute("audit_target", TenantDirectory.code(Json.required(body, "username")));
    return db.tx(() -> directory.saveUser(tid, body));
  }

  @PostMapping("/iam/entries")
  ObjectNode entry(@RequestBody JsonNode body, HttpServletRequest req) {
    long tid = management();
    req.setAttribute("audit_target", TenantDirectory.code(Json.required(body, "code")));
    return db.tx(
        () -> {
          db.one("SELECT id FROM iris_tenant WHERE id=? FOR UPDATE", tid);
          directory.saveEntry(tid, body);
          return Json.obj("saved", true);
        });
  }

  @GetMapping("/iam/audit")
  ObjectNode audit(@RequestParam(defaultValue = "9223372036854775807") long before) {
    var id = Identity.current();
    id.require("audit.read");
    return Json.obj(
        "items",
        db.rows(
            "SELECT * FROM iris_audit WHERE tenant_id=? AND environment=? AND id<? ORDER BY id DESC"
                + " LIMIT 100",
            id.tenant(),
            id.environment(),
            before));
  }

  @GetMapping("/me/agents")
  ObjectNode available() {
    var actor = Identity.current();
    var items = Json.arr();
    for (var agent :
        db.rows(
            "SELECT config_key,name FROM iris_config WHERE tenant_id=? AND environment=? AND"
                + " kind='agent' AND status='active' AND published_version_id IS NOT NULL ORDER BY"
                + " name",
            actor.tenant(),
            actor.environment())) {
      String key = agent.path("config_key").asText();
      if (!actor.allows("agent.execute", key)) continue;
      try {
        var snapshot = configs.snapshot(key);
        Policy.checkAgent(actor, key, snapshot);
        RunAuthority.checkLibraries(db, actor, actor.consoleApp(), snapshot);
        items.add(agent);
      } catch (Failure ignored) {
        /* Hide unavailable configurations and their dependency names. */
      }
    }
    return Json.obj("items", items);
  }

  private Access personal() {
    var user = Identity.current();
    var a = auth.console(null);
    a.app().put("private_owner", RunAuthority.owner(user));
    return a;
  }

  @PostMapping("/me/chat")
  ObjectNode chat(
      @RequestBody JsonNode body,
      @RequestHeader("Idempotency-Key") String key,
      HttpServletRequest req) {
    var user = Identity.current();
    String agent = Json.required(body, "agent");
    user.require("agent.execute", agent);
    var text = body.path("text").asText("");
    if (text.isBlank() || text.length() > 32000) throw TenantDirectory.invalid("请填写 1–32000 个字符");
    var input =
        Json.obj(
            "agent",
            agent,
            "messages",
            List.of(Json.obj("sender_id", user.actor(), "content", text)));
    if (body.hasNonNull("session_id")) input.put("session_id", Json.required(body, "session_id"));
    var result = runs.submit(personal(), key, input);
    req.setAttribute("audit_target", agent + "/" + result.path("run_id").asText());
    return safe(result);
  }

  @GetMapping("/me/chat/{id}")
  ObjectNode result(@PathVariable String id) {
    var me = Identity.current();
    var access = personal();
    var s =
        db.one(
            "SELECT s.owner_id,s.agent_key FROM iris_session s JOIN iris_run r ON r.session_id=s.id"
                + " WHERE r.id=? AND s.tenant_id=? AND s.environment=?",
            id,
            me.tenant(),
            me.environment());
    if (!s.path("owner_id").asText().equals(RunAuthority.owner(me))) throw Identity.denied();
    me.require("agent.execute", s.path("agent_key").asText());
    return safe(runs.result(access, id));
  }

  private ObjectNode safe(ObjectNode out) {
    return out.retain("run_id", "session_id", "status", "reply", "stop_reason");
  }
}
