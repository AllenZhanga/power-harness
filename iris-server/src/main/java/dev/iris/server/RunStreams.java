package dev.iris.server;

import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.iris.api.*;
import dev.iris.runtimeredis.RedisSupport;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Service
public class RunStreams {
  private final RedisSupport redis;
  private final RunService runs;
  private final AuthService auth;

  public RunStreams(RedisSupport redis, RunService runs, AuthService auth) {
    this.redis = redis;
    this.runs = runs;
    this.auth = auth;
  }

  public void publish(String id, String type, ObjectNode data) {
    try {
      redis.publish(id, type, data.toString());
    } catch (Exception ignored) {
      /* Final DB state remains authoritative. */
    }
  }

  public SseEmitter subscribe(Access access, String id, String cursor) {
    runs.result(access, id);
    var emitter = new SseEmitter(300000L);
    var closed = new java.util.concurrent.atomic.AtomicBoolean();
    emitter.onCompletion(() -> closed.set(true));
    emitter.onTimeout(() -> closed.set(true));
    emitter.onError(e -> closed.set(true));
    Thread.startVirtualThread(
        () -> {
          String after = cursor != null && cursor.matches("[0-9]+-[0-9]+") ? cursor : "0-0";
          long heartbeat = System.nanoTime();
          long authorized = 0;
          Access current = access;
          try {
            emitter.send(SseEmitter.event().name("run.snapshot").data(runs.result(access, id)));
            while (!closed.get()) {
              if (System.nanoTime() - authorized > 1000000000L) {
                current = auth.refresh(access);
                current.scope("runs:read");
                authorized = System.nanoTime();
              }
              var result = runs.result(current, id);
              if (!Set.of("queued", "running").contains(result.path("status").asText())) {
                // Drain emitted deltas before publishing the authoritative final result.
                while (true) {
                  var batch = redis.events(id, after);
                  if (batch.isEmpty()) break;
                  for (var event : batch) {
                    emitter.send(
                        SseEmitter.event()
                            .id(event.id())
                            .name(event.type())
                            .data(Json.parse(event.json())));
                    after = event.id();
                  }
                }
                emitter.send(
                    SseEmitter.event()
                        .name(
                            result.path("status").asText().equals("completed")
                                ? "run.completed"
                                : result.path("status").asText().equals("needs_action")
                                    ? "run.paused"
                                    : "run.stopped")
                        .data(result));
                emitter.complete();
                return;
              }
              for (var event : redis.events(id, after)) {
                emitter.send(
                    SseEmitter.event()
                        .id(event.id())
                        .name(event.type())
                        .data(Json.parse(event.json())));
                after = event.id();
              }
              if (System.nanoTime() - heartbeat > 15000000000L) {
                emitter.send(SseEmitter.event().comment("heartbeat"));
                heartbeat = System.nanoTime();
              }
              Thread.sleep(60);
            }
          } catch (Failure e) {
            try {
              emitter.send(
                  SseEmitter.event()
                      .name("stream.error")
                      .data(
                          Json.obj(
                              "error", Json.obj("code", e.code(), "message", e.getMessage()))));
              emitter.complete();
            } catch (Exception disconnected) {
              emitter.completeWithError(disconnected);
            }
          } catch (Exception e) {
            emitter.completeWithError(e);
          }
        });
    return emitter;
  }
}
