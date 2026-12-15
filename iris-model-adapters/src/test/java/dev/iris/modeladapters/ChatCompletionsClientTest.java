package dev.iris.modeladapters;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.iris.api.*;
import dev.iris.spi.*;
import java.io.*;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.Flow;
import org.junit.jupiter.api.Test;

class ChatCompletionsClientTest {
  static final String BASE = "https://inference.internal/v1";

  ObjectNode model() {
    return Json.obj("provider", "openai-compatible", "base_url", BASE, "model_id", "private-model");
  }

  ModelClient.Request request(ObjectNode model) {
    return new ModelClient.Request(
        model, Json.arr().add(Json.obj("role", "user", "content", "hello")), Json.arr(), 19);
  }

  String body(HttpRequest request) {
    var output = new ByteArrayOutputStream();
    var complete = new CompletableFuture<Void>();
    request
        .bodyPublisher()
        .orElseThrow()
        .subscribe(
            new Flow.Subscriber<ByteBuffer>() {
              public void onSubscribe(Flow.Subscription value) {
                value.request(Long.MAX_VALUE);
              }

              public void onNext(ByteBuffer value) {
                byte[] bytes = new byte[value.remaining()];
                value.get(bytes);
                output.writeBytes(bytes);
              }

              public void onError(Throwable error) {
                complete.completeExceptionally(error);
              }

              public void onComplete() {
                complete.complete(null);
              }
            });
    complete.join();
    return output.toString(StandardCharsets.UTF_8);
  }

  @SuppressWarnings("unchecked")
  @Test
  void compatiblePayloadUsesExplicitOptionsAndBudgetWithoutVendorDefaults() throws Exception {
    var http = mock(HttpClient.class);
    HttpResponse<InputStream> response = mock(HttpResponse.class);
    when(response.statusCode()).thenReturn(200);
    when(response.body())
        .thenReturn(
            new ByteArrayInputStream(
                "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":\"ok\"}}]}"
                    .getBytes(StandardCharsets.UTF_8)));
    when(http.send(
            any(HttpRequest.class),
            org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<InputStream>>any()))
        .thenAnswer(
            invocation -> {
              var wire = (HttpRequest) invocation.getArgument(0);
              var payload = Json.parseStrict(body(wire));
              assertEquals(BASE + "/chat/completions", wire.uri().toString());
              assertEquals(
                  "Bearer fixture-secret",
                  wire.headers().firstValue("Authorization").orElseThrow());
              assertEquals(19, payload.path("max_completion_tokens").asInt());
              assertFalse(payload.has("max_tokens"));
              assertFalse(payload.has("thinking"));
              assertFalse(payload.has("stream_options"));
              assertFalse(payload.has("response_format"));
              assertFalse(payload.path("stream").asBoolean());
              assertEquals(0.2, payload.path("temperature").asDouble());
              assertFalse(
                  payload.path("chat_template_kwargs").path("enable_thinking").asBoolean(true));
              assertFalse(body(wire).contains("fixture-secret"));
              return response;
            });
    var model = model();
    model.put("secret_ref", "private-key");
    model.put("token_limit_field", "max_completion_tokens");
    model.put("json_mode", "prompt");
    model.set("response_format", Json.obj("type", "json_object"));
    model.set(
        "request_options",
        Json.obj("temperature", 0.2, "chat_template_kwargs", Json.obj("enable_thinking", false)));
    assertEquals(
        "ok",
        new ChatCompletionsClient(ref -> "fixture-secret", model, http, Set.of(BASE))
            .generate(request(model))
            .message()
            .path("content")
            .asText());
    verify(http, times(1))
        .send(
            any(HttpRequest.class),
            org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<InputStream>>any());
  }

  @SuppressWarnings("unchecked")
  @Test
  void unauthenticatedPrivateStreamUsesRealDeltasAndHidesReasoning() throws Exception {
    var http = mock(HttpClient.class);
    HttpResponse<InputStream> response = mock(HttpResponse.class);
    when(response.statusCode()).thenReturn(200);
    when(response.body())
        .thenReturn(
            new ByteArrayInputStream(
                ("data:"
                     + " {\"choices\":[{\"delta\":{\"reasoning_content\":\"internal\",\"content\":\"A\"}}]}\n\n"
                     + "data:"
                     + " {\"choices\":[{\"delta\":{\"content\":\"B\"},\"finish_reason\":\"stop\"}]}\n\n"
                     + "data: [DONE]\n\n")
                    .getBytes(StandardCharsets.UTF_8)));
    when(http.send(
            any(HttpRequest.class),
            org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<InputStream>>any()))
        .thenAnswer(
            invocation -> {
              HttpRequest wire = invocation.getArgument(0);
              assertTrue(wire.headers().firstValue("Authorization").isEmpty());
              assertTrue(Json.parse(body(wire)).path("stream").asBoolean());
              return response;
            });
    var pieces = new ArrayList<ObjectNode>();
    var model = model();
    var result =
        new ChatCompletionsClient(
                ref -> {
                  throw new AssertionError();
                },
                model,
                http,
                Set.of(BASE))
            .stream(request(model), pieces::add);
    assertEquals("AB", result.message().path("content").asText());
    assertEquals("internal", result.message().path("reasoning_content").asText());
    assertFalse(pieces.toString().contains("internal"));
    assertEquals(2, pieces.size());
  }

  @Test
  void blockedEndpointNeverReadsCredentialOrSendsNetworkRequest() throws Exception {
    var http = mock(HttpClient.class);
    var model = model();
    model.put("secret_ref", "private");
    assertThrows(
        Failure.class,
        () ->
            new ChatCompletionsClient(
                    ref -> {
                      throw new AssertionError();
                    },
                    model,
                    http,
                    Set.of())
                .generate(request(model)));
    verifyNoInteractions(http);
  }

  @SuppressWarnings("unchecked")
  @Test
  void tokenTruncationIsNotReportedAsSuccessfulFinalOutput() throws Exception {
    var http = mock(HttpClient.class);
    HttpResponse<InputStream> response = mock(HttpResponse.class);
    when(response.statusCode()).thenReturn(200);
    when(response.body())
        .thenReturn(
            new ByteArrayInputStream(
                "{\"choices\":[{\"finish_reason\":\"length\",\"message\":{\"content\":\"partial\"}}]}"
                    .getBytes(StandardCharsets.UTF_8)));
    when(http.send(
            any(HttpRequest.class),
            org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<InputStream>>any()))
        .thenReturn(response);
    var model = model();
    assertEquals(
        "MODEL_OUTPUT_INCOMPLETE",
        assertThrows(
                Failure.class,
                () ->
                    new ChatCompletionsClient(ref -> "", model, http, Set.of(BASE))
                        .generate(request(model)))
            .code());
  }
}
