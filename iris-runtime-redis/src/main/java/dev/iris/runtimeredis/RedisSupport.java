package dev.iris.runtimeredis;

import dev.iris.api.*;
import java.time.Duration;
import java.util.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

public final class RedisSupport {
  private final StringRedisTemplate redis;

  public RedisSupport(StringRedisTemplate redis) {
    this.redis = redis;
  }

  public void requireAvailable() {
    try {
      redis.execute((org.springframework.data.redis.core.RedisCallback<String>) c -> c.ping());
    } catch (Exception e) {
      throw new Failure(503, "REDIS_UNAVAILABLE", "运行协调暂不可用，请稍后重试");
    }
  }

  public void admission(String appId, int limit) {
    requireAvailable();
    String key = "iris:quota:" + appId + ":" + (System.currentTimeMillis() / 60000);
    Long count =
        redis.execute(
            new DefaultRedisScript<>(
                "local n=redis.call('INCR',KEYS[1]); if n==1 then redis.call('EXPIRE',KEYS[1],65)"
                    + " end; return n",
                Long.class),
            List.of(key));
    if (count != null && count > limit) throw new Failure(429, "RATE_LIMIT", "应用请求频率达到上限");
  }

  public void wake(String id) {
    redis.opsForStream().add("iris:dispatch", Map.of("run_id", id));
    redis.opsForStream().trim("iris:dispatch", 10000);
  }

  public record StreamEvent(String id, String type, String json) {}

  public void publish(String run, String type, String json) {
    String key = "iris:events:" + run;
    redis.opsForStream().add(key, Map.of("type", type, "json", json));
    redis.opsForStream().trim(key, 10000);
    redis.expire(key, Duration.ofDays(1));
  }

  public java.util.List<StreamEvent> events(String run, String after) {
    var records =
        redis
            .opsForStream()
            .read(
                org.springframework.data.redis.connection.stream.StreamReadOptions.empty()
                    .count(100),
                org.springframework.data.redis.connection.stream.StreamOffset.create(
                    "iris:events:" + run,
                    org.springframework.data.redis.connection.stream.ReadOffset.from(after)));
    if (records == null) return java.util.List.of();
    return records.stream()
        .map(
            r ->
                new StreamEvent(
                    r.getId().getValue(),
                    r.getValue().get("type").toString(),
                    r.getValue().get("json").toString()))
        .toList();
  }

  public String take(String key) {
    return redis.opsForValue().getAndDelete("iris:" + key);
  }

  public String get(String key) {
    return redis.opsForValue().get("iris:" + key);
  }

  public void put(String key, String value, Duration ttl) {
    redis.opsForValue().set("iris:" + key, value, ttl);
  }

  public void removeHistory(Set<String> sessions, Set<String> runs) {
    var keys = new ArrayList<String>();
    for (String run : runs) keys.add("iris:events:" + run);
    try (var cursor =
        redis.scan(
            org.springframework.data.redis.core.ScanOptions.scanOptions()
                .match("iris:session_snapshot:*")
                .count(500)
                .build())) {
      cursor.forEachRemaining(
          key -> {
            String[] parts = key.split(":");
            if (parts.length == 4 && sessions.contains(parts[2])) keys.add(key);
          });
    }
    if (!keys.isEmpty()) redis.delete(keys);
    if (!runs.isEmpty()) {
      var stream = redis.opsForStream();
      var records =
          stream.range("iris:dispatch", org.springframework.data.domain.Range.unbounded());
      if (records != null) {
        var matches =
            records.stream()
                .filter(row -> runs.contains(row.getValue().get("run_id")))
                .map(row -> row.getId())
                .toArray(org.springframework.data.redis.connection.stream.RecordId[]::new);
        if (matches.length > 0) stream.delete("iris:dispatch", matches);
      }
    }
  }

  public void delete(String key) {
    redis.delete("iris:" + key);
  }
}
