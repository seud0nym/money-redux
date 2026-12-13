package io.github.seud0nym.moneyredux.server.book;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.seud0nym.moneyredux.common.log.Log;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.EnumSet;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@link Book#copyTo}: the full backup's byte-for-byte copy (issue #280, D18.11). Synthetic. */
class BookCopyTest {

  @TempDir Path tmp;

  private ByteArrayOutputStream out;
  private Log log;
  private Path file;

  @BeforeEach
  void setUp() {
    out = new ByteArrayOutputStream();
    log = Log.consoleOnly(new PrintStream(out, true, UTF_8));
    file = tmp.resolve("book.db");
  }

  /** The log names no file, folder or canary row: a copy's failure is logged by reason only. */
  private void assertLogHoldsNoPathOrData() {
    String logged = out.toString(UTF_8);
    assertFalse(logged.contains("CANARY"), "no canary row");
    assertFalse(logged.contains("copy.db"), "no file name");
    assertFalse(logged.contains(tmp.toString()), "no folder");
  }

  private static int count(Connection c, String sql) throws SQLException {
    try (Statement st = c.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      rs.next();
      return rs.getInt(1);
    }
  }

  /** A table of canary rows, written after the last checkpoint so they are only in the WAL. */
  private static void writeCanaries(Book book, int rows) throws SQLException {
    try (Connection c = book.connection();
        Statement st = c.createStatement()) {
      st.execute("create table if not exists canary_copy (t text not null) strict");
      for (int i = 0; i < rows; i++) {
        st.execute("insert into canary_copy values ('CANARY_COPY_" + i + "')");
      }
    }
  }

  @Test
  void theCopyHoldsRowsThatWereOnlyInTheWal() throws Exception {
    Path copy = tmp.resolve("copy.db");
    try (Book book = Book.create(file, log)) {
      writeCanaries(book, 50);
      assertTrue(Files.size(file.resolveSibling("book.db-wal")) > 0, "the rows are in the WAL");
      book.copyTo(copy);
      // The book is still usable, for reads and writes, after the copy.
      writeCanaries(book, 1);
    }
    try (Book opened = Book.open(copy, log);
        Connection c = opened.connection()) {
      assertEquals(50, count(c, "select count(*) from canary_copy"));
      try (Statement st = c.createStatement();
          ResultSet rs = st.executeQuery("pragma integrity_check")) {
        rs.next();
        assertEquals("ok", rs.getString(1));
      }
    }
  }

  @Test
  void anExistingTargetIsRefusedAndLeftAlone() throws Exception {
    Path copy = tmp.resolve("copy.db");
    byte[] before = "CANARY_NOT_A_BOOK".getBytes(UTF_8);
    Files.write(copy, before);
    try (Book book = Book.create(file, log)) {
      BookException e = assertThrows(BookException.class, () -> book.copyTo(copy));
      assertEquals(BookException.Reason.ALREADY_EXISTS, e.reason());
    }
    assertArrayEquals(before, Files.readAllBytes(copy));
  }

  @Test
  void aTargetNamedLikeANewBooksTemporaryFileIsRefused() throws Exception {
    // Opening a book in the folder would sweep such a file away once it is an hour old.
    Path copy = tmp.resolve(Book.TEMP_PREFIX + java.util.UUID.randomUUID() + Book.TEMP_SUFFIX);
    try (Book book = Book.create(file, log)) {
      BookException e = assertThrows(BookException.class, () -> book.copyTo(copy));
      assertEquals(BookException.Reason.INVALID_PATH, e.reason());
    }
    assertFalse(Files.exists(copy, java.nio.file.LinkOption.NOFOLLOW_LINKS));
  }

  @Test
  void theCopyIsOwnerOnly() throws Exception {
    assumeTrue(
        tmp.getFileSystem().supportedFileAttributeViews().contains("posix"), "POSIX permissions");
    Path copy = tmp.resolve("copy.db");
    try (Book book = Book.create(file, log)) {
      book.copyTo(copy);
    }
    assertEquals(
        EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
        Files.getPosixFilePermissions(copy));
  }

  @Test
  void aReaderThatKeepsTheLogFromTheMainFileFailsTheCopyAndLeavesNothing() throws Exception {
    Path copy = tmp.resolve("copy.db");
    try (Book book = Book.create(file, log)) {
      writeCanaries(book, 1);
      try (Connection reader = book.connection()) {
        // An older snapshot: the checkpoint may not copy frames written after it.
        reader.setAutoCommit(false);
        assertEquals(1, count(reader, "select count(*) from canary_copy"));
        writeCanaries(book, 5);

        BookException e = assertThrows(BookException.class, () -> book.copyTo(copy));
        assertEquals(BookException.Reason.CHECKPOINT_FAILED, e.reason());
        reader.rollback();
      }
      assertFalse(Files.exists(copy));
      // With the reader gone, the copy succeeds and the book still takes writes.
      book.copyTo(copy);
      writeCanaries(book, 1);
    }
  }

  @Test
  void aCopyThatCannotBeMadeFailsAsCopyFailedLeavesNothingAndLogsNoPath() throws Exception {
    Path copy = tmp.resolve("CANARY_PERSON_missing").resolve("copy.db");
    try (Book book = Book.create(file, log)) {
      writeCanaries(book, 3);
      BookException e = assertThrows(BookException.class, () -> book.copyTo(copy));
      assertEquals(BookException.Reason.COPY_FAILED, e.reason());
      // The write lock was released: the book still takes writes.
      writeCanaries(book, 1);
    }
    assertFalse(Files.exists(copy.getParent()));
    assertTrue(
        out.toString(UTF_8).toUpperCase(java.util.Locale.ROOT).contains("COPY_FAILED"),
        "the failure is logged by reason");
    assertLogHoldsNoPathOrData();
  }

  @Test
  void aLinkAtTheTargetIsRefusedAndNotFollowed() throws Exception {
    Path elsewhere = tmp.resolve("elsewhere.db");
    byte[] before = "CANARY_NOT_A_BOOK".getBytes(UTF_8);
    Files.write(elsewhere, before);
    Path copy = tmp.resolve("copy.db");
    try {
      Files.createSymbolicLink(copy, elsewhere);
    } catch (UnsupportedOperationException | java.io.IOException e) {
      assumeTrue(false, "symbolic links");
    }
    try (Book book = Book.create(file, log)) {
      BookException e = assertThrows(BookException.class, () -> book.copyTo(copy));
      assertEquals(BookException.Reason.ALREADY_EXISTS, e.reason());
    }
    assertArrayEquals(before, Files.readAllBytes(elsewhere));
    assertTrue(Files.isSymbolicLink(copy), "the link is left as it was");
    assertLogHoldsNoPathOrData();
  }

  @Test
  void aBookInMemoryHasNoFileToCopy() {
    try (Book book = Book.inMemory(log)) {
      assertThrows(IllegalStateException.class, () -> book.copyTo(tmp.resolve("copy.db")));
    }
  }
}
