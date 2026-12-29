package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.imports.Extractor;
import io.github.seud0nym.moneyredux.server.imports.ImportAbandonedException;
import io.github.seud0nym.moneyredux.server.imports.ImportService;
import io.github.seud0nym.moneyredux.server.imports.MnyImport;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A run that outlasts the shutdown's waits fails the imports step (issue #230). */
class ImportShutdownTest {

  private static final String CANARY_UPLOAD = "CANARY_ABANDONED_UPLOAD_5e1b";

  @TempDir Path tmp;

  private final ByteArrayOutputStream out = new ByteArrayOutputStream();
  private final CountDownLatch entered = new CountDownLatch(1);
  private final CountDownLatch release = new CountDownLatch(1);
  private Log log;
  private Book book;
  private Path tempRoot;

  /** Ignores interrupts: waits until released, however often it is interrupted. */
  private final Extractor stubborn =
      (file, password, fullNumbers, workDir) -> {
        entered.countDown();
        while (true) {
          try {
            if (release.await(30, TimeUnit.SECONDS)) {
              throw new IllegalStateException("released");
            }
          } catch (InterruptedException ignored) {
            // keeps going
          }
        }
      };

  @BeforeEach
  void setUp() {
    log = Log.consoleOnly(new PrintStream(out, true, StandardCharsets.UTF_8));
    book = Book.create(tmp.resolve("book.db"), log);
    tempRoot = tmp.resolve("import-temp");
  }

  @AfterEach
  void tearDown() {
    release.countDown();
    book.close();
  }

  private String logged() {
    return out.toString(StandardCharsets.UTF_8);
  }

  private ImportService newService() {
    return new ImportService(book, stubborn, tempRoot, log, Duration.ofMillis(100));
  }

  private ImportService runningService() throws Exception {
    ImportService s = newService();
    s.start(
        new ByteArrayInputStream(CANARY_UPLOAD.getBytes(StandardCharsets.UTF_8)),
        0L,
        null,
        MnyImport.Confirmed.NONE);
    assertTrue(entered.await(10, TimeUnit.SECONDS));
    return s;
  }

  private List<Path> leftInTempRoot() throws Exception {
    try (Stream<Path> s = Files.walk(tempRoot)) {
      return s.filter(Files::isRegularFile).toList();
    }
  }

  @Test
  void closeFailsWhenARunIgnoresInterruptsAndOutlastsBothWaits() throws Exception {
    ImportService service = runningService();

    assertThrows(ImportAbandonedException.class, service::close);

    String logged = logged();
    assertEquals(1, logged.split("event=import.abandoned", -1).length - 1);
    assertFalse(logged.contains(CANARY_UPLOAD), "no upload content in the log");
    assertFalse(logged.contains(tempRoot.toString()), "no path in the log");
  }

  @Test
  void anAbandonedRunLeavesNoUploadedFileInTheImportFolder() throws Exception {
    ImportService service = runningService();
    assertEquals(1, leftInTempRoot().size(), "the upload is in the run's folder");

    assertThrows(ImportAbandonedException.class, service::close);

    assertEquals(List.of(), leftInTempRoot());
  }

  @Test
  void theShutdownStatusIsOneAndTheBookStillClosesAfterTheImportsStep() throws Exception {
    ImportService service = runningService();
    List<String> ran = new ArrayList<>();
    ServerShutdown shutdown =
        new ServerShutdown(log, List.of(service::close, () -> ran.add("after"), book::close));

    assertEquals(ServerShutdown.FAILED, shutdown.run());

    assertEquals(List.of("after"), ran);
    assertTrue(logged().contains("event=server.shutdown_step_failed"));
    assertTrue(logged().contains("event=book.closed"), "the book's close ran after the failure");
  }

  @Test
  void closeIsCleanWhenNothingIsRunning() {
    newService().close();

    assertFalse(logged().contains("import.abandoned"));
  }
}
