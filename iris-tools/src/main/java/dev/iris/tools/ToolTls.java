package dev.iris.tools;

final class ToolTls {
  static javax.net.ssl.SSLContext context() {
    return dev.iris.api.TrustedTls.fromCaFile(System.getenv("IRIS_TOOL_CA_FILE"));
  }
}
