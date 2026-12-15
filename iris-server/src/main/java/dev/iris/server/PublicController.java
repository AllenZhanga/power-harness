package dev.iris.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import dev.iris.api.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
public class PublicController {
  private final RunService runs;
  private final MediaService media;
  private final RunStreams streams;
  private final int defaultWaitSeconds;

  public PublicController(
      RunService runs,
      MediaService media,
      RunStreams streams,
      @Value("${iris.api.run-wait-seconds:60}") int defaultWaitSeconds) {
    if (defaultWaitSeconds < 0 || defaultWaitSeconds > 300)
      throw new IllegalArgumentException("iris.api.run-wait-seconds 必须为 0–300 秒");
    this.runs = runs;
    this.media = media;
    this.streams = streams;
    this.defaultWaitSeconds = defaultWaitSeconds;
  }

  @PostMapping("/runs")
  public ResponseEntity<?> run(
      @RequestAttribute Access access,
      @RequestHeader(value = "Idempotency-Key", required = false) String idem,
      @RequestBody JsonNode body,
      @RequestHeader(value = "Prefer", defaultValue = "") String prefer)
      throws InterruptedException {
    int seconds = waitSeconds(prefer);
    var result = runs.submit(access, idem, body);
    return waitResult(access, result, seconds * 1000L);
  }

  int waitSeconds(String prefer) {
    int seconds = defaultWaitSeconds;
    boolean async = false, hasWait = false;
    for (String preference : prefer.split(",")) {
      String[] parts = preference.strip().split("=", 2);
      String name = parts[0].strip().toLowerCase(Locale.ROOT);
      if (name.equals("respond-async") && parts.length == 1) async = true;
      if (!name.equals("wait")) continue;
      if (hasWait || parts.length != 2 || !parts[1].strip().matches("[0-9]{1,3}"))
        throw new Failure(400, "INVALID_WAIT", "Prefer: wait 需要单个 0–300 的整数秒数");
      hasWait = true;
      seconds = Integer.parseInt(parts[1].strip());
      if (seconds > 300) throw new Failure(400, "INVALID_WAIT", "Prefer: wait 范围为 0–300 秒");
    }
    return async ? 0 : seconds;
  }

  ResponseEntity<?> waitResult(Access a, ObjectNode out, long wait) throws InterruptedException {
    long end = System.nanoTime() + wait * 1_000_000;
    while (Set.of("queued", "running").contains(out.path("status").asText())
        && System.nanoTime() < end) {
      TimeUnit.NANOSECONDS.sleep(Math.min(end - System.nanoTime(), 100_000_000L));
      out = runs.result(a, out.path("run_id").asText());
    }
    boolean pending = Set.of("queued", "running").contains(out.path("status").asText());
    return ResponseEntity.status(pending ? 202 : 200)
        .header("Location", "/api/v1/runs/" + out.path("run_id").asText())
        .body(out);
  }

  @GetMapping(value = "/runs/{id}/stream", produces = "text/event-stream")
  public org.springframework.web.servlet.mvc.method.annotation.SseEmitter stream(
      @RequestAttribute Access access,
      @PathVariable String id,
      @RequestHeader(value = "Last-Event-ID", required = false) String cursor,
      HttpServletResponse response) {
    response.setHeader("Cache-Control", "no-cache");
    response.setHeader("X-Accel-Buffering", "no");
    return streams.subscribe(access, id, cursor);
  }

  @GetMapping("/runs/{id}")
  public ObjectNode get(@RequestAttribute Access access, @PathVariable String id) {
    return runs.result(access, id);
  }

  @PostMapping("/runs/{id}/cancel")
  public ObjectNode cancel(
      @RequestAttribute Access access,
      @PathVariable String id,
      @RequestHeader(value = "Idempotency-Key", required = false) String idem) {
    return runs.cancel(access, id, idem);
  }

  @PostMapping("/runs/{id}/actions/{aid}/decision")
  public ObjectNode decision(
      @RequestAttribute Access access,
      @PathVariable String id,
      @PathVariable String aid,
      @RequestHeader(value = "Idempotency-Key", required = false) String idem,
      @RequestBody JsonNode body) {
    return runs.decision(access, id, aid, idem, body);
  }

