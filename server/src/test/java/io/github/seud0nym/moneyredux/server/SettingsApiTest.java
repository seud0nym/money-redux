package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.Uid;
import io.github.seud0nym.moneyredux.server.book.Users;
import io.javalin.Javalin;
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
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The settings endpoints over a book with its local user. Synthetic data, canary strings. */
class SettingsApiTest {

  private static final String VALID =
      "{\"locale\":\"en-AU\",\"fyStartMonth\":7,\"fyStartDay\":1,\"firstDayOfWeek\":1}";

  @TempDir Path tmp;

  private final ByteArrayOutputStream logBuffer = new ByteArrayOutputStream();
  private final HttpClient http = HttpClient.newHttpClient();
  private final ObjectMapper json = new ObjectMapper();
  private Book book;
  private Connection conn;
  private WindowTracker tracker;
  private Javalin app;

  @BeforeEach
  void start() throws Exception {
    Log log = Log.consoleOnly(new PrintStream(logBuffer, true, StandardCharsets.UTF_8));
    book = Book.create(tmp.resolve("x.db"), log);
    conn = book.connection();
    Users.ensure(book.dsl(), Users.LOCAL, Users.LOCAL, "en-US");
    Users.ensureSignedIn(book.dsl(), SignedInServer.SUBJECT, SignedInServer.NAME);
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
    app = SignedInServer.create(c, log, tracker, null, book, null);
    app.start(c.host(), c.port());
  }

  @AfterEach
  void stop() throws Exception {
    app.stop();
    tracker.close();
    conn.close();
    book.close();
  }

  private JsonNode send(HttpRequest.Builder b, int expectedStatus) throws Exception {
    HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    assertEquals(expectedStatus, r.statusCode(), r.body());
    assertFalse(r.body().contains("CANARY"), "a response must not echo a submitted value");
    assertFalse(logBuffer.toString(StandardCharsets.UTF_8).contains("CANARY"));
    return json.readTree(r.body());
  }

