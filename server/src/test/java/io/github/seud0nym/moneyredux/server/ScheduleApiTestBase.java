package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.Uid;
import io.github.seud0nym.moneyredux.server.imports.ImportService;
import io.javalin.Javalin;
import io.javalin.config.JavalinConfig;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;

/**
 * Shared harness of the bills and forecast API tests: a server over a fresh book with a fixed clock
 * (today is {@link #TODAY}), raw JDBC seeding helpers and HTTP helpers. Synthetic data only.
 */
abstract class ScheduleApiTestBase {

  /** The fixed "today" of the server under test. */
  static final String TODAY = "2025-01-10";

  static final String[] CANARIES = {
    "CANARY_PAYEE",
    "CANARY_MEMO",
    "CANARY_NUMBER",
    "CANARY_BILLS",
    "CANARY_POWER",
    "CANARY_CHEQUE",
    "CANARY_SAVINGS",
    "CANARY_LOAN",
    "CANARY_USD",
    "CANARY_OTHER",
    "CANARY_LINE",
    "CANARY_CARD",
    "CANARY_GROUP",
    "CANARY_CLOSED",
    "CANARY_HIDDEN",
    "CANARY_WALLET"
  };

  /** The server's clock: noon on {@link #TODAY} until {@link #setToday}. */
  private static final class DayClock extends Clock {
    private volatile Instant now = Instant.parse(TODAY + "T12:00:00Z");

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return Clock.fixed(now, zone);
    }

