package io.github.seud0nym.moneyredux.server.standalone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.seud0nym.moneyredux.common.log.Log;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class WindowLabellerTest {

  private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
  private final Log log = Log.consoleOnly(new PrintStream(buffer, true, StandardCharsets.UTF_8));
  private WindowLabeller labeller;

  /** Counts the looks; the look numbered {@code failAt} fails. */
  private static final class Opener implements Standalone.WindowOpener {
    final AtomicInteger looks = new AtomicInteger();
    final boolean labels;
    final int failAt;

    Opener(boolean labels, int failAt) {
      this.labels = labels;
      this.failAt = failAt;
    }

    @Override
    public AppWindow.Browser open(String url) {
      return AppWindow.Browser.EDGE;
    }

    @Override
    public boolean labelsWindows() {
      return labels;
    }

    @Override
    public void labelWindows() throws IOException {
      if (looks.incrementAndGet() == failAt) {
        throw new IOException("CANARY_TITLE");
      }
    }
  }

  @AfterEach
  void close() {
    if (labeller != null) {
      labeller.close();
    }
  }

  private static void awaitLooks(Opener opener, int looks) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(8).toNanos();
    while (opener.looks.get() < looks) {
      assertTrue(System.nanoTime() < deadline, "timed out");
      Thread.sleep(20);
    }
  }

  @Test
  void itKeepsLookingAfterAWindowIsAnnouncedUntilClosed() throws Exception {
    Opener opener = new Opener(true, 0);
    labeller = new WindowLabeller(log, opener);
    Thread.sleep(300);
    assertEquals(0, opener.looks.get(), "nothing announced");
    labeller.expectWindow();
    labeller.expectWindow();
    // More than once: the browser can take the label off again.
    awaitLooks(opener, 3);
    labeller.close();
    Thread.sleep(400);
    int looks = opener.looks.get();
    Thread.sleep(500);
    assertEquals(looks, opener.looks.get());
  }

  @Test
  void itDoesNothingWhereWindowsAreNotLabelled() throws Exception {
    Opener opener = new Opener(false, 0);
    labeller = new WindowLabeller(log, opener);
    labeller.expectWindow();
    Thread.sleep(400);
    assertEquals(0, opener.looks.get());
  }

  @Test
  void aFailureIsLoggedOnceWithoutItsMessageAndEndsTheWatch() throws Exception {
    Opener opener = new Opener(true, 2);
    labeller = new WindowLabeller(log, opener);
    labeller.expectWindow();
    awaitLooks(opener, 2);
    Thread.sleep(500);
    labeller.expectWindow();
    Thread.sleep(300);
    assertEquals(2, opener.looks.get());
    String logged = buffer.toString(StandardCharsets.UTF_8);
    assertEquals(2, logged.split("window\\.label_failed", -1).length, "logged once");
    assertFalse(logged.contains("CANARY"));
  }
}
