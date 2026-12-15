package dev.iris.server;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import dev.iris.api.*;
import dev.iris.identity.*;
import dev.iris.media.MediaStore;
import dev.iris.spi.Secrets;
import dev.iris.storagejdbc.Database;
import dev.iris.storagejdbc.TenantQuota;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
public class MediaService {
  private final Database db;
  private final ConfigService configs;
  private final Secrets secrets;
  private final MediaStore store;
  private final dev.iris.runtimeredis.RedisSupport redis;
  private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
  private final Set<String> active = ConcurrentHashMap.newKeySet();
  private final String workerId = Json.id("asrworker");

  public MediaService(
      Database db,
      ConfigService configs,
      Secrets secrets,
      dev.iris.runtimeredis.RedisSupport redis) {
    this.db = db;
    this.configs = configs;
    this.secrets = secrets;
    this.redis = redis;
    store = new MediaStore(Path.of(System.getenv().getOrDefault("IRIS_MEDIA_DIR", ".run/media")));
  }

  public ObjectNode create(Access a, JsonNode body) {
    a.scope("media:write");
    String mime = Json.required(body, "mime_type");
    if (mime.startsWith("video/"))
      throw new Failure(422, "UNSUPPORTED_VIDEO", "Iris 不处理原始视频，请在平台侧处理后提交文本或图片");
    long size = body.path("size_bytes").asLong(-1);
    if (size < 1 || size > 10 * 1024 * 1024)
      throw new Failure(413, "MEDIA_SIZE_LIMIT", "文件大小需为 1 字节至 10MB");
    if (!Set.of(
            "image/png",
            "image/jpeg",
            "image/webp",
            "audio/wav",
            "audio/ogg",
            "audio/mpeg",
            "text/plain",
            "application/json",
            "application/zip")
        .contains(mime)) throw new Failure(422, "UNSUPPORTED_MEDIA", "不支持的文件类型");
    var quota = TenantQuota.usage(db, a.tenantId());
    long limit = quota.path("storage_limit_bytes").asLong();
    if (limit > 0 && size > limit - quota.path("storage_used_bytes").asLong())
      throw new Failure(413, "TENANT_STORAGE_LIMIT", "租户可用存储空间不足");
    String id = Json.id("media"), upload = Json.id("upload");
    db.update(
        "INSERT INTO iris_media_ref(id,app_id,upload_id,storage_ref,filename,mime_type,size_bytes)"
            + " VALUES(?,?,?,?,?,?,?)",
        id,
        a.appId(),
        upload,
        id,
        Json.text(body, "filename", "upload"),
        mime,
        size);
    return Json.obj(
        "upload_id",
        upload,
        "resource_ref",
        id,
        "upload_mode",
        "proxy",
        "upload_url",
        "/api/v1/media/uploads/" + upload + "/content",
        "status",
        "uploading");
  }

  /**
   * Import from an operator-mounted registry; the caller supplies an ID, never a filesystem path.
   */
  public ObjectNode register(Access access, JsonNode body) {
    access.scope("media:write");
    if (!body.path("provider").asText().equals("local-registry"))
      throw new Failure(422, "UNSUPPORTED_MEDIA_REGISTRY", "需要已配置的受信媒体来源");
    String directory = System.getenv("IRIS_MEDIA_REGISTRY_DIR");
    if (directory == null || directory.isBlank())
      throw new Failure(503, "MEDIA_REGISTRY_UNAVAILABLE", "尚未配置受信媒体来源");
    String external = Json.required(body, "resource_id");
    if (!external.matches("[A-Za-z0-9_-]{1,64}"))
      throw new Failure(400, "INVALID_MEDIA_REF", "外部资源 ID 无效");
    Path base = Path.of(directory).toAbsolutePath().normalize(),
        manifest = base.resolve(external + ".json"),
        content = base.resolve(external + ".bin");
    try {
      if (Files.isSymbolicLink(manifest)
          || Files.isSymbolicLink(content)
          || !Files.isRegularFile(manifest)
          || !Files.isRegularFile(content)) throw new Failure(404, "MEDIA_NOT_FOUND", "受信媒体资源不存在");
      if (Files.size(manifest) > 16384) throw new Failure(422, "INVALID_MEDIA_MANIFEST", "媒体清单过大");
      var metadata = Json.parse(Files.readString(manifest));
      if (!metadata.path("app_id").asText().equals(access.appId()))
        throw new Failure(404, "MEDIA_NOT_FOUND", "受信媒体资源不在当前应用范围");
      long size = Files.size(content);
      if (size < 1 || size > 10 * 1024 * 1024 || size != metadata.path("size_bytes").asLong(-1))
        throw new Failure(422, "MEDIA_SIZE_MISMATCH", "媒体清单大小不匹配");
      byte[] bytes = Files.readAllBytes(content);
      String digest =
          java.util.HexFormat.of()
              .formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
      if (!digest.equals(metadata.path("sha256").asText()))
        throw new Failure(422, "MEDIA_DIGEST_MISMATCH", "媒体清单摘要不匹配");
      var upload =
          create(
              access,
              Json.obj(
                  "filename",
                  metadata.path("filename").asText(external),
                  "mime_type",
                  metadata.path("mime_type").asText(),
                  "size_bytes",
                  size));
      upload(access, upload.path("upload_id").asText(), new ByteArrayInputStream(bytes));
      var ready = complete(access, upload.path("upload_id").asText());
      var origin =
          Json.obj("provider", "local-registry", "resource_id", external, "sha256", digest);
      db.update(
          "UPDATE iris_media_ref SET origin_json=? WHERE id=?",
          origin.toString(),
          ready.path("id").asText());
      ready.set("origin", origin);
      ready.put("resource_ref", ready.path("id").asText());
      return ready;
    } catch (Failure e) {
      throw e;
    } catch (Exception e) {
      throw new Failure(422, "INVALID_MEDIA_MANIFEST", "受信媒体清单或文件无效");
    }
  }

