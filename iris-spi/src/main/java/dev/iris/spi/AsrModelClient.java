package dev.iris.spi;

import com.fasterxml.jackson.databind.node.ObjectNode;

/** One file transcription request, independent of the Agent decision loop. */
public interface AsrModelClient {
  record Request(ObjectNode model, String resourceRef, String mimeType, byte[] audio) {}

  ObjectNode transcribe(Request request);
}
