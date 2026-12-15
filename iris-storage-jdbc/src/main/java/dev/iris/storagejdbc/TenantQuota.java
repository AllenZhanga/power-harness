package dev.iris.storagejdbc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.iris.api.*;
import java.math.BigDecimal;
import java.util.List;

/** Tenant-local serialization. Never keep a transaction open across a provider request. */
public final class TenantQuota {
  private TenantQuota() {}

  private static final String MONTH = "DATE_FORMAT(UTC_TIMESTAMP(),'%Y-%m')";
  private static final String TOTALS =
      """
      SELECT t.*,DATE_FORMAT(UTC_TIMESTAMP(),'%Y-%m') AS period,
        COALESCE(m.used_tokens,0) used_tokens,COALESCE(m.estimated_tokens,0) estimated_tokens,
        COALESCE(m.unpriced_tokens,0) unpriced_tokens,COALESCE(m.reserved_tokens,0) reserved_tokens,
        COALESCE(m.used_cost,0) used_cost,COALESCE(m.reserved_cost,0) reserved_cost
      FROM iris_tenant t LEFT JOIN iris_quota_month m ON m.tenant_id=t.id AND m.period=
      """
          + MONTH;

  public static List<ObjectNode> tenants(Database db, boolean multi) {
    return db.rows(TOTALS + " WHERE t.id=1 OR ?=1 ORDER BY t.id", multi ? 1 : 0);
  }

  public static ObjectNode usage(Database db, long tenant) {
    return db.one(TOTALS + " WHERE t.id=?", tenant);
  }

  public static void preflight(Database db, long tenant) {
    check(usage(db, tenant), 1);
  }

  private static void check(ObjectNode row, long requested) {
    if (row.path("enabled").asInt() != 1) throw new Failure(403, "TENANT_DISABLED", "租户已停用");
    long cap = row.path("monthly_token_limit").asLong();
    if (cap > 0
        && requested
            > cap - row.path("used_tokens").asLong() - row.path("reserved_tokens").asLong())
      throw new Failure(429, "TENANT_TOKEN_LIMIT", "本月可用 Token 不足");
    var costCap = row.path("monthly_cost_limit").decimalValue();
    var required = amount(requested, row.path("price_per_million").decimalValue());
    if (costCap.signum() > 0
        && row.path("used_cost")
                .decimalValue()
                .add(row.path("reserved_cost").decimalValue())
                .add(required)
                .compareTo(costCap)
            > 0) throw new Failure(429, "TENANT_COST_LIMIT", "本月费用预算不足");
  }

  private static BigDecimal amount(long tokens, BigDecimal rate) {
    return rate.multiply(BigDecimal.valueOf(tokens)).movePointLeft(6);
  }

  /** A call ID belongs to one actual outbound attempt. A duplicate cannot dispatch again. */
  public static void reserve(
      Database db, long tenant, String id, String kind, JsonNode model, long tokens) {
    if (tokens <= 0) throw new IllegalArgumentException("Invalid reservation");
    db.tx(
        () -> {
          var t =
              db.one(
                  "SELECT *, " + MONTH + " AS period FROM iris_tenant WHERE id=? FOR UPDATE",
                  tenant);
          var period = t.path("period").asText();
          // Take an exclusive upsert lock immediately. INSERT IGNORE would upgrade a shared
          // duplicate-key lock while a settlement waits.
          db.update(
              "INSERT INTO iris_quota_month(tenant_id,period) VALUES(?,?) ON DUPLICATE KEY UPDATE"
                  + " tenant_id=VALUES(tenant_id)",
              tenant,
              period);
          t.setAll(
              db.one(
                  "SELECT * FROM iris_quota_month WHERE tenant_id=? AND period=? FOR UPDATE",
                  tenant,
                  period));
          check(t, tokens);
          var rate = t.path("price_per_million").decimalValue();
          db.update(
              "INSERT INTO iris_quota_call(id,tenant_id,period,kind,model_key,state,tokens,rate)"
                  + " VALUES(?,?,?,?,?,'held',?,?)",
              id,
              tenant,
              period,
              kind,
              model.path("_config_key").asText(""),
              tokens,
              rate);
          db.update(
              "UPDATE iris_quota_month SET"
                  + " reserved_tokens=reserved_tokens+?,reserved_cost=reserved_cost+? WHERE"
                  + " tenant_id=? AND period=?",
              tokens,
              amount(tokens, rate),
              tenant,
              period);
          return null;
        });
  }