  public ObjectNode metadata(Access a, String id) {
    a.scope("media:read");
    return db.one(
        "SELECT id,upload_id,filename,mime_type,size_bytes,sha256,status,origin_json FROM"
            + " iris_media_ref WHERE id=? AND app_id=?",
        id,
        a.appId());
  }

  public byte[] skillBundle(Access a, String id) {
    var m = metadata(a, id);
    if (!m.path("status").asText().equals("ready")
        || !m.path("mime_type").asText().equals("application/zip"))
      throw new Failure(422, "INVALID_SKILL_BUNDLE", "需要已校验的 Skill ZIP 资源");
    return store.read(id);
  }

  public ObjectNode upload(Access a, String upload, InputStream in) throws IOException {
    a.scope("media:write");
    var m =
        db.one("SELECT * FROM iris_media_ref WHERE upload_id=? AND app_id=?", upload, a.appId());
    if (!m.path("status").asText().equals("uploading"))
      throw new Failure(409, "UPLOAD_COMPLETE", "已完成的媒体不可覆盖");
    // Receive outside the transaction; only publish bytes while holding the same lock as complete.
    try (var prepared = store.stage(m.path("id").asText(), in, m.path("size_bytes").asLong())) {
      return db.tx(
          () -> {
            var current =
                db.one(
                    "SELECT status,quota_counted FROM iris_media_ref WHERE upload_id=? AND app_id=?"
                        + " FOR UPDATE",
                    upload,
                    a.appId());
            if (!current.path("status").asText().equals("uploading"))
              throw new Failure(409, "UPLOAD_COMPLETE", "已完成的媒体不可覆盖");
            if (current.path("quota_counted").asInt() == 0) {
              TenantQuota.storage(db, a.tenantId(), m.path("size_bytes").asLong());
              db.update(
                  "UPDATE iris_media_ref SET quota_counted=1 WHERE id=?", m.path("id").asText());
            }
            try {
              prepared.commit();
            } catch (IOException e) {
              throw new Failure(500, "MEDIA_STORAGE_ERROR", "媒体对象保存失败");
            }
            return Json.obj("upload_id", upload, "status", "uploaded");
          });
    }
  }

  void eraseLocalFile(String id) {
    store.discardUpload(id);
  }

  public ObjectNode discard(Access a, String upload) {
    a.scope("media:write");
    return db.tx(
        () -> {
          var m =
              db.one(
                  "SELECT * FROM iris_media_ref WHERE upload_id=? AND app_id=? FOR UPDATE",
                  upload,
                  a.appId());
          if (!"uploading".equals(m.path("status").asText()))
            throw new Failure(409, "UPLOAD_COMPLETE", "只能取消未完成的上传");
          if (m.path("quota_counted").asInt() == 1)
            TenantQuota.storage(db, a.tenantId(), -m.path("size_bytes").asLong());
          db.update("DELETE FROM iris_media_ref WHERE id=?", m.path("id").asText());
          store.discardUpload(m.path("id").asText());
          return Json.obj("deleted", true);
        });
  }

