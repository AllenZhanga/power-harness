package dev.iris.core;

import com.fasterxml.jackson.databind.node.*;
import dev.iris.api.*;
import dev.iris.spi.*;

/** Iris owns all model iterations; reserve first, then call, then persist. */
public final class AgentRuntime {
  private final ModelClient client;

  public AgentRuntime(ModelClient client) {
    this.client = client;
  }

  public void run(RuntimePort port) {
    try {
      while (true) {
        port.checkActive();
        ObjectNode message = port.pendingResponse();
        if (message == null) {
          var request = port.request();
          port.checkActive();
          String callId = port.reserveModel(request);
          ModelClient.Response response;
          try {
            response =
                client.capabilities().path("streaming").asBoolean()
                    ? client.stream(request, delta -> port.modelDelta(callId, delta))
                    : client.generate(request);
          } catch (Failure e) {
            port.modelFailed(callId, e.code());
            throw e;
          } catch (Exception e) {
            port.modelFailed(callId, "MODEL_ERROR");
            throw new Failure(502, "MODEL_ERROR", "模型请求失败");
          }
          port.recordModel(callId, response);
          port.checkActive();
          message = response.message();
        }
        try {
          var calls = message.path("tool_calls");
          if (calls.isArray() && !calls.isEmpty()) {
            if (port.executeTools((ArrayNode) calls)) return;
          } else {
            String reply = message.path("content").asText("");
            if (reply.isBlank()) throw new Failure(422, "EMPTY_MODEL_OUTPUT", "模型没有返回可用内容");
            port.finishText(reply);
            return;
          }
        } catch (Failure e) {
          if (!port.correct(e, message)) throw e;
        }
      }
    } catch (Failure e) {
      port.fail(e.code(), e.getMessage());
    } catch (Exception e) {
      port.fail("RUNTIME_ERROR", "运行失败，请检查运行轨迹");
    }
  }
}
