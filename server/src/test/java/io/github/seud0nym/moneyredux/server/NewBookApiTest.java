package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT_GROUP;
import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT_KIND_DEFAULT;
import static io.github.seud0nym.moneyredux.server.db.Tables.BOOK;
import static io.github.seud0nym.moneyredux.server.db.Tables.BUDGET_GROUP;
import static io.github.seud0nym.moneyredux.server.db.Tables.CATEGORY;
import static io.github.seud0nym.moneyredux.server.db.Tables.CURRENCY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.Cipher;
import io.javalin.Javalin;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Giving a book with no {@code book} row its name, base currency and starter data (issue #485).
 * Synthetic data, canary strings: the book's name never reaches a log.
 */
class NewBookApiTest {

  private static final String NAME = "CANARY_BOOK_485";
  private static final String PASSWORD = "CANARY_PASSWORD_485";
  private static final String NEW = "/api/book/new";

  @TempDir Path tmp;

  private final ByteArrayOutputStream logBuffer = new ByteArrayOutputStream();
  private final Log log = Log.consoleOnly(new PrintStream(logBuffer, true, StandardCharsets.UTF_8));
  private final HttpClient http = HttpClient.newHttpClient();
  private final List<WebSocket> sockets = new ArrayList<>();
  private Locale locale = Locale.forLanguageTag("en-AU");
  private Path bookFile;
  private WindowTracker tracker;
  private BookHolder holder;
  private Javalin app;
  private final CountDownLatch held = new CountDownLatch(1);
  private final CountDownLatch release = new CountDownLatch(1);

  private record Resp(int status, String body) {
    JsonNode json() throws Exception {
      return new ObjectMapper().readTree(body);
    }
  }

  @AfterEach
  void stop() {
    for (WebSocket s : sockets) {
      s.abort();
    }
    stopServer();
  }

  private void stopServer() {
    if (app != null) {
      app.stop();
      app = null;
    }
    if (tracker != null) {
      tracker.close();
      tracker = null;
    }
    if (holder != null) {
      holder.close();
      holder = null;
    }
  }

  private void start(Path file) {
    stopServer();
    bookFile = file;
    Config c =
        new Config(
            Mode.SERVER,
            "127.0.0.1",
            0,
            tmp,
            true,
            tmp.resolve("logs"),
            bookFile,
            Duration.ofSeconds(15));
    holder = OneBook.start(c, log, locale, new UnlockThrottle(() -> 1_000_000_000_000L));
    tracker = WindowTracker.counting();
    app =
        SignedInServer.create(
            c,
            log,
            tracker,
            null,
            holder,
            Clock.systemDefaultZone(),
            // A book request that stays in flight, as an import's upload does.
            cfg ->
                cfg.routes.get(
                    "/api/test/hold",
                    ctx ->
                        holder.serve(
                            ctx,
                            c2 -> {
                              held.countDown();
                              release.await();
                            })));
    app.start(c.host(), 0);
  }

  /** A book file as setup made it before this issue: no {@code book} row. */
  private Path rowlessBook() {
    Path file = tmp.resolve("rowless.sqlite");
    Book.create(file, log).close();
    return file;
  }

  // ---- http ----

  private Resp send(String method, String path, String body) throws Exception {
    HttpRequest.Builder b =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path));
    if (body != null) {
      b.header("Content-Type", "application/json");
    }
    b.method(
        method,
        body == null
            ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(body));
    HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    return new Resp(r.statusCode(), r.body());
  }

  private Resp get(String path) throws Exception {
    return send("GET", path, null);
  }

  private Resp post(String path, String body) throws Exception {
    return send("POST", path, body);
  }

  private static String newBook(String name, String currency) {
    return "{\"name\":\"" + name + "\",\"baseCurrency\":\"" + currency + "\"}";
  }

  private static JsonNode ok(Resp r) throws Exception {
    assertEquals(200, r.status(), r.body());
    return r.json();
  }

  private static void assertError(Resp r, int status, String code) throws Exception {
    assertEquals(status, r.status(), r.body());
    assertEquals(code, r.json().get("code").asText());
  }

  private boolean isNewBook() throws Exception {
    return ok(get("/api/book/state")).required("newBook").asBoolean();
  }

  private Resp setupPlain() throws Exception {
    return post("/api/book/setup/plain", "{\"confirmNotEncrypted\":true}");
  }

  private void connect(List<String> messages) throws Exception {
    WebSocket ws =
        http.newWebSocketBuilder()
            .buildAsync(
                URI.create("ws://127.0.0.1:" + app.port() + ServerApp.WS_PATH),
                new WebSocket.Listener() {
                  @Override
                  public void onOpen(WebSocket w) {
                    w.request(1);
                  }

                  @Override
                  public CompletionStage<?> onText(WebSocket w, CharSequence data, boolean last) {
                    messages.add(data.toString());
                    w.request(1);
                    return null;
                  }
                })
            .get(5, TimeUnit.SECONDS);
    sockets.add(ws);
  }

  private static void await(String what, BooleanSupplier condition) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(8).toNanos();
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("timed out waiting for " + what);
      }
      Thread.sleep(20);
    }
  }

  /** The data rows of a seed file. */
  private static int seedRows(String resource) throws IOException {
    try (InputStream in = NewBookApiTest.class.getClassLoader().getResourceAsStream(resource)) {
      String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
      return (int) text.lines().filter(l -> !l.isBlank()).count() - 1;
    }
  }

  // ---- the choices ----

  @Test
  void theChoicesAreEveryCurrentCurrencySortedWithTheLocalesAsTheDefault() throws Exception {
    start(rowlessBook());
    JsonNode choices = ok(get(NEW));
    List<String> codes = new ArrayList<>();
    choices.required("baseCurrencies").forEach(c -> codes.add(c.asText()));
    assertEquals(codes.stream().sorted().toList(), codes);
    assertTrue(codes.containsAll(List.of("AUD", "JPY", "USD")), "also those with no cents");
    assertFalse(codes.contains("DEM"), "no historic currency");
    assertEquals("AUD", choices.required("defaultBaseCurrency").asText());
  }

  @Test
  void theDefaultCurrencyFollowsTheUsersLocaleSetting() throws Exception {
    start(rowlessBook());
    ok(
        send(
            "PUT",
            "/api/settings",
            "{\"locale\":\"ja-JP\",\"fyStartMonth\":1,\"fyStartDay\":1,\"firstDayOfWeek\":1,"
                + "\"version\":"
                + ok(get("/api/settings")).required("version").asLong()
                + "}"));
    assertEquals("JPY", ok(get(NEW)).required("defaultBaseCurrency").asText());
  }

  @Test
  void aLocaleWithNoRegionHasNoDefaultCurrency() throws Exception {
    locale = Locale.ENGLISH;
    start(rowlessBook());
    assertTrue(ok(get(NEW)).required("defaultBaseCurrency").isNull());
  }

  // ---- setting up ----

  @Test
  void aPlainSetupWithoutAnImportLeavesANewBookThatCanThenBeNamed() throws Exception {
    start(tmp.resolve("book.sqlite"));
    assertFalse(isNewBook(), "no book file is not a new book");
    assertTrue(ok(setupPlain()).required("newBook").asBoolean());
    assertTrue(isNewBook());

    JsonNode done = ok(post(NEW, newBook(NAME, "AUD")));
    assertEquals("UNLOCKED", done.required("state").asText());
    assertFalse(done.required("encrypted").asBoolean());
    assertFalse(done.required("newBook").asBoolean());
    for (String field :
        List.of("recoveryKeyPending", "replacements", "stateNumber", "passwordChanges")) {
      assertTrue(done.has(field), field);
    }
    assertFalse(isNewBook());
    assertFalse(logged().contains(NAME));
  }

  @Test
  void anExistingBookWithNoBookRowIsSeededWithItsStrippedNameAndBaseCurrency() throws Exception {
    Path file = rowlessBook();
    start(file);
    assertTrue(isNewBook());
    ok(post(NEW, newBook("  " + NAME + "  ", "JPY")));
    stopServer();

    try (Book book = Book.open(file, log)) {
      var dsl = book.dsl();
      assertEquals(1, dsl.fetchCount(BOOK));
      assertEquals(NAME, dsl.fetchValue(dsl.select(BOOK.NAME).from(BOOK)));
      assertEquals("JPY", dsl.fetchValue(dsl.select(BOOK.BASE_CURRENCY_CODE).from(BOOK)));
      assertEquals(seedRows("seed/currency.csv"), dsl.fetchCount(CURRENCY));
      assertEquals(
          List.of("JPY"),
          dsl.select(CURRENCY.CODE)
              .from(CURRENCY)
              .where(CURRENCY.IS_ENABLED.eq(1L))
              .fetch(CURRENCY.CODE));
      assertEquals(seedRows("seed/en/account_group.csv"), dsl.fetchCount(ACCOUNT_GROUP));
      assertEquals(7, dsl.fetchCount(ACCOUNT_KIND_DEFAULT), "every account kind");
      assertEquals(seedRows("seed/en/budget_group.csv"), dsl.fetchCount(BUDGET_GROUP));
      assertEquals(seedRows("seed/en/category.csv"), dsl.fetchCount(CATEGORY));
    }
    assertFalse(logged().contains(NAME));
  }

  @Test
  void aNameOfExactly100CodePointsIsTaken() throws Exception {
    start(rowlessBook());
    // Two chars each in Java: the limit is on code points.
    ok(post(NEW, newBook("\uD83D\uDCB0".repeat(100), "AUD")));
    assertFalse(isNewBook());
  }

  @Test
  void anAccountCanBeAddedAndTheHomePanelsLoadOnTheNewBook() throws Exception {
    start(rowlessBook());
    ok(post(NEW, newBook(NAME, "AUD")));

    Resp created =
        post(
            "/api/accounts",
            "{\"name\":\"CANARY_ACCOUNT_485\",\"kind\":\"bank\",\"currencyCode\":\"AUD\","
                + "\"openedOn\":\"2020-02-29\"}");
    assertEquals(201, created.status(), created.body());
    String groupUid = created.json().required("groupUid").asText();

    JsonNode accounts = ok(get("/api/accounts"));
    assertEquals(1, accounts.required("accounts").size());
    List<String> names = new ArrayList<>();
    accounts
        .required("groups")
        .forEach(
            g -> {
              if (g.get("uid").asText().equals(groupUid)) {
                names.add(g.get("name").asText());
              }
            });
    assertEquals(List.of("Bank accounts"), names);
    ok(get("/api/bills"));
    ok(get("/api/forecast?until=" + LocalDate.now().plusDays(30)));
    ok(get("/api/spending"));
    ok(get("/api/portfolio"));
  }

  @Test
  void categoriesTheUserAlreadyMadeAreKeptUsedAsParentsAndGivenTheirRole() throws Exception {
    Path file = rowlessBook();
    start(file);
    String food = category("\"name\":\"fOOD\",\"kind\":\"expense\"");
    String interest = category("\"name\":\"INTEREST EXPENSE\",\"kind\":\"expense\"");
    String loan = category("\"name\":\"loan INTEREST\",\"parentUid\":\"" + interest + "\"");

    ok(post(NEW, newBook(NAME, "AUD")));
    stopServer();

    try (Book book = Book.open(file, log)) {
      var dsl = book.dsl();
      assertEquals(seedRows("seed/en/category.csv"), dsl.fetchCount(CATEGORY), "no duplicates");
      var kept = dsl.selectFrom(CATEGORY).where(CATEGORY.UID.eq(food)).fetchOne();
      assertEquals("fOOD", kept.get(CATEGORY.NAME));
      var groceries = dsl.selectFrom(CATEGORY).where(CATEGORY.NAME.eq("Groceries")).fetchOne();
      assertEquals(kept.get(CATEGORY.ID), groceries.get(CATEGORY.PARENT_ID));
      var keptLoan = dsl.selectFrom(CATEGORY).where(CATEGORY.UID.eq(loan)).fetchOne();
      assertEquals("loan_interest", keptLoan.get(CATEGORY.ROLE));
    }
  }

  private String category(String properties) throws Exception {
    Resp r = post("/api/categories", "{" + properties + "}");
    assertEquals(201, r.status(), r.body());
    return r.json().required("uid").asText();
  }

  // ---- refusals ----

  @Test
  void aBadNameCurrencyOrPropertyIsRefusedAndNothingIsWritten() throws Exception {
    Path file = rowlessBook();
    start(file);
    for (String name : List.of("", "   ", "x".repeat(101))) {
      assertField(post(NEW, newBook(name, "AUD")), "name");
    }
    for (String currency : List.of("ZZZ", "DEM", "")) {
      assertField(post(NEW, newBook(NAME, currency)), "baseCurrency");
    }
    assertField(
        post(NEW, "{\"name\":\"" + NAME + "\",\"baseCurrency\":\"AUD\",\"CANARY_EXTRA\":1}"),
        "body");
    assertTrue(isNewBook());
    stopServer();

    try (Book book = Book.open(file, log)) {
      assertEquals(0, book.dsl().fetchCount(BOOK));
      assertEquals(0, book.dsl().fetchCount(CURRENCY));
      assertEquals(0, book.dsl().fetchCount(ACCOUNT_GROUP));
      assertEquals(0, book.dsl().fetchCount(BUDGET_GROUP));
      assertEquals(0, book.dsl().fetchCount(CATEGORY));
    }
    assertFalse(logged().contains(NAME));
    assertFalse(logged().contains("CANARY_EXTRA"));
  }

  private static void assertField(Resp r, String field) throws Exception {
    assertError(r, 400, "BAD_REQUEST");
    assertEquals(field, r.json().get("params").get("field").asText(), r.body());
  }

  @Test
  void aSecondSetupIs409BookExists() throws Exception {
    start(rowlessBook());
    ok(post(NEW, newBook(NAME, "AUD")));
    Resp second = post(NEW, newBook("CANARY_SECOND_485", "USD"));
    assertError(second, 409, "BOOK_EXISTS");
    assertFalse(logged().contains("CANARY_SECOND_485"));
  }

  @Test
  void aDatabaseErrorIsAnInternalErrorThatEchoesNothingAndLeavesTheBookNew() throws Exception {
    Path file = rowlessBook();
    try (Book book = Book.open(file, log)) {
      // In the way of the starter currencies.
      book.dsl()
          .insertInto(CURRENCY)
          .set(CURRENCY.CODE, "ZAR")
          .set(CURRENCY.MINOR_UNITS, 2L)
          .execute();
    }
    start(file);
    Resp failed = post(NEW, newBook(NAME, "AUD"));
    assertError(failed, 500, "INTERNAL_ERROR");
    assertFalse(failed.body().contains(NAME));
    assertFalse(logged().contains(NAME));
    assertTrue(isNewBook());
  }

  /**
   * So an import whose upload is on its way has started, and is seen, before the book is filled.
   */
  @Test
  void setupWaitsForTheBookRequestsInFlight() throws Exception {
    start(rowlessBook());
    try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
      Future<Resp> holding = pool.submit(() -> get("/api/test/hold"));
      assertTrue(held.await(8, TimeUnit.SECONDS));
      Future<Resp> setup = pool.submit(() -> post(NEW, newBook(NAME, "AUD")));
      try {
        assertThrows(TimeoutException.class, () -> setup.get(1, TimeUnit.SECONDS));
      } finally {
        release.countDown();
      }
      assertEquals(200, holding.get(8, TimeUnit.SECONDS).status());
      ok(setup.get(8, TimeUnit.SECONDS));
    }
    assertFalse(isNewBook());
  }

  @Test
  void withNoBookFileTheChoicesAreLockedAndSetupIsNoBook() throws Exception {
    Path file = tmp.resolve("none.sqlite");
    start(file);
    assertError(get(NEW), 423, "BOOK_LOCKED");
    assertError(post(NEW, newBook(NAME, "AUD")), 409, "NO_BOOK");
    assertFalse(Files.exists(file));
  }

  // ---- encrypted ----

  @Test
  void anEncryptedNewBookStaysNewOverLockAndUnlockUntilItIsNamed() throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    start(tmp.resolve("enc.sqlite"));
    String key =
        ok(post("/api/book/setup/key", "{\"password\":\"" + PASSWORD + "\"}"))
            .get("recoveryKey")
            .asText();
    JsonNode made =
        ok(
            post(
                "/api/book/setup/encrypted",
                "{\"lastGroup\":\"" + key.substring(key.length() - 4) + "\"}"));
    assertTrue(made.required("newBook").asBoolean());

    assertFalse(ok(post("/api/book/lock", null)).required("newBook").asBoolean());
    assertError(get(NEW), 423, "BOOK_LOCKED");
    assertError(post(NEW, newBook(NAME, "AUD")), 423, "BOOK_LOCKED");
    String unlock = "{\"password\":\"" + PASSWORD + "\"}";
    assertTrue(ok(post("/api/book/unlock", unlock)).required("newBook").asBoolean());

    JsonNode done = ok(post(NEW, newBook(NAME, "AUD")));
    assertTrue(done.required("encrypted").asBoolean());
    assertFalse(done.required("newBook").asBoolean());
    ok(post("/api/book/lock", null));
    assertFalse(ok(post("/api/book/unlock", unlock)).required("newBook").asBoolean());
    assertFalse(logged().contains(NAME));
    assertFalse(logged().contains(PASSWORD));
  }

  // ---- websocket ----

  @Test
  void everyWindowIsToldTheBookIsNewAndThenThatItIsNot() throws Exception {
    start(rowlessBook());
    List<String> first = new CopyOnWriteArrayList<>();
    List<String> second = new CopyOnWriteArrayList<>();
    connect(first);
    connect(second);
    await("the new book on connect", () -> told(first, true) && told(second, true));

    ok(post(NEW, newBook(NAME, "AUD")));
    await("the named book", () -> told(first, false) && told(second, false));
    assertFalse(String.join("", first).contains(NAME));
  }

  /** Whether a book message with that {@code newBook} arrived. */
  private static boolean told(List<String> messages, boolean newBook) {
    return messages.stream()
        .map(m -> m.replaceAll("\\s", ""))
        .anyMatch(
            m ->
                m.startsWith("{\"type\":\"book\",\"id\":\"")
                    && m.contains(",\"state\":\"UNLOCKED\"")
                    && m.contains(",\"newBook\":" + newBook + ","));
  }

  private String logged() {
    return logBuffer.toString(StandardCharsets.UTF_8);
  }
}
