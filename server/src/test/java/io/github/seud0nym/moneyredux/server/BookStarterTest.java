package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.BookStatuses.assertStatus;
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
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Clock;
import java.time.Duration;
import java.util.Locale;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Starting the configured book at startup, in server mode: no book, a plain book, an encrypted
 * book. Synthetic data, canary names.
 */
@SuppressWarnings("try") // A lock is held open, not read.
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
      try (BookLock other = BookLock.acquire(file, log)) {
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
    assertTrue(java.util.Arrays.equals(book, Files.readAllBytes(file)));
    assertTrue(java.util.Arrays.equals(keys, Files.readAllBytes(KeyFile.pathFor(file))));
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

  @Test
  void aFileThatIsNotABookFailsWithATypedReasonAndNoPathInTheLog() throws Exception {
    Path file = tmp.resolve(CANARY_BOOK_DIR + ".sqlite");
    Files.writeString(file, "not a book");
    BookException e = assertThrows(BookException.class, () -> BookStarter.start(config(file), log));
    assertEquals(BookException.Reason.OPEN_FAILED, e.reason());
    assertTrue(logged().contains("OPEN_FAILED"));
    assertFalse(logged().contains(CANARY_BOOK_DIR));
    assertEquals("not a book", Files.readString(file), "a refused file is left untouched");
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
  void aFileThatIsNeitherPlainSqliteNorWholePagesIsNotTakenForAnEncryptedBook() throws Exception {
    Path file = tmp.resolve("not-a-book.sqlite");
    // More than the 16-byte header, and not a whole number of pages.
    Files.writeString(file, "CANARY_NOT_A_BOOK_6b1d ".repeat(10), StandardCharsets.UTF_8);
    BookException e = assertThrows(BookException.class, () -> BookStarter.start(config(file), log));
    assertEquals(BookException.Reason.NOT_A_BOOK, e.reason());
    assertFalse(logged().contains("CANARY_NOT_A_BOOK"));
  }

  @Test
  void aLinkWhoseTargetIsMissingIsNotTakenForAVacantPath() throws Exception {
    Path link = tmp.resolve("dangling.sqlite");
    try {
      Files.createSymbolicLink(link, tmp.resolve("missing-target.sqlite"));
    } catch (UnsupportedOperationException | IOException e) {
      assumeTrue(false, "symbolic links not available");
    }
    assertThrows(BookException.class, () -> BookStarter.start(config(link), log));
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
