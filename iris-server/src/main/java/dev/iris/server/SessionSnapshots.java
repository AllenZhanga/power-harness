package dev.iris.server;

import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.iris.api.Json;
import dev.iris.runtimeredis.RedisSupport;
import dev.iris.storagejdbc.Database;
import java.time.Duration;
import org.springframework.stereotype.Service;

/** Versioned hot snapshots; MySQL remains authoritative when Redis loses its cache. */
@Service
public final class SessionSnapshots {
  private final Database db;
  private final RedisSupport redis;

  public SessionSnapshots(Database db, RedisSupport redis) {
    this.db = db;
    this.redis = redis;
  }

  public ObjectNode load(String id) {
    long version =
        db.one("SELECT version FROM iris_session WHERE id=?", id).path("version").asLong();
    try {
      String cached = redis.get("session_snapshot:" + id + ":" + version);
      if (cached != null) return (ObjectNode) Json.parse(cached);
    } catch (Exception ignored) {
      // Reconstruct from durable storage if a cache entry is unavailable.
    }
    ObjectNode session = db.one("SELECT * FROM iris_session WHERE id=?", id);
    try {
      redis.put(
          "session_snapshot:" + id + ":" + session.path("version").asLong(),
          session.toString(),
          Duration.ofMinutes(5));
    } catch (Exception ignored) {
      // Cache writes never decide whether a durable Run can execute.
    }
    return session;
  }
}
