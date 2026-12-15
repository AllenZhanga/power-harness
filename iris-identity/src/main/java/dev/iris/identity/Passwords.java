package dev.iris.identity;

import dev.iris.api.*;
import java.security.*;
import java.util.*;
import javax.crypto.*;
import javax.crypto.spec.*;

public final class Passwords {
  private Passwords() {}

  private static final int ITERATIONS = 600000;

  public static String hash(String password) {
    if (password.length() < 12 || password.length() > 256)
      throw new Failure(422, "INVALID_PASSWORD", "密码长度须为 12–256 个字符");
    byte[] salt = new byte[16];
    new SecureRandom().nextBytes(salt);
    return "pbkdf2-sha256$"
        + ITERATIONS
        + "$"
        + HexFormat.of().formatHex(salt)
        + "$"
        + HexFormat.of().formatHex(derive(password, salt, ITERATIONS));
  }

  public static boolean verify(String password, String hash) {
    if (hash == null || password.length() > 256) return false;
    var fields = hash.split("[$]");
    return fields.length == 4
        && fields[0].equals("pbkdf2-sha256")
        && MessageDigest.isEqual(
            derive(password, HexFormat.of().parseHex(fields[2]), Integer.parseInt(fields[1])),
            HexFormat.of().parseHex(fields[3]));
  }

  private static byte[] derive(String password, byte[] salt, int iterations) {
    var spec = new PBEKeySpec(password.toCharArray(), salt, iterations, 256);
    try {
      return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    } finally {
      spec.clearPassword();
    }
  }
}
