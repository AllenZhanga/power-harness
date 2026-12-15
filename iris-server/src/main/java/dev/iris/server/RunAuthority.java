package dev.iris.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.iris.api.*;
import dev.iris.authorization.Policy;
import dev.iris.identity.*;
import dev.iris.storagejdbc.Database;
import java.util.*;

/** Durable principal reference only. Re-resolve current grants instead of trusting model input. */
final class RunAuthority {
  static String owner(Identity user) {
    if (!user.member() && !user.actor().equals("root")) return null;
    return Json.sha256(
        user.actor()
            + "|"
            + Json.canonical(user.attributes())
            + "|"
            + new TreeSet<>(user.grants()));
  }

  static ObjectNode reference(Database db, Identity id) {
    if (!id.member()) return Json.obj("actor", id.actor());
    var member =
        db.one(
            "SELECT version FROM iris_member WHERE tenant_id=? AND id=? AND enabled=1",
            id.tenant(),
            id.actor());
    return Json.obj("actor", id.actor(), "version", member.path("version"), "owner", owner(id));
  }

  static void check(Identity user, Access access, String agent, JsonNode snapshot) {
    if (user.member()) Policy.checkAgent(user, agent, snapshot);
    if (!access.admin()) {
      for (var tool : snapshot.path("tools")) {
        if (Policy.knowledgeTool(tool)) access.scope("knowledge:read");
        else if ("write".equals(tool.path("effect").asText())
            || "caller".equals(tool.path("execution_mode").asText())) access.scope("tools:execute");
      }
    }
  }

  /** Check the current library allowlist before exposing a frozen tool catalog. */
  static void checkLibraries(Database db, Identity user, String app, JsonNode snapshot) {
    for (var kb : snapshot.path("agent").path("knowledge_bases")) {
      var library =
          db.optional(
              "SELECT app_ids_json FROM iris_knowledge_base WHERE id=? AND tenant_id=? AND"
                  + " environment=?",
              kb.asText(),
              user.tenant(),
              user.environment());
      if (library == null) throw Identity.denied();
      var apps = library.path("app_ids");
      boolean allowed = apps.isArray() && apps.isEmpty();
      for (var item : apps) if (app.equals(item.asText())) allowed = true;
      if (!allowed) throw Identity.denied();
    }
  }

  static Identity forLease(RunLease lease) {
    return forRun(lease.db(), lease.appId(), lease.runId());
  }

  static Identity forRun(Database db, String appId, String runId) {
    var base = TenantDirectory.worker(db, appId);
    var row =
        db.one(
            "SELECT r.principal_json,s.config_snapshot_json,s.agent_key,s.tenant_id,s.environment"
                + " FROM iris_run r JOIN iris_session s ON r.session_id=s.id WHERE r.id=?",
            runId);
    base.owns(row.path("tenant_id").asLong(), row.path("environment").asText());
    checkLibraries(db, base, appId, row.path("config_snapshot"));
    var ref = row.path("principal");
    String actor = ref.path("actor").asText(), agent = row.path("agent_key").asText();
    if (actor.startsWith("member_")) {
      var current =
          TenantDirectory.member(
              db, actor, ref.path("version").asLong(), TenantDirectory.organizationEnabled());
      base.owns(current.tenant(), current.environment());
      if (!ref.path("owner").asText().equals(owner(current))) throw Identity.denied();
      Policy.checkAgent(current, agent, row.path("config_snapshot"));
      return current;
    }
    if (actor.startsWith("key:")) {
      var key =
          db.one(
              "SELECT * FROM iris_api_key WHERE id=? AND app_id=? AND status='active' AND"
                  + " (expires_at IS NULL OR expires_at>UTC_TIMESTAMP(3))",
              actor.substring(4),
              appId);
      var access = AuthService.application(db, key);
      access.scope("runs:write");
      boolean allowed = false;
      for (var item : access.app().path("allowed_agents"))
        if (Set.of("*", agent).contains(item.asText())) allowed = true;
      if (!allowed) throw Identity.denied();
      check(base, access, agent, row.path("config_snapshot"));
    }
    return base;
  }
}
