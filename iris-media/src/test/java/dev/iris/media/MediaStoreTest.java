package dev.iris.media;

import static org.junit.jupiter.api.Assertions.*;

import java.io.*;
import java.nio.file.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MediaStoreTest {
  @TempDir Path directory;

  @Test
  void receivingBytesDoesNotPublishBeforeAuthorizationIsRechecked() throws Exception {
    var store = new MediaStore(directory);
    Files.writeString(directory.resolve("media_test"), "original");
    try (var upload = store.stage("media_test", new ByteArrayInputStream("new".getBytes()), 3)) {
      assertEquals("original", new String(store.read("media_test")));
    }
    assertEquals("original", new String(store.read("media_test")));
    try (var files = Files.list(directory)) {
      assertEquals(1, files.count());
    }
  }

  @Test
  void commitPublishesVerifiedBytesAndSizeFailureCleansTemporaryData() throws Exception {
    var store = new MediaStore(directory);
    try (var upload = store.stage("media_test", new ByteArrayInputStream("new".getBytes()), 3)) {
      upload.commit();
    }
    assertEquals("new", new String(store.read("media_test")));
    assertThrows(
        dev.iris.api.Failure.class,
        () -> store.stage("media_bad", new ByteArrayInputStream(new byte[4]), 3));
    try (var files = Files.list(directory)) {
      assertEquals(1, files.count());
    }
  }
}
