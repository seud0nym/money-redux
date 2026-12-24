package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.BookStatuses.assertStatus;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.BookException;
import io.github.seud0nym.moneyredux.server.book.BookLock;
import io.github.seud0nym.moneyredux.server.book.BookUnlock;
import io.github.seud0nym.moneyredux.server.book.Cipher;
import io.github.seud0nym.moneyredux.server.book.KeyFile;
import io.github.seud0nym.moneyredux.server.book.PasswordKey;
import io.github.seud0nym.moneyredux.server.book.Uid;
import io.github.seud0nym.moneyredux.server.db.Tables;
import io.javalin.Javalin;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.RandomAccessFile;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Starting the configured book at startup, in server mode: no book, a plain book, an encrypted
 * book. Synthetic data, canary names.
 */
class BookStarterTest {

  private static final String CANARY_BOOK_DIR = "CANARY_BOOK_DIR_7c2e";
  private static final String CANARY_PASSWORD = "CANARY_PASSWORD_4d2e";

  @TempDir Path tmp;

  private final ByteArrayOutputStream logBuffer = new ByteArrayOutputStream();
  private final Log log = Log.consoleOnly(new PrintStream(logBuffer, true, StandardCharsets.UTF_8));

  private Config config(Path bookFile) {
    return new Config(
        Mode.SERVER,
        "127.0.0.1",
        0,
        tmp,
        true,
        tmp.resolve("logs"),
        bookFile,
        Duration.ofSeconds(15));
  }

  private String logged() {
    return logBuffer.toString(StandardCharsets.UTF_8);
  }

  private Path plainBook(String name) {
    Path file = tmp.resolve(name);
    Book.create(file, log).close();
    return file;
  }

  private Path encryptedBook(String name) {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    Path file = tmp.resolve(name);
    byte[] dataKey = BookUnlock.newDataKey();
    Book.create(file, dataKey, log).close();
    KeyFile.create(dataKey, PasswordKey.utf8Nfc(CANARY_PASSWORD)).writeFirst(file, log);
    return file;
  }

  // ---- the three states at start ----

  @Test
  void noBookFileStartsAsNoBookAndMakesNeitherFileNorFolder() {
    Path dir = tmp.resolve(CANARY_BOOK_DIR);
    Path file = dir.resolve("books.sqlite");
    try (BookHolder holder = BookStarter.start(config(file), log)) {
      assertStatus(BookState.NO_BOOK, false, holder.status());
    }
    assertFalse(Files.exists(file));
    assertFalse(Files.exists(dir));
    assertFalse(logged().contains("book.created"));
    assertFalse(logged().contains(CANARY_BOOK_DIR));
  }

  /** Issue #288: with no folder at start, the lock is taken when setup makes it. */
  @Test
  void setupTakesTheLockAndIsRefusedWhileAnotherAppHoldsIt() throws Exception {
    Path file = tmp.resolve(CANARY_BOOK_DIR).resolve("CANARY_BOOK_NAME_9d4b.sqlite");
    try (BookHolder holder = BookStarter.start(config(file), log)) {
      Files.createDirectories(file.getParent());
      try (BookLock _ = BookLock.acquire(file, log)) {
        ApiException e = assertThrows(ApiException.class, holder::setupPlain);
        assertEquals(409, e.status());
        assertFalse(Files.exists(file));
      }
      holder.setupPlain();
      BookException e = assertThrows(BookException.class, () -> BookLock.acquire(file, log));
      assertEquals(BookException.Reason.IN_USE, e.reason());
    }
    BookLock.acquire(file, log).close();
    assertFalse(logged().contains(CANARY_BOOK_DIR));
    assertFalse(logged().contains("CANARY_BOOK_NAME_9d4b"));
  }

  @Test
  void aPlainBookIsOpenedAndMigratedAndStartsUnlockedAndNotEncrypted() {
    Path file = plainBook("existing.sqlite");
    try (BookHolder holder = BookStarter.start(config(file), log)) {
      assertStatus(BookState.UNLOCKED, false, holder.status());
    }
    assertTrue(logged().contains("book.opened"));
  }

