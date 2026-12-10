package io.github.seud0nym.moneyredux.server.book;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.probe.V1__Probe;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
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
  void aMigrationFailureAfterTheClaimRemovesTheFileAndAllowsARetry() throws Exception {
    BookException e =
        assertThrows(BookException.class, () -> Book.create(file, log, "classpath:db-broken"));
    assertEquals(BookException.Reason.MIGRATION_FAILED, e.reason());
    assertFalse(Files.exists(file), "nothing is left at the path");
    assertTrue(folder().isEmpty(), "the unfinished book and its sidecars are removed");
    try (Book _ = Book.create(file, log)) {
      assertTrue(Files.isRegularFile(file), "a retry succeeds");
    }
  }

  // ---- an interrupted create (issue 165) ----

  /** Test migrations whose {@link V1__Probe} lets a test act in the middle of a create. */
  static final String PROBE_MIGRATIONS =
      "classpath:io/github/seud0nym/moneyredux/server/book/probe";

  private List<String> folder() throws Exception {
    try (Stream<Path> files = Files.list(file.getParent())) {
      return files.map(p -> p.getFileName().toString()).sorted().toList();
    }
  }

  /** Only the book and its own sidecars: nothing from the create is left beside it. */
  private void assertOnlyTheBookIsInTheFolder() throws Exception {
    for (String name : folder()) {
      assertTrue(name.startsWith(CANARY_FILE), "a leftover beside the book");
    }
  }

  @Test
  void theBookAppearsAtItsPathOnlyOnceMigrated() throws Exception {
    AtomicBoolean seenDuring = new AtomicBoolean();
    AtomicBoolean somethingElseDuring = new AtomicBoolean();
    V1__Probe.during =
        () -> {
          seenDuring.set(Files.exists(file, LinkOption.NOFOLLOW_LINKS));
          try {
            somethingElseDuring.set(!folder().isEmpty());
          } catch (Exception e) {
            throw new IllegalStateException(e);
          }
        };
    // Not reopened with Book.open: that would validate the probe book against the app's migrations.
    try (Book book = Book.create(file, log, PROBE_MIGRATIONS)) {
      assertFalse(seenDuring.get(), "nothing is at the book's path while it is migrated");
      assertTrue(somethingElseDuring.get(), "the book is built under another name");
      assertTrue(Files.isRegularFile(file));
      assertEquals(1, count(book, "select count(*) from probe"), "the migrated content moved too");
    } finally {
      V1__Probe.during = () -> {};
    }
    assertOnlyTheBookIsInTheFolder();
  }

  @Test
  void aFileThatAppearsDuringTheCreateIsNeverReplaced() throws Exception {
    V1__Probe.during =
        () -> {
          try {
            Files.writeString(file, "x");
          } catch (Exception e) {
            throw new IllegalStateException(e);
          }
        };
    try {
      BookException e =
          assertThrows(BookException.class, () -> Book.create(file, log, PROBE_MIGRATIONS));
      assertEquals(BookException.Reason.ALREADY_EXISTS, e.reason());
    } finally {
      V1__Probe.during = () -> {};
    }
    assertEquals("x", Files.readString(file), "the other file is untouched");
    assertEquals(List.of(CANARY_FILE), folder(), "the unfinished book is removed");
  }

  @Test
  @SuppressWarnings("try") // the Book is opened only to prove it can be created
  void aCreateKilledMidMigrationDoesNotBlockTheNextStart() throws Exception {
    Path java = Path.of(System.getProperty("java.home"), "bin", "java");
    ProcessBuilder pb =
        new ProcessBuilder(
                java.toString(),
                "--enable-native-access=ALL-UNNAMED",
                CreateCrashChild.class.getName(),
                file.toString())
            .redirectErrorStream(true);
    // In the environment, not on the command line, which is short on Windows.
    pb.environment().put("CLASSPATH", System.getProperty("java.class.path"));
    Process child = pb.start();
    StringBuilder childOutput = new StringBuilder();
    try {
      CompletableFuture<Boolean> ready =
          CompletableFuture.supplyAsync(
              () -> {
                try (BufferedReader r = child.inputReader(StandardCharsets.UTF_8)) {
                  String line;
                  while ((line = r.readLine()) != null) {
                    synchronized (childOutput) {
                      childOutput.append(line).append('\n');
                    }
                    if (line.equals(CreateCrashChild.READY)) {
                      return true;
                    }
                  }
                  return false;
                } catch (Exception e) {
                  return false;
                }
              });
      assertTrue(
          ready.get(90, TimeUnit.SECONDS),
          () -> "the child never reached the migration:\n" + childOutput);
    } finally {
      // Killed, not stopped: no shutdown hook, finally block or cleanup runs in the child.
      child.destroyForcibly();
      assertTrue(child.waitFor(30, TimeUnit.SECONDS), "the child was killed");
      // Checked whatever else failed: the child's output is console output too.
      synchronized (childOutput) {
        assertFalse(childOutput.toString().contains(CANARY_DIR), "no path in the child's output");
        assertFalse(childOutput.toString().contains(CANARY_FILE));
      }
    }
    assertFalse(folder().isEmpty(), "the killed create left its unfinished book behind");
    assertFalse(Files.exists(file, LinkOption.NOFOLLOW_LINKS), "but not at the book's path");

    // So the next start (BookStarter: open when the file exists, else create) creates the book.
    assertEquals(
        BookException.Reason.NOT_FOUND,
        assertThrows(BookException.class, () -> Book.open(file, log)).reason());
    try (Book book = Book.create(file, log)) {
      assertTrue(count(book, "select count(*) from flyway_schema_history where success = 1") >= 1);
    }
    try (Book _ = Book.open(file, log)) {
      assertTrue(Files.isRegularFile(file));
    }
  }

  // The fallback for file systems without hard links, called directly: no test file system lacks
  // them.

  @Test
  void publishByClaimPutsTheFileAtAFreePathUnderOneName() throws Exception {
    Path temp = Files.writeString(file.resolveSibling("temp.tmp"), "CANARY_CONTENT_e1");
    Book.publishByClaim(temp, file);
    assertEquals("CANARY_CONTENT_e1", Files.readString(file));
    assertEquals(List.of(CANARY_FILE), folder(), "moved, not copied or linked");
  }

  @Test
  void publishByClaimNeverReplacesAnExistingFile() throws Exception {
    Path temp = Files.writeString(file.resolveSibling("temp.tmp"), "CANARY_CONTENT_e2");
    Files.writeString(file, "x");
    assertThrows(FileAlreadyExistsException.class, () -> Book.publishByClaim(temp, file));
    assertEquals("x", Files.readString(file), "the existing file is untouched");
    assertTrue(Files.exists(temp), "the caller removes its own file");
  }

  @Test
  void aCleanupFailureIsLoggedWithoutAPath() throws Exception {
    // A non-empty directory where the unfinished book's journal would be cannot be deleted, and the
    // exception for that names the path, so the cleanup's log line must not carry its message.
    V1__Probe.during =
        () -> {
          try {
            String temp = folder().getFirst();
            Path journal = Files.createDirectory(file.resolveSibling(temp + "-journal"));
            Files.writeString(journal.resolve("CANARY_KEEP_4f1a"), "x");
          } catch (Exception e) {
            throw new IllegalStateException(e);
          }
          throw new IllegalStateException("CANARY_MIGRATION_FAILURE_9b3d");
        };
    PrintStream realOut = System.out;
    PrintStream realErr = System.err;
    ByteArrayOutputStream console = new ByteArrayOutputStream();
    PrintStream capture = new PrintStream(console, true, StandardCharsets.UTF_8);
    System.setOut(capture);
    System.setErr(capture);
    try {
      BookException e =
          assertThrows(BookException.class, () -> Book.create(file, log, PROBE_MIGRATIONS));
      assertEquals(BookException.Reason.MIGRATION_FAILED, e.reason());
    } finally {
      V1__Probe.during = () -> {};
      System.setOut(realOut);
      System.setErr(realErr);
    }
    List<String> left = folder();
    assertEquals(1, left.size(), "only the undeletable directory is left");
    assertTrue(left.getFirst().endsWith("-journal"));
    assertTrue(logged().contains("book.cleanup_failed"), "the cleanup failure is logged");
    String all = logged() + console.toString(StandardCharsets.UTF_8);
    assertFalse(all.contains(CANARY_DIR), "no path in logs or console");
    assertFalse(all.contains("CANARY_KEEP"));
    assertFalse(all.contains("CANARY_MIGRATION_FAILURE"), "no exception message");
  }

  private static final String LEFTOVER_ID = "0b8f6f7e-3c52-4c0a-9d5e-1a2b3c4d5e6f";
  private static final String LEFTOVER = Book.TEMP_PREFIX + LEFTOVER_ID + Book.TEMP_SUFFIX;

  private Path leftover(String name, String age) throws Exception {
    Path p = Files.writeString(file.resolveSibling(name), "CANARY_LEFTOVER_8c1e");
    Files.setLastModifiedTime(
        p,
        java.nio.file.attribute.FileTime.from(
            java.time.Instant.now().minus(java.time.Duration.parse(age))));
    return p;
  }

  @Test
  void aStartRemovesOldLeftoversAndTheirSidecars() throws Exception {
    List<String> names =
        List.of(LEFTOVER, LEFTOVER + "-wal", LEFTOVER + "-shm", LEFTOVER + "-journal");
    for (String name : names) {
      leftover(name, "PT48H");
    }
    Book.create(file, log).close();
    assertOnlyTheBookIsInTheFolder();
    for (String name : names) {
      assertFalse(Files.exists(file.resolveSibling(name)), "removed: " + name);
    }
  }

  @Test
  void aRecentLeftoverIsKeptBecauseAnotherCreateMayBeUsingIt() throws Exception {
    Path recent = leftover(LEFTOVER, "PT1M");
    Book.create(file, log).close();
    assertTrue(Files.exists(recent));
  }

  @Test
  void aNameThatDoesNotMatchExactlyIsNeverTouched() throws Exception {
    String upper = LEFTOVER_ID.toUpperCase(java.util.Locale.ROOT);
    List<String> names =
        List.of(
            LEFTOVER + ".bak",
            Book.TEMP_PREFIX + LEFTOVER_ID,
            Book.TEMP_PREFIX + "not-a-uuid" + Book.TEMP_SUFFIX,
            Book.TEMP_PREFIX + upper + Book.TEMP_SUFFIX,
            "x" + LEFTOVER,
            LEFTOVER + "-wal2",
            LEFTOVER.substring(1),
            "CANARY_JUNK_31c9.db");
    for (String name : names) {
      leftover(name, "PT48H");
    }
    // A directory with a matching name is not a leftover file either.
    Path dir = Files.createDirectory(file.resolveSibling(LEFTOVER + "-shm"));
    Book.create(file, log).close();
    for (String name : names) {
      assertTrue(Files.exists(file.resolveSibling(name)), "untouched: " + name);
      assertEquals("CANARY_LEFTOVER_8c1e", Files.readString(file.resolveSibling(name)));
    }
    assertTrue(Files.isDirectory(dir));
  }

  @Test
  void aLeftoverThatIsASecondLinkToTheBookIsUnlinkedAtEveryStartWhateverItsAge() throws Exception {
    Book.create(file, log).close();
    long before = Files.size(file);
    // What a kill between the hard link and the unlink of the temporary name leaves. It is brand
    // new, so only being the same file as the book can make the sweep remove it. Removing it only
    // unlinks one name: the book is another name for the same data and is unaffected.
    Path second = file.resolveSibling(LEFTOVER);
    Files.createLink(second, file);
    assertTrue(Files.isSameFile(second, file));
    try (Book book = Book.open(file, log)) {
      assertFalse(Files.exists(second), "the second link is gone");
      assertEquals(before, Files.size(file), "the book's data is untouched");
      assertTrue(count(book, "select count(*) from flyway_schema_history where success = 1") >= 1);
    }
  }

  @Test
  void aBookNamedLikeALeftoverIsNeverSweptAway() throws Exception {
    Path named = file.resolveSibling(LEFTOVER);
    Book.create(named, log).close();
    long size = Files.size(named);
    // Old sidecar-named files beside it are the book's own, too.
    Path wal = leftover(LEFTOVER + "-wal", "PT48H");
    // Checked straight after the sweep: SQLite itself deletes a -wal when the last connection
    // closes.
    Book.sweepLeftovers(named, log, Book.LEFTOVER_MIN_AGE);
    assertTrue(Files.exists(wal), "the book's own sidecar name is not a leftover");
    try (Book book = Book.open(named, log)) {
      assertTrue(Files.isRegularFile(named), "the book is still there");
      assertEquals(size, Files.size(named));
      assertTrue(count(book, "select count(*) from flyway_schema_history where success = 1") >= 1);
    }
    assertEquals(
        BookException.Reason.ALREADY_EXISTS,
        assertThrows(BookException.class, () -> Book.create(named, log)).reason());
    assertTrue(Files.isRegularFile(named), "a refused create leaves the book");
  }

  @Test
  void aBookReachedThroughASymbolicLinkToALeftoverNameIsNeverSweptAway() throws Exception {
    Path target = file.resolveSibling(LEFTOVER);
    Book.create(target, log).close();
    long size = Files.size(target);
    try {
      Files.createSymbolicLink(file, target.getFileName());
    } catch (UnsupportedOperationException | java.io.IOException e) {
      org.junit.jupiter.api.Assumptions.abort("no symbolic links here");
    }
    try (Book _ = Book.open(file, log)) {
      assertEquals(size, Files.size(target), "the target is not swept away");
    }
    assertTrue(Files.isRegularFile(target));
  }

  @Test
  void aBookNamedLikeALeftoverInAFolderReachedThroughALinkIsNeverSweptAway() throws Exception {
    Path real = file.getParent();
    Path named = real.resolve(LEFTOVER);
    Book.create(named, log).close();
    long size = Files.size(named);
    Path viaLink = tmp.resolve("CANARY_LINKED_DIR_6e2f");
    try {
      Files.createSymbolicLink(viaLink, real);
    } catch (UnsupportedOperationException | java.io.IOException e) {
      org.junit.jupiter.api.Assumptions.abort("no symbolic links here");
    }
    try (Book _ = Book.open(viaLink.resolve(LEFTOVER), log)) {
      assertEquals(size, Files.size(named), "the real file is not swept away");
    }
    assertTrue(Files.isRegularFile(named));
  }

  @Test
  void aSecondLinkIsStillUnlinkedWhenThePathHasDotDotAfterALink() throws Exception {
    // Windows collapses ".." lexically before following a link, so the path means base/books
    // there; only on POSIX does ".." after a link name the link target's parent.
    assumeFalse(System.getProperty("os.name").toLowerCase(java.util.Locale.ROOT).contains("win"));
    // base/link -> elsewhere/child; the book is elsewhere/books/book.db; base/books does not exist.
    Path elsewhere = Files.createDirectory(tmp.resolve("CANARY_ELSEWHERE_3a7c"));
    Path books = Files.createDirectory(elsewhere.resolve("books"));
    Path child = Files.createDirectory(elsewhere.resolve("child"));
    Path base = Files.createDirectory(tmp.resolve("CANARY_BASE_9d41"));
    try {
      Files.createSymbolicLink(base.resolve("link"), child);
    } catch (UnsupportedOperationException | java.io.IOException e) {
      org.junit.jupiter.api.Assumptions.abort("no symbolic links here");
    }
    Path real = books.resolve(CANARY_FILE);
    Book.create(real, log).close();
    Path second = books.resolve(LEFTOVER);
    Files.createLink(second, real);
    Path viaDots = base.resolve("link").resolve("..").resolve("books").resolve(CANARY_FILE);
    try (Book _ = Book.open(viaDots, log)) {
      assertFalse(Files.exists(second), "the second link is unlinked");
    }
    assertTrue(Files.isRegularFile(real));
  }

  @Test
  void aSweepFailureIsLoggedWithoutAPathAndDoesNotThrow() {
    Path missing = tmp.resolve("CANARY_MISSING_DIR_0a1b").resolve("book.db");
    Book.sweepLeftovers(missing, log, Book.LEFTOVER_MIN_AGE);
    assertTrue(logged().contains("book.cleanup_failed"));
    assertFalse(logged().contains("CANARY_MISSING_DIR"), "no path in the log");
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
