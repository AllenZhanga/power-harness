package dev.iris.server;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import dev.iris.api.*;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class PublicControllerTest {
  private final RunService runs = mock(RunService.class);
  private final Access access = new Access("app-test", 1, "test", true, null, Json.obj());

  private PublicController controller(int seconds) {
    return new PublicController(runs, mock(MediaService.class), mock(RunStreams.class), seconds);
  }

  @Test
  void defaultAndConfiguredWaitBindAtStartup() {
    var context =
        new ApplicationContextRunner()
            .withBean(RunService.class, () -> runs)
            .withBean(MediaService.class, () -> mock(MediaService.class))
            .withBean(RunStreams.class, () -> mock(RunStreams.class))
            .withBean(PublicController.class);
    context.run(c -> assertEquals(60, c.getBean(PublicController.class).waitSeconds("")));
    context
        .withPropertyValues("iris.api.run-wait-seconds=7")
        .run(c -> assertEquals(7, c.getBean(PublicController.class).waitSeconds("")));
    for (int seconds : new int[] {-1, 301})
      context
          .withPropertyValues("iris.api.run-wait-seconds=" + seconds)
          .run(c -> assertNotNull(c.getStartupFailure()));
  }

  @Test
  void preferencesOverrideTheDefaultAndInvalidWaitDoesNotSubmit() throws Exception {
    var controller = controller(60);
    assertEquals(3, controller.waitSeconds("wait=3"));
    assertEquals(4, controller.waitSeconds("Wait = 4, return=representation"));
    assertEquals(0, controller.waitSeconds("wait=60, RESPOND-ASYNC"));
    assertEquals(60, controller.waitSeconds("not-respond-async"));
    for (String prefer :
        new String[] {
          "wait", "wait=x", "wait=-1", "wait=1.5", "wait=301", "wait=9999999999", "wait=1, wait=2"
        }) {
      var error =
          assertThrows(
              Failure.class, () -> controller.run(access, "idempotent-test", Json.obj(), prefer));
      assertEquals(400, error.status());
      assertEquals("INVALID_WAIT", error.code());
    }
    verifyNoInteractions(runs);
  }

  @Test
  void asyncAndPausedOrTerminalRunsReturnImmediately() throws Exception {
    var body = Json.obj("messages", Json.arr().add(Json.obj("content", "hello")));
    var controller = controller(60);
    for (String status :
        new String[] {
          "completed",
          "needs_input",
          "needs_action",
          "handoff",
          "failed",
          "limit_reached",
          "cancelled"
        }) {
      var out = Json.obj("session_id", "sess-test", "run_id", "run-test", "status", status);
      when(runs.submit(access, "idempotent-test", body)).thenReturn(out);
      var response = controller.run(access, "idempotent-test", body, "");
      assertEquals(200, response.getStatusCode().value());
      assertSame(out, response.getBody());
    }
    var pending = Json.obj("session_id", "sess-test", "run_id", "run-test", "status", "queued");
    when(runs.submit(access, "idempotent-test", body)).thenReturn(pending);
    for (String prefer : new String[] {"respond-async", "wait=0", "wait=60, respond-async"}) {
      var response = controller.run(access, "idempotent-test", body, prefer);
      assertEquals(202, response.getStatusCode().value());
      assertEquals("/api/v1/runs/run-test", response.getHeaders().getFirst("Location"));
      assertSame(pending, response.getBody());
    }
    verify(runs, never()).result(any(), anyString());
  }

  @Test
  void waitTimeoutReturnsTheOriginalRunWithoutCancellingOrSubmittingAgain() throws Exception {
    var body = Json.obj();
    var pending = Json.obj("session_id", "sess-test", "run_id", "run-test", "status", "running");
    when(runs.submit(access, "idempotent-test", body)).thenReturn(pending);
    when(runs.result(access, "run-test")).thenReturn(pending);
    long started = System.nanoTime();
    var response = controller(1).run(access, "idempotent-test", body, "");
    assertTrue(System.nanoTime() - started >= 950_000_000L);
    assertEquals(202, response.getStatusCode().value());
    assertSame(pending, response.getBody());
    assertEquals("/api/v1/runs/run-test", response.getHeaders().getFirst("Location"));
    verify(runs).submit(access, "idempotent-test", body);
    verify(runs, atLeastOnce()).result(access, "run-test");
    verify(runs, never()).cancel(any(), anyString(), anyString());
  }
}
