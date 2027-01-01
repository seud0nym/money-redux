package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT;
import static io.github.seud0nym.moneyredux.server.db.Tables.BOOK;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.Cipher;
import io.github.seud0nym.moneyredux.server.book.Seed;
import io.github.seud0nym.moneyredux.server.book.Uid;
import io.github.seud0nym.moneyredux.server.imports.ExtractFailed;
import io.github.seud0nym.moneyredux.server.imports.Extraction;
import io.github.seud0nym.moneyredux.server.imports.Extractor;
import io.github.seud0nym.moneyredux.server.imports.ImportService;
import io.github.seud0nym.moneyredux.server.imports.ImportStatus;
import io.github.seud0nym.moneyredux.server.imports.ImportTurn;
import io.github.seud0nym.moneyredux.server.imports.MnyExtractor;
import io.github.seud0nym.moneyredux.server.imports.MnyImport;
import io.github.seud0nym.moneyredux.server.imports.StagingSamples;
import io.javalin.Javalin;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.net.Socket;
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
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The import API: GET/POST /api/import and the status messages on /api/ws, over a fresh book and a
 * fake extractor that hands back a synthetic staging file. Synthetic data, canary strings.
 */
class ImportApiTest {

  private static final String PASSWORD = "CANARY_PASSWORD_ONE";
  private static final String UPLOAD_NAME = "CANARY_UPLOAD_NAME.mny";
  private static final String UPLOAD_CONTENT = "CANARY_FILE_CONTENT_ONE";
  private static final String[] CANARIES = {
    PASSWORD,
    "CANARY_UPLOAD_NAME",
    UPLOAD_CONTENT,
    "CANARY_ACCT_ONE",
    "CANARY_ACCT_TWO",
    "CANARY_ACCT_IN_APP",
    "CANARY_PAYEE_ONE",
    "CANARY_MEMO_ONE",
    "CANARY_INSTITUTION_ONE"
  };
  private static final long LAST_MODIFIED = 1_700_000_000_000L;
  private static final String BOUNDARY = "----CanaryBoundary7MA4YWxk";

  @TempDir Path tmp;

  private final ByteArrayOutputStream logBuffer = new ByteArrayOutputStream();
  private final HttpClient http = HttpClient.newHttpClient();
  private final ObjectMapper json = new ObjectMapper();
  private final List<WebSocket> sockets = new ArrayList<>();

  private Log log;
  private Book book;
  private WindowTracker tracker;
  private Javalin app;
  private Path tempRoot;
  private Path stagingTemplate;
  private FakeExtractor extractor;

  /**
   * A fake extractor: records what it was given, optionally blocks, then fails or copies staging.
   */
  private final class FakeExtractor implements Extractor {
    final List<String> passwords = new CopyOnWriteArrayList<>();
    final List<byte[]> uploads = new CopyOnWriteArrayList<>();
    final List<Long> lastModifiedMs = new CopyOnWriteArrayList<>();
    final List<Boolean> fullAccountNumbers = new CopyOnWriteArrayList<>();
    final CountDownLatch entered = new CountDownLatch(1);
    volatile CountDownLatch gate;
    volatile RuntimeException failure;

