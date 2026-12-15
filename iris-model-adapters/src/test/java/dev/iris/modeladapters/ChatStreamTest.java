package dev.iris.modeladapters;

import static org.junit.jupiter.api.Assertions.*;

import dev.iris.api.*;
import java.io.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class ChatStreamTest {
  @Test
  void chunksStreamPublicTextWhileReasoningIsPreservedOnlyForProviderContinuation()
      throws Exception {
    var events = new ArrayList<String>();
    String data =
        "data:"
            + " {\"choices\":[{\"delta\":{\"content\":\"hello\",\"reasoning_content\":\"private\"}}]}\n\n"
            + "data: {\"choices\":[],\"usage\":{\"completion_tokens\":1}}\n\n"
            + "data: [DONE]\n\n";
    var response =
        ChatStream.read(
            new ByteArrayInputStream(data.getBytes()),
            d -> events.add(d.toString()),
            System.nanoTime());
    assertEquals("hello", response.message().path("content").asText());
    assertEquals("private", response.message().path("reasoning_content").asText());
    assertEquals(1, events.size());
    assertFalse(events.toString().contains("private"));
    assertEquals(1, response.usage().path("completion_tokens").asInt());
  }

  @Test
  void interruptedStreamIsNotAcceptedAsFinal() {
    assertThrows(
        Failure.class,
        () ->
            ChatStream.read(
                new ByteArrayInputStream(
                    "data: {\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}\n\n".getBytes()),
                d -> {},
                System.nanoTime()));
  }
}
