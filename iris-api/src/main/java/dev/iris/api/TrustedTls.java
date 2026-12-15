package dev.iris.api;

import java.nio.file.*;
import java.security.*;
import java.security.cert.*;
import javax.net.ssl.*;

/** Add operator-provided private roots while retaining the system roots and hostname checks. */
public final class TrustedTls {
  private TrustedTls() {}

  public static SSLContext fromCaFile(String file) {
    if (file == null || file.isBlank()) return null;
    try {
      KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
      store.load(null);
      var defaults = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
      defaults.init((KeyStore) null);
      int i = 0;
      for (var manager : defaults.getTrustManagers())
        if (manager instanceof X509TrustManager x)
          for (var cert : x.getAcceptedIssuers()) store.setCertificateEntry("system-" + i++, cert);
      try (var input = Files.newInputStream(Path.of(file))) {
        for (var cert : CertificateFactory.getInstance("X.509").generateCertificates(input))
          store.setCertificateEntry("extra-" + i++, cert);
      }
      var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
      trust.init(store);
      var context = SSLContext.getInstance("TLS");
      context.init(null, trust.getTrustManagers(), null);
      return context;
    } catch (Exception e) {
      throw new IllegalStateException("Cannot load configured private CA", e);
    }
  }
}
