package dev.iris.server;

import com.fasterxml.jackson.databind.node.*;
import dev.iris.api.*;
import dev.iris.core.*;
import dev.iris.identity.*;
import dev.iris.modeladapters.*;
import dev.iris.runtimeredis.RedisSupport;
import dev.iris.spi.*;
import dev.iris.storagejdbc.Database;
import dev.iris.tools.JavaToolRegistry;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
public class RuntimeWorker {
  private final Database db;
  private final RedisSupport redis;
  private final Secrets secrets;
  private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
  private final Set<String> active = ConcurrentHashMap.newKeySet();
  private final String worker = Json.id("worker");
  private final ConfigService configs;
  private final MediaService media;
  private final SessionSnapshots snapshots;
  private final JavaToolRegistry javaTools;
  private final RunStreams streams;

  public RuntimeWorker(
      Database db,
      RedisSupport redis,
      Secrets secrets,
      MediaService media,
      SessionSnapshots snapshots,
      JavaToolRegistry javaTools,
      RunStreams streams,
      ConfigService configs) {
    this.configs = configs;
    this.db = db;
    this.redis = redis;
    this.secrets = secrets;
    this.media = media;
    this.snapshots = snapshots;
    this.javaTools = javaTools;
    this.streams = streams;
  }

  private static final int SLOTS = 4;
  private static final String ELIGIBLE =
      """
      FROM iris_run r JOIN iris_session s ON s.id=r.session_id
      WHERE (s.active_run_id IS NULL OR s.active_run_id=r.id)
        AND ((r.status='running' AND r.lease_until<UTC_TIMESTAMP(3))
          OR (r.status='queued' AND (s.active_run_id=r.id OR NOT EXISTS (
            SELECT 1 FROM iris_run earlier WHERE earlier.session_id=r.session_id
              AND earlier.run_seq<r.run_seq AND earlier.status IN ('queued','running','needs_action')
              AND NOT (earlier.status='needs_action' AND earlier.stop_reason <=> 'approval_required')
          ))))
      """;
  private long lastTenant;
  private long nextPoll = System.nanoTime();

  List<ObjectNode> candidates() {
    if (!Identity.multiEnabled())
      return db.rows(
          "SELECT r.id,s.tenant_id "
              + ELIGIBLE
              + " AND s.tenant_id=1 ORDER BY r.created_at,r.id LIMIT 20");
    return fairCandidates(lastTenant);
  }

  // Select eligible tenants before taking any per-tenant queue limit. A single backlog must
  // not hide a later arrival. Cursor advances on dispatch; claims still fence competing nodes.
  List<ObjectNode> fairCandidates(long after) {
    var tenants =
        db.rows(
            "SELECT s.tenant_id "
                + ELIGIBLE
                + " GROUP BY s.tenant_id ORDER BY (s.tenant_id<=?),s.tenant_id LIMIT ?",
            after,
            SLOTS);
    var queues = new ArrayList<List<ObjectNode>>();
    for (var tenant : tenants)
      queues.add(
          db.rows(
              "SELECT r.id,s.tenant_id "
                  + ELIGIBLE
                  + " AND s.tenant_id=? ORDER BY r.created_at,r.id LIMIT ?",
              tenant.path("tenant_id").asLong(),
              SLOTS));
    var ready = new ArrayList<ObjectNode>();
    for (int i = 0; i < SLOTS; i++)
      for (var queue : queues) if (queue.size() > i) ready.add(queue.get(i));
    return ready;
  }

  @Scheduled(fixedDelay = 50)
  public void tick() {
    if (active.size() >= SLOTS || System.nanoTime() - nextPoll < 0) return;
    var ready = candidates();
    if (ready.isEmpty()) {
      nextPoll = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(300);
      return;
    }
    for (var candidate : ready) {
      String id = candidate.path("id").asText();
      if (active.size() >= SLOTS) break;
      if (!active.add(id)) continue;
      lastTenant = candidate.path("tenant_id").asLong();
      executor.submit(
          () -> {
            try {
              RunLease lease = claim(id);
              if (lease != null) {
                try (var binding = Identity.bind(RunAuthority.forLease(lease))) {
                  var port = open(lease);
                  ModelClient model = ModelClients.chat(port.config.path("model"), secrets);
                  new AgentRuntime(model).run(port);
                }
              }
            } catch (Exception e) {
              org.slf4j.LoggerFactory.getLogger(getClass())
                  .error("run={} worker_error={}", id, e.getClass().getSimpleName());
              db.tx(
                  () -> {
                    var r = db.one("SELECT * FROM iris_run WHERE id=? FOR UPDATE", id);
                    if (r.path("worker_id").asText().equals(worker)
                        && r.path("status").asText().equals("running")) {
                      db.update(
                          "UPDATE iris_run SET status=?,stop_reason=?,error_json=?,lease_until=NULL"
                              + " WHERE id=?",
                          e instanceof Failure f && f.code().endsWith("LIMIT")
                              ? "limit_reached"
                              : "failed",
                          e instanceof Failure f ? f.code() : "INITIALIZATION_ERROR",
                          Json.obj(
                                  "code",
                                  e instanceof Failure f ? f.code() : "INITIALIZATION_ERROR",
                                  "message",
                                  e instanceof Failure ? e.getMessage() : "运行初始化失败")
                              .toString(),
                          id);
                      ActionStore.cancelUnstarted(db, id);
                      db.update(
                          "UPDATE iris_session SET active_run_id=NULL WHERE id=? AND"
                              + " active_run_id=?",
                          r.path("session_id").asText(),
                          id);
                    }
                    return null;
                  });
            } finally {
              active.remove(id);
            }
          });
    }
  }