  @Test
  void anEncryptedBookStartsLockedAndEncryptedAndIsNotOpened() {
    Path file = encryptedBook("encrypted.sqlite");
    logBuffer.reset();
    try (BookHolder holder = BookStarter.start(config(file), log)) {
      assertStatus(BookState.LOCKED, true, holder.status());
    }
    assertFalse(logged().contains("book.opened"));
    assertFalse(logged().contains(CANARY_PASSWORD));
  }

  @Test
  void startingAnEncryptedBookLeavesItsFilesUntouched() throws Exception {
    Path file = encryptedBook("untouched.sqlite");
    byte[] book = Files.readAllBytes(file);
    byte[] keys = Files.readAllBytes(KeyFile.pathFor(file));
    BookStarter.start(config(file), log).close();
    assertEquals(book.length, Files.readAllBytes(file).length);
    assertTrue(Arrays.equals(book, Files.readAllBytes(file)));
    assertTrue(Arrays.equals(keys, Files.readAllBytes(KeyFile.pathFor(file))));
  }

  // ---- a plain book's user ----

  @Test
  void aPlainBookGetsTheSingleLocalUserWithSettingsForTheGivenLocale() {
    Path file = plainBook("user.sqlite");
    BookStarter.start(config(file), log, Locale.forLanguageTag("en-AU")).close();
    try (Book book = Book.open(file, log)) {
      assertEquals(1, book.dsl().fetchCount(Tables.APP_USER));
      assertEquals("local", book.dsl().fetchValue(Tables.APP_USER.SUBJECT));
      assertEquals("local", book.dsl().fetchValue(Tables.APP_USER.DISPLAY_NAME));
      assertEquals(1, book.dsl().fetchCount(Tables.USER_SETTING));
      var s = book.dsl().selectFrom(Tables.USER_SETTING).fetchOne();
      assertEquals(book.dsl().fetchValue(Tables.APP_USER.ID), s.getUserId());
      assertEquals("en-AU", s.getLocale());
      assertEquals(7L, s.getFyStartMonth());
      assertEquals(1L, s.getFyStartDay());
      assertEquals(1L, s.getFirstDayOfWeek());
    }
  }

  @Test
  void startingAPlainBookAgainWithAnotherLocaleKeepsOneUserAndUnchangedSettings() {
    Path file = plainBook("again.sqlite");
    BookStarter.start(config(file), log, Locale.forLanguageTag("en-AU")).close();
    BookStarter.start(config(file), log, Locale.forLanguageTag("en-US")).close();
    try (Book book = Book.open(file, log)) {
      assertEquals(1, book.dsl().fetchCount(Tables.APP_USER));
      assertEquals(1, book.dsl().fetchCount(Tables.USER_SETTING));
      var s = book.dsl().selectFrom(Tables.USER_SETTING).fetchOne();
      assertEquals("en-AU", s.getLocale());
      assertEquals(7L, s.getFyStartMonth());
      assertEquals(1L, s.getFirstDayOfWeek());
    }
  }

  @Test
  void aUserThatCannotBeMadeFailsWithATypedReasonAndNothingPrivateInTheLog() {
    Path file = tmp.resolve(CANARY_BOOK_DIR + "_user.sqlite");
    try (Book book = Book.create(file, log)) {
      book.dsl()
          .execute(
              "create trigger t_fail before insert on user_setting"
                  + " begin select raise(abort, 'CANARY_FAIL'); end");
    }
    BookException e =
        assertThrows(
            BookException.class,
            () -> BookStarter.start(config(file), log, Locale.forLanguageTag("en-AU")));
    assertEquals(BookException.Reason.USER_SETUP_FAILED, e.reason());
    assertTrue(logged().contains("book.failed"));
    assertTrue(logged().contains("USER_SETUP_FAILED"));
    assertFalse(logged().contains("CANARY_FAIL"));
    assertFalse(logged().contains(CANARY_BOOK_DIR));
    try (Book reopened = Book.open(file, log)) {
      assertEquals(0, reopened.dsl().fetchCount(Tables.APP_USER), "nothing kept");
    }
  }

  // ---- leftovers and bad files ----

  @Test
  void aLeftoverKeyFileTempBesideAPlainBookIsDeletedAtStart() throws Exception {
    Path file = plainBook("keys.sqlite");
    Path leftover = KeyFile.tempPathFor(file);
    Files.writeString(leftover, "CANARY_LEFTOVER_KEYS_TMP");
    BookStarter.start(config(file), log).close();
    assertFalse(Files.exists(leftover));
    assertFalse(logged().contains("CANARY_LEFTOVER_KEYS_TMP"));
  }