  public ObjectNode complete(Access a, String upload) {
    a.scope("media:write");
    return db.tx(
        () -> {
          var m =
              db.one(
                  "SELECT * FROM iris_media_ref WHERE upload_id=? AND app_id=? FOR UPDATE",
                  upload,
                  a.appId());
          if (m.path("status").asText().equals("ready")) return metadata(a, m.path("id").asText());
          if (!m.path("status").asText().equals("uploading"))
            throw new Failure(409, "UPLOAD_COMPLETE", "附件正在清理");
          store.validateType(m.path("id").asText(), m.path("mime_type").asText());
          String hash = store.digest(m.path("id").asText());
          db.update(
              "UPDATE iris_media_ref SET status='ready',sha256=? WHERE id=?",
              hash,
              m.path("id").asText());
          return metadata(a, m.path("id").asText());
        });
  }

  public ObjectNode createTask(Access a, JsonNode body, String runId) {
    a.scope("media:write");
    redis.admission(
        "asr:" + a.appId(), a.app().path("quota").path("requests_per_minute").asInt(60));
    if (!body.path("task_type").asText().equals("asr"))
      throw new Failure(422, "UNSUPPORTED_MODEL_TASK", "当前独立任务支持 ASR");
    var model = configs.published("model", Json.required(body, "model_ref"));
    if (!Set.of("deepseek-asr", "openai-compatible-asr", "mock-asr")
        .contains(model.path("provider").asText()))
      throw new Failure(422, "UNSUPPORTED_MODEL_CAPABILITY", "所选模型不支持独立 ASR");
    String ref = Json.required(body.path("input"), "resource_ref");
    var m = metadata(a, ref);
    if (!m.path("status").asText().equals("ready")
        || !m.path("mime_type").asText().startsWith("audio/"))
      throw new Failure(422, "INVALID_ASR_INPUT", "ASR 需要 ready 音频资源");
    if (body.path("options").has("timestamps")
        && body.path("options").path("timestamps").asBoolean())
      throw new Failure(422, "UNSUPPORTED_MODEL_CAPABILITY", "当前 ASR 不返回分段时间戳");
    String id = Json.id("task");
    db.update(
        "INSERT INTO"
            + " iris_model_task(id,app_id,run_id,task_type,model_version_id,input_json,options_json)"
            + " VALUES(?,?,?,'asr',?,?,?)",
        id,
        a.appId(),
        runId,
        model.path("_version_id").asText(),
        body.path("input").toString(),
        body.path("options").isObject() ? body.path("options").toString() : "{}");
    return task(a, id);
  }

  public ObjectNode task(Access a, String id) {
    a.scope("media:read");
    return db.one("SELECT * FROM iris_model_task WHERE id=? AND app_id=?", id, a.appId());
  }

  @Scheduled(fixedDelay = 500)
  public void tasks() {
    if (active.size() >= 2) return;
    for (var task :
        db.rows(
            "SELECT * FROM iris_model_task WHERE status='queued' ORDER BY created_at,id LIMIT 5")) {
      String id = task.path("id").asText();
      if (!active.add(id)) continue;
      executor.submit(
          () -> {
            try {
              if (db.update(
                      "UPDATE iris_model_task SET"
                          + " status='running',worker_id=?,lease_until=DATE_ADD(UTC_TIMESTAMP(3),INTERVAL"
                          + " 90 SECOND) WHERE id=? AND status='queued'",
                      workerId,
                      id)
                  != 1) return;
              try (var binding =
                  Identity.bind(TenantDirectory.worker(db, task.path("app_id").asText()))) {
                performTask(task);
              }
            } catch (Exception e) {
              db.update(
                  "UPDATE iris_model_task SET status='failed',error_json=?,lease_until=NULL WHERE"
                      + " id=? AND status='running'",
                  Json.obj(
                          "code",
                          e instanceof Failure f ? f.code() : "ASR_ERROR",
                          "message",
                          e instanceof Failure ? e.getMessage() : "ASR 转写失败")
                      .toString(),
                  id);
            } finally {
              active.remove(id);
            }
          });
    }
  }

  @Scheduled(fixedDelay = 15000)
  public void recoverTasks() {
    for (String id : active)
      db.update(
          "UPDATE iris_model_task SET lease_until=DATE_ADD(UTC_TIMESTAMP(3),INTERVAL 90 SECOND)"
              + " WHERE id=? AND worker_id=? AND status='running'",
          id,
          workerId);
    for (var task :
        db.rows(
            "SELECT id FROM iris_model_task WHERE status='running' AND (lease_until IS NULL OR"
                + " lease_until<UTC_TIMESTAMP(3))"))
      db.tx(
          () -> {
            String id = task.path("id").asText();
            int n =
                db.update(
                    "UPDATE iris_model_task SET"
                        + " status='failed',error_json='{\"code\":\"ASR_ATTEMPT_UNKNOWN\",\"message\":\"转写执行中断，已保留原调用记录\"}',lease_until=NULL"
                        + " WHERE id=? AND status='running' AND (lease_until IS NULL OR"
                        + " lease_until<UTC_TIMESTAMP(3))",
                    id);
            if (n > 0)
              db.update(
                  "UPDATE iris_model_call SET"
                      + " status='unknown',error_json='{\"code\":\"WORKER_LOST\"}' WHERE task_id=?"
                      + " AND status='started'",
                  id);
            return null;
          });
  }