    @Override
    public Instant instant() {
      return now;
    }
  }

  private final DayClock clock = new DayClock();

  /** Moves the server's clock to noon on another day. */
  void setToday(String day) {
    clock.now = Instant.parse(day + "T12:00:00Z");
  }

  /** The import service served with the book; null, for no import routes, unless overridden. */
  ImportService importService(Log log) {
    return null;
  }

  /** Adds a test's own routes to the server; none unless overridden. */
  void routes(JavalinConfig cfg) {}

  @TempDir Path tmp;

  final ByteArrayOutputStream logBuffer = new ByteArrayOutputStream();
  final HttpClient http = HttpClient.newHttpClient();
  final ObjectMapper json = new ObjectMapper();
  Book book;
  Connection conn;
  WindowTracker tracker;
  Javalin app;

  @BeforeEach
  void start() throws Exception {
    Log log = Log.consoleOnly(new PrintStream(logBuffer, true, StandardCharsets.UTF_8));
    book = Book.create(tmp.resolve("x.db"), log);
    conn = book.connection();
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
    app =
        SignedInServer.create(c, log, tracker, null, book, clock, importService(log), this::routes);
    app.start(c.host(), c.port());
  }

  @AfterEach
  void stop() throws Exception {
    app.stop();
    tracker.close();
    conn.close();
    book.close();
  }

  // ---- seeding ---------------------------------------------------------------------------------

  void exec(String sql, Object... params) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        ps.setObject(i + 1, params[i]);
      }
      ps.executeUpdate();
    }
  }

  long id(String table, String uid) throws SQLException {
    return queryLong("select id from " + table + " where uid = ?", uid);
  }

  /** First column of the first row as a long; fails when there is no row or it is null. */
  long queryLong(String sql, Object... params) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        ps.setObject(i + 1, params[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new AssertionError("no row for: " + sql);
        }
        long v = rs.getLong(1);
        if (rs.wasNull()) {
          throw new AssertionError("null for: " + sql);
        }
        return v;
      }
    }
  }

  /** First column of the first row as text; null when the value is null. */
  String queryString(String sql, Object... params) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        ps.setObject(i + 1, params[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new AssertionError("no row for: " + sql);
        }
        return rs.getString(1);
      }
    }
  }

  long count(String table) throws SQLException {
    return queryLong("select count(*) from " + table);
  }

  String account(String name, String kind) throws SQLException {
    return account(name, kind, "AUD");
  }

  String account(String name, String kind, String currency) throws SQLException {
    exec(
        "insert or ignore into currency(code, minor_units, is_historic, is_enabled)"
            + " values (?, 2, 0, 1)",
        currency);
    String uid = Uid.next();
    exec(
        "insert into account(uid, name, kind, currency_code, opened_on, is_value_only,"
            + " is_favourite, include_in_forecast, sort_order)"
            + " values (?, ?, ?, ?, '2000-01-01', 0, 0, 1, 0)",
        uid,
        name,
        kind,
        currency);
    return uid;
  }

  String payee(String name) throws SQLException {
    String uid = Uid.next();
    exec("insert into payee(uid, name) values (?, ?)", uid, name);
    return uid;
  }

  String category(String name, String parentUid, int depth) throws SQLException {
    String uid = Uid.next();
    Long parentId = parentUid == null ? null : id("category", parentUid);
    exec(
        "insert into category(uid, parent_id, depth, kind, name) values (?, ?, ?, 'expense', ?)",
        uid,
        parentId,
        depth,
        name);
    return uid;
  }

  String txn(String accountUid, String date, long cents) throws SQLException {
    return txn(accountUid, date, cents, 0);
  }

  String txn(String accountUid, String date, long cents, int isVoid) throws SQLException {
    String uid = Uid.next();
    exec(
        "insert into txn(uid, account_id, posted_on, kind, amount_cents, cleared_state, is_void)"
            + " values (?, ?, ?, 'standard', ?, 'cleared', ?)",
        uid,
        id("account", accountUid),
        date,
        cents,
        isVoid);
    return uid;
  }

  /** A loan account's terms (interest rule) and one rate from effectiveOn. */
  void loan(String loanAccountUid, String interestRule, String effectiveOn, long rateE6)
      throws SQLException {
    exec(
        "insert into loan(account_id, interest_rule) values (?, ?)",
        id("account", loanAccountUid),
        interestRule);
    if (effectiveOn != null) {
      exec(
          "insert into loan_rate(account_id, effective_on, annual_rate_e6) values (?, ?, ?)",
          id("account", loanAccountUid),
          effectiveOn,
          rateE6);
    }
  }

  /**
   * A fixed-amount, active schedule with no end, no payee and no lines. accountUid may be null (a
   * reminder with no account).
   */
  String schedule(
      String accountUid, long cents, String frequency, int n, String startOn, String nextDueOn)
      throws SQLException {
    String uid = Uid.next();
    exec(
        "insert into schedule(uid, account_id, amount_cents, amount_method, frequency,"
            + " interval_count, start_on, next_due_on) values (?, ?, ?, 'fixed', ?, ?, ?, ?)",
        uid,
        accountUid == null ? null : id("account", accountUid),
        cents,
        frequency,
        n,
        startOn,
        nextDueOn);
    return uid;
  }

  /** Sets one column of a schedule (end_on, max_occurrences, occurrences_done, memo, ...). */
  void setSchedule(String scheduleUid, String column, Object value) throws SQLException {
    exec("update schedule set " + column + " = ? where uid = ?", value, scheduleUid);
  }

  /** A schedule line; categoryUid and transferAccountUid may each be null, loanPart too. */
  void line(
      String scheduleUid,
      int lineNo,
      long cents,
      String categoryUid,
      String transferAccountUid,
      String loanPart,
      String memo)
      throws SQLException {
    exec(
        "insert into schedule_split(uid, schedule_id, line_no, amount_cents, category_id,"
            + " transfer_account_id, loan_part, memo) values (?, ?, ?, ?, ?, ?, ?, ?)",
        Uid.next(),
        id("schedule", scheduleUid),
        lineNo,
        cents,
        categoryUid == null ? null : id("category", categoryUid),
        transferAccountUid == null ? null : id("account", transferAccountUid),
        loanPart,
        memo);
  }

  void skipException(String scheduleUid, String occurrenceOn) throws SQLException {
    exec(
        "insert into schedule_exception(schedule_id, occurrence_on, action)"
            + " values (?, ?, 'skip')",
        id("schedule", scheduleUid),
        occurrenceOn);
  }

  /** A change exception; movedToOn and amountCents may each be null but not both. */
  void changeException(String scheduleUid, String occurrenceOn, String movedToOn, Long amountCents)
      throws SQLException {
    exec(
        "insert into schedule_exception(schedule_id, occurrence_on, action, moved_to_on,"
            + " amount_cents) values (?, ?, 'change', ?, ?)",
        id("schedule", scheduleUid),
        occurrenceOn,
        movedToOn,
        amountCents);
  }

  // ---- HTTP ------------------------------------------------------------------------------------

  void assertLogHasNoCanary() {
    String logged = logBuffer.toString(StandardCharsets.UTF_8);
    for (String canary : CANARIES) {
      assertFalse(logged.contains(canary), "log must not contain " + canary);
    }
  }

  /** An error response carries a code and structural params only, never user content. */
  static void assertErrorBodyHasNoCanary(HttpResponse<String> r) {
    if (r.statusCode() >= 400) {
      for (String canary : CANARIES) {
        assertFalse(r.body().contains(canary), "error body must not contain " + canary);
      }
    }
  }

  JsonNode get(String path, int expectedStatus) throws Exception {
    HttpResponse<String> r =
        http.send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path)).build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(expectedStatus, r.statusCode(), "status of GET " + path + ": " + r.body());
    assertLogHasNoCanary();
    assertErrorBodyHasNoCanary(r);
    return json.readTree(r.body());
  }

  /** POSTs a JSON body (null: no body at all) and checks the status. */
  JsonNode post(String path, String body, int expectedStatus) throws Exception {
    HttpRequest.Builder b =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path))
            .header("Content-Type", "application/json");
    HttpResponse<String> r =
        http.send(
            (body == null
                    ? b.POST(HttpRequest.BodyPublishers.noBody())
                    : b.POST(HttpRequest.BodyPublishers.ofString(body)))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(expectedStatus, r.statusCode(), "status of POST " + path + ": " + r.body());
    assertLogHasNoCanary();
    assertErrorBodyHasNoCanary(r);
    return json.readTree(r.body());
  }

  static boolean isNull(JsonNode node, String field) {
    JsonNode n = node.get(field);
    return n == null || n.isNull();
  }

  static List<String> texts(JsonNode array, String field) {
    List<String> out = new ArrayList<>();
    for (JsonNode n : array) {
      out.add(n.get(field).asText());
    }
    return out;
  }

  /**
   * The JSON of a bill request with no version, with the given occurrenceOn (and optional
   * postedOn).
   */
  static String body(String occurrenceOn, String postedOn) {
    return postedOn == null
        ? "{\"occurrenceOn\":\"" + occurrenceOn + "\"}"
        : "{\"occurrenceOn\":\"" + occurrenceOn + "\",\"postedOn\":\"" + postedOn + "\"}";
  }

  /**
   * The JSON of an enter or skip request: {@code version} is that of the bill the user reviewed.
   */
  static String billBody(String occurrenceOn, String postedOn, long version) {
    String bare = body(occurrenceOn, postedOn);
    return bare.substring(0, bare.length() - 1) + ",\"version\":" + version + "}";
  }

  /** The version the bill list gives the schedule's next occurrence; 0 when it is not listed. */
  long billVersion(String scheduleUid) throws Exception {
    for (JsonNode b : get("/api/bills", 200).get("bills")) {
      if (b.get("scheduleUid").asText().equals(scheduleUid)) {
        JsonNode version = b.get("version");
        assertNotNull(version, "a listed bill has a version");
        return version.asLong();
      }
    }
    return 0;
  }

  /** Reads the bill list, then enters the occurrence with the version listed for the schedule. */
  JsonNode enter(String scheduleUid, String occurrenceOn, String postedOn, int expectedStatus)
      throws Exception {
    return post(
        "/api/bills/" + scheduleUid + "/enter",
        billBody(occurrenceOn, postedOn, billVersion(scheduleUid)),
        expectedStatus);
  }

  /** Reads the bill list, then skips the occurrence with the version listed for the schedule. */
  JsonNode skip(String scheduleUid, String occurrenceOn, int expectedStatus) throws Exception {
    return post(
        "/api/bills/" + scheduleUid + "/skip",
        billBody(occurrenceOn, null, billVersion(scheduleUid)),
        expectedStatus);
  }
}