  @PostMapping("/runs/{id}/actions/{aid}/claim")
  public ObjectNode claim(
      @RequestAttribute Access access,
      @PathVariable String id,
      @PathVariable String aid,
      @RequestHeader(value = "Idempotency-Key", required = false) String idem) {
    return runs.claim(access, id, aid, idem);
  }

  @PostMapping("/runs/{id}/tool-results")
  public ResponseEntity<?> results(
      @RequestAttribute Access access,
      @PathVariable String id,
      @RequestHeader(value = "Idempotency-Key", required = false) String idem,
      @RequestBody JsonNode body) {
    return ResponseEntity.accepted().body(runs.toolResults(access, id, idem, body));
  }

  @PostMapping("/media/registrations")
  public ObjectNode register(@RequestBody JsonNode body) {
    return mutate(
        "media-register",
        body,
        () -> {
          var request =
              ((org.springframework.web.context.request.ServletRequestAttributes)
                      org.springframework.web.context.request.RequestContextHolder
                          .currentRequestAttributes())
                  .getRequest();
          return media.register((Access) request.getAttribute("access"), body);
        });
  }

  @PostMapping("/media/uploads")
  public ObjectNode upload(
      @RequestAttribute Access access,
      @RequestBody JsonNode body,
      @RequestHeader(value = "Idempotency-Key", required = false) String idem) {
    return generic(access, "media-create", idem, body, () -> media.create(access, body));
  }

  @PutMapping("/media/uploads/{id}/content")
  public ObjectNode content(
      @RequestAttribute Access access, @PathVariable String id, HttpServletRequest req)
      throws IOException {
    return media.upload(access, id, req.getInputStream());
  }

  @DeleteMapping("/media/uploads/{id}")
  public ObjectNode discardUpload(@RequestAttribute Access access, @PathVariable String id) {
    return media.discard(access, id);
  }

  @PostMapping("/media/uploads/{id}/complete")
  public ObjectNode complete(@RequestAttribute Access access, @PathVariable String id) {
    return this.mutate(
        "complete",
        Json.obj(),
        () -> {
          return media.complete(access, id);
        });
  }

  @GetMapping("/media/{id}")
  public ObjectNode media(@RequestAttribute Access access, @PathVariable String id) {
    return media.metadata(access, id);
  }

  @PostMapping("/model-tasks")
  public ObjectNode task(
      @RequestAttribute Access access,
      @RequestBody JsonNode body,
      @RequestHeader(value = "Idempotency-Key", required = false) String idem) {
    return generic(
        access, "model-task", idem, body, () -> taskView(media.createTask(access, body, null)));
  }

  @GetMapping("/model-tasks/{id}")
  public ObjectNode task(@RequestAttribute Access access, @PathVariable String id) {
    return taskView(media.task(access, id));
  }

  @PostMapping("/model-tasks/{id}/cancel")
  public ObjectNode cancelTask(@RequestAttribute Access access, @PathVariable String id) {
    return this.mutate(
        "cancelTask",
        Json.obj(),
        () -> {
          access.scope("media:write");
          media.task(access, id);
          runs.db.update(
              "UPDATE iris_model_task SET status='cancelled' WHERE id=? AND status IN"
                  + " ('queued','running')",
              id);
          return taskView(media.task(access, id));
        });
  }

  private ObjectNode taskView(ObjectNode task) {
    ObjectNode view =
        Json.obj("task_id", task.path("id").asText(), "status", task.path("status").asText());
    if (task.hasNonNull("result")) view.set("result", task.path("result"));
    if (task.hasNonNull("error")) view.set("error", task.path("error"));
    return view;
  }

  @PostMapping("/sessions/{id}/close")
  public ObjectNode close(@RequestAttribute Access access, @PathVariable String id) {
    return this.mutate(
        "close",
        Json.obj(),
        () -> {
          access.scope("runs:write");
          return runs.db.tx(
              () -> {
                var s = runs.session(access, id);
                runs.db.one("SELECT id FROM iris_session WHERE id=? FOR UPDATE", id);
                if (s.hasNonNull("active_run_id"))
                  throw new Failure(409, "RUN_IN_PROGRESS", "请先取消或完成活动 Run");
                runs.db.update(
                    "UPDATE iris_session SET status='closed',version=version+1 WHERE id=?", id);
                return Json.obj("session_id", id, "status", "closed");
              });
        });
  }

