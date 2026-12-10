package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Server mode's shutdown steps and the exit status they give (issue #166). */
class ServerShutdownTest {

  private static final String CANARY_DIR = "CANARY_SHUTDOWN_DIR_3c9a";
  private static final String CANARY_ROW = "CANARY_SHUTDOWN_ROW_3c9a";
  private static final String CANARY_FAILURE = "CANARY_SHUTDOWN_FAILURE_3c9a";

  @TempDir Path tmp;

  private final ByteArrayOutputStream out = new ByteArrayOutputStream();
  private Log log;
  private Path file;

  @BeforeEach
  void setUp() throws Exception {
    log = Log.consoleOnly(new PrintStream(out, true, StandardCharsets.UTF_8));
    file = Files.createDirectory(tmp.resolve(CANARY_DIR)).resolve("book.sqlite");
  }

  private String logged() {
    return out.toString(StandardCharsets.UTF_8);
  }

  /**
   * Writes a row and then keeps a read transaction open on it, so the book's {@code
   * wal_checkpoint(TRUNCATE)} cannot finish: its close fails with {@code CHECKPOINT_FAILED}.
   */
  static Connection holdReader(Connection c) throws SQLException {
    try (Statement st = c.createStatement()) {
      st.execute("create table canary_hold (t text) strict");
      st.execute("insert into canary_hold values ('" + CANARY_ROW + "')");
    }
    c.setAutoCommit(false);
    try (Statement st = c.createStatement();
        ResultSet rs = st.executeQuery("select count(*) from canary_hold")) {
      assertTrue(rs.next());
    }
    return c;
  }

  @Test
  void aBookWhoseCheckpointFailsGivesStatusOneAndEveryOtherStepStillRuns() throws Exception {
    Book book = Book.create(file, log);
    List<String> ran = new ArrayList<>();
    try (Connection reader = holdReader(book.connection())) {
      ServerShutdown shutdown =
          new ServerShutdown(
              log,
              List.of(
                  () -> ran.add("before"),
                  book::close,
                  () -> {
                    throw new IllegalStateException(CANARY_FAILURE);
                  },
                  () -> ran.add("after")));

      assertEquals(ServerShutdown.FAILED, shutdown.run());
      reader.rollback();
    } finally {
      book.close();
    }

    assertEquals(List.of("before", "after"), ran);
    String logged = logged();
    assertTrue(logged.contains("CHECKPOINT_FAILED"), "the book's own failure is logged");
    assertEquals(2, count(logged, "event=server.shutdown_step_failed"), "each failed step");
    assertTrue(
        logged.indexOf("event=server.stopped")
            > logged.lastIndexOf("event=server.shutdown_step_failed"),
        "stopped is logged after the steps");
    assertFalse(logged.contains(CANARY_DIR), "no path in the log");
    assertFalse(logged.contains(CANARY_ROW), "no data in the log");
    assertFalse(logged.contains(CANARY_FAILURE), "no exception message in the log");
  }

  @Test
  void stepsThatAllSucceedGiveStatusZero() {
    Book book = Book.create(file, log);
    List<String> ran = new ArrayList<>();
    ServerShutdown shutdown = new ServerShutdown(log, List.of(() -> ran.add("first"), book::close));

    assertEquals(ServerShutdown.CLEAN, shutdown.run());

    assertEquals(List.of("first"), ran);
    assertTrue(logged().contains("event=book.closed"));
    assertTrue(logged().contains("event=server.stopped"));
    assertFalse(logged().contains("shutdown_step_failed"));
  }

  @Test
  void aSecondRunRunsNothingAndGivesTheSameStatus() {
    List<String> ran = new ArrayList<>();
    ServerShutdown shutdown =
        new ServerShutdown(
            log,
            List.of(
                () -> {
                  ran.add("step");
                  throw new IllegalStateException(CANARY_FAILURE);
                }));

    assertEquals(ServerShutdown.FAILED, shutdown.run());
    assertEquals(ServerShutdown.FAILED, shutdown.run());

    assertEquals(List.of("step"), ran);
    assertEquals(1, count(logged(), "event=server.stopped"));
  }

  private static int count(String text, String part) {
    int n = 0;
    for (int i = text.indexOf(part); i >= 0; i = text.indexOf(part, i + 1)) {
      n++;
    }
    return n;
  }
}