  ObjectNode performTask(ObjectNode task) {
    String id = task.path("id").asText();
    var version =
        db.one(
            "SELECT document_json FROM iris_config_version WHERE id=?",
            task.path("model_version_id").asText());
    var model = version.path("document");
    String ref = task.path("input").path("resource_ref").asText();
    var media =
        db.one(
            "SELECT * FROM iris_media_ref WHERE id=? AND app_id=? AND status='ready'",
            ref,
            task.path("app_id").asText());
    String call = Json.id("inference");
    db.tx(
        () -> {
          TenantQuota.reserve(
              db,
              Identity.current().tenant(),
              call,
              "asr",
              model,
              Math.max(1, (media.path("size_bytes").asLong() + 1023) / 1024));

          db.update(
              "INSERT INTO"
                  + " iris_model_call(id,run_id,task_id,call_type,model_version_id,request_snapshot_json)"
                  + " VALUES(?,?,?,'asr',?,?)",
              call,
              Json.text(task, "run_id", null),
              id,
              task.path("model_version_id").asText(),
              task.path("input").toString());
          return null;
        });
    long start = System.nanoTime();
    try {
      ObjectNode result;
      if (model.path("provider").asText().equals("mock-asr"))
        result =
            Json.obj(
                "transcript",
                model.path("transcript").asText("模拟转写"),
                "source_resource_ref",
                ref,
                "duration_ms",
                1000);
      else result = transcribe(media, model);
      TenantQuota.settle(db, call, result.path("usage"));
      db.update(
          "UPDATE iris_model_call SET"
              + " status='succeeded',response_snapshot_json=?,usage_json=?,duration_ms=?,finished_at=UTC_TIMESTAMP(3)"
              + " WHERE id=?",
          result.toString(),
          Json.obj(
                  "audio_duration_ms",
                  result.path("duration_ms"),
                  "cost_status",
                  "provider_not_reported")
              .toString(),
          (System.nanoTime() - start) / 1_000_000,
          call);
      db.update(
          "UPDATE iris_model_task SET"
              + " status='completed',result_json=?,lease_until=NULL,updated_at=UTC_TIMESTAMP(3)"
              + " WHERE id=? AND status='running'",
          result.toString(),
          id);
      return result;
    } catch (Exception e) {
      TenantQuota.release(db, call);
      db.update(
          "UPDATE iris_model_call SET status='failed',error_json=?,finished_at=UTC_TIMESTAMP(3)"
              + " WHERE id=?",
          Json.obj("code", e instanceof Failure f ? f.code() : "ASR_ERROR").toString(),
          call);
      throw e;
    }
  }

  ObjectNode transcribe(JsonNode media, JsonNode model) {
    return dev.iris.modeladapters.ModelClients.asr(model, secrets)
        .transcribe(
            new dev.iris.spi.AsrModelClient.Request(
                (ObjectNode) model,
                media.path("id").asText(),
                media.path("mime_type").asText(),
                store.read(media.path("id").asText())));
  }

  public void validateReply(JsonNode reply, String appId) {
    dev.iris.core.OutputContract.normalize(
        Json.obj(), Json.obj("status", "completed", "reply", reply));
    if (reply.isArray())
      for (var part : reply)
        if (!part.path("type").asText().equals("text")
            && db.count(
                    "SELECT COUNT(*) FROM iris_media_ref WHERE app_id=? AND id=?"
                        + " AND status='ready' AND mime_type LIKE ?",
                    appId,
                    part.path("resource_ref").asText(),
                    part.path("type").asText() + "/%")
                != 1) throw new Failure(422, "INVALID_MODEL_OUTPUT", "reply 媒体引用不存在或不可访问");
  }

