package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT;
import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT_GROUP;
import static io.github.seud0nym.moneyredux.server.db.Tables.BOOK;
import static io.github.seud0nym.moneyredux.server.db.Tables.CURRENCY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.Users;
import io.github.seud0nym.moneyredux.server.imports.Extraction;
import io.github.seud0nym.moneyredux.server.imports.Extractor;
import io.github.seud0nym.moneyredux.server.imports.ImportService;
import io.github.seud0nym.moneyredux.server.imports.StagingSamples;
import io.javalin.Javalin;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The first import into a new book: GET /api/import offers the base currencies, POST /api/import
 * takes the base currency and book name and makes the book in the import's transaction. The book is
 * made empty, as setup makes it ({@link BookHolder}), and has no {@code book} row until the import.
 * Synthetic data, canary strings.
 */
class ImportNewBookApiTest {

  private static final String CANARY_BOOK_NAME = "CANARY_BOOK_NAME_4f1a";
  private static final String PASSWORD = "CANARY_PASSWORD_NEWBOOK";
  private static final String UPLOAD_NAME = "CANARY_UPLOAD_NAME_NEWBOOK.mny";
  private static final String UPLOAD_CONTENT = "CANARY_FILE_CONTENT_NEWBOOK";
  private static final long LAST_MODIFIED = 1_700_000_000_000L;
  private static final String BOUNDARY = "----CanaryBoundaryNewBook9XQ";

  @TempDir Path tmp;

  private final ByteArrayOutputStream logBuffer = new ByteArrayOutputStream();
  private final HttpClient http = HttpClient.newHttpClient();
  private final ObjectMapper json = new ObjectMapper();

  private Log log;
  private Book book;
  private WindowTracker tracker;
  private Javalin app;
  private Path tempRoot;
  private Path stagingTemplate;
  private FakeExtractor extractor;

  /** A fake extractor: records the calls and copies the synthetic staging file. */
  private final class FakeExtractor implements Extractor {
    final List<String> passwords = new CopyOnWriteArrayList<>();

    /** What a run waits for before it extracts; nothing unless a test sets it. */
    volatile CountDownLatch gate = new CountDownLatch(0);

