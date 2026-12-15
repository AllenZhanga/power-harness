package dev.iris.server;

import static org.junit.jupiter.api.Assertions.*;

import dev.iris.api.*;
import dev.iris.authorization.Policy;
import dev.iris.identity.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class IdentityPolicyTest {
  private Identity user(String... grants) {
    return new Identity(1, "test", "member_a", "alice", Set.of(grants), Json.obj(), 5);
  }

  @Test
  void bindingsRestoreAndFailClosed() {
    assertThrows(Failure.class, Identity::current);
    var alice = user("agent.execute");
    try (var first = Identity.bind(alice)) {
      try (var second = Identity.bind(Identity.system(2, "prod"))) {
        assertThrows(Failure.class, () -> Identity.current().owns(1, "prod"));
        assertThrows(Failure.class, () -> Identity.current().owns(2, "test"));
      }
      assertSame(alice, Identity.current());
    }
    assertThrows(Failure.class, Identity::current);
  }

  @Test
  void dependencyPermissionsAreConjunctive() {
    var tool = Json.obj("name", "query", "_config_key", "lookup");
    var kb =
        Json.obj(
            "name",
            "search_knowledge",
            "_version_id",
            "kt_frozen",
            "parameters",
            Json.obj("knowledge_ids", List.of("kb_1", "kb_2")));
    var snapshot = Json.obj("tools", List.of(tool, kb));
    var alice =
        user(
            "agent.execute:helper",
            "tool.execute:lookup",
            "knowledge.read:kb_1",
            "knowledge.read:kb_2");
    Policy.checkAgent(alice, "helper", snapshot);
    assertThrows(Failure.class, () -> Policy.checkAgent(alice, "other", snapshot));
    var limited = user("agent.execute:helper", "tool.execute:lookup", "knowledge.read:kb_1");
    assertThrows(Failure.class, () -> Policy.checkAgent(limited, "helper", snapshot));
    assertNotEquals(RunAuthority.owner(alice), RunAuthority.owner(limited));
    assertThrows(
        Failure.class,
        () ->
            Policy.checkTool(
                user("knowledge.read"),
                Json.obj("name", "search_knowledge", "_version_id", "ver_custom")));
    assertFalse(Policy.valid("*"));
    assertFalse(Policy.valid("history.read:someone"));
  }

  @Test
  void clientScopesAreIndependentFromMembership() {
    var access =
        new Access("app", 1, "test", false, "key", Json.obj("scopes", List.of("runs:write")));
    var tool = Json.obj("name", "update", "effect", "write");
    var kb = Json.obj("name", "read_knowledge", "_version_id", "kt_a");
    for (var cfg : List.of(tool, kb)) {
      var snapshot = Json.obj("tools", List.of(cfg));
      assertThrows(
          Failure.class,
          () -> RunAuthority.check(Identity.system(1, "test"), access, "helper", snapshot));
    }
  }
}