  public void resolveTranscript(ArrayNode transcript, String appId, JsonNode config, String runId) {
    for (var message : transcript) {
      JsonNode content = message.path("content");
      if (!content.isArray()) continue;
      ArrayNode converted = Json.arr();
      for (var part : content) {
        String type = part.path("type").asText();
        if (type.equals("text") || type.equals("image_url")) {
          converted.add(part);
          continue;
        }
        var m =
            db.one(
                "SELECT * FROM iris_media_ref WHERE id=? AND app_id=? AND status='ready'",
                part.path("resource_ref").asText(),
                appId);
        if (type.equals("image")) {
          if (!config.path("model").path("vision").asBoolean(false))
            throw new Failure(422, "UNSUPPORTED_MODEL_CAPABILITY", "该模型未启用图片输入");
          converted.add(
              Json.obj(
                  "type",
                  "image_url",
                  "image_url",
                  Json.obj(
                      "url", store.dataUri(m.path("id").asText(), m.path("mime_type").asText()))));
        } else if (type.equals("audio")) {
          String modelRef = config.path("agent").path("asr_model").asText("");
          if (modelRef.isBlank())
            throw new Failure(422, "UNSUPPORTED_MODEL_CAPABILITY", "Agent 未配置 ASR 模型");
          var model =
              config.path("asr").isObject()
                  ? config.path("asr")
                  : configs.published("model", modelRef);
          var cached =
              db.optional(
                  "SELECT result_json FROM iris_model_task WHERE app_id=? AND model_version_id=?"
                      + " AND status='completed' AND"
                      + " JSON_UNQUOTE(JSON_EXTRACT(input_json,'$.resource_ref'))=? ORDER BY"
                      + " created_at DESC LIMIT 1",
                  appId,
                  model.path("_version_id").asText(),
                  m.path("id").asText());
          ObjectNode result;
          if (cached != null) result = (ObjectNode) cached.path("result");
          else {
            String tid = Json.id("task");
            ObjectNode input = Json.obj("resource_ref", m.path("id").asText());
            db.tx(
                () -> {
                  var run = db.one("SELECT * FROM iris_run WHERE id=? FOR UPDATE", runId);
                  if (!run.path("status").asText().equals("running"))
                    throw new Failure(409, "LEASE_LOST", "运行已停止");
                  if (run.path("asr_calls").asInt()
                      >= run.path("budget").path("max_asr_calls").asInt(4))
                    throw new Failure(422, "ASR_CALL_LIMIT", "达到 ASR 调用次数上限");
                  db.update("UPDATE iris_run SET asr_calls=asr_calls+1 WHERE id=?", runId);
                  db.update(
                      "INSERT INTO"
                          + " iris_model_task(id,app_id,run_id,task_type,model_version_id,input_json,options_json,status,worker_id,lease_until)"
                          + " VALUES(?,?,?,'asr',?,?,'{}','running',?,DATE_ADD(UTC_TIMESTAMP(3),INTERVAL"
                          + " 90 SECOND))",
                      tid,
                      appId,
                      runId,
                      model.path("_version_id").asText(),
                      input.toString(),
                      workerId);
                  return null;
                });
            try {
              result = performTask(db.one("SELECT * FROM iris_model_task WHERE id=?", tid));
            } catch (Exception e) {
              db.update(
                  "UPDATE iris_model_task SET status='failed',error_json=? WHERE id=?",
                  Json.obj("code", e instanceof Failure f ? f.code() : "ASR_ERROR").toString(),
                  tid);
              throw e;
            }
          }
          converted.add(
              Json.obj(
                  "type",
                  "text",
                  "text",
                  "[音频转写，source="
                      + m.path("id").asText()
                      + "] "
                      + result.path("transcript").asText()));
        } else if (type.equals("file") && m.path("mime_type").asText().startsWith("text/")) {
          converted.add(
              Json.obj(
                  "type",
                  "text",
                  "text",
                  new String(
                      store.read(m.path("id").asText()), java.nio.charset.StandardCharsets.UTF_8)));
        } else throw new Failure(422, "UNSUPPORTED_MODEL_CAPABILITY", "当前适配器不支持该媒体输入");
      }
      ((ObjectNode) message).set("content", converted);
    }
  }

  public JsonNode traceSnapshot(JsonNode node) {
    if (node.isObject()) {
      ObjectNode copy = Json.obj();
      node.fields()
          .forEachRemaining(
              e -> {
                if (e.getKey().equals("url")
                    && e.getValue().isTextual()
                    && e.getValue().asText().startsWith("data:"))
                  copy.put("media_digest", Json.sha256(e.getValue().asText()));
                else copy.set(e.getKey(), traceSnapshot(e.getValue()));
              });
      return copy;
    }
    if (node.isArray()) {
      ArrayNode a = Json.arr();
      node.forEach(x -> a.add(traceSnapshot(x)));
      return a;
    }
    return node;
  }
}
