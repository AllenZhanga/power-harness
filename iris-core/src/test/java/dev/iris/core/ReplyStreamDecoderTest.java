package dev.iris.core;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class ReplyStreamDecoderTest {
  @Test
  void emitsBeforeJsonIsCompleteAndDoesNotExposeOtherFields() {
    var d = new ReplyStreamDecoder();
    assertEquals("你", d.accept("{\"reply\":\"你"));
    assertEquals("好\n", d.accept("好\\n"));
    assertEquals("", d.accept("\",\"result\":{\"secret\":\"hidden\"}}"));
  }

  @Test
  void handlesEscapesAndSplitSurrogates() {
    var d = new ReplyStreamDecoder();
    assertEquals("", d.accept("{\"reply\":\"\\uD83D"));
    assertEquals("😀", d.accept("\\uDE00"));
  }

  @Test
  void streamsTextPartsBeforeTheArrayOrStringIsCompleteAndSkipsOtherData() {
    var d = new ReplyStreamDecoder();
    assertEquals(
        "你",
        d.accept("{\"result\":{\"text\":\"private\"},\"reply\":[{\"type\":\"text\",\"text\":\"你"));
    assertEquals(
        "好",
        d.accept(
            "好\"},{\"type\":\"image\",\"resource_ref\":\"secret\"},{\"type\":\"text\",\"text\":\""));
    assertEquals("再见", d.accept("再见\"}]}"));
  }

  @Test
  void waitsForTextTypeAndDoesNotTreatNestedTextAsAReplyPart() {
    var d = new ReplyStreamDecoder();
    assertEquals("", d.accept("{\"reply\":[{\"text\":\"hello\","));
    assertEquals(
        "hello", d.accept("\"type\":\"text\"},{\"type\":\"image\",\"meta\":{\"text\":\"hidden\"}"));
    assertEquals("", d.accept("}]}"));
  }

  @Test
  void ignoresNestedReplyKeys() {
    var d = new ReplyStreamDecoder();
    assertEquals("", d.accept("{\"result\":{\"reply\":\"private\"},"));
    assertEquals("ok", d.accept("\"reply\":\"ok"));
  }
}
