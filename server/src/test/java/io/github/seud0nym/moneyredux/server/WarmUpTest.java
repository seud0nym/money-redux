package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.log.Code;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The first screen's queries are loaded as the server starts, not by its request (issue #283). */
class WarmUpTest {

  private static final String CANARY_FAILURE = "CANARY_WARM_UP_FAILURE_7d1e";

  /** jOOQ's query class, the generated tables, and the queries of the two screens. */
  private static final List<String> FIRST_SCREEN =
      List.of(
          "org.jooq.impl.SelectImpl ",
          "server.db.Tables ",
          "server.db.tables.VAccountBalance ",
          "server.AccountsHandler ",
          "server.RegisterHandler ");

  @TempDir Path tmp;

  private final ByteArrayOutputStream out = new ByteArrayOutputStream();
  private final Log log = Log.consoleOnly(new PrintStream(out, true, StandardCharsets.UTF_8));

  @Test
  void aServerWithABookLoadsTheFirstScreensQueriesBeforeAnyRequest() throws Exception {
    // Neither opening a book nor building the app loads them: that is what makes the check real.
    String without = loadedClasses("no-warm-up");
    assertFalse(without.contains(FIRST_SCREEN.get(0)), "loaded without the warm-up");

    String with = loadedClasses("server");
    for (String name : FIRST_SCREEN) {
      assertTrue(with.contains(name), name + "is not loaded at start");
    }
  }

  @Test
  void aFailureIsLoggedByClassOnlyAndGoesNoFurther() {
    WarmUp.run(
        log,
        () -> {
          throw new IllegalStateException(CANARY_FAILURE);
        });
    WarmUp.run(
        log,
        () -> {
          throw new NoClassDefFoundError(CANARY_FAILURE);
        });
    String logged = out.toString(StandardCharsets.UTF_8);
    assertEquals(2, logged.split("server\\.warm_up_failed", -1).length - 1);
    assertTrue(logged.contains("IllegalStateException"));
    assertTrue(logged.contains("NoClassDefFoundError"));
    assertFalse(logged.contains(CANARY_FAILURE));
  }

  /** The classes a fresh JVM has loaded when {@link Child} ends, as the JVM lists them. */
  private String loadedClasses(String what) throws Exception {
    Path dir = Files.createDirectory(tmp.resolve(what));
    Path classes = dir.resolve("classes.txt");
    Process p =
        new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--enable-native-access=ALL-UNNAMED",
                "-Xlog:class+load:file=classes.txt",
                "-cp",
                System.getProperty("java.class.path"),
                Child.class.getName(),
                what)
            .directory(dir.toFile())
            .redirectErrorStream(true)
            .redirectOutput(dir.resolve("out.txt").toFile())
            .start();
    boolean finished = p.waitFor(60, TimeUnit.SECONDS);
    if (!finished) {
      p.destroyForcibly();
    }
    assertTrue(finished, what);
    assertEquals(0, p.exitValue(), what);
    // Some classes load before a query fails to render, so the classes alone do not prove it ran.
    String logged = Files.readString(dir.resolve("out.txt"), StandardCharsets.UTF_8);
    assertTrue(logged.contains("book."), "the child's log is captured");
    assertFalse(logged.contains(Code.SERVER_WARM_UP_FAILED.id()), what);
    return Files.readString(classes, StandardCharsets.UTF_8);
  }

  /** Opens a new, empty book, builds the app on it and waits for the warm-up. No request. */
  static final class Child {

    public static void main(String[] args) throws Exception {
      Log log = Log.consoleOnly(System.out);
      Config config =
          new Config(
              Mode.SERVER,
              "127.0.0.1",
              0,
              Path.of("data"),
              true,
              Path.of("data").resolve("logs"),
              Duration.ofSeconds(15));
      try (Book book = Book.create(Path.of("book.sqlite").toAbsolutePath(), log)) {
        boolean served = args[0].equals("server");
        // With no book to serve there is no warm-up.
        SignedInServer.create(
            config, log, WindowTracker.counting(), null, served ? book : null, null, null);
        for (Thread t : Thread.getAllStackTraces().keySet()) {
          if (t.getName().equals(WarmUp.THREAD_NAME)) {
            t.join();
          }
        }
      }
      System.exit(0);
    }
  }
}
