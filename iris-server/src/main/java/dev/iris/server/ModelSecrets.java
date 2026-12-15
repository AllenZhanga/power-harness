package dev.iris.server;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.iris.api.*;
import dev.iris.identity.Identity;
import dev.iris.modeladapters.ModelEndpoints;
import dev.iris.spi.Secrets;
import dev.iris.storagejdbc.Database;
import java.security.*;
import java.util.*;
import javax.crypto.Cipher;
import javax.crypto.spec.*;

/** Model-only credentials. The colon keeps these references outside the file secret namespace. */
final class ModelSecrets implements Secrets {
  private static final String PREFIX = "model-key:";
  private static final SecureRandom RANDOM = new SecureRandom();
  private final Database db;
  private final Secrets files;

  ModelSecrets(Database db, Secrets files) {
    this.db = db;
    this.files = files;
  }

  @Override
  public String resolve(String reference) {
    if (reference.startsWith(PREFIX)) throw Identity.denied();
    return files.resolve(reference);
  }

  // Called inside the same transaction as the version write.
  void prepare(String configId, ObjectNode model, JsonNode key) {
    String ref = model.path("secret_ref").asText("");
    if (key.isMissingNode() || (key.isTextual() && key.textValue().isEmpty())) {
      if (ref.startsWith(PREFIX)) read(ref, model, configId);
      else if (!ref.isEmpty() && (!ref.matches("[a-zA-Z0-9_-]{1,64}") || ref.startsWith("sk-")))
        throw new Failure(422, "SECRET_REF_INVALID", "请在 API Key 输入框填写密钥，引用仅填写部署端名称");
      return;
    }
    if (!key.isTextual() || !key.textValue().matches("[!-~]{1,4096}"))
      throw new Failure(422, "INVALID_MODEL_KEY", "API Key 不能包含空格或换行，最多 4096 个字符");
    String id = PREFIX + UUID.randomUUID();
    model.put("secret_ref", id);
    String ciphertext = crypt(key.textValue(), true, context(id, configId, model));
    db.update(
        "INSERT INTO iris_model_credential(id,config_id,ciphertext) VALUES(?,?,?)",
        id,
        configId,
        ciphertext);
  }

  void discardUnused(String configId, JsonNode oldDoc, JsonNode newDoc) {
    String ref = oldDoc.path("secret_ref").asText("");
    if (!ref.startsWith(PREFIX) || ref.equals(newDoc.path("secret_ref").asText())) return;
    db.update(
        "DELETE FROM iris_model_credential WHERE id=? AND config_id=? AND NOT EXISTS"
            + " (SELECT 1 FROM iris_config_version WHERE config_id=? AND"
            + " JSON_UNQUOTE(JSON_EXTRACT(document_json,'$.secret_ref'))=?)",
        ref,
        configId,
        configId,
        ref);
  }

  @Override
  public String resolveModel(JsonNode model) {
    String ref = model.path("secret_ref").asText("");
    return ref.startsWith(PREFIX) ? read(ref, model, null) : Secrets.super.resolveModel(model);
  }

  private String read(String ref, JsonNode model, String expectedConfig) {
    var user = Identity.current();
    var row =
        db.optional(
            "SELECT k.config_id,k.ciphertext FROM iris_model_credential k"
                + " JOIN iris_config c ON c.id=k.config_id WHERE k.id=? AND c.kind='model'"
                + " AND c.tenant_id=? AND c.environment=?",
            ref,
            user.tenant(),
            user.environment());
    if (row == null
        || (expectedConfig != null && !expectedConfig.equals(row.path("config_id").asText())))
      throw unavailable();
    return crypt(
        row.path("ciphertext").asText(),
        false,
        context(ref, row.path("config_id").asText(), model));
  }

  // A credential can be shared by several versions. Rewrap each row only once in the
  // same transaction as its owner. Never fall back to another environment on a normal read.
  void moveEnvironment(String target) {
    var user = Identity.current();
    for (var key :
        db.rows(
            "SELECT k.id,k.config_id,k.ciphertext FROM iris_model_credential k JOIN iris_config c"
                + " ON c.id=k.config_id WHERE c.tenant_id=? AND BINARY c.environment=? FOR UPDATE",
            user.tenant(),
            user.environment())) {
      String ref = key.path("id").asText();
      String config = key.path("config_id").asText();
      var version =
          db.optional(
              "SELECT document_json FROM iris_config_version WHERE config_id=?"
                  + " AND JSON_UNQUOTE(JSON_EXTRACT(document_json,'$.secret_ref'))=? LIMIT 1",
              config,
              ref);
      if (version == null) throw new IllegalStateException("模型密钥缺少关联版本，配置 " + config);
      var model = version.path("document");
      String plain = crypt(key.path("ciphertext").asText(), false, context(ref, config, model));
      String wrapped = crypt(plain, true, context(ref, config, model, target));
      db.update(
          "UPDATE iris_model_credential SET ciphertext=? WHERE id=? AND config_id=?",
          wrapped,
          ref,
          config);
    }
  }

  private String context(String ref, String configId, JsonNode model) {
    return context(ref, configId, model, Identity.current().environment());
  }

  private String context(String ref, String configId, JsonNode model, String environment) {
    var user = Identity.current();
    String provider = Json.required(model, "provider");
    String base =
        provider.equals("deepseek-asr")
            ? "https://api.deepseek.com/v1/tools/asr"
            : ModelEndpoints.base(model);
    return Json.stringify(
        List.of("iris-model-key-v1", user.tenant(), environment, configId, ref, provider, base));
  }

  private String crypt(String value, boolean encrypt, String context) {
    String master = files.resolve("encryption-key");
    if (master.isBlank()) throw unavailable();
    var key =
        new SecretKeySpec(
            HexFormat.of().parseHex(Json.sha256("iris-model-key-v1:" + master)), "AES");
    try {
      var cipher = Cipher.getInstance("AES/GCM/NoPadding");
      byte[] data = encrypt ? value.getBytes(UTF_8) : Base64.getDecoder().decode(value);
      if (!encrypt && data.length < 28) throw unavailable();
      byte[] nonce = encrypt ? new byte[12] : Arrays.copyOf(data, 12);
      if (encrypt) RANDOM.nextBytes(nonce);
      cipher.init(
          encrypt ? Cipher.ENCRYPT_MODE : Cipher.DECRYPT_MODE,
          key,
          new GCMParameterSpec(128, nonce));
      cipher.updateAAD(context.getBytes(UTF_8));
      if (!encrypt) return new String(cipher.doFinal(data, 12, data.length - 12), UTF_8);
      byte[] encrypted = cipher.doFinal(data);
      return Base64.getEncoder()
          .encodeToString(
              java.nio.ByteBuffer.allocate(12 + encrypted.length)
                  .put(nonce)
                  .put(encrypted)
                  .array());
    } catch (GeneralSecurityException | IllegalArgumentException e) {
      throw unavailable();
    }
  }

  private Failure unavailable() {
    return new Failure(422, "MODEL_KEY_UNAVAILABLE", "此模型或 API 地址无法使用原密钥，请重新填写 API Key");
  }
}
