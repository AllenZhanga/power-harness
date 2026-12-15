package dev.iris.tools;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import dev.iris.api.*;
import java.net.http.*;
import java.nio.*;
import java.util.*;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.Flow;
import org.junit.jupiter.api.Test;

class HttpToolExecutorTest {
  @Test
  void rejectsUnregisteredAndNonHttpsTargetsBeforeNetworkOrSecrets() {
    var executor =
        new HttpToolExecutor(
            ref -> {
              throw new AssertionError("must not read credentials");
            },
            Set.of("example.com"));
    for (String url :
        new String[] {
          "http://example.com/tool",
          "https://unregistered.example/tool",
          "https://user:password@example.com/tool",
          "file:///etc/passwd"
        })
      assertEquals(
          "TOOL_URL_DENIED",
          assertThrows(
                  Failure.class,
                  () ->
                      executor.execute(
                          Json.obj("url", url, "secret_ref", "private"),
                          Json.obj(),
                          "idem",
                          Json.obj()))
              .code());
  }

  @Test
  void rejectsPrivateTargetsEvenWhenHostWasAllowlisted() {
    for (String host : new String[] {"127.0.0.1", "169.254.169.254", "10.0.0.1"}) {
      var executor =
          new HttpToolExecutor(
              ref -> {
                throw new AssertionError();
              },
              Set.of(host));
      assertEquals(
          "TOOL_URL_DENIED",
          assertThrows(
                  Failure.class,
                  () ->
                      executor.execute(
                          Json.obj("url", "https://" + host + "/tool"),
                          Json.obj(),
                          "idem",
                          Json.obj()))
              .code());
    }
  }

  @SuppressWarnings("unchecked")
  @Test
  void ambiguousWriteResponsesPreserveUnknownOutcome() throws Exception {
    var http = mock(HttpClient.class);
    HttpResponse<byte[]> response = mock(HttpResponse.class);
    when(http.send(
            any(HttpRequest.class),
            org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<byte[]>>any()))
        .thenReturn(response);
    var executor = new HttpToolExecutor(ref -> "test-only-secret", Set.of("8.8.8.8"), http);
    var config = Json.obj("url", "https://8.8.8.8/test", "effect", "write");
    for (int status : new int[] {302, 400, 408, 409, 429, 500, 502, 504}) {
      when(response.statusCode()).thenReturn(status);
      assertEquals(
          "TOOL_RESULT_UNKNOWN",
          assertThrows(
                  Failure.class,
                  () -> executor.execute(config, Json.obj(), "operation-1", Json.obj()))
              .code());
    }
    when(response.statusCode()).thenReturn(200);
    when(response.body()).thenReturn("not json".getBytes());
    assertEquals(
        "TOOL_RESULT_UNKNOWN",
        assertThrows(
                Failure.class,
                () -> executor.execute(config, Json.obj(), "operation-1", Json.obj()))
            .code());
    when(response.statusCode()).thenReturn(500);
    config.put("effect", "read");
    assertEquals(
        "TOOL_HTTP_ERROR",
        assertThrows(
                Failure.class,
                () -> executor.execute(config, Json.obj(), "operation-1", Json.obj()))
            .code());
  }

  @Test
  void receivingOversizedResponseCancelsBeforeBufferingAllData() {
    var body = HttpToolExecutor.limitedBody(8);
    var subscription = mock(Flow.Subscription.class);
    body.onSubscribe(subscription);
    body.onNext(List.of(ByteBuffer.wrap(new byte[6])));
    body.onNext(List.of(ByteBuffer.wrap(new byte[6])));
    verify(subscription).cancel();
    assertThrows(CompletionException.class, () -> body.getBody().toCompletableFuture().join());
  }

  @Test
  void responseWithinLimitIsReassembledInOrder() {
    var body = HttpToolExecutor.limitedBody(8);
    body.onSubscribe(mock(Flow.Subscription.class));
    body.onNext(List.of(ByteBuffer.wrap("abc".getBytes()), ByteBuffer.wrap("def".getBytes())));
    body.onComplete();
    assertEquals("abcdef", new String(body.getBody().toCompletableFuture().join()));
  }
}
