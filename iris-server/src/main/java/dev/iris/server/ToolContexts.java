package dev.iris.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import dev.iris.api.*;
import dev.iris.spi.ToolExecutionContext;
import dev.iris.storagejdbc.Database;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Immutable per-Run attestation from the authenticated platform, outside model context. */
public final class ToolContexts {
  private ToolContexts() {}

  private static final Set<String> OWNED =
      Set.of(
          "version",
          "app_id",
          "tenant_id",
          "environment",
          "session_id",
          "run_id",
          "action_id",
          "idempotency_key",
          "sender_ids",
          "attributes");
  private static final Set<String> CREDENTIALS =
      Set.of(
          "authorization",
          "api_key",
          "access_token",
          "refresh_token",
          "token",
          "password",
          "secret",
          "secret_ref",
          "execution_token",
          "cookie",
          "credentials",
          "headers");

  public static ObjectNode input(JsonNode value) {
    if (value.isMissingNode()) return Json.obj();
    if (!value.isObject() || value.toString().getBytes(StandardCharsets.UTF_8).length > 2048)
      throw new Failure(400, "INVALID_EXECUTION_CONTEXT", "execution_context 需要不超过2048字节的 JSON 对象");
    value
        .fieldNames()
        .forEachRemaining(
            key -> {
              if (OWNED.contains(key))
                throw new Failure(400, "INVALID_EXECUTION_CONTEXT", "执行身份字段由服务生成：" + key);
            });
    credentials(value);
    return (ObjectNode) value.deepCopy();
  }

  private static void credentials(JsonNode value) {
    if (value.isObject())
      value
          .fields()
          .forEachRemaining(
              e -> {
                if (CREDENTIALS.contains(e.getKey().toLowerCase(Locale.ROOT)))
                  throw new Failure(400, "INVALID_EXECUTION_CONTEXT", "执行上下文只接收身份与范围标识，不接收凭据");
                credentials(e.getValue());
              });
    else if (value.isArray()) value.forEach(ToolContexts::credentials);
  }

  public static ObjectNode freeze(Database db, String runId, String actionId) {
    var row =
        db.one(
            "SELECT r.execution_context_json,s.id AS session_id,s.app_id,s.tenant_id,s.environment"
                + " FROM iris_run r JOIN iris_session s ON s.id=r.session_id WHERE r.id=?",
            runId);
    var senders = new TreeSet<String>();
    for (var message :
        db.rows("SELECT sender_id FROM iris_message WHERE run_id=? AND actor='user'", runId))
      senders.add(message.path("sender_id").asText());
    if (!row.path("execution_context").isObject())
      throw new Failure(409, "EXECUTION_CONTEXT_MISSING", "旧运行没有执行上下文，请发起新运行");
    ObjectNode value =
        Json.obj(
            "version",
            1,
            "app_id",
            row.path("app_id"),
            "tenant_id",
            row.path("tenant_id"),
            "environment",
            row.path("environment"),
            "session_id",
            row.path("session_id"),
            "run_id",
            runId,
            "action_id",
            actionId,
            "idempotency_key",
            actionId,
            "sender_ids",
            senders,
            "attributes",
            row.path("execution_context"));
    ToolExecutionContext.header(value);
    return value;
  }
}