    @Override
    public Extraction extract(
        Path money, String password, boolean fullAccountNumbers, Path workDir) {
      passwords.add(password);
      try {
        gate.await();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException(e);
      }
      try {
        Path staging =
            Files.copy(
                stagingTemplate,
                workDir.resolve("staging.sqlite"),
                StandardCopyOption.REPLACE_EXISTING);
        Instant saved =
            Files.getLastModifiedTime(money).toInstant().truncatedTo(ChronoUnit.SECONDS);
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + staging);
            PreparedStatement ps = c.prepareStatement("update meta set value = ? where key = ?")) {
          ps.setString(1, saved.toString());
          ps.setString(2, "source_mtime");
          ps.executeUpdate();
          ps.setString(1, saved.plusSeconds(3600).toString());
          ps.setString(2, "extracted_at");
          ps.executeUpdate();
        }
        return new Extraction(staging, null);
      } catch (IOException | SQLException e) {
        throw new IllegalStateException(e);
      }
    }
  }

  @BeforeEach
  void start() throws Exception {
    log = Log.consoleOnly(new PrintStream(logBuffer, true, StandardCharsets.UTF_8));
    Config c =
        new Config(
            Mode.SERVER,
            "127.0.0.1",
            0,
            tmp,
            true,
            tmp.resolve("logs"),
            tmp.resolve("bookdir").resolve("books.sqlite"),
            Duration.ofSeconds(15));
    // As a plain setup makes it: the schema and the local user, no book row.
    Files.createDirectories(c.bookFile().getParent());
    book = Book.create(c.bookFile(), log);
    Users.ensure(
        book.dsl(), Users.LOCAL, Users.LOCAL, Locale.forLanguageTag("en-AU").toLanguageTag());
    stagingTemplate =
        StagingSamples.minimal(
            Files.createDirectories(tmp.resolve("staging-template")), "template.sqlite");
    tempRoot = tmp.resolve("import-temp");
    extractor = new FakeExtractor();
    tracker = WindowTracker.counting();
    app =
        SignedInServer.create(
            c,
            log,
            tracker,
            null,
            book,
            Clock.systemUTC(),
            new ImportService(book, extractor, tempRoot, log),
            null);
    app.start(c.host(), c.port());
  }

  @AfterEach
  void stop() throws Exception {
    app.stop();
    tracker.close();
    book.close();
  }

  // ---- helpers ---------------------------------------------------------------------------------

  private String url(String path) {
    return "http://127.0.0.1:" + app.port() + path;
  }

  private HttpResponse<String> get(String path) throws Exception {
    return http.send(
        HttpRequest.newBuilder(URI.create(url(path))).build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private JsonNode info() throws Exception {
    HttpResponse<String> r = get("/api/import");
    assertEquals(200, r.statusCode(), r.body());
    return json.readTree(r.body());
  }

  /**
   * A multipart body; a null value omits that field. The file goes last, as the web app sends it.
   */
  private static byte[] multipart(String baseCurrency, String bookName) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try {
      String[][] fields = {
        {"password", PASSWORD},
        {"lastModified", String.valueOf(LAST_MODIFIED)},
        {"baseCurrency", baseCurrency},
        {"bookName", bookName}
      };
      for (String[] field : fields) {
        if (field[1] != null) {
          out.write(
              ("--"
                      + BOUNDARY
                      + "\r\nContent-Disposition: form-data; name=\""
                      + field[0]
                      + "\"\r\n\r\n"
                      + field[1]
                      + "\r\n")
                  .getBytes(StandardCharsets.UTF_8));
        }
      }
      out.write(
          ("--"
                  + BOUNDARY
                  + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\""
                  + UPLOAD_NAME
                  + "\"\r\nContent-Type: application/octet-stream\r\n\r\n")
              .getBytes(StandardCharsets.UTF_8));
      out.write(UPLOAD_CONTENT.getBytes(StandardCharsets.UTF_8));
      out.write("\r\n".getBytes(StandardCharsets.UTF_8));
      out.write(("--" + BOUNDARY + "--\r\n").getBytes(StandardCharsets.UTF_8));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return out.toByteArray();
  }

  private HttpResponse<String> post(String baseCurrency, String bookName) throws Exception {
    return http.send(
        HttpRequest.newBuilder(URI.create(url("/api/import")))
            .header("Content-Type", "multipart/form-data; boundary=" + BOUNDARY)
            .header("X-MoneyRedux-Request", "1")
            .POST(HttpRequest.BodyPublishers.ofByteArray(multipart(baseCurrency, bookName)))
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private JsonNode status() throws Exception {
    return info().get("status");
  }

  private boolean stateIs(String state) {
    try {
      return status().get("state").asText().equals(state);
    } catch (Exception e) {
      return false;
    }
  }

  private JsonNode awaitFinished() throws Exception {
    await("the import to finish", () -> stateIs("DONE") || stateIs("FAILED"));
    return status();
  }

  private static void await(String what, BooleanSupplier condition) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("timed out waiting for " + what);
      }
      Thread.sleep(20);
    }
  }

  private void assertRefused(HttpResponse<String> r, int status, String code, String field)
      throws Exception {
    assertEquals(status, r.statusCode(), r.body());
    JsonNode e = json.readTree(r.body());
    assertEquals(code, e.get("code").asText());
    if (field != null) {
      assertEquals(field, e.get("params").get("field").asText());
    }
    assertEquals(0, extractor.passwords.size(), "nothing ran");
    assertEquals(0, book.dsl().fetchCount(BOOK), "no book row written by a refusal");
  }

  /** No canary (book name, password, upload name or content) and no temp path in the log. */
  private void assertNoBookNameInLog() {
    String logged = logBuffer.toString(StandardCharsets.UTF_8);
    for (String canary :
        new String[] {"CANARY_BOOK_NAME", PASSWORD, "CANARY_UPLOAD_NAME", UPLOAD_CONTENT}) {
      assertFalse(logged.contains(canary), "log must not contain " + canary);
    }
    assertFalse(logged.contains(tempRoot.toString()), "log must not contain the temp root path");
  }

  private static List<String> baseCurrencies(JsonNode info) {
    List<String> codes = new ArrayList<>();
    info.get("baseCurrencies").forEach(n -> codes.add(n.asText()));
    return codes;
  }

  private void deleteSourceIdentityFromStaging() throws SQLException {
    try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + stagingTemplate);
        Statement s = c.createStatement()) {
      s.executeUpdate("delete from meta where key = 'source_identity'");
    }
  }

  private String bookName() {
    return book.dsl().select(BOOK.NAME).from(BOOK).fetchOne(BOOK.NAME);
  }

  private String bookBaseCurrency() {
    return book.dsl().select(BOOK.BASE_CURRENCY_CODE).from(BOOK).fetchOne(BOOK.BASE_CURRENCY_CODE);
  }

  // ---- GET /api/import -------------------------------------------------------------------------

  @Test
  void infoOfABrandNewBookIsNewBook() throws Exception {
    assertTrue(info().get("newBook").asBoolean());
    assertEquals(0, book.dsl().fetchCount(BOOK));
  }

  @Test
  void infoListsTheTwoDecimalCurrenciesFromTheSeedSortedByCode() throws Exception {
    List<String> codes = baseCurrencies(info());
    assertTrue(codes.containsAll(List.of("AUD", "EUR", "USD")), codes.toString());
    assertFalse(codes.contains("JPY"), "a currency with no minor units is not offered");
    assertEquals(codes.stream().sorted().toList(), codes, "sorted by code");
    assertEquals(codes.stream().distinct().toList(), codes, "no duplicates");
  }

  @Test
  void infoDefaultsTheBaseCurrencyFromTheLocalUsersLocaleRegion() throws Exception {
    // The book was started with en-AU.
    assertEquals("AUD", info().get("defaultBaseCurrency").asText());
  }

  @Test
  void infoDefaultsToUsdWhenTheUsersLocaleIsUs() throws Exception {
    book.dsl().execute("update user_setting set locale = ?", "en-US");
    assertEquals("USD", info().get("defaultBaseCurrency").asText());
  }

  @Test
  void infoHasNoDefaultWhenTheLocaleHasNoRegion() throws Exception {
    book.dsl().execute("update user_setting set locale = ?", "en");
    JsonNode body = info();
    assertTrue(body.get("newBook").asBoolean());
    assertTrue(body.get("defaultBaseCurrency").isNull(), body.toString());
  }

  // ---- POST validation: new book ---------------------------------------------------------------

  @Test
  void postWithoutBaseCurrencyIsBadRequestForThatFieldAndNothingRuns() throws Exception {
    assertRefused(post(null, CANARY_BOOK_NAME), 400, "BAD_REQUEST", "baseCurrency");
  }

  @Test
  void postWithABlankBaseCurrencyIsBadRequestForThatField() throws Exception {
    assertRefused(post("  ", CANARY_BOOK_NAME), 400, "BAD_REQUEST", "baseCurrency");
  }

  @Test
  void postWithAnUnknownBaseCurrencyIsBadRequestForThatField() throws Exception {
    assertRefused(post("ZZZ", CANARY_BOOK_NAME), 400, "BAD_REQUEST", "baseCurrency");
  }

  @Test
  void postWithAZeroDecimalBaseCurrencyIsBadRequestForThatField() throws Exception {
    assertRefused(post("JPY", CANARY_BOOK_NAME), 400, "BAD_REQUEST", "baseCurrency");
  }

  @Test
  void postWithoutBookNameIsBadRequestForThatField() throws Exception {
    assertRefused(post("AUD", null), 400, "BAD_REQUEST", "bookName");
  }

  @Test
  void postWithABlankBookNameIsBadRequestForThatField() throws Exception {
    assertRefused(post("AUD", " \t "), 400, "BAD_REQUEST", "bookName");
  }

  @Test
  void postWithABookNameOver100CharactersIsBadRequestForThatField() throws Exception {
    assertRefused(post("AUD", "N".repeat(101)), 400, "BAD_REQUEST", "bookName");
  }

  @Test
  void postWithABookNameOf100CharactersIsAccepted() throws Exception {
    String name = "N".repeat(100);
    assertEquals(202, post("AUD", name).statusCode());
    assertEquals("DONE", awaitFinished().get("state").asText());
    assertEquals(name, bookName());
  }

  @Test
  void baseCurrencyIsCheckedBeforeBookName() throws Exception {
    assertRefused(post(null, null), 400, "BAD_REQUEST", "baseCurrency");
  }

  // ---- POST: the first import ------------------------------------------------------------------

  @Test
  void firstImportWritesTheBookRowWithTheNameStrippedAndTheBaseCurrency() throws Exception {
    HttpResponse<String> r = post("EUR", "  " + CANARY_BOOK_NAME + "  ");
    assertEquals(202, r.statusCode(), r.body());
    JsonNode st = awaitFinished();
    assertEquals("DONE", st.get("state").asText(), st.toString());
    assertFalse(st.get("result").get("reimport").asBoolean());
    assertEquals(1, book.dsl().fetchCount(BOOK));
    assertEquals(CANARY_BOOK_NAME, bookName());
    assertEquals("EUR", bookBaseCurrency());
    assertEquals(1, book.dsl().fetchCount(ACCOUNT));
    assertNoBookNameInLog();
  }

  @Test
  void firstImportSeedsCurrenciesWithOnlyTheBaseCurrencyEnabled() throws Exception {
    assertEquals(0, book.dsl().fetchCount(CURRENCY), "a new book has no currencies yet");
    assertEquals(202, post("USD", CANARY_BOOK_NAME).statusCode());
    assertEquals("DONE", awaitFinished().get("state").asText());
    assertTrue(book.dsl().fetchCount(CURRENCY) > 100, "the seed's currencies are present");
    List<String> enabled =
        book.dsl()
            .select(CURRENCY.CODE)
            .from(CURRENCY)
            .where(CURRENCY.IS_ENABLED.eq(1L))
            .fetch(CURRENCY.CODE);
    assertEquals(List.of("USD"), enabled);
  }

  @Test
  void firstImportSeedsAccountGroupsAndAccountKindDefaults() throws Exception {
    assertEquals(0, book.dsl().fetchCount(ACCOUNT_GROUP));
    assertEquals(202, post("AUD", CANARY_BOOK_NAME).statusCode());
    assertEquals("DONE", awaitFinished().get("state").asText());
    assertTrue(book.dsl().fetchCount(ACCOUNT_GROUP) > 0);
    assertTrue(
        book.dsl().fetchCount(DSL.table("account_kind_default")) > 0,
        "account_kind_default is seeded");
  }

  @Test
  void afterTheFirstImportInfoIsNoLongerNewBook() throws Exception {
    assertEquals(202, post("AUD", CANARY_BOOK_NAME).statusCode());
    assertEquals("DONE", awaitFinished().get("state").asText());
    JsonNode body = info();
    assertFalse(body.get("newBook").asBoolean());
    assertEquals(0, body.get("baseCurrencies").size());
    assertTrue(body.get("defaultBaseCurrency").isNull());
  }

  @Test
  void afterTheFirstImportTheBookIsNoLongerNewInItsStateOrOverTheSocket() throws Exception {
    List<String> before = connect();
    await("the new book on connect", () -> toldNewBook(before, true));
    assertTrue(bookState().get("newBook").asBoolean());

    assertEquals(202, post("AUD", CANARY_BOOK_NAME).statusCode());
    assertEquals("DONE", awaitFinished().get("state").asText());

    assertFalse(bookState().get("newBook").asBoolean());
    await("the filled book, in the open window", () -> toldNewBook(before, false));
    List<String> after = connect();
    await("the filled book on connect", () -> toldNewBook(after, false));
    assertFalse(toldNewBook(after, true));
  }

  @Test
  void whileAnImportRunsTheBookCannotBeSetUpWithoutOne() throws Exception {
    extractor.gate = new CountDownLatch(1);
    try {
      assertEquals(202, post("AUD", CANARY_BOOK_NAME).statusCode());
      HttpResponse<String> r =
          http.send(
              HttpRequest.newBuilder(URI.create(url("/api/book/new")))
                  .header("Content-Type", "application/json")
                  .POST(
                      HttpRequest.BodyPublishers.ofString(
                          "{\"name\":\"CANARY_BOOK_NAME_B\",\"baseCurrency\":\"AUD\"}"))
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      assertEquals(409, r.statusCode(), r.body());
      assertEquals("BOOK_BUSY", json.readTree(r.body()).get("code").asText());
    } finally {
      extractor.gate.countDown();
    }
    assertEquals("DONE", awaitFinished().get("state").asText());
    assertEquals(CANARY_BOOK_NAME, bookName());
  }

  private JsonNode bookState() throws Exception {
    return json.readTree(get("/api/book/state").body());
  }

  /** A window's socket, and the messages it is sent. */
  private List<String> connect() throws Exception {
    List<String> messages = new CopyOnWriteArrayList<>();
    http.newWebSocketBuilder()
        .buildAsync(
            URI.create("ws://127.0.0.1:" + app.port() + ServerApp.WS_PATH),
            new WebSocket.Listener() {
              @Override
              public CompletionStage<?> onText(WebSocket w, CharSequence data, boolean last) {
                messages.add(data.toString());
                w.request(1);
                return null;
              }
            })
        .get(5, TimeUnit.SECONDS);
    return messages;
  }

  private static boolean toldNewBook(List<String> messages, boolean newBook) {
    return messages.stream()
        .anyMatch(m -> m.contains("\"type\":\"book\"") && m.contains("\"newBook\":" + newBook));
  }

  @Test
  void aFailedFirstImportLeavesNoBookRowNoCurrenciesAndNoAccountGroups() throws Exception {
    deleteSourceIdentityFromStaging();
    assertEquals(202, post("AUD", CANARY_BOOK_NAME).statusCode());
    JsonNode st = awaitFinished();
    assertEquals("FAILED", st.get("state").asText(), st.toString());
    assertEquals("SOURCE_IDENTITY_MISSING", st.get("reason").asText());
    assertEquals(0, book.dsl().fetchCount(BOOK));
    assertEquals(0, book.dsl().fetchCount(CURRENCY));
    assertEquals(0, book.dsl().fetchCount(ACCOUNT_GROUP));
    assertEquals(0, book.dsl().fetchCount(ACCOUNT));
    assertTrue(info().get("newBook").asBoolean(), "still a new book, so the user can retry");
    assertNoBookNameInLog();
  }

  @Test
  void aRetryWithValidStagingAfterAFailedFirstImportSucceeds() throws Exception {
    Path good = Files.copy(stagingTemplate, tmp.resolve("good.sqlite"));
    deleteSourceIdentityFromStaging();
    assertEquals(202, post("AUD", CANARY_BOOK_NAME).statusCode());
    assertEquals("FAILED", awaitFinished().get("state").asText());

    Files.copy(good, stagingTemplate, StandardCopyOption.REPLACE_EXISTING);
    assertEquals(202, post("USD", CANARY_BOOK_NAME).statusCode());
    JsonNode st = awaitFinished();
    assertEquals("DONE", st.get("state").asText(), st.toString());
    assertEquals(1, book.dsl().fetchCount(BOOK));
    assertEquals("USD", bookBaseCurrency());
    assertEquals(1, book.dsl().fetchCount(ACCOUNT));
  }

  @Test
  void theBookNameIsNeverLoggedOnSuccessOrRefusal() throws Exception {
    assertEquals(400, post("ZZZ", CANARY_BOOK_NAME).statusCode());
    assertEquals(202, post("AUD", CANARY_BOOK_NAME).statusCode());
    assertEquals("DONE", awaitFinished().get("state").asText());
    assertNoBookNameInLog();
  }

  // ---- re-import -------------------------------------------------------------------------------

  @Test
  void reimportAfterTheFirstImportWithoutTheFieldsSucceedsAndIsMarkedReimport() throws Exception {
    assertEquals(202, post("AUD", CANARY_BOOK_NAME).statusCode());
    JsonNode first = awaitFinished();
    assertEquals("DONE", first.get("state").asText(), first.toString());
    long firstRun = first.get("result").get("importRunId").asLong();

    assertEquals(202, post(null, null).statusCode());
    await(
        "a second finished run",
        () -> {
          try {
            JsonNode s = status();
            return s.get("state").asText().equals("DONE")
                && s.get("result").get("importRunId").asLong() != firstRun;
          } catch (Exception e) {
            return false;
          }
        });
    assertTrue(status().get("result").get("reimport").asBoolean());
    assertEquals(1, book.dsl().fetchCount(ACCOUNT), "a re-import does not duplicate rows");
    assertEquals(1, book.dsl().fetchCount(BOOK));
  }

  @Test
  void reimportWithTheFieldsIsConflictBookExistsAndNothingRuns() throws Exception {
    assertEquals(202, post("AUD", CANARY_BOOK_NAME).statusCode());
    assertEquals("DONE", awaitFinished().get("state").asText());
    int ran = extractor.passwords.size();

    HttpResponse<String> r = post("AUD", CANARY_BOOK_NAME);
    assertEquals(409, r.statusCode(), r.body());
    assertEquals("BOOK_EXISTS", json.readTree(r.body()).get("code").asText());
    assertEquals(ran, extractor.passwords.size(), "the extractor was not called again");
    assertFalse(r.body().contains(CANARY_BOOK_NAME));
    assertNoBookNameInLog();
  }

  // ---- a brand-new book serves the other endpoints ---------------------------------------------

  @Test
  void accountsCurrenciesAndSettingsAnswer200OnABookWithNoBookRow() throws Exception {
    assertEquals(0, book.dsl().fetchCount(BOOK));
    for (String path : List.of("/api/accounts", "/api/currencies", "/api/settings")) {
      HttpResponse<String> r = get(path);
      assertEquals(200, r.statusCode(), path + " " + r.body());
    }
  }
}