  @Test
  void aLeftoverKeyFileTempBesideALockedBookIsDeletedAtStart() throws Exception {
    Path file = encryptedBook("lockedkeys.sqlite");
    Path leftover = KeyFile.tempPathFor(file);
    Files.writeString(leftover, "CANARY_LEFTOVER_KEYS_TMP");
    try (BookHolder holder = BookStarter.start(config(file), log)) {
      assertEquals(BookState.LOCKED, holder.status().state());
    }
    assertFalse(Files.exists(leftover));
    assertTrue(Files.exists(KeyFile.pathFor(file)), "the real key file stays");
    assertFalse(logged().contains("CANARY_LEFTOVER_KEYS_TMP"));
  }

  // ---- damaged books ----

  private static final int PAGE_BYTES = 4096;

  /** Starts over a file that is to be taken for damaged, and checks that nothing was written. */
  private void assertStartsDamaged(Path file) throws Exception {
    Path wal = file.resolveSibling(file.getFileName() + "-wal");
    byte[] book = Files.readAllBytes(file);
    byte[] log0 = Files.exists(wal) ? Files.readAllBytes(wal) : new byte[0];
    logBuffer.reset();
    try (BookHolder holder = BookStarter.start(config(file), log)) {
      assertStatus(BookState.DAMAGED, false, holder.status());
    }
    assertArrayEquals(book, Files.readAllBytes(file), "the damaged file is not written to");
    assertArrayEquals(
        log0, Files.exists(wal) ? Files.readAllBytes(wal) : new byte[0], "nor is its log");
    assertTrue(logged().contains("book.failed"));
    assertFalse(logged().contains("CANARY"), "no path, name or content in the log");
  }

  private BookException.Reason startFails(Path file) {
    BookException e =
        assertThrows(BookException.class, () -> BookStarter.start(config(file), log).close());
    assertFalse(logged().contains("CANARY"), "no path, name or content in the log");
    return e.reason();
  }

  private Path canaryBook() throws Exception {
    Path file = plainBook(CANARY_BOOK_DIR + ".sqlite");
    sql(
        file,
        "insert into payee (uid, name) values ('" + Uid.next() + "', 'CANARY_PAYEE_5d1e')",
        "pragma wal_checkpoint(truncate)");
    return file;
  }

