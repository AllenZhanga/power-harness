package dev.iris.media;

import dev.iris.api.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;

public final class MediaStore {
  private final Path directory;

  public MediaStore(Path directory) {
    this.directory = directory.toAbsolutePath().normalize();
    try {
      Files.createDirectories(this.directory);
    } catch (IOException e) {
      throw new IllegalStateException("Cannot initialize media storage");
    }
  }

  private Path path(String id) {
    if (!id.matches("[A-Za-z0-9_]{1,64}")) throw new Failure(400, "INVALID_MEDIA_REF", "资源标识无效");
    return directory.resolve(id);
  }

  public final class PreparedUpload implements AutoCloseable {
    private final Path temporary;
    private final Path destination;

    private PreparedUpload(Path temporary, Path destination) {
      this.temporary = temporary;
      this.destination = destination;
    }

    /** Caller must hold the media row lock and recheck that upload is still permitted. */
    public void commit() throws IOException {
      Files.move(
          temporary,
          destination,
          StandardCopyOption.REPLACE_EXISTING,
          StandardCopyOption.ATOMIC_MOVE);
    }

    @Override
    public void close() throws IOException {
      Files.deleteIfExists(temporary);
    }
  }

  public PreparedUpload stage(String id, InputStream input, long expectedSize) throws IOException {
    Path destination = path(id);
    Path temp = directory.resolve(id + ".tmp_" + UUID.randomUUID());
    try (var out = Files.newOutputStream(temp)) {
      byte[] buffer = new byte[8192];
      long count = 0;
      int n;
      while ((n = input.read(buffer)) != -1) {
        count += n;
        if (count > 10 * 1024 * 1024 || count > expectedSize)
          throw new Failure(413, "MEDIA_SIZE_LIMIT", "媒体超过声明大小或 10MB 上限");
        out.write(buffer, 0, n);
      }
      if (count != expectedSize) throw new Failure(422, "MEDIA_SIZE_MISMATCH", "实际大小与声明大小不符");
    } catch (Exception e) {
      Files.deleteIfExists(temp);
      throw e;
    }
    return new PreparedUpload(temp, destination);
  }

  public void discardUpload(String id) {
    try {
      Files.deleteIfExists(path(id));
    } catch (IOException e) {
      throw new Failure(500, "MEDIA_STORAGE_ERROR", "无法清理未完成上传");
    }
  }

  public byte[] read(String id) {
    try {
      return Files.readAllBytes(path(id));
    } catch (IOException e) {
      throw new Failure(404, "MEDIA_NOT_FOUND", "媒体对象不存在");
    }
  }

  public String dataUri(String id, String mime) {
    return "data:" + mime + ";base64," + Base64.getEncoder().encodeToString(read(id));
  }

  public String digest(String id) {
    try {
      return HexFormat.of()
          .formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(read(id)));
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  public void validateType(String id, String mime) {
    byte[] bytes = read(id);
    boolean valid;
    if (mime.equals("image/png"))
      valid =
          bytes.length > 8
              && bytes[0] == (byte) 137
              && bytes[1] == 80
              && bytes[2] == 78
              && bytes[3] == 71;
    else if (mime.equals("image/jpeg"))
      valid = bytes.length > 3 && bytes[0] == (byte) 255 && bytes[1] == (byte) 216;
    else if (mime.equals("image/webp"))
      valid =
          bytes.length > 12
              && new String(bytes, 0, 4, java.nio.charset.StandardCharsets.US_ASCII).equals("RIFF")
              && new String(bytes, 8, 4, java.nio.charset.StandardCharsets.US_ASCII).equals("WEBP");
    else if (mime.equals("audio/wav"))
      valid =
          bytes.length > 12
              && new String(bytes, 0, 4, java.nio.charset.StandardCharsets.US_ASCII).equals("RIFF")
              && new String(bytes, 8, 4, java.nio.charset.StandardCharsets.US_ASCII).equals("WAVE");
    else if (mime.equals("audio/ogg"))
      valid =
          bytes.length > 4
              && new String(bytes, 0, 4, java.nio.charset.StandardCharsets.US_ASCII).equals("OggS");
    else if (mime.equals("audio/mpeg"))
      valid =
          bytes.length > 3
              && ((bytes[0] == 73 && bytes[1] == 68 && bytes[2] == 51)
                  || (bytes[0] == (byte) 255 && (bytes[1] & 0xe0) == 0xe0));
    else if (mime.equals("application/zip"))
      valid =
          bytes.length > 4 && bytes[0] == 80 && bytes[1] == 75 && bytes[2] == 3 && bytes[3] == 4;
    else if (mime.equals("text/plain") || mime.equals("application/json")) valid = true;
    else valid = false;
    if (!valid) throw new Failure(422, "MEDIA_TYPE_MISMATCH", "文件内容与 MIME 类型不匹配或类型不支持");
  }
}