  private HttpRequest.Builder req() {
    return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + "/api/settings"));
  }

  private JsonNode get(int status) throws Exception {
    return send(req(), status);
  }

  /** Sends the body with the current version added, if it has a locale and names no version. */
  private JsonNode put(String body, int status) throws Exception {
    return putAsIs(
        body.contains("\"locale\":\"") && !body.contains("\"version\"")
            ? withVersion(body, version())
            : body,
        status);
  }

  private long version() throws Exception {
    return get(200).get("version").asLong();
  }

  private static String withVersion(String body, Object version) {
    return body.substring(0, body.length() - 1) + ",\"version\":" + version + "}";
  }

  private JsonNode putAsIs(String body, int status) throws Exception {
    return send(
        req()
            .header("Content-Type", "application/json")
            .PUT(HttpRequest.BodyPublishers.ofString(body)),
        status);
  }

  private String row() throws Exception {
    try (PreparedStatement ps =
            conn.prepareStatement(
                "select user_id || '|' || updated_at_ms || '|' || locale from user_setting"
                    + " where user_id = (select id from app_user where subject = '"
                    + SignedInServer.SUBJECT
                    + "')");
        ResultSet rs = ps.executeQuery()) {
      rs.next();
      return rs.getString(1);
    }
  }

  private void refused(String body, String field) throws Exception {
    String before = row();
    JsonNode e = put(body, 400);
    assertEquals("BAD_REQUEST", e.get("code").asText());
    assertEquals(field, e.get("params").get("field").asText());
    assertEquals(before, row(), "a refused change writes nothing");
  }

  private static String body(String locale, Object month, Object day, Object first) {
    return "{\"locale\":\""
        + locale
        + "\",\"fyStartMonth\":"
        + month
        + ",\"fyStartDay\":"
        + day
        + ",\"firstDayOfWeek\":"
        + first
        + "}";
  }

  @Test
  void aUserStartsWithTheHouseholdsSettings() throws Exception {
    JsonNode s = get(200);
    assertEquals("en-US", s.get("locale").asText());
    assertEquals(1, s.get("fyStartMonth").asInt());
    assertEquals(1, s.get("fyStartDay").asInt());
    assertEquals(7, s.get("firstDayOfWeek").asInt());
  }

  @Test
  void changesSettingsKeepingTheUserAndLettingTheTriggerStampTheTime() throws Exception {
    String[] before = row().split("\\|");
    Thread.sleep(5);
    JsonNode s = put(VALID, 200);
    assertEquals("en-AU", s.get("locale").asText());
    assertEquals(7, s.get("fyStartMonth").asInt());
    assertEquals(1, s.get("firstDayOfWeek").asInt());
    assertEquals(s, get(200));
    String[] after = row().split("\\|");
    assertEquals(before[0], after[0], "user_id is kept");
    assertTrue(Long.parseLong(after[1]) > Long.parseLong(before[1]), "updated_at_ms advanced");
  }

  @Test
  void aTagIsStoredInItsCanonicalForm() throws Exception {
    assertEquals("en-AU", put(body("en-au", 7, 1, 1), 200).get("locale").asText());
    assertEquals("zh-Hant-TW", put(body("zh-hant-tw", 1, 1, 1), 200).get("locale").asText());
  }

  @Test
  void refusesAnUnknownOrMalformedLocale() throws Exception {
    refused(body("CANARY", 7, 1, 1), "locale");
    refused(body("", 7, 1, 1), "locale");
    refused(body("en-ZZ", 7, 1, 1), "locale");
    refused(body("en_AU", 7, 1, 1), "locale");
    refused(body("und", 7, 1, 1), "locale");
    refused(body("xx", 7, 1, 1), "locale");
    refused(body("zzz", 7, 1, 1), "locale");
    refused(body("en-000", 7, 1, 1), "locale");
    refused(body("en-x-" + "a".repeat(40), 7, 1, 1), "locale");
  }

  @Test
  void refusesADayThatDoesNotExistInThatMonth() throws Exception {
    refused(body("en-AU", 2, 29, 1), "fyStartDay");
    refused(body("en-AU", 4, 31, 1), "fyStartDay");
    refused(body("en-AU", 7, 0, 1), "fyStartDay");
    refused(body("en-AU", 7, 32, 1), "fyStartDay");
    assertEquals(28, put(body("en-AU", 2, 28, 1), 200).get("fyStartDay").asInt());
  }

  @Test
  void refusesAMonthOrFirstDayOutOfRange() throws Exception {
    refused(body("en-AU", 0, 1, 1), "fyStartMonth");
    refused(body("en-AU", 13, 1, 1), "fyStartMonth");
    refused(body("en-AU", 4294967297L, 1, 1), "fyStartMonth");
    refused(body("en-AU", 7, 1, 0), "firstDayOfWeek");
    refused(body("en-AU", 7, 1, 8), "firstDayOfWeek");
    refused(body("en-AU", 7, 1, 1.5), "firstDayOfWeek");
  }

  @Test
  void refusesMissingFieldsAndUnknownProperties() throws Exception {
    refused("{\"locale\":\"en-AU\"}", "fyStartMonth");
    refused(VALID.replace("}", ",\"userId\":2}"), "body");
    refused("[]", "body");
  }

  @Test
  void aWrongContentTypeIsRefused() throws Exception {
    JsonNode e =
        send(
            req()
                .header("Content-Type", "text/plain")
                .PUT(HttpRequest.BodyPublishers.ofString(VALID)),
            415);
    assertEquals("UNSUPPORTED_MEDIA_TYPE", e.get("code").asText());
  }

  @Test
  void withoutHouseholdSettingsTheUserStartsWithTheDefaults() throws Exception {
    try (PreparedStatement ps = conn.prepareStatement("delete from app_user")) {
      ps.executeUpdate();
    }
    assertEquals("en", get(200).get("locale").asText());
    assertEquals("en-AU", put(VALID, 200).get("locale").asText());
  }

  // ---- a save made from stale settings (issue #222) ----

  @Test
  void aSaveFromStaleSettingsIsRefusedAndWritesNothing() throws Exception {
    long read = version();
    put(withVersion(VALID, read), 200);
    String before = row();

    JsonNode e = putAsIs(withVersion(body("de-DE", 1, 1, 1), read), 409);

    assertEquals("STALE", e.get("code").asText());
    assertEquals(before, row());
    assertEquals("en-AU", get(200).get("locale").asText());
  }

  @Test
  void theVersionMovesOnWithEverySaveEvenOfTheSameValues() throws Exception {
    long first = version();
    long second = put(VALID, 200).get("version").asLong();
    long third = put(VALID, 200).get("version").asLong();
    assertTrue(first < second && second < third);
    assertEquals(third, version());
  }

  @Test
  void theFourSettingsNeedTheVersion() throws Exception {
    String before = row();
    for (String body : List.of(VALID, withVersion(VALID, "null"), withVersion(VALID, "\"1\""))) {
      JsonNode e = putAsIs(body, 400);
      assertEquals("version", e.get("params").get("field").asText());
    }
    assertEquals(before, row());
  }

  @Test
  void aStaleSaveKeepsTheForecastChoiceSentWithIt() throws Exception {
    String a = account("CANARY_A");
    String b = account("CANARY_B");
    put(choice(a), 200);
    long read = version();
    put(VALID, 200);

    putAsIs(withVersion(withChoice(VALID, array(b)), read), 409);

    assertEquals(List.of(a), storedUids());
  }

  @Test
  void theForecastChoiceNeedsNoVersionAndLeavesItAsItIs() throws Exception {
    String a = account("CANARY_A");
    long read = version();
    assertEquals(read, put(choice(a), 200).get("version").asLong());
    put(withVersion(VALID, read), 200);
  }

  // ---- the accounts the forecast starts with (issue #351) ----

  private void execute(String sql, Object... params) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        ps.setObject(i + 1, params[i]);
      }
      ps.executeUpdate();
    }
  }

  private List<String> query(String sql, Object... params) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        ps.setObject(i + 1, params[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        List<String> out = new ArrayList<>();
        while (rs.next()) {
          out.add(rs.getString(1));
        }
        return out;
      }
    }
  }

  /** A bank account, open unless {@code closedOn} is given; returns its uid. */
  private String account(String name, int sortOrder, String closedOn) throws SQLException {
    execute(
        "insert or ignore into currency(code, minor_units, is_historic, is_enabled)"
            + " values ('AUD', 2, 0, 1)");
    String uid = Uid.next();
    execute(
        "insert into account(uid, name, kind, currency_code, opened_on, closed_on,"
            + " include_in_forecast, sort_order) values (?, ?, 'bank', 'AUD', '2020-01-01', ?, 1,"
            + " ?)",
        uid,
        name,
        closedOn,
        sortOrder);
    return uid;
  }

  private String account(String name) throws SQLException {
    return account(name, 0, null);
  }

  /** The stored choice of the user with this subject: account uid and row time. */
  private List<String> stored(String subject) throws SQLException {
    return query(
        "select a.uid || '|' || f.updated_at_ms from user_forecast_account f"
            + " join app_user u on u.id = f.user_id join account a on a.id = f.account_id"
            + " where u.subject = ? order by a.uid",
        subject);
  }

  private List<String> storedUids() throws SQLException {
    return stored(SignedInServer.SUBJECT).stream().map(r -> r.split("\\|")[0]).toList();
  }

  private void chooseBySql(String subject, String accountUid) throws SQLException {
    execute(
        "insert into user_forecast_account(user_id, account_id)"
            + " select u.id, a.id from app_user u, account a where u.subject = ? and a.uid = ?",
        subject,
        accountUid);
  }

  private long choiceTombstones() throws SQLException {
    return Long.parseLong(
        query("select count(*) from deleted_row where table_name = 'user_forecast_account'")
            .get(0));
  }

  private static List<String> sorted(String... uids) {
    return List.of(uids).stream().sorted().toList();
  }

  private static List<String> forecast(JsonNode settings) {
    JsonNode a = settings.get("forecastAccountUids");
    assertTrue(a != null && a.isArray(), "forecastAccountUids is always an array");
    List<String> out = new ArrayList<>();
    a.forEach(n -> out.add(n.asText()));
    return out;
  }

  /** An array of JSON strings. */
  private static String array(String... uids) {
    return List.of(uids).stream()
        .map(u -> "\"" + u + "\"")
        .collect(Collectors.joining(",", "[", "]"));
  }

  private static String choice(String... uids) {
    return "{\"forecastAccountUids\":" + array(uids) + "}";
  }

  private static String withChoice(String settings, String value) {
    return settings.substring(0, settings.length() - 1) + ",\"forecastAccountUids\":" + value + "}";
  }

  private void refusedKeepingTheChoice(String body, String field) throws Exception {
    List<String> before = stored(SignedInServer.SUBJECT);
    long tombstones = choiceTombstones();
    refused(body, field);
    assertEquals(before, stored(SignedInServer.SUBJECT), "a refused change writes no choice");
    assertEquals(tombstones, choiceTombstones());
  }

  @Test
  void withNoChoiceTheForecastAccountsAreAnEmptyArray() throws Exception {
    account("CANARY_ACCOUNT");
    assertEquals(List.of(), forecast(get(200)));
  }

  @Test
  void theChoiceIsStoredAndAnsweredInAccountDisplayOrder() throws Exception {
    String last = account("CANARY_A", 2, null);
    String second = account("CANARY_c", 1, null);
    String first = account("canary_B", 1, null);
    account("CANARY_NOT_CHOSEN");

    JsonNode s = put(choice(last, second, first), 200);

    assertEquals(List.of(first, second, last), forecast(s));
    assertEquals(s, get(200));
    assertEquals(sorted(first, second, last), storedUids());
  }

  @Test
  void theChoiceAloneLeavesTheOtherSettingsAlone() throws Exception {
    put(VALID, 200);
    String before = row();
    String a = account("CANARY_A");

    JsonNode s = put(choice(a), 200);

    assertEquals("en-AU", s.get("locale").asText());
    assertEquals(7, s.get("fyStartMonth").asInt());
    assertEquals(1, s.get("fyStartDay").asInt());
    assertEquals(1, s.get("firstDayOfWeek").asInt());
    assertEquals(List.of(a), forecast(s));
    assertEquals(before, row());
  }

  @Test
  void theFourSettingsAloneLeaveTheChoiceAlone() throws Exception {
    String a = account("CANARY_A");
    put(choice(a), 200);
    List<String> before = stored(SignedInServer.SUBJECT);

    JsonNode s = put(VALID, 200);

    assertEquals("en-AU", s.get("locale").asText());
    assertEquals(List.of(a), forecast(s));
    assertEquals(before, stored(SignedInServer.SUBJECT));
  }

  @Test
  void theFourSettingsAndTheChoiceChangeTogether() throws Exception {
    String a = account("CANARY_A");
    JsonNode s = put(withChoice(VALID, array(a)), 200);
    assertEquals("en-AU", s.get("locale").asText());
    assertEquals(7, s.get("fyStartMonth").asInt());
    assertEquals(List.of(a), forecast(s));
    assertEquals(s, get(200));
  }

  @Test
  void aNullPartCountsAsNotSent() throws Exception {
    String a = account("CANARY_A");
    put(choice(a), 200);

    JsonNode four = put(withChoice(VALID, "null"), 200);
    assertEquals("en-AU", four.get("locale").asText());
    assertEquals(List.of(a), forecast(four));

    String b = account("CANARY_B");
    JsonNode only =
        put(
            "{\"locale\":null,\"fyStartMonth\":null,\"fyStartDay\":null,"
                + "\"firstDayOfWeek\":null,\"forecastAccountUids\":"
                + array(b)
                + "}",
            200);
    assertEquals("en-AU", only.get("locale").asText());
    assertEquals(List.of(b), forecast(only));
  }

  @Test
  void theFourSettingsGoTogetherAndOneOfTheTwoPartsIsNeeded() throws Exception {
    String a = account("CANARY_A");
    put(choice(a), 200);

    refusedKeepingTheChoice("{}", "locale");
    refusedKeepingTheChoice("{\"forecastAccountUids\":null}", "locale");
    refusedKeepingTheChoice("{\"locale\":\"en-AU\"}", "fyStartMonth");
    refusedKeepingTheChoice("{\"locale\":\"en-AU\",\"forecastAccountUids\":[]}", "fyStartMonth");
    refusedKeepingTheChoice("{\"fyStartDay\":1,\"forecastAccountUids\":[]}", "locale");
  }

  @Test
  void aNewChoiceReplacesTheStoredOne() throws Exception {
    String a = account("CANARY_A");
    String b = account("CANARY_B");
    String c = account("CANARY_C");
    put(choice(a, b), 200);

    assertEquals(List.of(b, c), forecast(put(choice(b, c), 200)));
    assertEquals(sorted(b, c), storedUids());
    assertEquals(1, choiceTombstones());
  }

  @Test
  void savingTheSameChoiceAgainWritesNothing() throws Exception {
    String a = account("CANARY_A");
    String b = account("CANARY_B");
    put(choice(a, b), 200);
    List<String> before = stored(SignedInServer.SUBJECT);
    Thread.sleep(5);

    put(choice(b, a), 200);

    assertEquals(before, stored(SignedInServer.SUBJECT), "the rows keep their times");
    assertEquals(0, choiceTombstones());
  }

  @Test
  void anAccountKeptInANewChoiceKeepsItsRow() throws Exception {
    String a = account("CANARY_A");
    String b = account("CANARY_B");
    put(choice(a), 200);
    List<String> before = stored(SignedInServer.SUBJECT);
    Thread.sleep(5);

    put(choice(a, b), 200);

    assertTrue(stored(SignedInServer.SUBJECT).containsAll(before), "the row keeps its time");
    assertEquals(sorted(a, b), storedUids());
    assertEquals(0, choiceTombstones());
  }

  @Test
  void anEmptyArrayGoesBackToTheDefaultSet() throws Exception {
    String a = account("CANARY_A");
    put(choice(a), 200);

    assertEquals(List.of(), forecast(put(choice(), 200)));
    assertEquals(List.of(), storedUids());
    assertEquals(1, choiceTombstones());
  }

  @Test
  void uidsThatNameNoAccountAreDroppedAndDuplicatesCollapse() throws Exception {
    String a = account("CANARY_A");

    JsonNode s = put(choice(a, Uid.next(), "CANARY_NOT_A_UID", "", a), 200);

    assertEquals(List.of(a), forecast(s));
    assertEquals(List.of(a), storedUids());
  }

  @Test
  void aChoiceNamingNoAccountAtAllClearsTheStoredOne() throws Exception {
    String a = account("CANARY_A");
    put(choice(a), 200);

    assertEquals(List.of(), forecast(put(choice(Uid.next()), 200)));
    assertEquals(List.of(), storedUids());
  }

  @Test
  void aClosedAccountStaysInTheChoice() throws Exception {
    String closing = account("CANARY_CLOSING");
    String open = account("CANARY_OPEN");
    put(choice(open, closing), 200);

    execute("update account set closed_on = '2024-12-31' where uid = ?", closing);
    assertEquals(List.of(closing, open), forecast(get(200)));
    assertEquals(List.of(closing, open), forecast(put(VALID, 200)));
  }

  /** An empty answer means the default set, which is not what this user picked. */
  @Test
  void aChoiceWhoseAccountsHaveAllClosedIsNotTheDefaultSet() throws Exception {
    String only = account("CANARY_ONLY");
    put(choice(only), 200);
    execute("update account set closed_on = '2024-12-31' where uid = ?", only);
    assertEquals(List.of(only), forecast(get(200)));
  }

  @Test
  void theNextPickReplacesTheChoiceAsSeenSoAClosedAccountDoesNotComeBack() throws Exception {
    String closing = account("CANARY_CLOSING");
    String kept = account("CANARY_KEPT");
    String next = account("CANARY_NEXT");
    put(choice(closing, kept), 200);
    execute("update account set closed_on = '2024-12-31' where uid = ?", closing);

    put(choice(kept, next), 200);

    execute("update account set closed_on = null where uid = ?", closing);
    assertEquals(List.of(kept, next), forecast(get(200)));
  }

  @Test
  void theChoiceIsEachUsersOwn() throws Exception {
    String mine = account("CANARY_MINE");
    String theirs = account("CANARY_THEIRS");
    chooseBySql(Users.LOCAL, theirs);
    List<String> before = stored(Users.LOCAL);
    assertEquals(List.of(), forecast(get(200)), "another user's choice is not answered");

    assertEquals(List.of(mine), forecast(put(choice(mine), 200)));
    assertEquals(before, stored(Users.LOCAL));
    put(choice(), 200);
    assertEquals(before, stored(Users.LOCAL));
  }

  @Test
  void aChoiceThatIsNotAnArrayIsRefused() throws Exception {
    String a = account("CANARY_A");
    put(choice(a), 200);

    for (String value : List.of("\"CANARY\"", "1", "true", "{}")) {
      refusedKeepingTheChoice("{\"forecastAccountUids\":" + value + "}", "forecastAccountUids");
    }
    refusedKeepingTheChoice(withChoice(VALID, "\"CANARY\""), "forecastAccountUids");
  }

  @Test
  void anElementThatIsNotAStringIsRefusedByItsIndex() throws Exception {
    String a = account("CANARY_A");
    String b = account("CANARY_B");
    put(choice(a), 200);

    for (String element : List.of("1", "null", "true", "{}", "[\"CANARY\"]")) {
      refusedKeepingTheChoice(
          "{\"forecastAccountUids\":[\"" + b + "\"," + element + "]}", "forecastAccountUids[1]");
    }
    refusedKeepingTheChoice(withChoice(VALID, "[7]"), "forecastAccountUids[0]");
  }

  @Test
  void moreThanAThousandElementsAreRefused() throws Exception {
    String a = account("CANARY_A");
    String b = account("CANARY_B");
    put(choice(b), 200);

    refusedKeepingTheChoice(
        choice(Collections.nCopies(1001, a).toArray(String[]::new)), "forecastAccountUids");
    assertEquals(
        List.of(a),
        forecast(put(choice(Collections.nCopies(1000, a).toArray(String[]::new)), 200)));
  }

  @Test
  void invalidSettingsLeaveTheChoiceInTheSameBodyUnwritten() throws Exception {
    String a = account("CANARY_A");
    String b = account("CANARY_B");
    put(choice(a), 200);

    refusedKeepingTheChoice(withChoice(body("CANARY", 7, 1, 1), array(b)), "locale");
    refusedKeepingTheChoice(withChoice(body("en-AU", 13, 1, 1), array(b)), "fyStartMonth");
    refusedKeepingTheChoice(withChoice(body("en-AU", 2, 29, 1), array(b)), "fyStartDay");
    refusedKeepingTheChoice(withChoice(body("en-AU", 7, 1, 8), "[]"), "firstDayOfWeek");
  }

  // ---- the Home page panels (issue #391) ----

  private static String panel(String id, boolean collapsed, boolean hidden) {
    return "{\"id\":\"" + id + "\",\"collapsed\":" + collapsed + ",\"hidden\":" + hidden + "}";
  }

  private static String panels(String... entries) {
    return "{\"homePanels\":[" + String.join(",", entries) + "]}";
  }

  private static String withPanels(String settings, String value) {
    return settings.substring(0, settings.length() - 1) + ",\"homePanels\":" + value + "}";
  }

  /** The answered panels as {@code id|collapsed|hidden}, in order. */
  private static List<String> answered(JsonNode settings) {
    JsonNode a = settings.get("homePanels");
    assertTrue(a != null && a.isArray(), "homePanels is always an array");
    List<String> out = new ArrayList<>();
    a.forEach(
        n -> {
          assertTrue(n.get("collapsed").isBoolean() && n.get("hidden").isBoolean());
          out.add(
              n.get("id").asText()
                  + "|"
                  + n.get("collapsed").asBoolean()
                  + "|"
                  + n.get("hidden").asBoolean());
        });
    return out;
  }

  /** The stored rows of the user with this subject: panel, flags and row time, in order. */
  private List<String> storedPanels(String subject) throws SQLException {
    return query(
        "select p.panel || '|' || p.is_collapsed || '|' || p.is_hidden || '|' || p.updated_at_ms"
            + " from user_home_panel p join app_user u on u.id = p.user_id"
            + " where u.subject = ? order by p.sort_order",
        subject);
  }

  private String storedPanel(String id) throws SQLException {
    return storedPanels(SignedInServer.SUBJECT).stream()
        .filter(r -> r.startsWith(id + "|"))
        .findFirst()
        .orElseThrow();
  }

  private long panelTombstones() throws SQLException {
    return Long.parseLong(
        query("select count(*) from deleted_row where table_name = 'user_home_panel'").get(0));
  }

  private void refusedKeepingThePanels(String body, String field) throws Exception {
    List<String> before = storedPanels(SignedInServer.SUBJECT);
    long tombstones = panelTombstones();
    refused(body, field);
    assertEquals(before, storedPanels(SignedInServer.SUBJECT), "a refused change writes no panel");
    assertEquals(tombstones, panelTombstones());
  }

  @Test
  void withNoChoiceTheHomePanelsAreAnEmptyArray() throws Exception {
    assertEquals(List.of(), answered(get(200)));
  }

  @Test
  void thePanelsAreAnsweredInTheUsersOrderIncludingIdsTheServerDoesNotKnow() throws Exception {
    JsonNode s =
        put(
            panels(
                panel("spending", false, true),
                panel("canary-unheard-of", true, false),
                panel("bills", true, true)),
            200);

    assertEquals(
        List.of("spending|false|true", "canary-unheard-of|true|false", "bills|true|true"),
        answered(s));
    assertEquals(s, get(200));
  }

  @Test
  void thePanelsNeedNoVersionAndLeaveTheOtherPartsAlone() throws Exception {
    put(VALID, 200);
    String a = account("CANARY_A");
    put(choice(a), 200);
    String before = row();
    long read = version();

    JsonNode s = put(panels(panel("bills", true, false)), 200);

    assertEquals(read, s.get("version").asLong());
    assertEquals("en-AU", s.get("locale").asText());
    assertEquals(List.of(a), forecast(s));
    assertEquals(before, row());
  }

  @Test
  void otherSavesKeepTheStoredPanelsWhenTheyAreAbsentOrNull() throws Exception {
    put(panels(panel("bills", true, false)), 200);
    List<String> before = storedPanels(SignedInServer.SUBJECT);
    String a = account("CANARY_A");

    put(VALID, 200);
    put(withPanels(VALID, "null"), 200);
    put(choice(a), 200);
    JsonNode s = put(withPanels(choice(a), "null"), 200);

    assertEquals(List.of("bills|true|false"), answered(s));
    assertEquals(before, storedPanels(SignedInServer.SUBJECT));
  }

  @Test
  void allThreePartsChangeTogether() throws Exception {
    String a = account("CANARY_A");
    JsonNode s =
        put(withPanels(withChoice(VALID, array(a)), "[" + panel("bills", false, true) + "]"), 200);
    assertEquals("en-AU", s.get("locale").asText());
    assertEquals(List.of(a), forecast(s));
    assertEquals(List.of("bills|false|true"), answered(s));
  }

  @Test
  void aStaleSaveKeepsThePanelsSentWithIt() throws Exception {
    put(panels(panel("bills", true, false)), 200);
    long read = version();
    put(VALID, 200);
    List<String> before = storedPanels(SignedInServer.SUBJECT);

    putAsIs(withVersion(withPanels(VALID, "[]"), read), 409);

    assertEquals(before, storedPanels(SignedInServer.SUBJECT));
  }

  @Test
  void aNewListReplacesTheWholeChoiceAndUnchangedRowsKeepTheirTimes() throws Exception {
    String bills = panel("bills", false, false);
    put(panels(bills, panel("forecast", false, false), panel("spending", false, false)), 200);
    String kept = storedPanel("bills");
    String changed = storedPanel("forecast");
    Thread.sleep(5);

    JsonNode s = put(panels(bills, panel("forecast", true, false)), 200);

    assertEquals(List.of("bills|false|false", "forecast|true|false"), answered(s));
    assertEquals(2, storedPanels(SignedInServer.SUBJECT).size());
    assertEquals(kept, storedPanel("bills"));
    assertFalse(changed.equals(storedPanel("forecast")));
  }

  @Test
  void savingTheSameListAgainWritesNothing() throws Exception {
    String body = panels(panel("bills", true, false), panel("forecast", false, true));
    put(body, 200);
    List<String> before = storedPanels(SignedInServer.SUBJECT);
    long tombstones = panelTombstones();
    Thread.sleep(5);

    put(body, 200);

    assertEquals(before, storedPanels(SignedInServer.SUBJECT));
    assertEquals(tombstones, panelTombstones());
  }

  @Test
  void reorderingChangesTheAnsweredOrder() throws Exception {
    String a = panel("bills", false, false);
    String b = panel("forecast", false, false);
    put(panels(a, b), 200);

    assertEquals(
        List.of("forecast|false|false", "bills|false|false"), answered(put(panels(b, a), 200)));
  }

  @Test
  void anEmptyListGoesBackToTheDefault() throws Exception {
    put(panels(panel("bills", true, false), panel("forecast", false, true)), 200);

    assertEquals(List.of(), answered(put(panels(), 200)));
    assertEquals(List.of(), storedPanels(SignedInServer.SUBJECT));
    assertEquals(2, panelTombstones());
  }

  @Test
  void thePanelsAreEachUsersOwn() throws Exception {
    execute(
        "insert into user_home_panel(user_id, panel, sort_order, is_collapsed, is_hidden)"
            + " select id, 'canary-theirs', 0, 1, 1 from app_user where subject = ?",
        Users.LOCAL);
    List<String> before = storedPanels(Users.LOCAL);
    assertEquals(List.of(), answered(get(200)));

    assertEquals(
        List.of("bills|false|false"), answered(put(panels(panel("bills", false, false)), 200)));
    put(panels(), 200);

    assertEquals(before, storedPanels(Users.LOCAL));
  }

  @Test
  void panelsThatAreNotAnArrayAreRefused() throws Exception {
    put(panels(panel("bills", true, false)), 200);
    for (String value : List.of("\"CANARY\"", "1", "true", "{}")) {
      refusedKeepingThePanels("{\"homePanels\":" + value + "}", "homePanels");
    }
    refusedKeepingThePanels(withPanels(VALID, "\"CANARY\""), "homePanels");
  }

  @Test
  void anEntryThatIsNotAnObjectOrHasAnUnknownPropertyIsRefusedByItsIndex() throws Exception {
    put(panels(panel("bills", true, false)), 200);
    String ok = panel("forecast", false, false);
    for (String element : List.of("1", "null", "true", "\"CANARY\"", "[]")) {
      refusedKeepingThePanels(panels(ok, element), "homePanels[1]");
    }
    refusedKeepingThePanels(
        panels(panel("bills", false, false).replace("}", ",\"CANARY\":1}")), "homePanels[0]");
  }

  @Test
  void aBadMissingOrRepeatedIdIsRefused() throws Exception {
    put(panels(panel("bills", true, false)), 200);
    for (String id : List.of("", "CANARY", "1canary", "-canary", "can_ary", "a".repeat(41))) {
      refusedKeepingThePanels(panels(panel(id, false, false)), "homePanels[0].id");
    }
    refusedKeepingThePanels(panels("{\"collapsed\":false,\"hidden\":false}"), "homePanels[0].id");
    for (String id : List.of("null", "7")) {
      refusedKeepingThePanels(
          panels("{\"id\":" + id + ",\"collapsed\":false,\"hidden\":false}"), "homePanels[0].id");
    }
    refusedKeepingThePanels(
        panels(
            panel("forecast", false, false),
            panel("spending", false, false),
            panel("forecast", true, true)),
        "homePanels[2].id");
    assertEquals(1, answered(put(panels(panel("a".repeat(40), false, false)), 200)).size());
  }

  @Test
  void aMissingOrNonBooleanFlagIsRefused() throws Exception {
    put(panels(panel("bills", true, false)), 200);
    for (String flag : List.of("collapsed", "hidden")) {
      String other = flag.equals("hidden") ? "collapsed" : "hidden";
      String start = "{\"id\":\"forecast\",\"" + other + "\":false";
      String field = "homePanels[0]." + flag;
      refusedKeepingThePanels(panels(start + "}"), field);
      for (String value : List.of("null", "0", "1", "\"true\"")) {
        refusedKeepingThePanels(panels(start + ",\"" + flag + "\":" + value + "}"), field);
      }
    }
    refusedKeepingThePanels(withPanels(VALID, "[{\"id\":\"bills\"}]"), "homePanels[0].collapsed");
  }

  @Test
  void moreThanFiftyPanelsAreRefused() throws Exception {
    put(panels(panel("bills", true, false)), 200);
    String[] many = new String[51];
    for (int i = 0; i < many.length; i++) {
      many[i] = panel("canary-" + i, false, false);
    }
    refusedKeepingThePanels(panels(many), "homePanels");
    assertEquals(50, answered(put(panels(Arrays.copyOf(many, 50)), 200)).size());
  }

  @Test
  void theOpenApiDescriptionPublishesBothOperations() throws Exception {
    HttpResponse<String> r =
        http.send(
            HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + app.port() + ServerApp.OPENAPI_PATH))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    JsonNode path = json.readTree(r.body()).get("paths").get("/api/settings");
    assertTrue(path.has("get") && path.has("put"), r.body());
  }
}
