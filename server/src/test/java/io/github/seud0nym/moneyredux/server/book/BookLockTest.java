package io.github.seud0nym.moneyredux.server.book;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.abort;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.BookHolder;
import io.github.seud0nym.moneyredux.server.Config;
import io.github.seud0nym.moneyredux.server.Main;
import io.github.seud0nym.moneyredux.server.Mode;
import io.github.seud0nym.moneyredux.server.OneBook;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** One running app per book (issue #288). Synthetic data, canary names. */
class BookLockTest {

  private static final String CANARY_BOOK_DIR = "CANARY_LOCK_BOOK_DIR_3b9a";
  private static final String CANARY_BOOK_NAME = "CANARY_LOCK_BOOK_NAME_5f02.sqlite";
  private static final PasswordKey.Params CHEAP = new PasswordKey.Params(64, 1, 1);
  private static final long WAIT_SECONDS = 90;

  @TempDir Path tmp;

  private final ByteArrayOutputStream logBuffer = new ByteArrayOutputStream();
  private final Log log = Log.consoleOnly(new PrintStream(logBuffer, true, StandardCharsets.UTF_8));

  private Path plainBook() throws IOException {
    Path file = Files.createDirectories(tmp.resolve(CANARY_BOOK_DIR)).resolve(CANARY_BOOK_NAME);
    Book.create(file, log).close();
    return file;
  }

  private Config config(Path bookFile) {
    return new Config(
        Mode.SERVER,
        "127.0.0.1",
        0,
        tmp.resolve("first-data"),
        true,
        tmp.resolve("first-data").resolve("logs"),
        bookFile,
        Duration.ofSeconds(15));
  }

  private String logged() {
    return logBuffer.toString(StandardCharsets.UTF_8);
  }

  @Test
  void aSecondServerProcessLeavesAWriteInProgressAloneAndItCompletes() throws Exception {
    Path book = plainBook();
    byte[] dataKey = BookUnlock.newDataKey();
    KeyFile keys = KeyFile.create(dataKey, PasswordKey.utf8Nfc("CANARY_PASSWORD_9a1c"), CHEAP);

    try (BookHolder _ = OneBook.start(config(book), log)) {
      keys.writeFirst(
          book,
          log,
          () -> {
            // Its own data folder: only the book is shared.
            String second = runSecondServer(book);
            assertTrue(second.contains("event=server.started"), "it runs without the book");
            assertTrue(second.contains("event=book.failed"), second);
            assertTrue(second.contains("IN_USE"), second);
            assertFalse(second.contains(CANARY_BOOK_DIR), "no path in the output");
            assertFalse(second.contains(CANARY_BOOK_NAME), "no file name in the output");
            assertTrue(Files.exists(KeyFile.tempPathFor(book)), "the temporary file is kept");
          });

      assertFalse(Files.exists(KeyFile.tempPathFor(book)));
      assertArrayEquals(keys.fileKeyId(), KeyFile.read(book, log).fileKeyId());
    }
    assertFalse(logged().contains(CANARY_BOOK_DIR), "no path in the log");
    assertFalse(logged().contains(CANARY_BOOK_NAME), "no file name in the log");
  }

  @Test
  void aSecondStartOnAHeldBookIsRefusedBeforeItCleansUp() throws Exception {
    Path book = plainBook();
    try (BookHolder _ = OneBook.start(config(book), log)) {
      Files.write(KeyFile.tempPathFor(book), new byte[] {1});

      BookException e = assertThrows(BookException.class, () -> OneBook.start(config(book), log));

      assertEquals(BookException.Reason.IN_USE, e.reason());
      assertTrue(Files.exists(KeyFile.tempPathFor(book)));
    }
  }

  @Test
  void closingTheHolderLetsTheNextStartTakeTheBookAndSweepTheLeftover() throws Exception {
    Path book = plainBook();
    OneBook.start(config(book), log).close();
    Files.write(KeyFile.tempPathFor(book), new byte[] {1});

    try (BookHolder _ = OneBook.start(config(book), log)) {
      assertFalse(Files.exists(KeyFile.tempPathFor(book)));
    }
    assertTrue(Files.exists(BookLock.pathFor(book)), "the lock file stays");
  }

  @Test
  void aLockFileThatCannotBeOpenedStopsTheStart() throws Exception {
    Path book = plainBook();
    Files.createDirectory(BookLock.pathFor(book));

    BookException e = assertThrows(BookException.class, () -> OneBook.start(config(book), log));

    assertEquals(BookException.Reason.LOCK_FAILED, e.reason());
    assertFalse(logged().contains(CANARY_BOOK_DIR), "no path in the log");
    assertFalse(logged().contains(CANARY_BOOK_NAME), "no file name in the log");
  }

  @Test
  void aLinkToAHeldBookAndTheBookBehindAHeldLinkAreRefused() throws Exception {
    Path book = plainBook();
    Path link = tmp.resolve("CANARY_LOCK_LINK_71de.sqlite");
    try {
      Files.createSymbolicLink(link, book);
    } catch (IOException | UnsupportedOperationException e) {
      abort("links cannot be made here");
    }
    for (Path[] pair : new Path[][] {{book, link}, {link, book}}) {
      try (BookHolder _ = OneBook.start(config(pair[0]), log)) {
        BookException e =
            assertThrows(BookException.class, () -> OneBook.start(config(pair[1]), log));

        assertEquals(BookException.Reason.IN_USE, e.reason());
      }
    }
    OneBook.start(config(link), log).close();
    for (String canary :
        new String[] {CANARY_BOOK_DIR, CANARY_BOOK_NAME, "CANARY_LOCK_LINK_71de"}) {
      assertFalse(logged().contains(canary), "no path in the log");
    }
  }

  @Test
  void aStartWithNoFolderMakesNoneAndTakesNoLock() {
    Path book = tmp.resolve(CANARY_BOOK_DIR).resolve(CANARY_BOOK_NAME);
    try (BookHolder _ = OneBook.start(config(book), log);
        BookHolder _ = OneBook.start(config(book), log)) {
      assertFalse(Files.exists(book.getParent()));
    }
  }

  /** A server-mode process on the book, stopped once it has started: its output. */
  private String runSecondServer(Path book) {
    try {
      Path output = tmp.resolve("second.out");
      List<String> command = new ArrayList<>();
      command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
      command.add("--enable-native-access=ALL-UNNAMED");
      command.add(Main.class.getName());
      command.add("--mode=server");
      command.add("--host=127.0.0.1");
      command.add("--port=0");
      command.add("--data-dir=" + tmp.resolve("second-data"));
      command.add("--book-file=" + book);
      ProcessBuilder pb =
          new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile());
      // In the environment, not on the command line, which is short on Windows.
      pb.environment().put("CLASSPATH", System.getProperty("java.class.path"));
      pb.environment().keySet().removeIf(k -> k.startsWith("MONEYREDUX_"));
      Process child = pb.start();
      try {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (child.isAlive() && !Files.readString(output).contains("event=server.started")) {
          if (System.nanoTime() > deadline) {
            throw new AssertionError("the second server did not start");
          }
          Thread.sleep(50);
        }
      } finally {
        child.destroyForcibly().waitFor(WAIT_SECONDS, TimeUnit.SECONDS);
      }
      return Files.readString(output);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted", e);
    }
  }
}
