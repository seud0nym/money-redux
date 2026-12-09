package io.github.seud0nym.moneyredux.server.book;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import io.github.seud0nym.moneyredux.common.log.Log;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BookTest {

  /** A canary in the folder name: no log line or exception may carry it. */
  private static final String CANARY_DIR = "CANARY_PERSON_5d2e";

  private static final String CANARY_FILE = "CANARY_BOOK_77ab.db";

  @TempDir Path tmp;

  private ByteArrayOutputStream out;
  private Log log;
  private Path file;

  @BeforeEach
  void setUp() throws Exception {
    out = new ByteArrayOutputStream();
    log = Log.consoleOnly(new PrintStream(out, true, StandardCharsets.UTF_8));
    Path dir = Files.createDirectory(tmp.resolve(CANARY_DIR));
    file = dir.resolve(CANARY_FILE);
  }

  private String logged() {
    return out.toString(StandardCharsets.UTF_8);
  }

  private static int count(Book book, String sql) {
    return ((Number) book.dsl().fetchValue(sql)).intValue();
  }

  @Test
  void createMakesAFileAndMigratesIt() {
    try (Book book = Book.create(file, log)) {
      assertTrue(Files.isRegularFile(file));
      assertTrue(count(book, "select count(*) from flyway_schema_history where success = 1") >= 1);
    }
  }

  @Test
  void everyConnectionSetsWalForeignKeysAndBusyTimeout() throws Exception {
    try (Book book = Book.create(file, log)) {
      for (int i = 0; i < 2; i++) {
        try (var c = book.connection();
            var st = c.createStatement()) {
          try (var rs = st.executeQuery("pragma journal_mode")) {
            assertEquals("wal", rs.getString(1));
          }
          try (var rs = st.executeQuery("pragma foreign_keys")) {
            assertEquals(1, rs.getInt(1));
          }
          try (var rs = st.executeQuery("pragma busy_timeout")) {
            assertTrue(rs.getInt(1) > 0);
          }
        }
      }
    }
  }

  @Test
  void openReopensACreatedBook() {
    Book.create(file, log).close();
    try (Book book = Book.open(file, log)) {
      assertTrue(count(book, "select count(*) from flyway_schema_history where success = 1") >= 1);
    }
  }

  @Test
  void createRefusesAnExistingFile() throws Exception {
    Files.writeString(file, "x");
    BookException e = assertThrows(BookException.class, () -> Book.create(file, log));
    assertEquals(BookException.Reason.ALREADY_EXISTS, e.reason());
    assertEquals("x", Files.readString(file), "an existing file is never touched");
  }

  @Test
  void openRefusesAMissingFileAndDoesNotCreateIt() {
    BookException e = assertThrows(BookException.class, () -> Book.open(file, log));
    assertEquals(BookException.Reason.NOT_FOUND, e.reason());
    assertFalse(Files.exists(file));
  }

  @Test
  void openRefusesAnEmptyFile() throws Exception {
    Files.write(file, new byte[0]);
    BookException e = assertThrows(BookException.class, () -> Book.open(file, log));
    assertEquals(BookException.Reason.NOT_A_BOOK, e.reason());
    assertEquals(0, Files.size(file), "an empty file is not turned into a book by open");
  }

  @Test
  void openRefusesAFileThatIsNotADatabase() throws Exception {
    Files.writeString(file, "this is not a database file, not at all, not even close ".repeat(20));
    BookException e = assertThrows(BookException.class, () -> Book.open(file, log));
    assertTrue(
        e.reason() == BookException.Reason.NOT_A_BOOK
            || e.reason() == BookException.Reason.OPEN_FAILED);
  }

  @Test
  void pathsWithAQuestionMarkAreRefused() {
    // Windows cannot form such a path at all (a question mark is illegal in a file name there), so
    // Book can never be handed one.
    assumeFalse(
        System.getProperty("os.name").startsWith("Windows"), "a ? cannot be in a Windows path");
    Path odd = file.resolveSibling("odd?mode=ro.db");
    assertEquals(
        BookException.Reason.INVALID_PATH,
        assertThrows(BookException.class, () -> Book.create(odd, log)).reason());
    assertEquals(
        BookException.Reason.INVALID_PATH,
        assertThrows(BookException.class, () -> Book.open(odd, log)).reason());
    assertFalse(Files.exists(odd));
  }

  @Test
  void aFailedCreateLeavesNoFileBehind() throws Exception {
    // A migration failure after the claim must not leave a half-made file that blocks a retry.
    Path missingDir = tmp.resolve("no-such-dir").resolve("x.db");
    assertThrows(BookException.class, () -> Book.create(missingDir, log));
    assertFalse(Files.exists(missingDir));
  }

  @Test
  @SuppressWarnings("try") // the retried Book is opened only to prove it can be created
  void aMigrationFailureAfterTheClaimRemovesTheFileAndAllowsARetry() {
    BookException e =
        assertThrows(BookException.class, () -> Book.create(file, log, "classpath:db-broken"));
    assertEquals(BookException.Reason.MIGRATION_FAILED, e.reason());
    assertFalse(Files.exists(file), "the claimed file is removed");
    assertFalse(Files.exists(file.resolveSibling(file.getFileName() + "-wal")));
    try (Book ignored = Book.create(file, log)) {
      assertTrue(Files.isRegularFile(file), "a retry succeeds");
    }
  }

  @Test
  void closeIsIdempotent() {
    Book book = Book.create(file, log);
    book.close();
    book.close();
  }

  @Test
  void nothingAboutTheFileReachesLogsOrExceptions() {
    Book.create(file, log).close();
    Book.open(file, log).close();
    BookException e = assertThrows(BookException.class, () -> Book.create(file, log));
    assertFalse(e.toString().contains(CANARY_DIR));
    assertFalse(e.toString().contains(CANARY_FILE));
    assertEquals(null, e.getMessage());
    assertFalse(logged().contains(CANARY_DIR));
    assertFalse(logged().contains(CANARY_FILE));
    assertTrue(logged().contains("book."), "events are logged");
  }

  @Test
  void failurePathsLeakNothing() throws Exception {
    PrintStream realOut = System.out;
    PrintStream realErr = System.err;
    ByteArrayOutputStream console = new ByteArrayOutputStream();
    PrintStream capture = new PrintStream(console, true, StandardCharsets.UTF_8);
    System.setOut(capture);
    System.setErr(capture);
    try {
      // MIGRATION_FAILED: a recorded migration whose checksum no longer matches.
      Book.create(file, log).close();
      try (var c = java.sql.DriverManager.getConnection("jdbc:sqlite:" + file);
          var st = c.createStatement()) {
        st.executeUpdate("update flyway_schema_history set checksum = 12345 where version = '1'");
      }
      BookException migration = assertThrows(BookException.class, () -> Book.open(file, log));
      assertEquals(BookException.Reason.MIGRATION_FAILED, migration.reason());

      // OPEN_FAILED or NOT_A_BOOK: garbage in the file.
      Path junk = file.resolveSibling("CANARY_JUNK_31c9.db");
      Files.writeString(junk, "not a database, nothing like one ".repeat(40));
      BookException notDb = assertThrows(BookException.class, () -> Book.open(junk, log));

      for (BookException e : new BookException[] {migration, notDb}) {
        assertFalse(e.toString().contains(CANARY_DIR));
        assertEquals(null, e.getMessage());
      }
    } finally {
      System.setOut(realOut);
      System.setErr(realErr);
    }
    String all = logged() + console.toString(StandardCharsets.UTF_8);
    assertFalse(all.contains(CANARY_DIR), "no path in logs or console");
    assertFalse(all.contains(CANARY_FILE));
    assertFalse(all.contains("CANARY_JUNK"));
    assertTrue(logged().contains("MIGRATION_FAILED"));
  }

  // ---- checkpoint ----

  private static long walSize(Path file) throws Exception {
    Path wal = file.resolveSibling(file.getFileName() + "-wal");
    return Files.exists(wal) ? Files.size(wal) : 0;
  }

  /**
   * Writes rows on a connection the caller keeps open, so the write-ahead log is not auto-reset.
   */
  private static void writeRows(java.sql.Connection c) throws Exception {
    try (var st = c.createStatement()) {
      st.execute("create table canary_rows (n integer, t text) strict");
      for (int i = 0; i < 200; i++) {
        st.execute("insert into canary_rows values (" + i + ", 'CANARY_ROW_0000')");
      }
    }
  }

  @Test
  void checkpointEmptiesTheWriteAheadLogAfterWrites() throws Exception {
    try (Book book = Book.create(file, log);
        var c = book.connection()) {
      writeRows(c);
      assertTrue(walSize(file) > 0, "the test needs a non-empty WAL before checkpointing");
      book.checkpoint();
      assertEquals(0, walSize(file));
    }
  }

  @Test
  void checkpointOnABookWithNoPendingWritesDoesNotFail() {
    try (Book book = Book.create(file, log)) {
      book.checkpoint();
      book.checkpoint();
    }
  }

  @Test
  void closeCheckpointsTheWriteAheadLog() throws Exception {
    Book book = Book.create(file, log);
    try (var c = book.connection()) {
      writeRows(c);
      assertTrue(walSize(file) > 0, "the test needs a non-empty WAL before closing");
      book.close();
      assertEquals(0, walSize(file));
    } finally {
      book.close();
    }
  }
}
