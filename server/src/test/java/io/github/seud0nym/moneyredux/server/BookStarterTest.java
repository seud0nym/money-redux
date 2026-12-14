package io.github.seud0nym.moneyredux.server;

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
import io.github.seud0nym.moneyredux.server.book.KeyFile;
import io.github.seud0nym.moneyredux.server.book.Uid;
import io.github.seud0nym.moneyredux.server.db.Tables;
import io.javalin.Javalin;
import java.io.ByteArrayOutputStream;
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
import java.time.Duration;
import java.util.Locale;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Opening the configured book at startup, in server mode. Synthetic data, canary names. */
class BookStarterTest {

  private static final String CANARY_BOOK_DIR = "CANARY_BOOK_DIR_7c2e";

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

  @Test
  void createsTheBookAndItsFolderWhenTheFileIsAbsent() {
    Path file = tmp.resolve(CANARY_BOOK_DIR).resolve("books.sqlite");
    BookStarter.openConfigured(config(file), log).close();
    assertTrue(Files.isRegularFile(file));
    assertTrue(logged().contains("book.created"));
    assertFalse(logged().contains(CANARY_BOOK_DIR));
  }

  @Test
  void aCreatedBookHasTheSingleLocalUserWithSettingsForTheGivenLocale() {
    Path file = tmp.resolve("user.sqlite");
    try (Book book =
        BookStarter.openConfigured(config(file), log, Locale.forLanguageTag("en-AU"))) {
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
  void openingTheBookAgainWithAnotherLocaleKeepsOneUserAndUnchangedSettings() {
    Path file = tmp.resolve("again.sqlite");
    BookStarter.openConfigured(config(file), log, Locale.forLanguageTag("en-AU")).close();
    try (Book book =
        BookStarter.openConfigured(config(file), log, Locale.forLanguageTag("en-US"))) {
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
            () -> BookStarter.openConfigured(config(file), log, Locale.forLanguageTag("en-AU")));
    assertEquals(BookException.Reason.USER_SETUP_FAILED, e.reason());
    assertTrue(logged().contains("book.failed"));
    assertTrue(logged().contains("USER_SETUP_FAILED"));
    assertFalse(logged().contains("CANARY_FAIL"));
    assertFalse(logged().contains(CANARY_BOOK_DIR));
    try (Book reopened = Book.open(file, log)) {
      assertEquals(0, reopened.dsl().fetchCount(Tables.APP_USER), "nothing kept");
    }
  }

  @Test
  void opensAnExistingBook() {
    Path file = tmp.resolve("existing.sqlite");
    Book.create(file, log).close();
    BookStarter.openConfigured(config(file), log).close();
    assertTrue(logged().contains("book.opened"));
  }

  @Test
  void aLeftoverKeyFileTempBesideAnExistingBookIsDeletedAtStart() throws Exception {
    Path file = tmp.resolve("keys.sqlite");
    Book.create(file, log).close();
    Path leftover = KeyFile.tempPathFor(file);
    Files.writeString(leftover, "CANARY_LEFTOVER_KEYS_TMP");
    BookStarter.openConfigured(config(file), log).close();
    assertFalse(Files.exists(leftover));
    assertFalse(logged().contains("CANARY_LEFTOVER_KEYS_TMP"));
  }

  @Test
  void aFileThatIsNotABookFailsWithATypedReasonAndNoPathInTheLog() throws Exception {
    Path file = tmp.resolve(CANARY_BOOK_DIR + ".sqlite");
    Files.writeString(file, "not a book");
    BookException e =
        assertThrows(BookException.class, () -> BookStarter.openConfigured(config(file), log));
    assertEquals(BookException.Reason.OPEN_FAILED, e.reason());
    assertTrue(logged().contains("OPEN_FAILED"));
    assertFalse(logged().contains(CANARY_BOOK_DIR));
    assertEquals("not a book", Files.readString(file), "a refused file is left untouched");
  }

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
    try (Book book = BookStarter.openConfigured(config, log)) {
      Javalin app = ServerApp.create(config, log, tracker, null, book, null);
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

  private static boolean posix(Path p) {
    return p.getFileSystem().supportedFileAttributeViews().contains("posix");
  }

  private static String mode(Path p) throws java.io.IOException {
    return PosixFilePermissions.toString(Files.getPosixFilePermissions(p));
  }

  @Test
  void aNewBookItsFoldersAndItsSidecarsAreOwnerOnly() throws Exception {
    assumeTrue(posix(tmp));
    Path dir = tmp.resolve("a").resolve("b");
    Path file = dir.resolve("books.sqlite");
    try (Book book = BookStarter.openConfigured(config(file), log)) {
      assertEquals("rw-------", mode(file));
      assertEquals("rwx------", mode(dir));
      assertEquals("rwx------", mode(dir.getParent()));
      // The sidecars exist only while a connection is open, and the book keeps none.
      try (var c = book.connection();
          var st = c.createStatement()) {
        st.execute("select count(*) from app_user");
        for (String suffix : new String[] {"-wal", "-shm"}) {
          Path side = dir.resolve("books.sqlite" + suffix);
          assertTrue(
              Files.exists(side), "sidecar " + suffix + " exists while a connection is open");
          assertEquals("rw-------", mode(side));
        }
      }
    }
    assertFalse(logged().contains("book.location_shared"));
  }

  @Test
  void aSharedBookFolderIsLoggedButNeitherRefusedNorChanged() throws Exception {
    assumeTrue(posix(tmp));
    Path dir = Files.createDirectory(tmp.resolve("shared"));
    var open = PosixFilePermissions.fromString("rwxrwxr-x");
    Files.setPosixFilePermissions(dir, open);
    BookStarter.openConfigured(config(dir.resolve("books.sqlite")), log).close();
    assertTrue(logged().contains("book.location_shared"));
    assertEquals(open, Files.getPosixFilePermissions(dir));
  }

  @Test
  void anExistingBookThatOthersCanReadIsLogged() throws Exception {
    assumeTrue(posix(tmp));
    Path file = tmp.resolve("readable.sqlite");
    BookStarter.openConfigured(config(file), log).close();
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
    assertFalse(logged().contains("book.location_shared"));
    BookStarter.openConfigured(config(file), log).close();
    assertTrue(logged().contains("book.location_shared"));
  }

  @Test
  void aKeyFileThatOthersCanReadIsLogged() throws Exception {
    assumeTrue(posix(tmp));
    Path file = tmp.resolve("keyed.sqlite");
    BookStarter.openConfigured(config(file), log).close();
    // Only its permissions are looked at: its content does not matter here.
    Path keys = KeyFile.pathFor(file);
    Files.writeString(keys, "{}");
    Files.setPosixFilePermissions(keys, PosixFilePermissions.fromString("rw-------"));
    BookStarter.openConfigured(config(file), log).close();
    assertFalse(logged().contains("book.location_shared"));
    Files.setPosixFilePermissions(keys, PosixFilePermissions.fromString("rw-r--r--"));
    BookStarter.openConfigured(config(file), log).close();
    assertTrue(logged().contains("book.location_shared"));
  }

  @Test
  void aBookLinkedIntoASharedFolderIsLogged() throws Exception {
    assumeTrue(posix(tmp));
    Path shared = Files.createDirectory(tmp.resolve("realdir"));
    Path real = shared.resolve("real.sqlite");
    BookStarter.openConfigured(config(real), log).close();
    Files.setPosixFilePermissions(shared, PosixFilePermissions.fromString("rwxrwx---"));
    Path privateDir = Files.createDirectory(tmp.resolve("privdir"));
    Files.setPosixFilePermissions(privateDir, PosixFilePermissions.fromString("rwx------"));
    Path link = Files.createSymbolicLink(privateDir.resolve("link.sqlite"), real);
    assertFalse(logged().contains("book.location_shared"));
    BookStarter.openConfigured(config(link), log).close();
    assertTrue(logged().contains("book.location_shared"));
  }
}
