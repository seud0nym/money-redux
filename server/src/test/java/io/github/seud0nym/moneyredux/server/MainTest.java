package io.github.seud0nym.moneyredux.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.seud0nym.moneyredux.common.log.Log;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import org.junit.jupiter.api.Test;

class MainTest {

  private static final String CANARY = "CANARY_THREAD_FAILURE_617";

  @Test
  void whatEndsAThreadIsLoggedWithoutItsMessage() throws Exception {
    Thread.UncaughtExceptionHandler before = Thread.getDefaultUncaughtExceptionHandler();
    PrintStream stderr = System.err;
    ByteArrayOutputStream printed = new ByteArrayOutputStream();
    ByteArrayOutputStream logged = new ByteArrayOutputStream();
    try (PrintStream err = new PrintStream(printed, true, UTF_8);
        Log log = Log.consoleOnly(new PrintStream(logged, true, UTF_8))) {
      System.setErr(err);
      Main.logUncaught(log);
      Thread thread =
          new Thread(
              () -> {
                throw new IllegalStateException(CANARY);
              });
      thread.start();
      thread.join();
    } finally {
      System.setErr(stderr);
      Thread.setDefaultUncaughtExceptionHandler(before);
    }

    String log = logged.toString(UTF_8);
    assertTrue(log.contains("event=server.thread_failed"), log);
    assertTrue(log.contains("IllegalStateException"), log);
    assertFalse(log.contains(CANARY));
    assertEquals("", printed.toString(UTF_8));
  }
}