  @PostMapping("/sessions/{id}/delivery-receipts")
  public ObjectNode receipt(
      @RequestAttribute Access access,
      @PathVariable String id,
      @RequestBody JsonNode body,
      @RequestHeader(value = "Idempotency-Key", required = false) String idem) {
    access.scope("runs:write");
    runs.session(access, id);
    return generic(
        access,
        "receipt:" + id,
        idem,
        body,
        () -> {
          String reply = Json.required(body, "reply_id"), status = Json.required(body, "status");
          if (!Set.of("delivered", "failed", "edited").contains(status))
            throw new Failure(400, "INVALID_RECEIPT", "交付状态无效");
          var row =
              runs.db.one(
                  "SELECT * FROM iris_reply WHERE id=? AND session_id=? FOR UPDATE", reply, id);
          JsonNode actual = body.has("content") ? body.get("content") : row.path("parts");
          media.validateReply(actual, access.appId());
          if (status.equals("edited") && !body.has("content"))
            throw new Failure(400, "ACTUAL_CONTENT_REQUIRED", "人工修改需传实际发送内容");
          runs.db.update(
              "INSERT INTO"
                  + " iris_delivery_receipt(id,reply_id,receipt_key,status,actual_parts_json,external_message_id)"
                  + " VALUES(?,?,?,?,?,?)",
              Json.id("receipt"),
              reply,
              idem,
              status,
              actual.toString(),
              Json.text(body, "external_message_id", null));
          runs.db.update("UPDATE iris_reply SET delivery_status=? WHERE id=?", status, reply);
          if (!status.equals("failed")) {
            if (runs.db.count("SELECT COUNT(*) FROM iris_message WHERE source_reply_id=?", reply)
                == 0) {
              long seq =
                  runs.db
                      .one("SELECT next_event_seq FROM iris_session WHERE id=? FOR UPDATE", id)
                      .path("next_event_seq")
                      .asLong();
              runs.db.update(
                  "INSERT INTO"
                      + " iris_message(id,session_id,run_id,actor,parts_json,content_hash,source_reply_id,message_seq)"
                      + " VALUES(?,?,?,'assistant',?,?,?,?)",
                  Json.id("msg"),
                  id,
                  row.path("run_id").asText(),
                  actual.toString(),
                  Json.sha256(Json.canonical(actual)),
                  reply,
                  seq);
            } else
              runs.db.update(
                  "UPDATE iris_message SET parts_json=?,content_hash=? WHERE source_reply_id=?",
                  actual.toString(),
                  Json.sha256(Json.canonical(actual)),
                  reply);
          }
          runs.db.event(
              id,
              row.path("run_id").asText(),
              "reply." + status,
              Json.obj("reply_id", reply, "actual_content", actual));
          return Json.obj("reply_id", reply, "status", status);
        });
  }

  ObjectNode mutate(String operation, JsonNode body, java.util.function.Supplier<ObjectNode> work) {
    var attributes =
        (org.springframework.web.context.request.ServletRequestAttributes)
            org.springframework.web.context.request.RequestContextHolder.currentRequestAttributes();
    var request = attributes.getRequest();
    ObjectNode result =
        generic(
            (Access) request.getAttribute("access"),
            "http:" + request.getMethod() + ":" + request.getRequestURI() + ":" + operation,
            request.getHeader("Idempotency-Key"),
            body,
            work);
    if (operation.equals("execute") || operation.equals("replay"))
      return runs.db.one(
          "SELECT * FROM iris_test_execution WHERE id=?", result.path("id").asText());
    return result;
  }

  ObjectNode generic(
      Access a,
      String scope,
      String idem,
      JsonNode body,
      java.util.function.Supplier<ObjectNode> work) {
    runs.key(idem);
    return runs.db.tx(
        () -> {
          runs.lockApp(a);
          var old = runs.dedup(a, scope, idem, body);
          if (old != null)
            return old.hasNonNull("response_ciphertext")
                ? (ObjectNode)
                    Json.parse(runs.crypt(old.path("response_ciphertext").asText(), false))
                : (ObjectNode) old.path("response");
          var out = work.get();
          runs.remember(
              a,
              scope,
              idem,
              body,
              DeletionLedger.target(out),
              null,
              runs.crypt(out.toString(), true));
          return out;
        });
  }
}