    @Override
    public Extraction extract(Path money, String password, boolean fullNumbers, Path workDir) {
      passwords.add(password);
      fullAccountNumbers.add(fullNumbers);
      try {
        uploads.add(Files.readAllBytes(money));
        lastModifiedMs.add(Files.getLastModifiedTime(money).toMillis());
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
      entered.countDown();
      CountDownLatch g = gate;
      if (g != null) {
        try {
          if (!g.await(20, TimeUnit.SECONDS)) {
            throw new IllegalStateException("gate never opened");
          }
        } catch (InterruptedException e) {
          throw new IllegalStateException(e);
        }
      }
      if (failure != null) {
        throw failure;
      }
      try {
        Path staging =
            Files.copy(
                stagingTemplate,
                workDir.resolve("staging.sqlite"),
                StandardCopyOption.REPLACE_EXISTING);
        // Like the real extractor: staging's source_mtime is the upload's modification time.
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
    book = Book.create(tmp.resolve("book.db"), log);
    Seed.currencies(book.dsl());
    Seed.accountGroups(book.dsl(), "en");
    book.dsl()
        .insertInto(BOOK)
        .set(BOOK.ID, 1L)
        .set(BOOK.UID, Uid.next())
        .set(BOOK.NAME, "CANARY_BOOK")
        .set(BOOK.BASE_CURRENCY_CODE, "AUD")
        .execute();
    Path stagingDir = Files.createDirectories(tmp.resolve("staging-template"));
    stagingTemplate = StagingSamples.minimal(stagingDir, "template.sqlite");
    tempRoot = tmp.resolve("import-temp");
    extractor = new FakeExtractor();
    startServer(extractor, true);
  }

  private void startServer(Extractor ex, boolean withService) {
    tracker = WindowTracker.counting();
    Config c =
        new Config(
            Mode.SERVER,
            "127.0.0.1",
            0,
            Path.of("canary-data-dir"),
            true,
            Path.of("canary-data-dir").resolve("logs"),
            Duration.ofSeconds(15));
    ImportService imports = withService ? new ImportService(book, ex, tempRoot, log) : null;
    app = SignedInServer.create(c, log, tracker, null, book, Clock.systemUTC(), imports, null);
    app.start(c.host(), c.port());
  }

  @AfterEach
  void stop() throws Exception {
    if (extractor != null && extractor.gate != null) {
      extractor.gate.countDown();
    }
    for (WebSocket ws : sockets) {
      ws.abort();
    }
    app.stop();
    tracker.close();
    book.close();
  }

  // ---- helpers ---------------------------------------------------------------------------------

  private String url(String path) {
    return "http://127.0.0.1:" + app.port() + path;
  }

  /**
   * A multipart body by hand; a null fileBytes omits the file part, a null field omits that field.
   */
  private static byte[] multipart(
      byte[] fileBytes, String fileName, String password, String confirmOwnFile) {
    return multipart(
        fileBytes, fileName, password, confirmOwnFile, String.valueOf(LAST_MODIFIED), null, null);
  }

  private static byte[] multipart(
      byte[] fileBytes,
      String fileName,
      String password,
      String confirmOwnFile,
      String lastModified,
      String confirmOlder,
      String confirmRemovals) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try {
      if (fileBytes != null) {
        out.write(
            ("--"
                    + BOUNDARY
                    + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\""
                    + fileName
                    + "\"\r\nContent-Type: application/octet-stream\r\n\r\n")
                .getBytes(StandardCharsets.UTF_8));
        out.write(fileBytes);
        out.write("\r\n".getBytes(StandardCharsets.UTF_8));
      }
      String[][] fields = {
        {"password", password},
        {"confirmOwnFile", confirmOwnFile},
        {"lastModified", lastModified},
        {"confirmOlder", confirmOlder},
        {"confirmRemovals", confirmRemovals}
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
      out.write(("--" + BOUNDARY + "--\r\n").getBytes(StandardCharsets.UTF_8));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return out.toByteArray();
  }

  private HttpResponse<String> postImport(byte[] body, boolean withHeader) throws Exception {
    HttpRequest.Builder b =
        HttpRequest.newBuilder(URI.create(url("/api/import")))
            .header("Content-Type", "multipart/form-data; boundary=" + BOUNDARY);
    if (withHeader) {
      b.header("X-MoneyRedux-Request", "1");
    }
    return http.send(
        b.POST(HttpRequest.BodyPublishers.ofByteArray(body)).build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private HttpResponse<String> postUpload() throws Exception {
    return postImport(
        multipart(UPLOAD_CONTENT.getBytes(StandardCharsets.UTF_8), UPLOAD_NAME, PASSWORD, null),
        true);
  }

  private HttpResponse<String> postUpload(String lastModified, String confirmOlder)
      throws Exception {
    return postUpload(lastModified, confirmOlder, null);
  }

  private HttpResponse<String> postUpload(
      String lastModified, String confirmOlder, String confirmRemovals) throws Exception {
    return postImport(
        multipart(
            UPLOAD_CONTENT.getBytes(StandardCharsets.UTF_8),
            UPLOAD_NAME,
            PASSWORD,
            null,
            lastModified,
            confirmOlder,
            confirmRemovals),
        true);
  }

  private JsonNode status() throws Exception {
    HttpResponse<String> r =
        http.send(
            HttpRequest.newBuilder(URI.create(url("/api/import"))).build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(200, r.statusCode());
    return json.readTree(r.body()).get("status");
  }

  private boolean stateIs(String state) {
    try {
      return status().get("state").asText().equals(state);
    } catch (Exception e) {
      return false;
    }
  }

  /** Polls GET /api/import until the state is DONE or FAILED, and returns that status. */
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

  private void connect(List<String> messages) throws Exception {
    sockets.add(
        TestSocket.open(
                http.newWebSocketBuilder(),
                URI.create("ws://127.0.0.1:" + app.port() + ServerApp.WS_PATH),
                messages)
            .ws);
  }

  private void assertTempRootEmpty() throws IOException {
    if (Files.exists(tempRoot)) {
      // The server deletes an upload's parts as the request completes, which can be just after the
      // client has the response: wait for that, then check (issue #402).
      long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
      while (spooled() && System.nanoTime() < deadline) {
        Thread.onSpinWait();
      }
      // Only the (empty) spool folder may remain.
      try (Stream<Path> s = Files.walk(tempRoot)) {
        assertEquals(
            List.of(tempRoot, tempRoot.resolve("spool")),
            s.sorted().toList(),
            "the import temp root is left empty");
      }
    }
  }

  /** Whether the spool folder holds any part of an upload. */
  private boolean spooled() throws IOException {
    Path spool = tempRoot.resolve("spool");
    if (!Files.exists(spool)) {
      return false;
    }
    try (Stream<Path> s = Files.list(spool)) {
      return s.findAny().isPresent();
    }
  }

  private void assertNoCanaryInLog() {
    String logged = logBuffer.toString(StandardCharsets.UTF_8);
    for (String canary : CANARIES) {
      assertFalse(logged.contains(canary), "log must not contain " + canary);
    }
    assertFalse(logged.contains(tempRoot.toString()), "log must not contain the temp root path");
  }

  private long accountCount() {
    return book.dsl().fetchCount(ACCOUNT);
  }

  private static void assertFailedWith(JsonNode st, String reason) {
    assertEquals("FAILED", st.get("state").asText(), st.toString());
    assertEquals(reason, st.get("reason").asText());
    assertTrue(st.get("result") == null || st.get("result").isNull(), "no result on failure");
  }

  private static boolean hasDone(List<String> messages) {
    return messages.stream().anyMatch(m -> m.contains("\"DONE\""));
  }

  // ---- info ------------------------------------------------------------------------------------

  @Test
  void infoReturnsMarkerWithDigitOnlyAccountNumberAndIdleStatus() throws Exception {
    HttpResponse<String> r =
        http.send(
            HttpRequest.newBuilder(URI.create(url("/api/import"))).build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(200, r.statusCode());
    JsonNode body = json.readTree(r.body());
    assertEquals("_MoneyRedux", body.get("marker").get("accountName").asText());
    String number = body.get("marker").get("accountNumber").asText();
    assertFalse(number.isEmpty());
    assertTrue(number.matches("[0-9]+"), "digits only");
    JsonNode st = body.get("status");
    assertEquals("IDLE", st.get("state").asText());
    assertTrue(st.get("step").isNull());
    assertTrue(st.get("reason").isNull());
    assertTrue(st.get("result").isNull());
    assertFalse(body.get("newBook").asBoolean());
    assertEquals(0, body.get("baseCurrencies").size());
    assertTrue(body.get("defaultBaseCurrency").isNull());
  }

  // ---- happy path ------------------------------------------------------------------------------

  @Test
  void uploadRunsTheImportToDoneAndReportsCounts() throws Exception {
    HttpResponse<String> r = postUpload();
    assertEquals(202, r.statusCode(), r.body());
    assertEquals("RUNNING", json.readTree(r.body()).get("state").asText());

    JsonNode st = awaitFinished();
    assertEquals("DONE", st.get("state").asText(), st.toString());
    assertTrue(st.get("step").isNull());
    JsonNode result = st.get("result");
    assertTrue(result.get("importRunId").asLong() > 0);
    assertFalse(result.get("reimport").asBoolean());
    assertTrue(result.get("checksPassed").asBoolean());
    assertEquals(1, result.get("counts").get("ACCOUNT").asLong());
    assertTrue(result.has("replacedAppEdits"));
    assertTrue(result.has("synced"));
    assertTrue(result.get("moneyPassword").asBoolean(), "a password into a book that was there");
    assertEquals(1, accountCount());
    assertTempRootEmpty();

    assertEquals(List.of(PASSWORD), extractor.passwords);
    assertEquals(1, extractor.uploads.size());
    assertEquals(UPLOAD_CONTENT, new String(extractor.uploads.get(0), StandardCharsets.UTF_8));
    assertNoCanaryInLog();
  }

  @Test
  void webSocketReceivesExtractingThenImportingThenDoneInOrder() throws Exception {
    List<String> messages = new CopyOnWriteArrayList<>();
    connect(messages);
    assertEquals(202, postUpload().statusCode());
    awaitFinished();
    await("the DONE message", () -> hasDone(messages));

    List<String> seen = new ArrayList<>();
    for (String m : messages) {
      JsonNode n = json.readTree(m);
      if (!"import".equals(n.get("type").asText())) {
        continue;
      }
      JsonNode s = n.get("status");
      String tag = s.get("state").asText();
      if (!s.get("step").isNull()) {
        tag += "/" + s.get("step").asText();
      }
      if (seen.isEmpty() || !seen.get(seen.size() - 1).equals(tag)) {
        seen.add(tag);
      }
    }
    assertEquals(List.of("RUNNING/EXTRACTING", "RUNNING/IMPORTING", "DONE"), seen);
  }

  @Test
  void everyStatusOfARunHasItsNumberAndALaterRunAHigherOne() throws Exception {
    List<String> messages = new CopyOnWriteArrayList<>();
    connect(messages);
    long idle = status().required("runNumber").asLong();

    extractor.failure = new ExtractFailed(ExtractFailed.Kind.FAILED);
    long failed = json.readTree(postUpload().body()).required("runNumber").asLong();
    assertTrue(failed > idle, "a run comes after the idle status");
    assertEquals(failed, awaitFinished().required("runNumber").asLong());
    await("the FAILED message", () -> runNumbers(messages, "FAILED").equals(Set.of(failed)));
    assertEquals(Set.of(failed), runNumbers(messages, "RUNNING"));

    extractor.failure = null;
    messages.clear();
    long done = json.readTree(postUpload().body()).required("runNumber").asLong();
    assertTrue(done > failed, "each run has a higher number");
    await("the DONE message", () -> runNumbers(messages, "DONE").equals(Set.of(done)));
    assertEquals(Set.of(done), runNumbers(messages, "RUNNING"));
    assertEquals(done, status().required("runNumber").asLong());
  }

  @Test
  void aServiceThatReplacesAnotherStartsWithAHigherNumberThanAnyRunBefore() throws Exception {
    // As when the book is locked and unlocked: a window may still hold the last run's status.
    ImportTurn turn = new ImportTurn();
    extractor.failure = new ExtractFailed(ExtractFailed.Kind.FAILED);
    long last;
    try (ImportService first =
        new ImportService(book, extractor, tmp.resolve("first"), log, turn)) {
      last =
          first
              .start(
                  new ByteArrayInputStream(new byte[] {1}),
                  LAST_MODIFIED,
                  null,
                  MnyImport.Confirmed.NONE)
              .runNumber();
    }
    try (ImportService next = new ImportService(book, extractor, tmp.resolve("next"), log, turn)) {
      assertEquals(ImportStatus.IDLE, next.status().state());
      assertTrue(next.status().runNumber() > last);
    }
  }

  /** The run numbers of the import messages with this state. */
  private Set<Long> runNumbers(List<String> messages, String state) {
    Set<Long> numbers = new HashSet<>();
    for (String m : messages) {
      try {
        JsonNode n = json.readTree(m);
        if ("import".equals(n.get("type").asText())
            && state.equals(n.get("status").get("state").asText())) {
          numbers.add(n.get("status").required("runNumber").asLong());
        }
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }
    return numbers;
  }

  @Test
  void aWindowThatConnectsAfterAnImportIsGivenAHigherChangeNumber() throws Exception {
    long before = numberOnConnect();
    assertEquals(before, numberOnConnect(), "nothing changed in between");

    assertEquals(202, postUpload().statusCode());
    assertEquals("DONE", awaitFinished().get("state").asText());

    assertTrue(numberOnConnect() > before);
  }

  @Test
  void aReadOrAFailedImportGivesNoNewChangeNumberAndAWriteDoes() throws Exception {
    List<String> messages = new CopyOnWriteArrayList<>();
    connect(messages);
    await("the number", () -> !numbers(messages).isEmpty());
    long before = numbers(messages).get(0);

    extractor.failure = new ExtractFailed(ExtractFailed.Kind.FAILED);
    assertEquals(202, postUpload().statusCode());
    assertEquals("FAILED", awaitFinished().get("state").asText());
    assertEquals(before, numberOnConnect());

    HttpResponse<String> r =
        http.send(
            HttpRequest.newBuilder(URI.create(url("/api/payees")))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"name\":\"CANARY_PAYEE_ONE\"}"))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(201, r.statusCode(), r.body());

    // The connected window is told too, so that it does not take this for a change it missed.
    await("the new number", () -> numbers(messages).size() > 1);
    long after = numbers(messages).get(1);
    assertTrue(after > before);
    assertEquals(after, numberOnConnect());
    assertNoCanaryInLog();
  }

  @Test
  void noWindowIsGivenTheNumberWhileAnyRequestIsStillChangingTheBook() throws Exception {
    long before = numberOnConnect();
    // Two writes held in their handlers: neither body is sent until the test lets it go.
    try (HeldPayee one = new HeldPayee("CANARY_PAYEE_ONE")) {
      List<String> during = new CopyOnWriteArrayList<>();
      long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
      do {
        assertTrue(System.nanoTime() < deadline, "the write never got in");
        during.clear();
        connect(during);
        Thread.sleep(500);
      } while (!numbers(during).isEmpty());

      try (HeldPayee two = new HeldPayee("CANARY_PAYEE_TWO")) {
        // Nothing shows that it has got in: allow it ample time.
        Thread.sleep(2000);
        assertEquals("HTTP/1.1 201 Created", one.send());
        Thread.sleep(500);
        assertEquals(List.of(), numbers(during), "the second is still writing");

        assertEquals("HTTP/1.1 201 Created", two.send());
        await("the number", () -> !numbers(during).isEmpty());
        assertTrue(numbers(during).get(0) >= before + 2);
      }
    }
    assertNoCanaryInLog();
  }

  /** A request to make a payee whose headers have been sent, and whose body waits. */
  private final class HeldPayee implements AutoCloseable {
    private final Socket socket;
    private final byte[] body;

    HeldPayee(String name) throws IOException {
      body = ("{\"name\":\"" + name + "\"}").getBytes(StandardCharsets.UTF_8);
      socket = new Socket("127.0.0.1", app.port());
      socket.setSoTimeout(20_000);
      String head =
          "POST /api/payees HTTP/1.1\r\nHost: 127.0.0.1:"
              + app.port()
              + "\r\nContent-Type: application/json\r\nContent-Length: "
              + body.length
              + "\r\nConnection: close\r\n\r\n";
      socket.getOutputStream().write(head.getBytes(StandardCharsets.US_ASCII));
      socket.getOutputStream().flush();
    }

    /** Sends the body and returns the answer's status line. Closes the connection. */
    String send() throws IOException {
      socket.getOutputStream().write(body);
      socket.getOutputStream().flush();
      try (BufferedReader answer =
          new BufferedReader(
              new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII))) {
        return answer.readLine();
      }
    }

    @Override
    public void close() throws IOException {
      socket.close();
    }
  }

  /** The change number a window is given as it connects. */
  private long numberOnConnect() throws Exception {
    List<String> messages = new CopyOnWriteArrayList<>();
    connect(messages);
    await("the number", () -> !numbers(messages).isEmpty());
    return numbers(messages).get(0);
  }

  /** The change numbers among the messages, each of which holds nothing else. */
  private List<Long> numbers(List<String> messages) {
    List<Long> numbers = new ArrayList<>();
    for (String m : messages) {
      try {
        JsonNode n = json.readTree(m);
        if ("changeNumber".equals(n.get("type").asText())) {
          assertEquals(3, n.size(), "the type, the number and the day only");
          assertEquals(LocalDate.now(Clock.systemUTC()).toString(), n.required("day").asText());
          numbers.add(n.required("number").asLong());
        }
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }
    return numbers;
  }

  @Test
  void everyConnectedSocketReceivesTheStatusMessages() throws Exception {
    List<String> a = new CopyOnWriteArrayList<>();
    List<String> b = new CopyOnWriteArrayList<>();
    connect(a);
    connect(b);
    assertEquals(202, postUpload().statusCode());
    awaitFinished();
    await("DONE on both sockets", () -> hasDone(a) && hasDone(b));
  }

  @Test
  void absentPasswordIsPassedToTheExtractorAsNullOrEmpty() throws Exception {
    byte[] body =
        multipart(UPLOAD_CONTENT.getBytes(StandardCharsets.UTF_8), UPLOAD_NAME, null, null);
    assertEquals(202, postImport(body, true).statusCode());
    JsonNode st = awaitFinished();
    assertEquals("DONE", st.get("state").asText());
    assertFalse(st.get("result").get("moneyPassword").asBoolean());
    String pw = extractor.passwords.get(0);
    assertTrue(pw == null || pw.isEmpty(), "no password given");
  }

  @Test
  void reimportOfTheSameStagingFileIntoTheSameBookIsMarkedReimport() throws Exception {
    assertEquals(202, postUpload().statusCode());
    JsonNode first = awaitFinished();
    assertEquals("DONE", first.get("state").asText(), first.toString());
    assertFalse(first.get("result").get("reimport").asBoolean());
    long firstRun = first.get("result").get("importRunId").asLong();

    assertEquals(202, postUpload().statusCode());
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
    JsonNode st = status();
    assertTrue(st.get("result").get("reimport").asBoolean(), st.toString());
    assertTrue(st.get("result").get("checksPassed").asBoolean());
    assertEquals(1, accountCount(), "a re-import does not duplicate rows");
    assertTempRootEmpty();
  }

  /**
   * Issue 335 (D21): Money is the source of truth for an imported account's currency, and for what
   * is in it (issue 394, D15): an entry made in the app goes once the user confirms how many.
   */
  @Test
  void aReimportRemovesEntriesMadeInMoneysAccountsOnceConfirmed() throws Exception {
    stagingTemplate = StagingSamples.withEmptyAccount(tmp, "two.sqlite");
    assertEquals(202, postUpload().statusCode());
    JsonNode first = awaitFinished();
    assertEquals("DONE", first.get("state").asText(), first.toString());
    long firstRun = first.get("result").get("importRunId").asLong();
    String uid =
        book.dsl()
            .select(ACCOUNT.UID)
            .from(ACCOUNT)
            .where(ACCOUNT.NAME.eq("CANARY_ACCT_TWO"))
            .fetchSingle(ACCOUNT.UID);
    JsonNode account = json("GET", "/api/accounts/" + uid, null, 200);
    assertTrue(account.get("currencyLocked").asBoolean());

    // The account has no transaction, yet its currency cannot be changed.
    ObjectNode edit = json.createObjectNode().put("currencyCode", "USD");
    for (String f :
        List.of("name", "kind", "openedOn", "favourite", "includeInForecast", "sortOrder")) {
      edit.set(f, account.get(f));
    }
    JsonNode refused =
        json(
            "PUT",
            "/api/accounts/" + uid + "?version=" + account.get("version").asLong(),
            edit,
            400);
    assertEquals("ACCOUNT_CURRENCY_LOCKED", refused.get("code").asText());

    ObjectNode entry =
        json.createObjectNode()
            .put("postedOn", "2024-02-01")
            .put("amountCents", -100)
            .put("currencyCode", "AUD");
    entry.putArray("splits").addObject().put("amountCents", -100);
    json("POST", "/api/accounts/" + uid + "/transactions", entry, 201);
    // Left alone, and named to the user: it may be one Money has under another name.
    book.dsl()
        .insertInto(ACCOUNT)
        .set(ACCOUNT.UID, Uid.next())
        .set(ACCOUNT.NAME, "CANARY_ACCT_IN_APP")
        .set(ACCOUNT.KIND, "cash")
        .set(ACCOUNT.CURRENCY_CODE, "AUD")
        .set(ACCOUNT.OPENED_ON, "2024-01-01")
        .set(ACCOUNT.INCLUDE_IN_FORECAST, 1L)
        .execute();

    assertEquals(202, postUpload().statusCode());
    await("a refused run", () -> stateIs("FAILED"));
    JsonNode failed = status();
    assertEquals("APP_ENTRIES_NOT_CONFIRMED", failed.get("reason").asText());
    assertEquals(1, failed.get("removal").get("total").asLong());
    assertEquals(1, failed.get("removal").get("rows").get("txn").asLong());
    assertEquals(0, failed.get("removal").get("unfinishedStatements").asLong());
    assertEquals("CANARY_ACCT_IN_APP", failed.get("removal").get("appAccounts").get(0).asText());
    assertEquals(-100, json("GET", "/api/accounts/" + uid, null, 200).get("balanceCents").asLong());

    String saved = String.valueOf(LAST_MODIFIED);
    assertEquals(400, postUpload(saved, null, "true").statusCode());
    assertEquals(202, postUpload(saved, null, "1").statusCode());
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

    JsonNode after = json("GET", "/api/accounts/" + uid, null, 200);
    assertEquals("AUD", after.get("currency").asText());
    assertEquals(0, after.get("balanceCents").asLong());
    JsonNode result = status().get("result");
    assertEquals(1, result.get("synced").get("txn").get("APP_REMOVED").asLong());
    assertEquals("CANARY_ACCT_IN_APP", result.get("appAccounts").get(0).asText());
    assertNoCanaryInLog();
  }

  private JsonNode json(String method, String path, JsonNode body, int status) throws Exception {
    HttpRequest.BodyPublisher publisher =
        body == null
            ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(body.toString());
    HttpResponse<String> r =
        http.send(
            HttpRequest.newBuilder(URI.create(url(path)))
                .header("Content-Type", "application/json")
                .method(method, publisher)
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(status, r.statusCode(), "status of " + method + " " + path);
    return json.readTree(r.body());
  }

  // ---- failures --------------------------------------------------------------------------------

  @Test
  void extractFailedGivesFailedWithExtractFailedReasonAndEmptyTempRoot() throws Exception {
    extractor.failure = new ExtractFailed(ExtractFailed.Kind.FAILED);
    assertEquals(202, postUpload().statusCode());
    assertFailedWith(awaitFinished(), "EXTRACT_FAILED");
    assertTempRootEmpty();
    assertEquals(0, accountCount());
    assertNoCanaryInLog();
  }

  @Test
  void extractVerifyFailedGivesFailedWithVerifyReasonAndEmptyTempRoot() throws Exception {
    extractor.failure = new ExtractFailed(ExtractFailed.Kind.VERIFY_FAILED);
    assertEquals(202, postUpload().statusCode());
    assertFailedWith(awaitFinished(), "EXTRACT_VERIFY_FAILED");
    assertTempRootEmpty();
    assertEquals(0, accountCount());
  }

  @Test
  void anImporterOutOfMemoryGivesFailedWithThatReason() throws Exception {
    extractor.failure = new ExtractFailed(ExtractFailed.Kind.OUT_OF_MEMORY);
    assertEquals(202, postUpload().statusCode());
    assertFailedWith(awaitFinished(), "OUT_OF_MEMORY");
    assertTempRootEmpty();
    assertEquals(0, accountCount());
  }

  @Test
  void unexpectedExceptionGivesInternalErrorAndNeverEchoesItsMessage() throws Exception {
    extractor.failure = new RuntimeException("CANARY_EXCEPTION_MESSAGE " + PASSWORD);
    assertEquals(202, postUpload().statusCode());
    JsonNode st = awaitFinished();
    assertFailedWith(st, "INTERNAL_ERROR");
    assertFalse(st.toString().contains("CANARY_EXCEPTION_MESSAGE"));
    assertTempRootEmpty();
    assertFalse(logBuffer.toString(StandardCharsets.UTF_8).contains("CANARY_EXCEPTION_MESSAGE"));
    assertNoCanaryInLog();
  }

  @Test
  void postingIntoABookWithNoBookRowIsRefusedForTheBaseCurrencyBeforeAnythingRuns()
      throws Exception {
    book.dsl().deleteFrom(BOOK).execute();
    HttpResponse<String> r = postUpload();
    assertEquals(400, r.statusCode(), r.body());
    JsonNode e = json.readTree(r.body());
    assertEquals("BAD_REQUEST", e.get("code").asText());
    assertEquals("baseCurrency", e.get("params").get("field").asText());
    assertEquals(0, extractor.passwords.size(), "nothing ran");
    assertEquals(0, accountCount());
    assertEquals(0, book.dsl().fetchCount(BOOK));
    assertTempRootEmpty();
    assertNoCanaryInLog();
  }

  @Test
  void postingABaseCurrencyOrBookNameIntoAnExistingBookIsConflictBookExistsAndNothingRuns()
      throws Exception {
    String[][] extras = {
      {"baseCurrency", "AUD"}, {"bookName", "CANARY_NAME"}, {"baseCurrency", ""}, {"bookName", ""}
    };
    for (String[] extra : extras) {
      byte[] base =
          multipart(UPLOAD_CONTENT.getBytes(StandardCharsets.UTF_8), UPLOAD_NAME, PASSWORD, null);
      String part =
          "--"
              + BOUNDARY
              + "\r\nContent-Disposition: form-data; name=\""
              + extra[0]
              + "\"\r\n\r\n"
              + extra[1]
              + "\r\n";
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      out.write(part.getBytes(StandardCharsets.UTF_8));
      out.write(base);
      HttpResponse<String> r = postImport(out.toByteArray(), true);
      assertEquals(409, r.statusCode(), extra[0] + " " + r.body());
      assertEquals("BOOK_EXISTS", json.readTree(r.body()).get("code").asText());
    }
    assertEquals(0, extractor.passwords.size(), "nothing ran");
    assertEquals(0, accountCount());
    assertNoCanaryInLog();
  }

  @Test
  void aNewUploadIsAcceptedAfterAFailedRun() throws Exception {
    extractor.failure = new ExtractFailed(ExtractFailed.Kind.FAILED);
    assertEquals(202, postUpload().statusCode());
    assertFailedWith(awaitFinished(), "EXTRACT_FAILED");
    extractor.failure = null;
    assertEquals(202, postUpload().statusCode());
    await("DONE", () -> stateIs("DONE"));
    assertEquals(1, accountCount());
  }

  // ---- request validation ----------------------------------------------------------------------

  @Test
  void postWithoutTheRequestHeaderIsBadRequestForTheHeaderField() throws Exception {
    HttpResponse<String> r =
        postImport(multipart("x".getBytes(StandardCharsets.UTF_8), UPLOAD_NAME, null, null), false);
    assertEquals(400, r.statusCode());
    JsonNode e = json.readTree(r.body());
    assertEquals("BAD_REQUEST", e.get("code").asText());
    assertEquals("header", e.get("params").get("field").asText());
    assertEquals(0, extractor.passwords.size(), "nothing ran");
  }

  @Test
  void postWithoutTheFilePartIsBadRequestForTheFileField() throws Exception {
    HttpResponse<String> r = postImport(multipart(null, null, PASSWORD, null), true);
    assertEquals(400, r.statusCode());
    JsonNode e = json.readTree(r.body());
    assertEquals("BAD_REQUEST", e.get("code").asText());
    assertEquals("file", e.get("params").get("field").asText());
    assertEquals(0, extractor.passwords.size(), "nothing ran");
    assertFalse(r.body().contains(PASSWORD));
    assertNoCanaryInLog();
  }

  @Test
  void secondPostWhileARunIsInProgressIsConflictAndTheFirstStillCompletes() throws Exception {
    extractor.gate = new CountDownLatch(1);
    assertEquals(202, postUpload().statusCode());
    assertTrue(extractor.entered.await(10, TimeUnit.SECONDS));
    JsonNode running = status();
    assertEquals("RUNNING", running.get("state").asText());
    assertEquals("EXTRACTING", running.get("step").asText());

    HttpResponse<String> second = postUpload();
    assertEquals(409, second.statusCode());
    assertEquals("CONFLICT", json.readTree(second.body()).get("code").asText());
    assertEquals(1, extractor.passwords.size(), "the second upload never reached the extractor");

    extractor.gate.countDown();
    JsonNode st = awaitFinished();
    assertEquals("DONE", st.get("state").asText(), st.toString());
    assertEquals(1, accountCount());
    assertTempRootEmpty();
  }

  @Test
  void theUploadsLastModifiedIsSetOnTheCopyTheExtractorReads() throws Exception {
    assertEquals(202, postUpload().statusCode());
    assertEquals("DONE", awaitFinished().get("state").asText());
    assertEquals(List.of(LAST_MODIFIED), extractor.lastModifiedMs);
  }

  @Test
  void wholeAccountNumbersAreReadFromTheFileOnlyWhenTheBookKeepsThem() throws Exception {
    assertEquals(202, postUpload().statusCode());
    assertEquals("DONE", awaitFinished().get("state").asText());
    book.dsl().update(BOOK).set(BOOK.KEEP_FULL_ACCOUNT_NUMBERS, 1L).execute();
    assertEquals(202, postUpload().statusCode());
    assertEquals("DONE", awaitFinished().get("state").asText());
    assertEquals(List.of(false, true), extractor.fullAccountNumbers);
  }

  @Test
  void postWithoutLastModifiedIsBadRequestForThatField() throws Exception {
    assertLastModifiedRefused(null);
  }

  @Test
  void postWithANonNumericLastModifiedIsBadRequestForThatField() throws Exception {
    assertLastModifiedRefused("CANARY_NOT_A_NUMBER");
  }

  @Test
  void postWithAZeroLastModifiedIsBadRequestForThatField() throws Exception {
    assertLastModifiedRefused("0");
  }

  @Test
  void postWithANegativeLastModifiedIsBadRequestForThatField() throws Exception {
    assertLastModifiedRefused("-1000");
  }

  private void assertLastModifiedRefused(String lastModified) throws Exception {
    HttpResponse<String> r = postUpload(lastModified, null);
    assertEquals(400, r.statusCode());
    JsonNode e = json.readTree(r.body());
    assertEquals("BAD_REQUEST", e.get("code").asText());
    assertEquals("lastModified", e.get("params").get("field").asText());
    assertEquals(0, extractor.passwords.size(), "nothing ran");
  }

  // ---- snapshot order --------------------------------------------------------------------------

  @Test
  void anOlderSnapshotIsRefusedWithSourceOlderUnlessConfirmOlderIsTrue() throws Exception {
    assertEquals(202, postUpload("1800000000000", null).statusCode());
    assertEquals("DONE", awaitFinished().get("state").asText());

    assertEquals(202, postUpload("1700000000000", null).statusCode());
    assertFailedWith(awaitFinished(), "SOURCE_OLDER");

    assertEquals(202, postUpload("1700000000000", "true").statusCode());
    JsonNode st = awaitFinished();
    assertEquals("DONE", st.get("state").asText(), st.toString());
    assertTrue(st.get("result").get("reimport").asBoolean());
    assertEquals(1, accountCount());
  }

  // ---- route registration ----------------------------------------------------------------------

  @Test
  void importRoutesAreNotRegisteredWithoutAnImportService() throws Exception {
    app.stop();
    tracker.close();
    startServer(extractor, false);
    HttpResponse<String> r =
        http.send(
            HttpRequest.newBuilder(URI.create(url("/api/import"))).build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(404, r.statusCode());
  }

  // ---- the real extractor ----------------------------------------------------------------------

  @Test
  void realMnyExtractorImportsTheSyntheticSampleToDone() throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    Path sample = Path.of("../importer/mny/src/test/resources/synthetic/sample.mny");
    assertTrue(Files.isRegularFile(sample), "synthetic sample is beside the importer");
    app.stop();
    tracker.close();
    startServer(new MnyExtractor(tmp.resolve("importer-logs")), true);
    HttpResponse<String> r =
        postImport(multipart(Files.readAllBytes(sample), UPLOAD_NAME, null, null), true);
    assertEquals(202, r.statusCode(), r.body());
    JsonNode st = awaitFinished();
    assertEquals("DONE", st.get("state").asText(), st.toString());
    assertTrue(st.get("result").get("checksPassed").asBoolean());
    assertTrue(st.get("result").get("counts").get("ACCOUNT").asLong() > 0);
    assertTrue(accountCount() > 0);
    // Spending is by the categories under Money's EXPENSE heading, not one line for them all.
    List<String> spent = new ArrayList<>();
    for (JsonNode c :
        json("GET", "/api/spending?from=2000-01-01&to=2030-12-31", null, 200).get("categories")) {
      spent.add(c.get("name").asText());
    }
    assertTrue(spent.size() > 2, "one entry for each category");
    assertFalse(spent.contains("EXPENSE"));
    // The first request after the import entered the automatic bills due: any left cannot be.
    json("GET", "/api/bills", null, 200)
        .get("bills")
        .forEach(
            b ->
                assertFalse(
                    b.get("autoEnter").asBoolean()
                        && b.get("overdue").asBoolean()
                        && b.get("linesMatch").asBoolean()
                        && !b.get("accountUid").isNull(),
                    "an automatic bill is overdue"));
    assertTempRootEmpty();
    assertNoCanaryInLog();
    // The importer's own log files carry no path or upload name either.
    try (Stream<Path> logs = Files.walk(tmp.resolve("importer-logs"))) {
      for (Path f : logs.filter(Files::isRegularFile).toList()) {
        String text = Files.readString(f, StandardCharsets.ISO_8859_1);
        assertFalse(text.contains(tempRoot.toString()), "importer log has no temp path");
        assertFalse(text.contains(UPLOAD_NAME), "importer log has no upload name");
      }
    }
  }

  @Test
  void theSyntheticSamplesAccountListGivesTheSameValuesAsItsInvestments() throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    Path sample = Path.of("../importer/mny/src/test/resources/synthetic/sample.mny");
    app.stop();
    tracker.close();
    startServer(new MnyExtractor(tmp.resolve("importer-logs")), true);
    HttpResponse<String> r =
        postImport(multipart(Files.readAllBytes(sample), UPLOAD_NAME, null, null), true);
    assertEquals(202, r.statusCode(), r.body());
    JsonNode st = awaitFinished();
    assertEquals("DONE", st.get("state").asText(), st.toString());

    Map<String, JsonNode> listed = new HashMap<>();
    for (JsonNode a : json("GET", "/api/accounts", null, 200).get("accounts")) {
      listed.put(a.get("uid").asText(), a);
    }
    JsonNode invested = json("GET", "/api/investments", null, 200).get("accounts");
    assertTrue(invested.size() > 0, "the sample has investment accounts");
    int nonZero = 0;
    int linked = 0;
    for (JsonNode i : invested) {
      String uid = i.get("uid").asText();
      JsonNode a = listed.get(uid);
      assertTrue(a != null && a.has("valueCents"), "valueCents is given");
      assertEquals(i.get("valueCents").isNull(), a.get("valueCents").isNull());
      assertEquals(i.get("valueCents").asLong(), a.get("valueCents").asLong());
      if (!a.get("valueCents").isNull() && a.get("valueCents").asLong() != 0) {
        nonZero++;
      }
      for (JsonNode c : i.get("linkedCash")) {
        List<String> of = new ArrayList<>();
        JsonNode cash = listed.get(c.get("accountUid").asText());
        cash.get("linkedCashOf").forEach(u -> of.add(u.asText()));
        assertTrue(of.contains(uid), "linkedCashOf names the investment account");
        linked++;
      }
    }
    assertTrue(nonZero > 0, "at least one value is known and not zero");
    assertTrue(linked > 0, "the sample has linked cash");
  }

  // ---- uploads bigger than memory --------------------------------------------------------------

  /** Bigger than Jetty's in-memory limit, so the upload is spooled to disk. */
  private static byte[] bigUpload() {
    byte[] big = new byte[3 * 1024 * 1024];
    byte[] canary = "CANARY_BIG_UPLOAD".getBytes(StandardCharsets.UTF_8);
    for (int i = 0; i + canary.length < big.length; i += canary.length) {
      System.arraycopy(canary, 0, big, i, canary.length);
    }
    return big;
  }

  @Test
  void aSpooledUploadLeavesNothingBehindWhenTheRunSucceeds() throws Exception {
    assertEquals(
        202, postImport(multipart(bigUpload(), UPLOAD_NAME, PASSWORD, null), true).statusCode());
    assertEquals("DONE", awaitFinished().get("state").asText());
    assertTempRootEmpty();
    assertNoCanaryInLog();
  }

  @Test
  void aSpooledUploadLeavesNothingBehindWhenTheRunFails() throws Exception {
    extractor.failure = new ExtractFailed(ExtractFailed.Kind.FAILED);
    assertEquals(
        202, postImport(multipart(bigUpload(), UPLOAD_NAME, PASSWORD, null), true).statusCode());
    assertEquals("FAILED", awaitFinished().get("state").asText());
    assertTempRootEmpty();
  }

  @Test
  void aSpooledUploadRefusedEarlyLeavesNothingBehind() throws Exception {
    // No request header: refused before the file is looked at.
    // The server answers before it reads the 3 MB body and closes the connection, so a client
    // still writing may see a broken pipe instead of the 400. Both are the early refusal; what
    // matters is that no import ran and nothing was left behind.
    try {
      assertEquals(
          400, postImport(multipart(bigUpload(), UPLOAD_NAME, PASSWORD, null), false).statusCode());
    } catch (IOException refusedWhileSending) {
      status(); // the server is still answering
      assertFalse(stateIs("DONE") || stateIs("FAILED"), "no import ran");
    }
    assertTempRootEmpty();
  }
}
