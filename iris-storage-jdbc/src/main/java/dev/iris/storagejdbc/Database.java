package dev.iris.storagejdbc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import dev.iris.api.*;
import java.util.*;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

public final class Database {
  public final JdbcTemplate jdbc;
  private final TransactionTemplate transaction;

  public Database(JdbcTemplate jdbc, TransactionTemplate transaction) {
    this.jdbc = jdbc;
    this.transaction = transaction;
  }

  public <T> T tx(Supplier<T> work) {
    return transaction.execute(s -> work.get());
  }

  public List<ObjectNode> rows(String sql, Object... args) {
    return jdbc.query(
        sql,
        (rs, n) -> {
          ObjectNode row = Json.obj();
          var md = rs.getMetaData();
          for (int i = 1; i <= md.getColumnCount(); i++) {
            String key = md.getColumnLabel(i);
            Object value = rs.getObject(i);
            if (value == null) row.putNull(key);
            else if (key.endsWith("_json"))
              row.set(key.substring(0, key.length() - 5), Json.parse(value.toString()));
            else if (value instanceof Number number) row.set(key, Json.MAPPER.valueToTree(number));
            else if (value instanceof Boolean bool) row.put(key, bool);
            else row.put(key, value.toString());
          }
          return row;
        },
        args);
  }

  public ObjectNode one(String sql, Object... args) {
    var list = rows(sql, args);
    if (list.isEmpty()) throw new Failure(404, "NOT_FOUND", "找不到当前访问范围内的资源");
    return list.getFirst();
  }

  public ObjectNode optional(String sql, Object... args) {
    var list = rows(sql, args);
    return list.isEmpty() ? null : list.getFirst();
  }

  public int update(String sql, Object... args) {
    return jdbc.update(sql, args);
  }

  public long count(String sql, Object... args) {
    Long n = jdbc.queryForObject(sql, Long.class, args);
    return n == null ? 0 : n;
  }

  public void event(String sessionId, String runId, String type, JsonNode payload) {
    ObjectNode session =
        one("SELECT next_event_seq FROM iris_session WHERE id=? FOR UPDATE", sessionId);
    long seq = session.path("next_event_seq").asLong();
    update(
        "UPDATE iris_session SET"
            + " next_event_seq=next_event_seq+1,version=version+1,updated_at=UTC_TIMESTAMP(3) WHERE"
            + " id=?",
        sessionId);
    update(
        "INSERT INTO iris_session_event(id,session_id,run_id,event_seq,event_type,payload_json)"
            + " VALUES(?,?,?,?,?,?)",
        Json.id("evt"),
        sessionId,
        runId,
        seq,
        type,
        payload.toString());
  }

  public void wake(String runId) {
    update(
        "INSERT INTO iris_outbox(id,aggregate_id,event_type,payload_json) VALUES(?,?,?,?)",
        Json.id("out"),
        runId,
        "run.ready",
        Json.obj("run_id", runId).toString());
  }
}
