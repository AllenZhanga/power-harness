package dev.iris.spi;

import com.fasterxml.jackson.databind.node.*;

/** Persistence and execution boundary. Every mutation is lease/fencing guarded. */
public interface RuntimePort {
  /** Already persisted provider output that has not yet been fully handled. */
  default ObjectNode pendingResponse() {
    return null;
  }

  ModelClient.Request request();

  default void modelDelta(String callId, ObjectNode delta) {}

  void checkActive();

  String reserveModel(ModelClient.Request request);

  void recordModel(String callId, ModelClient.Response response);

  void modelFailed(String callId, String code);

  boolean executeTools(ArrayNode calls);

  default void finishText(String text) {
    finish(dev.iris.api.Json.obj("status", "completed", "reply", text));
  }

  void finish(ObjectNode result);

  /** Called only after processing a persisted response, never to retry provider transport. */
  default boolean correct(dev.iris.api.Failure failure, ObjectNode message) {
    return false;
  }

  void fail(String code, String message);
}