  private static void sql(Path file, String... statements) throws Exception {
    try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + file);
        Statement st = c.createStatement()) {
      for (String s : statements) {
        st.execute(s);
      }
    }
  }

  /** Overwrites the root page of the payee table; the rest of the book stays readable. */
  private static void damagePage(Path file, String table) throws Exception {
    long root;
    try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + file);
        Statement st = c.createStatement();
        ResultSet rs =
            st.executeQuery("select rootpage from sqlite_master where name = '" + table + "'")) {
      assertTrue(rs.next());
      root = rs.getLong(1);
    }
    overwrite(file, (root - 1) * PAGE_BYTES, PAGE_BYTES);
  }

  private static void overwrite(Path file, long from, int length) throws Exception {
    byte[] junk = new byte[length];
    Arrays.fill(junk, (byte) 0x5a);
    try (RandomAccessFile f = new RandomAccessFile(file.toFile(), "rw")) {
      f.seek(from);
      f.write(junk);
    }
  }

  @Test
  void aShortFileThatIsNotABookStartsDamagedAndIsLeftAsItIs() throws Exception {
    Path file = tmp.resolve(CANARY_BOOK_DIR + ".sqlite");
    Files.writeString(file, "not a book");
    assertStartsDamaged(file);
    assertTrue(logged().contains("OPEN_FAILED") || logged().contains("NOT_A_BOOK"));
  }

  @Test
  void aFileThatIsNeitherPlainSqliteNorWholePagesStartsDamagedAndNotEncrypted() throws Exception {
    Path file = tmp.resolve(CANARY_BOOK_DIR + ".sqlite");
    Files.writeString(file, "CANARY_NOT_A_BOOK_6b1d ".repeat(10), StandardCharsets.UTF_8);
    assertStartsDamaged(file);
    assertTrue(logged().contains("NOT_A_BOOK"));
  }

  @Test
  void anEmptyFileStartsDamaged() throws Exception {
    Path file = Files.createFile(tmp.resolve(CANARY_BOOK_DIR + ".sqlite"));
    assertStartsDamaged(file);
    assertTrue(logged().contains("NOT_A_BOOK"));
  }

  @Test
  void aSqliteFileThatWasNeverABookStartsDamaged() throws Exception {
    Path file = tmp.resolve(CANARY_BOOK_DIR + ".sqlite");
    sql(file, "create table canary_other(x text)", "insert into canary_other values ('CANARY_1')");
    assertStartsDamaged(file);
    assertTrue(logged().contains("NOT_A_BOOK"));
  }

  @Test
  void aBookWithADamagedSchemaPageStartsDamaged() throws Exception {
    Path file = canaryBook();
    // Page 1 after the 100-byte file header: the root of the schema.
    overwrite(file, 100, PAGE_BYTES - 100);
    assertStartsDamaged(file);
  }

  @Test
  void aBookWithADamagedPageThatOpeningItReadsStartsDamaged() throws Exception {
    for (String table : List.of("flyway_schema_history", "app_user", "user_setting")) {
      Path file = plainBook(CANARY_BOOK_DIR + table + ".sqlite");
      damagePage(file, table);
      assertStartsDamaged(file);
    }
  }

  /** What is damaged is a part of the book that opening it does not need: the rest can be used. */
  @Test
  void aBookDamagedWhereOpeningItDoesNotReadStillOpens() throws Exception {
    Path file = canaryBook();
    damagePage(file, "payee");
    try (BookHolder holder = BookStarter.start(config(file), log)) {
      assertStatus(BookState.UNLOCKED, false, holder.status());
    }
  }

  @Test
  void aDamagedBookInRollbackJournalModeIsNotSwitchedToWal() throws Exception {
    Path file = canaryBook();
    sql(file, "pragma journal_mode=delete");
    damagePage(file, "flyway_schema_history");
    assertStartsDamaged(file);
  }

  @Test
  void aDamagedBookWithMigrationsPendingIsNotMigrated() throws Exception {
    Path file = canaryBook();
    sql(
        file,
        "delete from flyway_schema_history where installed_rank ="
            + " (select max(installed_rank) from flyway_schema_history)",
        "drop table user_forecast_account");
    damagePage(file, "payee");
    assertStartsDamaged(file);
  }

  @Test
  void aDamagedBooksWriteAheadLogIsNotCheckpointedOrChanged() throws Exception {
    Path source = plainBook("source.sqlite");
    Path file = tmp.resolve(CANARY_BOOK_DIR + ".sqlite");
    try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + source);
        Statement st = c.createStatement()) {
      st.execute("pragma journal_mode=wal");
      st.execute(
          "insert into currency(code, minor_units, is_historic, is_enabled)"
              + " values ('AUD', 2, 0, 1)");
      // Copied while the connection is open, so the last write is still in the log.
      Files.copy(source, file);
      Files.copy(
          source.resolveSibling("source.sqlite-wal"),
          file.resolveSibling(file.getFileName() + "-wal"));
    }
    // Not through a connection, which would checkpoint the log: page numbers as in the source.
    long root;
    try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + source);
        Statement st = c.createStatement();
        ResultSet rs =
            st.executeQuery("select rootpage from sqlite_master where name = 'user_setting'")) {
      assertTrue(rs.next());
      root = rs.getLong(1);
    }
    overwrite(file, (root - 1) * PAGE_BYTES, PAGE_BYTES);
    assertStartsDamaged(file);
  }

  @Test
  void aDamagedBookIsStillLockedAgainstAnotherApp() throws Exception {
    Path file = canaryBook();
    damagePage(file, "app_user");
    try (BookHolder holder = BookStarter.start(config(file), log)) {
      assertEquals(BookState.DAMAGED, holder.status().state());
      BookException e = assertThrows(BookException.class, () -> BookLock.acquire(file, log));
      assertEquals(BookException.Reason.IN_USE, e.reason());
    }
    BookLock.acquire(file, log).close();
  }

  @Test
  @SuppressWarnings("try") // The reader is closed inside its try, before the check.
  void aBookFoundDamagedOnceOpenKeepsNoConnectionEvenIfItsLogIsInUse() throws Exception {
    Path file = canaryBook();
    // An index, which the look before opening leaves unread, but finding the user reads.
    damagePage(file, "sqlite_autoindex_app_user_1");
    damagePage(file, "sqlite_autoindex_app_user_2");
    try (Connection reader = DriverManager.getConnection("jdbc:sqlite:" + file);
        Statement st = reader.createStatement()) {
      st.execute("insert into payee (uid, name) values ('" + Uid.next() + "', 'CANARY_LOG_5d1e')");
      // An open read transaction on the log keeps the book's close from emptying it.
      st.execute("begin");
      st.executeQuery("select count(*) from payee").close();
      try (BookHolder holder = BookStarter.start(config(file), log)) {
        assertStatus(BookState.DAMAGED, false, holder.status());
        assertTrue(logged().contains("USER_SETUP_FAILED"));
        assertTrue(logged().contains("CHECKPOINT_FAILED"));
        st.execute("rollback");
        reader.close();
        // SQLite deletes the log when the last connection closes, so the start left none open.
        assertFalse(Files.exists(walOf(file)));
      }
    }
    assertFalse(logged().contains("CANARY"), "no path, name or content in the log");
  }

  // ---- failures that still stop the start ----

  /** A schema this SQLite cannot read, which it reports as damage (result code 11). */
  private static void addUnreadableView(Path file) throws Exception {
    sql(
        file,
        "pragma writable_schema=on",
        "insert into sqlite_master values('view','CANARY_VIEW_5d1e','CANARY_VIEW_5d1e',0,"
            + "'create view CANARY_VIEW_5d1e as select CANARY_COL from CANARY_TABLE qualify CANARY_ZIP')",
        "pragma wal_checkpoint(truncate)");
  }

  @Test
  void aBookWhoseSchemaCannotBeReadStartsDamaged() throws Exception {
    Path file = canaryBook();
    addUnreadableView(file);
    assertStartsDamaged(file);
  }

  @Test
  void aBookWrittenByANewerSqliteIsNotTakenForADamagedOne() throws Exception {
    Path file = canaryBook();
    addUnreadableView(file);
    try (RandomAccessFile f = new RandomAccessFile(file.toFile(), "rw")) {
      // The header's version of the library that last wrote the file: 3.999.0.
      f.seek(96);
      f.writeInt(3_999_000);
    }
    byte[] book = Files.readAllBytes(file);
    startFails(file);
    assertArrayEquals(book, Files.readAllBytes(file));
  }

  /**
   * A book whose unreadable view is only in its write-ahead log, as an app that was killed leaves
   * it.
   */
  private Path bookWithAnUnreadableViewInItsLog() throws Exception {
    Path source = plainBook("source.sqlite");
    sql(source, "pragma wal_checkpoint(truncate)");
    Path file = tmp.resolve(CANARY_BOOK_DIR + ".sqlite");
    try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + source);
        Statement st = c.createStatement()) {
      st.execute("pragma journal_mode=wal");
      st.execute("pragma writable_schema=on");
      st.execute(
          "insert into sqlite_master values('view','CANARY_VIEW_5d1e','CANARY_VIEW_5d1e',0,"
              + "'create view CANARY_VIEW_5d1e as select CANARY_COL from CANARY_TABLE qualify CANARY_ZIP')");
      // As any change to the schema does, this writes the first page.
      st.execute("pragma schema_version = 9999");
      // Copied while the connection is open, so the view is still only in the log.
      Files.copy(source, file);
      Files.copy(walOf(source), walOf(file));
    }
    return file;
  }

  private static Path walOf(Path file) {
    return file.resolveSibling(file.getFileName() + "-wal");
  }

  /**
   * Writes the SQLite version into every copy of the first page in the log, and its checksums anew,
   * without which SQLite would ignore the log.
   */
  private static void setWriterInLog(Path wal, int version) throws IOException {
    byte[] bytes = Files.readAllBytes(wal);
    ByteBuffer log = ByteBuffer.wrap(bytes);
    ByteBuffer words =
        ByteBuffer.wrap(bytes)
            .order((log.getInt(0) & 1) == 1 ? ByteOrder.BIG_ENDIAN : ByteOrder.LITTLE_ENDIAN);
    int pageBytes = log.getInt(8);
    int[] sum = {log.getInt(24), log.getInt(28)};
    int changed = 0;
    for (int at = 32; at + 24 + pageBytes <= bytes.length; at += 24 + pageBytes) {
      if (log.getInt(at) == 1) {
        log.putInt(at + 24 + 96, version);
        changed++;
      }
      addToChecksum(sum, words, at, 8);
      addToChecksum(sum, words, at + 24, pageBytes);
      log.putInt(at + 16, sum[0]);
      log.putInt(at + 20, sum[1]);
    }
    assertTrue(changed > 0, "the first page is in the log");
    Files.write(wal, bytes);
  }

  private static void addToChecksum(int[] sum, ByteBuffer words, int from, int length) {
    for (int i = from; i < from + length; i += 8) {
      sum[0] += words.getInt(i) + sum[1];
      sum[1] += words.getInt(i + 4) + sum[0];
    }
  }

  @Test
  void aSchemaInTheLogThatCannotBeReadStartsDamaged() throws Exception {
    assertStartsDamaged(bookWithAnUnreadableViewInItsLog());
  }

  @Test
  void aBookWhoseLogANewerSqliteWroteIsNotTakenForADamagedOne() throws Exception {
    Path file = bookWithAnUnreadableViewInItsLog();
    setWriterInLog(walOf(file), 3_999_000);
    byte[] book = Files.readAllBytes(file);
    byte[] wal = Files.readAllBytes(walOf(file));
    startFails(file);
    assertArrayEquals(book, Files.readAllBytes(file));
    assertArrayEquals(wal, Files.readAllBytes(walOf(file)));
  }

  @Test
  void aFrameThatWasNotFinishedDoesNotHideThatANewerSqliteWroteTheLog() throws Exception {
    Path file = bookWithAnUnreadableViewInItsLog();
    Path wal = walOf(file);
    byte[] older = firstPageFrame(Files.readAllBytes(wal));
    setWriterInLog(wal, 3_999_000);
    // The log's own salts, but not the checksum that would follow: SQLite ignores the frame.
    Files.write(wal, older, StandardOpenOption.APPEND);
    startFails(file);
  }

  private static byte[] firstPageFrame(byte[] wal) {
    ByteBuffer log = ByteBuffer.wrap(wal);
    int frameBytes = 24 + log.getInt(8);
    int at = 32;
    while (log.getInt(at) != 1) {
      at += frameBytes;
    }
    return Arrays.copyOfRange(wal, at, at + frameBytes);
  }

  @Test
  void aDatabaseWithoutHistoryThatANewerSqliteWroteStopsTheStart() throws Exception {
    Path file = tmp.resolve(CANARY_BOOK_DIR + ".sqlite");
    sql(file, "create table CANARY_TABLE_5d1e (id integer)");
    assertStartsDamaged(file);
    try (RandomAccessFile f = new RandomAccessFile(file.toFile(), "rw")) {
      f.seek(96);
      f.writeInt(3_999_000);
    }
    assertEquals(BookException.Reason.NOT_A_BOOK, startFails(file));
  }

  @Test
  void aDamagedBookBehindALinkStopsTheStartSinceARestoreCannotReplaceIt() throws Exception {
    Path file = canaryBook();
    damagePage(file, "app_user");
    Path link = tmp.resolve("link.sqlite");
    try {
      Files.createSymbolicLink(link, file);
    } catch (UnsupportedOperationException | IOException e) {
      assumeTrue(false, "symbolic links not available");
    }
    startFails(link);
    assertStartsDamaged(file);
  }

  @Test
  void aBookInUseByAnotherAppStopsTheStart() throws Exception {
    Path file = canaryBook();
    try (BookLock _ = BookLock.acquire(file, log)) {
      assertEquals(BookException.Reason.IN_USE, startFails(file));
    }
  }

  @Test
  void aDirectoryAtTheBooksPlaceStopsTheStart() throws Exception {
    Path file = Files.createDirectory(tmp.resolve(CANARY_BOOK_DIR + ".sqlite"));
    assertEquals(BookException.Reason.NOT_FOUND, startFails(file));
  }

  @Test
  void aBookLockedByAnotherSqliteConnectionIsNotTakenForADamagedOne() throws Exception {
    Path file = canaryBook();
    // In WAL mode an exclusive transaction still lets others read.
    sql(file, "pragma journal_mode=delete");
    try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + file);
        Statement st = c.createStatement()) {
      st.execute("begin exclusive");
      startFails(file);
    }
  }

  @Test
  void aBookThatMayNotBeReadIsNotTakenForADamagedOne() throws Exception {
    assumeTrue(posix(tmp));
    Path file = canaryBook();
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("---------"));
    try {
      assumeTrue(!Files.isReadable(file), "root reads any file");
      startFails(file);
    } finally {
      Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
    }
  }

  @Test
  void aBookWithAChangedMigrationChecksumStopsTheStart() throws Exception {
    Path file = canaryBook();
    sql(file, "update flyway_schema_history set checksum = checksum + 1 where installed_rank = 1");
    assertEquals(BookException.Reason.MIGRATION_FAILED, startFails(file));
  }

  @Test
  void onlyANotABookFailureIsDamageAmongThoseWithoutASqliteResult() throws Exception {
    Path junk = Files.writeString(tmp.resolve("junk.sqlite"), "CANARY_NOT_A_BOOK ".repeat(10));
    BookException notABook = assertThrows(BookException.class, () -> Book.encryptedOnDisk(junk));
    assertTrue(Book.damaged(junk, notABook));
    Path none = tmp.resolve("none.sqlite");
    BookException notFound = assertThrows(BookException.class, () -> Book.encryptedOnDisk(none));
    assertFalse(Book.damaged(none, notFound));
  }

  // ---- serving the started book ----

  @Test
  void aServerLaunchOverASyntheticBookReturnsTheAccountList() throws Exception {
    Path file = tmp.resolve("synthetic.sqlite");
    String uid = Uid.next();
    try (Book seeded = Book.create(file, log);
        Connection c = seeded.connection()) {
      exec(
          c,
          "insert into currency(code, minor_units, is_historic, is_enabled)"
              + " values ('AUD', 2, 0, 1)");
      exec(
          c,
          "insert into account(uid, name, kind, currency_code, opened_on, is_value_only,"
              + " is_favourite, include_in_forecast, sort_order)"
              + " values ('"
              + uid
              + "', 'CANARY_STARTUP_ACCOUNT', 'bank', 'AUD', '2020-01-01', 0, 0, 1, 1)");
    }
    Config config = config(file);
    WindowTracker tracker = WindowTracker.counting();
    try (BookHolder holder = BookStarter.start(config, log)) {
      Javalin app =
          SignedInServer.create(
              config, log, tracker, null, holder, Clock.systemDefaultZone(), null);
      app.start(config.host(), 0);
      try {
        HttpResponse<String> r =
            HttpClient.newHttpClient()
                .send(
                    HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + app.port() + "/api/accounts"))
                        .build(),
                    HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode());
        JsonNode accounts = new ObjectMapper().readTree(r.body()).get("accounts");
        assertEquals(1, accounts.size());
        assertEquals(uid, accounts.get(0).get("uid").asText());
      } finally {
        app.stop();
        tracker.close();
      }
    }
    assertFalse(logged().contains("CANARY_STARTUP_ACCOUNT"));
  }

  private static void exec(Connection c, String sql) throws Exception {
    try (PreparedStatement ps = c.prepareStatement(sql)) {
      ps.executeUpdate();
    }
  }

  // ---- permissions ----

  private static boolean posix(Path p) {
    return p.getFileSystem().supportedFileAttributeViews().contains("posix");
  }

  private static String mode(Path p) throws java.io.IOException {
    return PosixFilePermissions.toString(Files.getPosixFilePermissions(p));
  }

  /** The folders and files are made at setup now, so this goes through the setup route. */
  @Test
  void aBookMadeAtSetupItsFoldersAreOwnerOnly() throws Exception {
    assumeTrue(posix(tmp));
    Path dir = tmp.resolve("a").resolve("b");
    Path file = dir.resolve("books.sqlite");
    Config config = config(file);
    WindowTracker tracker = WindowTracker.counting();
    try (BookHolder holder = BookStarter.start(config, log)) {
      Javalin app =
          SignedInServer.create(
              config, log, tracker, null, holder, Clock.systemDefaultZone(), null);
      app.start(config.host(), 0);
      try {
        HttpResponse<String> r =
            HttpClient.newHttpClient()
                .send(
                    HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + app.port() + "/api/book/setup/plain"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"confirmNotEncrypted\":true}"))
                        .build(),
                    HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode(), r.body());
      } finally {
        app.stop();
        tracker.close();
      }
    }
    assertEquals("rw-------", mode(file));
    assertEquals("rwx------", mode(dir));
    assertEquals("rwx------", mode(dir.getParent()));
    assertFalse(logged().contains("book.location_shared"));
  }

  @Test
  void aSharedBookFolderIsLoggedButNeitherRefusedNorChanged() throws Exception {
    assumeTrue(posix(tmp));
    Path dir = Files.createDirectory(tmp.resolve("shared"));
    Book.create(dir.resolve("books.sqlite"), log).close();
    var open = PosixFilePermissions.fromString("rwxrwxr-x");
    Files.setPosixFilePermissions(dir, open);
    BookStarter.start(config(dir.resolve("books.sqlite")), log).close();
    assertTrue(logged().contains("book.location_shared"));
    assertEquals(open, Files.getPosixFilePermissions(dir));
  }

  @Test
  void anExistingBookThatOthersCanReadIsLogged() throws Exception {
    assumeTrue(posix(tmp));
    Path file = plainBook("readable.sqlite");
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
    BookStarter.start(config(file), log).close();
    assertFalse(logged().contains("book.location_shared"));
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
    BookStarter.start(config(file), log).close();
    assertTrue(logged().contains("book.location_shared"));
  }

  @Test
  void aKeyFileThatOthersCanReadIsLoggedForALockedBook() throws Exception {
    assumeTrue(posix(tmp));
    Path file = encryptedBook("keyed.sqlite");
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
    Path keys = KeyFile.pathFor(file);
    Files.setPosixFilePermissions(keys, PosixFilePermissions.fromString("rw-------"));
    logBuffer.reset();
    BookStarter.start(config(file), log).close();
    assertFalse(logged().contains("book.location_shared"));
    Files.setPosixFilePermissions(keys, PosixFilePermissions.fromString("rw-r--r--"));
    BookStarter.start(config(file), log).close();
    assertTrue(logged().contains("book.location_shared"));
  }

  @Test
  void aBookLinkedIntoASharedFolderIsLogged() throws Exception {
    assumeTrue(posix(tmp));
    Path shared = Files.createDirectory(tmp.resolve("realdir"));
    Path real = shared.resolve("real.sqlite");
    Book.create(real, log).close();
    Files.setPosixFilePermissions(shared, PosixFilePermissions.fromString("rwxrwx---"));
    Path privateDir = Files.createDirectory(tmp.resolve("privdir"));
    Files.setPosixFilePermissions(privateDir, PosixFilePermissions.fromString("rwx------"));
    Path link = Files.createSymbolicLink(privateDir.resolve("link.sqlite"), real);
    assertFalse(logged().contains("book.location_shared"));
    BookStarter.start(config(link), log).close();
    assertTrue(logged().contains("book.location_shared"));
  }

  // ---- review fixes ----

  @Test
  void aLinkWhoseTargetIsMissingIsNotTakenForAVacantPath() throws Exception {
    Path link = tmp.resolve("dangling.sqlite");
    try {
      Files.createSymbolicLink(link, tmp.resolve("missing-target.sqlite"));
    } catch (UnsupportedOperationException | IOException e) {
      assumeTrue(false, "symbolic links not available");
    }
    assertEquals(BookException.Reason.NOT_FOUND, startFails(link));
  }

  @Test
  void aKilledImportsMoneyFileIsSweptAtStartEvenWithNoBookOpen() throws Exception {
    Path run = tmp.resolve(ImportStarter.TEMP_DIR).resolve("run-killed");
    Files.createDirectories(run);
    Path left = Files.writeString(run.resolve("money.mny"), "CANARY_LEFT_MONEY_FILE_2c8a");
    try (BookHolder holder = BookStarter.start(config(tmp.resolve("none.sqlite")), log)) {
      assertStatus(BookState.NO_BOOK, false, holder.status());
      assertFalse(Files.exists(left), "a killed run's Money file does not wait for a book");
      assertTrue(Files.isDirectory(holder.spoolDir()));
    }
  }
}
