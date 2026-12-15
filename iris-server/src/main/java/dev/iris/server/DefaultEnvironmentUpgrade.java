package dev.iris.server;

import dev.iris.identity.Identity;
import dev.iris.storagejdbc.Database;
import java.util.List;

/** Shared by external MySQL installs (no Flyway) and managed installs. */
final class DefaultEnvironmentUpgrade {
  private DefaultEnvironmentUpgrade() {}

  private static final List<String> SCOPED_TABLES =
      List.of(
          "iris_client_app",
          "iris_config",
          "iris_knowledge_base",
          "iris_session",
          "iris_test_case",
          "iris_test_execution",
          "iris_audit");

  static void apply(Database db, ModelSecrets secrets) {
    db.tx(
        () -> {
          // The tenant row is also the completion marker. Competing starters see the committed
          // name.
          for (var tenant :
              db.rows(
                  "SELECT id FROM iris_tenant WHERE BINARY environment='test' ORDER BY id FOR"
                      + " UPDATE")) {
            long id = tenant.path("id").asLong();
            String target = Identity.DEFAULT_ENVIRONMENT;
            try (var scope = Identity.bind(Identity.system(id, "test"))) {
              for (String table : SCOPED_TABLES) {
                if (db.optional(
                        "SELECT id FROM " + table + " WHERE tenant_id=? AND environment=? LIMIT 1",
                        id,
                        target)
                    != null)
                  throw new IllegalStateException(
                      "环境迁移冲突，租户 " + id + " 在 " + table + " 已有 default 数据");
              }
              secrets.moveEnvironment(target);
              for (String table : SCOPED_TABLES) {
                // Session caches are versioned. Invalidate only the migrated snapshots.
                String invalidate = table.equals("iris_session") ? ",version=version+1" : "";
                db.update(
                    "UPDATE "
                        + table
                        + " SET environment=?"
                        + invalidate
                        + " WHERE tenant_id=? AND BINARY environment='test'",
                    target,
                    id);
              }
              db.update("UPDATE iris_tenant SET environment=? WHERE id=?", target, id);
            }
          }
          return null;
        });
  }
}