  @Scheduled(fixedDelay = 10000)
  public void heartbeat() {
    for (String id : active)
      db.update(
          "UPDATE iris_run SET lease_until=DATE_ADD(UTC_TIMESTAMP(3),INTERVAL 60 SECOND) WHERE id=?"
              + " AND worker_id=? AND status='running' AND lease_until>UTC_TIMESTAMP(3)",
          id,
          worker);
  }

  @Scheduled(fixedDelay = 1000)
  public void outbox() {
    for (var event :
        db.rows("SELECT * FROM iris_outbox WHERE status='pending' ORDER BY created_at,id LIMIT 30"))
      try {
        redis.wake(event.path("aggregate_id").asText());
        db.update(
            "UPDATE iris_outbox SET status='sent',attempts=attempts+1 WHERE id=?",
            event.path("id").asText());
      } catch (Exception e) {
        return;
      }
  }

  @Scheduled(fixedDelay = 2000)
  public void expireApprovals() {
    ActionApprovals.expire(db);
  }

  @Scheduled(fixedDelay = 15000)
  public void expireClaims() {
    for (var a :
        db.rows(
            "SELECT * FROM iris_action WHERE status='executing' AND execution_mode='caller' AND"
                + " claim_until<UTC_TIMESTAMP(3)"))
      db.tx(
          () -> {
            db.one(
                "SELECT id FROM iris_session WHERE id=? FOR UPDATE", a.path("session_id").asText());
            int changed =
                db.update(
                    "UPDATE iris_action SET status='unknown',version=version+1 WHERE id=? AND"
                        + " status='executing' AND claim_until<UTC_TIMESTAMP(3)",
                    a.path("id").asText());
            if (changed > 0)
              db.event(
                  a.path("session_id").asText(),
                  a.path("run_id").asText(),
                  "action.unknown",
                  Json.obj("action_id", a.path("id").asText(), "reason", "claim_timeout"));
            return null;
          });
  }

  RunExecution open(RunLease lease) {
    return new RunExecution(
        lease, snapshots.load(lease.sessionId()), configs, secrets, media, javaTools, streams);
  }

  RunLease claim(String id) {
    return db.tx(
        () -> {
          var run = db.optional("SELECT * FROM iris_run WHERE id=?", id);
          if (run == null) return null;
          String sid = run.path("session_id").asText();
          var session = db.one("SELECT * FROM iris_session WHERE id=? FOR UPDATE", sid);
          run = db.one("SELECT * FROM iris_run WHERE id=? FOR UPDATE", id);
          String current = session.path("active_run_id").asText("");
          if (!current.isBlank() && !current.equals(id)) return null;
          if (run.path("status").asText().equals("queued")) {
            if (current.isBlank()
                && db.optional(
                        "SELECT id FROM iris_run WHERE session_id=? AND run_seq<? AND status IN"
                            + " ('queued','running','needs_action') AND NOT (status='needs_action'"
                            + " AND stop_reason <=> 'approval_required') LIMIT 1 FOR UPDATE",
                        sid,
                        run.path("run_seq").asLong())
                    != null) return null;
          } else if (run.path("status").asText().equals("running")) {
            if (db.count(
                    "SELECT COUNT(*) FROM iris_run WHERE id=? AND lease_until<UTC_TIMESTAMP(3)", id)
                == 0) return null;
            // A request in flight has already consumed its reserved attempt. Never silently replay
            // a side effect.
            db.update(
                "UPDATE iris_model_call SET"
                    + " status='unknown',error_json='{\"code\":\"WORKER_LOST\"}' WHERE run_id=? AND"
                    + " status='started'",
                id);
            db.update(
                "UPDATE iris_action SET status='unknown',version=version+1 WHERE run_id=? AND"
                    + " status='executing' AND execution_mode<>'caller'",
                id);
            if (db.count("SELECT COUNT(*) FROM iris_action WHERE run_id=? AND status='unknown'", id)
                    > 0
                && db.count(
                        "SELECT COUNT(*) FROM iris_action WHERE run_id=? AND status IN"
                            + " ('awaiting_approval','requested')",
                        id)
                    == 0) {
              db.update(
                  "UPDATE iris_run SET status='needs_action',stop_reason='execution_unknown' WHERE"
                      + " id=?",
                  id);
              return null;
            }
          } else return null;
          long token = run.path("fencing_token").asLong() + 1;
          db.update(
              "UPDATE iris_run SET"
                  + " status='running',worker_id=?,fencing_token=?,lease_until=DATE_ADD(UTC_TIMESTAMP(3),INTERVAL"
                  + " 60 SECOND),version=version+1 WHERE id=?",
              worker,
              token,
              id);
          db.update("UPDATE iris_session SET active_run_id=? WHERE id=?", id, sid);
          db.event(sid, id, "run.started", Json.obj("worker_id", worker, "fencing_token", token));
          return new RunLease(db, worker, id, sid, session.path("app_id").asText(), token);
        });
  }
}