  public static long reported(JsonNode usage) {
    if (usage == null) return 0;
    long total = number(usage, "total_tokens");
    long input = Math.max(number(usage, "prompt_tokens"), number(usage, "input_tokens"));
    long output = Math.max(number(usage, "completion_tokens"), number(usage, "output_tokens"));
    return Math.max(total, input + output);
  }

  private static long number(JsonNode node, String field) {
    var n = node.path(field);
    return n.isIntegralNumber()
            && n.canConvertToLong()
            && n.asLong() > 0
            && n.asLong() <= 1_000_000_000L
        ? n.asLong()
        : 0;
  }

  public static void settle(Database db, String id, JsonNode usage) {
    long tokens = reported(usage);
    finish(db, id, tokens > 0 ? "reported" : "estimated", tokens);
  }

  public static void release(Database db, String id) {
    finish(db, id, "failed", 0);
  }

  private static void finish(Database db, String id, String state, long actual) {
    db.tx(
        () -> {
          var c = db.one("SELECT * FROM iris_quota_call WHERE id=? FOR UPDATE", id);
          boolean late = c.path("state").asText().equals("expired");
          if (!late && !c.path("state").asText().equals("held") || late && state.equals("expired"))
            return null;
          long reserved = c.path("tokens").asLong();
          boolean estimate = state.equals("estimated") || state.equals("expired");
          long billable = estimate ? reserved : actual;
          long released = late ? 0 : reserved;
          long delta = billable - (late ? reserved : 0);
          var rate = c.path("rate").decimalValue();
          db.update(
              "UPDATE iris_quota_month SET"
                  + " reserved_tokens=reserved_tokens-?,reserved_cost=reserved_cost-?,used_tokens=used_tokens+?,used_cost=used_cost+?,estimated_tokens=estimated_tokens+?,unpriced_tokens=unpriced_tokens+?"
                  + " WHERE tenant_id=? AND period=?",
              released,
              amount(released, rate),
              delta,
              amount(delta, rate),
              (estimate ? billable : 0) - (late ? reserved : 0),
              rate.signum() == 0 ? delta : 0,
              c.path("tenant_id").asLong(),
              c.path("period").asText());
          db.update("UPDATE iris_quota_call SET state=?,tokens=? WHERE id=?", state, billable, id);
          return null;
        });
  }

  /** Process loss leaves an unknown provider outcome. Retain the budget as an explicit estimate. */
  public static void recover(Database db) {
    for (var entry :
        db.rows(
            "SELECT id FROM iris_quota_call WHERE state='held' AND"
                + " created_at<UTC_TIMESTAMP()-INTERVAL 15 MINUTE ORDER BY created_at LIMIT 100"))
      finish(db, entry.path("id").asText(), "expired", 0);
  }

  /** Same transaction as the asset pointer change. A reduced limit must still allow deletion. */
  public static void storage(Database db, long tenant, long delta) {
    if (delta == 0) return;
    if (db.update(
            "UPDATE iris_tenant SET storage_used_bytes=storage_used_bytes+? WHERE id=? AND"
                + " storage_used_bytes+?>=0 AND (?<0 OR (enabled=1 AND (storage_limit_bytes=0 OR"
                + " storage_used_bytes+?<=storage_limit_bytes)))",
            delta,
            tenant,
            delta,
            delta,
            delta)
        != 1) throw new Failure(413, "TENANT_STORAGE_LIMIT", "租户可用存储空间不足");
  }
}
