package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.seud0nym.moneyredux.server.book.Uid;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Create, edit, end and delete a schedule and change one occurrence (POST/GET/PUT/DELETE
 * /api/schedules, .../end, .../exceptions/{date}), the refusals, the version check, the effect on
 * GET /api/bills and the forecast, and the change events on /api/ws. Fixed today 2025-01-10.
 * Synthetic data, canary strings.
 */
class SchedulesApiTest extends ScheduleApiTestBase {

  private static final String SCHEDULES = "/api/schedules";

  private String chq;
  private String sav;
  private final List<String> messages = new CopyOnWriteArrayList<>();
  private final List<WebSocket> sockets = new ArrayList<>();

  @BeforeEach
  void seedBook() throws SQLException {
    exec(
        "insert or ignore into currency(code, minor_units, is_historic, is_enabled)"
            + " values ('AUD', 2, 0, 1)");
    exec(
        "insert into book(id, uid, name, base_currency_code) values (1, ?, 'Synthetic', 'AUD')",
        Uid.next());
    chq = account("CANARY_CHEQUE", "bank");
    sav = account("CANARY_SAVINGS", "bank");
  }

  @AfterEach
  void closeSockets() {
    for (WebSocket ws : sockets) {
      ws.abort();
    }
  }

  // ---- helpers ---------------------------------------------------------------------------------

  private JsonNode send(String method, String path, String requestBody, int expectedStatus)
      throws Exception {
    HttpRequest.Builder b =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path))
            .header("Content-Type", "application/json");
    b.method(
        method,
        requestBody == null
            ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(requestBody));
    HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    assertEquals(
        expectedStatus, r.statusCode(), "status of " + method + " " + path + ": " + r.body());
    assertLogHasNoCanary();
    assertErrorBodyHasNoCanary(r);
    return json.readTree(r.body());
  }

  private JsonNode put(String path, ObjectNode requestBody, int expectedStatus) throws Exception {
    return send("PUT", path, requestBody.toString(), expectedStatus);
  }

  private JsonNode delete(String path, int expectedStatus) throws Exception {
    return send("DELETE", path, null, expectedStatus);
  }

  private static String at(String uid, long version) {
    return SCHEDULES + "/" + uid + "?version=" + version;
  }

  private static String endAt(String uid, long version) {
    return SCHEDULES + "/" + uid + "/end?version=" + version;
  }

  private static String exAt(String uid, String on, Object version) {
    return SCHEDULES + "/" + uid + "/exceptions/" + on + "?version=" + version;
  }

  private static long version(JsonNode detail) {
    return detail.get("version").asLong();
  }

  private ObjectNode lineNode(long cents, String categoryUid, String transferUid) {
    ObjectNode l = json.createObjectNode();
    l.put("amountCents", cents);
    if (categoryUid != null) {
      l.put("categoryUid", categoryUid);
    }
    if (transferUid != null) {
      l.put("transferAccountUid", transferUid);
    }
    return l;
  }

  /** A fixed-amount input with one line for the whole amount. */
  private ObjectNode input(String accountUid, long cents, String frequency, String startOn) {
    ObjectNode n = json.createObjectNode();
    if (accountUid != null) {
      n.put("accountUid", accountUid).put("currencyCode", "AUD");
    }
    n.put("amountCents", cents);
    n.put("amountMethod", "fixed");
    n.put("frequency", frequency);
    n.put("startOn", startOn);
    n.putArray("lines").add(lineNode(cents, null, null));
    return n;
  }

  /** Monthly on the 15th, from 2025-01-15, one line. */
  private ObjectNode monthly(long cents) {
    return input(chq, cents, "monthly", "2025-01-15").put("monthDay", 15);
  }

  private JsonNode create(ObjectNode in) throws Exception {
    return post(SCHEDULES, in.toString(), 201);
  }

  private JsonNode detail(String uid) throws Exception {
    return get(SCHEDULES + "/" + uid, 200);
  }

  /** The input that would re-save the detail unchanged (lines keep their uids). */
  private ObjectNode inputOf(JsonNode d, boolean withNextDue) {
    ObjectNode n = json.createObjectNode();
    for (String f :
        List.of(
            "accountUid",
            "payeeUid",
            "memo",
            "number",
            "amountCents",
            "amountMethod",
            "estimateCount",
            "frequency",
            "intervalCount",
            "monthDay",
            "monthDay2",
            "startOn",
            "endOn",
            "maxOccurrences",
            "autoEnter",
            "autoEnterDays")) {
      n.set(f, d.get(f));
    }
    n.set("currencyCode", d.get("currency"));
    if (withNextDue) {
      n.set("nextDueOn", d.get("nextDueOn"));
    }
    ArrayNode lines = n.putArray("lines");
    for (JsonNode l : d.get("lines")) {
      ObjectNode ln = lines.addObject();
      for (String f : List.of("uid", "amountCents", "categoryUid", "transferAccountUid", "memo")) {
        ln.set(f, l.get(f));
      }
    }
    return n;
  }

  private static void assertError(JsonNode e, String code, String field) {
    assertEquals(code, e.get("code").asText(), e.toString());
    assertTrue(e.has("params"), "params present: " + e);
    if (field != null) {
      assertEquals(field, e.get("params").get("field").asText(), e.toString());
    }
  }

  /** Everything the schedule tables hold, as one string, to prove a refusal wrote nothing. */
  private String snapshot() throws SQLException {
    return count("schedule")
        + "/"
        + count("payee")
        + "/"
        + count("schedule_split")
        + "/"
        + count("schedule_exception")
        + "/"
        + count("txn")
        + "|"
        + queryString(
            "select group_concat(uid || '|' || amount_cents || '|' || amount_method || '|'"
                + " || frequency || '|' || start_on || '|' || ifnull(next_due_on, '') || '|'"
                + " || ifnull(end_on, '') || '|' || is_active || '|' || occurrences_done || '|'"
                + " || ifnull(memo, ''), ';') from schedule")
        + "|"
        + queryString(
            "select group_concat(uid || '|' || line_no || '|' || amount_cents || '|'"
                + " || ifnull(category_id, '') || '|' || ifnull(transfer_account_id, '') || '|'"
                + " || ifnull(loan_part, ''), ';') from schedule_split")
        + "|"
        + queryString(
            "select group_concat(occurrence_on || '|' || action || '|' || ifnull(moved_to_on, '')"
                + " || '|' || ifnull(amount_cents, ''), ';') from schedule_exception");
  }

  /** POSTs a body that must be refused, and checks nothing was written. */
  private void refuseCreate(ObjectNode in, int status, String code, String field) throws Exception {
    String before = snapshot();
    assertError(post(SCHEDULES, in.toString(), status), code, field);
    assertEquals(before, snapshot(), "a refused create writes nothing");
  }

  /** PUTs a body (at the current version) that must be refused, and checks nothing was written. */
  private void refuseUpdate(String uid, ObjectNode in, int status, String code, String field)
      throws Exception {
    long v = version(detail(uid));
    String before = snapshot();
    assertError(put(at(uid, v), in, status), code, field);
    assertEquals(before, snapshot(), "a refused update writes nothing");
    assertEquals(v, version(detail(uid)), "a refused update leaves the version");
  }

  private JsonNode bills(String query) throws Exception {
    return get("/api/bills" + query, 200).get("bills");
  }

  private JsonNode billOf(String scheduleUid, String until, String occurrenceOn) throws Exception {
    for (JsonNode b : bills("?until=" + until)) {
      if (b.get("scheduleUid").asText().equals(scheduleUid)
          && b.get("occurrenceOn").asText().equals(occurrenceOn)) {
        return b;
      }
    }
    return null;
  }

  private List<String> billDates(String scheduleUid, String until) throws Exception {
    List<String> out = new ArrayList<>();
    for (JsonNode b : bills("?until=" + until)) {
      if (b.get("scheduleUid").asText().equals(scheduleUid)) {
        out.add(b.get("dueOn").asText());
      }
    }
    return out;
  }

  /** The forecast items of one schedule on one account, as "dueOn:amount:occurrenceOn". */
  private List<String> forecastItems(String accountUid, String scheduleUid, String until)
      throws Exception {
    JsonNode f = get("/api/forecast?account=" + accountUid + "&until=" + until, 200);
    List<String> out = new ArrayList<>();
    for (JsonNode day : f.get("accounts").get(0).get("days")) {
      for (JsonNode item : day.get("items")) {
        if (!isNull(item, "scheduleUid") && item.get("scheduleUid").asText().equals(scheduleUid)) {
          out.add(
              item.get("dueOn").asText()
                  + ":"
                  + item.get("amountCents").asLong()
                  + ":"
                  + item.get("occurrenceOn").asText());
        }
      }
    }
    return out;
  }

  private static List<String> exceptionDates(JsonNode d) {
    return texts(d.get("exceptions"), "occurrenceOn");
  }

  /** A fixed schedule (DB-seeded, so with a loanPart on its lines) with the given method. */
  private String loanLikeSchedule(String method, String principalCategory) throws SQLException {
    String s = schedule(chq, -10_000, "monthly", 1, "2025-01-15", "2025-02-15");
    setSchedule(s, "amount_method", method);
    line(s, 0, -8_000, principalCategory, null, "principal", null);
    line(s, 1, -2_000, null, null, "interest", null);
    return s;
  }

  // ---- websocket -------------------------------------------------------------------------------

  private void connect() throws Exception {
    WebSocket ws =
        http.newWebSocketBuilder()
            .buildAsync(
                URI.create("ws://127.0.0.1:" + app.port() + ServerApp.WS_PATH),
                new WebSocket.Listener() {
                  private final StringBuilder partial = new StringBuilder();

                  @Override
                  public CompletionStage<?> onText(WebSocket w, CharSequence data, boolean last) {
                    partial.append(data);
                    if (last) {
                      messages.add(partial.toString());
                      partial.setLength(0);
                    }
                    w.request(1);
                    return null;
                  }
                })
            .get(5, TimeUnit.SECONDS);
    sockets.add(ws);
    await("the book state message", () -> !messages.isEmpty());
    assertEquals("book", json.readTree(messages.get(0)).get("type").asText());
  }

  private void await(String what, BooleanSupplier condition) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("timed out waiting for " + what);
      }
      Thread.sleep(10);
    }
  }

  private List<JsonNode> changes() throws Exception {
    List<JsonNode> out = new ArrayList<>();
    for (String m : messages) {
      JsonNode n = json.readTree(m);
      if ("change".equals(n.get("type").asText())) {
        out.add(n);
      }
    }
    return out;
  }

  /** Waits for the n-th change message and checks it. */
  private void awaitChange(int n, String uid, String action) throws Exception {
    await("change event " + n, () -> changesQuietly().size() >= n);
    JsonNode c = changes().get(n - 1);
    List<String> names = new ArrayList<>();
    c.fieldNames().forEachRemaining(names::add);
    assertEquals(List.of("type", "entity", "uid", "action"), names, "a change names the row only");
    for (String m : messages) {
      for (String canary : CANARIES) {
        assertFalse(m.contains(canary), "a WebSocket message must not contain " + canary);
      }
    }
    assertEquals("schedule", c.get("entity").asText());
    assertEquals(uid, c.get("uid").asText());
    assertEquals(action, c.get("action").asText());
  }

  private List<JsonNode> changesQuietly() {
    try {
      return changes();
    } catch (Exception e) {
      throw new AssertionError("bad message", e);
    }
  }

  // ---- a new payee, made in the same write ------------------------------------------------------

  private static final String NEW_PAYEE = "CANARY_PAYEE";

  @Test
  void createWithANewPayeeNameMakesThePayeeWithTheSchedule() throws Exception {
    JsonNode d = create(monthly(-100).put("newPayeeName", "  " + NEW_PAYEE + " "));

    assertEquals(NEW_PAYEE, d.get("payeeName").asText());
    assertEquals(1, count("payee"));
    assertEquals(
        NEW_PAYEE, queryString("select name from payee where uid = ?", d.get("payeeUid").asText()));
  }

  @Test
  void updateWithANewPayeeNameMakesThePayeeWithTheSchedule() throws Exception {
    JsonNode d = create(monthly(-100));
    ObjectNode in = inputOf(d, false).put("newPayeeName", NEW_PAYEE);
    in.remove("payeeUid");

    JsonNode after = put(at(d.get("uid").asText(), version(d)), in, 200);

    assertEquals(NEW_PAYEE, after.get("payeeName").asText());
    assertEquals(1, count("payee"));
  }

  @Test
  void aNewPayeeNameIsRefusedWithAPayeeUidOrWhenBlank() throws Exception {
    String payeeUid = payee("CANARY_OTHER");
    ObjectNode both = monthly(-100).put("payeeUid", payeeUid).put("newPayeeName", NEW_PAYEE);
    refuseCreate(both, 400, "BAD_REQUEST", "newPayeeName");
    refuseCreate(monthly(-100).put("newPayeeName", " "), 400, "BAD_REQUEST", "newPayeeName");

    JsonNode d = create(monthly(-100));
    ObjectNode update = inputOf(d, false).put("payeeUid", payeeUid).put("newPayeeName", NEW_PAYEE);
    refuseUpdate(d.get("uid").asText(), update, 400, "BAD_REQUEST", "newPayeeName");
  }

  @Test
  void aRefusedCreateLeavesNoNewPayee() throws Exception {
    ObjectNode wrongCurrency = monthly(-100).put("newPayeeName", NEW_PAYEE);
    wrongCurrency.put("currencyCode", "USD");
    refuseCreate(wrongCurrency, 409, "ACCOUNT_CURRENCY_CHANGED", "currencyCode");

    ObjectNode neverDue = monthly(-100).put("newPayeeName", NEW_PAYEE).put("endOn", "2025-01-01");
    refuseCreate(neverDue, 400, "SCHEDULE_NO_OCCURRENCE", null);
  }

  @Test
  void aRefusedUpdateLeavesNoNewPayee() throws Exception {
    JsonNode d = create(monthly(-10_000));
    String uid = d.get("uid").asText();
    ObjectNode neverDue =
        inputOf(d, false).put("endOn", "2025-01-01").put("newPayeeName", NEW_PAYEE);
    neverDue.remove("payeeUid");
    refuseUpdate(uid, neverDue, 400, "SCHEDULE_NO_OCCURRENCE", null);

    // This one is refused after the schedule is written, so only the rollback removes the payee.
    JsonNode changed = put(exAt(uid, "2025-02-15", version(d)), changeBody(null, -5_000L), 200);
    ObjectNode two = inputOf(changed, false).put("newPayeeName", NEW_PAYEE);
    two.remove("payeeUid");
    two.putArray("lines").add(lineNode(-4_000, null, null)).add(lineNode(-6_000, null, null));
    refuseUpdate(uid, two, 400, "SPLITS_DO_NOT_SUM", "lines");
  }

  @Test
  void createWithANewPayeeSentAgainMakesNoSecondPayee() throws Exception {
    ObjectNode in = monthly(-100).put("uid", Uid.next()).put("newPayeeName", NEW_PAYEE);
    JsonNode first = create(in);

    assertEquals(first, create(in));
    assertEquals(1, count("payee"));

    in.put("newPayeeName", "CANARY_OTHER");
    assertError(post(SCHEDULES, in.toString(), 409), "UID_IN_USE", null);
    assertEquals(1, count("payee"));
  }

  // ---- create ----------------------------------------------------------------------------------

  @Test
  void createSentAgainWithItsUidMakesNothingNew() throws Exception {
    ObjectNode in = input(chq, -5_000, "monthly", "2025-01-15").put("uid", Uid.next());
    JsonNode first = create(in);
    JsonNode again = create(in);

    assertEquals(in.get("uid").asText(), first.get("uid").asText());
    assertEquals(first, again);
    assertEquals(1, count("schedule"));
    assertEquals(1, count("schedule_split"));
  }

  @Test
  void createWithAUidInUseForSomethingElseIsRefused() throws Exception {
    ObjectNode in = input(chq, -5_000, "monthly", "2025-01-15").put("uid", Uid.next());
    JsonNode first = create(in);
    in.put("memo", "CANARY_MEMO");

    assertError(post(SCHEDULES, in.toString(), 409), "UID_IN_USE", null);
    assertEquals(1, count("schedule"));

    in.remove("memo");
    delete(at(first.get("uid").asText(), first.get("version").asLong()), 204);
    assertError(post(SCHEDULES, in.toString(), 409), "UID_IN_USE", null);
    assertEquals(0, count("schedule"));
  }

  @Test
  void createRefusesAUidThatIsNotOne() throws Exception {
    ObjectNode in = input(chq, -5_000, "monthly", "2025-01-15").put("uid", "CANARY_OTHER");

    assertError(post(SCHEDULES, in.toString(), 400), "BAD_REQUEST", "uid");
  }

  @Test
  void createMinimalDefaultsNextDueToStartOnAndRulesToDefaults() throws Exception {
    JsonNode d = create(input(chq, -5_000, "monthly", "2025-01-15"));

    assertTrue(d.get("active").asBoolean());
    assertEquals("2025-01-15", d.get("nextDueOn").asText());
    assertEquals("2025-01-15", d.get("startOn").asText());
    assertEquals(0, d.get("occurrencesDone").asInt());
    assertEquals(1, d.get("intervalCount").asInt());
    assertFalse(d.get("autoEnter").asBoolean());
    assertEquals(0, d.get("autoEnterDays").asInt());
    assertFalse(d.get("imported").asBoolean());
    assertFalse(d.get("hasEntries").asBoolean());
    assertEquals("fixed", d.get("amountMethod").asText());
    assertEquals(chq, d.get("accountUid").asText());
    assertEquals("CANARY_CHEQUE", d.get("accountName").asText());
    assertEquals("AUD", d.get("currency").asText());
    assertEquals(0, d.get("exceptions").size());
    assertEquals(1, d.get("lines").size());
    assertEquals(-5_000, d.get("lines").get(0).get("amountCents").asLong());
    assertFalse(d.get("lines").get(0).get("uid").asText().isEmpty());
    assertEquals(1, count("schedule"));
    assertEquals(1, count("schedule_split"));
  }

  @Test
  void createFullStoresEveryField() throws Exception {
    String p = payee("CANARY_PAYEE");
    String top = category("CANARY_BILLS", null, 0);
    String power = category("CANARY_POWER", top, 1);
    ObjectNode in = input(chq, -12_345, "semi_monthly", "2025-01-15");
    in.put("payeeUid", p)
        .put("memo", "CANARY_MEMO")
        .put("number", "CANARY_NUMBER_1")
        .put("intervalCount", 2)
        .put("monthDay", 15)
        .put("monthDay2", -1)
        .put("nextDueOn", "2025-02-15")
        .put("endOn", "2026-12-31")
        .put("maxOccurrences", 12)
        .put("autoEnter", true)
        .put("autoEnterDays", 3);
    ArrayNode lines = in.putArray("lines");
    lines.add(lineNode(-10_000, power, null).put("memo", "CANARY_LINE"));
    lines.add(lineNode(-2_345, null, sav));

    JsonNode d = create(in);

    assertEquals(p, d.get("payeeUid").asText());
    assertEquals("CANARY_PAYEE", d.get("payeeName").asText());
    assertEquals("CANARY_MEMO", d.get("memo").asText());
    assertEquals("CANARY_NUMBER_1", d.get("number").asText());
    assertEquals("semi_monthly", d.get("frequency").asText());
    assertEquals(2, d.get("intervalCount").asInt());
    assertEquals(15, d.get("monthDay").asInt());
    assertEquals(-1, d.get("monthDay2").asInt());
    assertEquals("2025-01-15", d.get("startOn").asText());
    assertEquals("2025-02-15", d.get("nextDueOn").asText());
    assertEquals("2026-12-31", d.get("endOn").asText());
    assertEquals(12, d.get("maxOccurrences").asInt());
    assertTrue(d.get("autoEnter").asBoolean());
    assertEquals(3, d.get("autoEnterDays").asInt());
    JsonNode l0 = d.get("lines").get(0);
    assertEquals(power, l0.get("categoryUid").asText());
    List<String> path = new ArrayList<>();
    l0.get("categoryPath").forEach(n -> path.add(n.asText()));
    assertEquals(List.of("CANARY_BILLS", "CANARY_POWER"), path);
    assertEquals("CANARY_LINE", l0.get("memo").asText());
    JsonNode l1 = d.get("lines").get(1);
    assertEquals(sav, l1.get("transferAccountUid").asText());
    assertEquals("CANARY_SAVINGS", l1.get("transferAccountName").asText());
  }

  @Test
  void theDaysToEnterEarlyMayBeFromZeroToThirtyOne() throws Exception {
    // Far enough ahead that nothing is entered meanwhile.
    ObjectNode in = input(chq, -100, "monthly", "2025-06-15").put("autoEnter", true);

    for (int days : new int[] {0, 1, 31}) {
      JsonNode d = create(in.deepCopy().put("autoEnterDays", days));
      assertEquals(days, d.get("autoEnterDays").asInt());
      assertEquals(d, detail(d.get("uid").asText()));
    }
    JsonNode none = create(in.deepCopy().putNull("autoEnterDays"));
    assertEquals(0, none.get("autoEnterDays").asInt());
  }

  @Test
  void daysOutOfRangeOrWithoutAutoEnterAreBadRequestOnCreate() throws Exception {
    ObjectNode on = monthly(-100).put("autoEnter", true);
    for (long days : new long[] {32, -1, 4_294_967_299L}) {
      refuseCreate(on.deepCopy().put("autoEnterDays", days), 400, "BAD_REQUEST", "autoEnterDays");
    }
    refuseCreate(
        monthly(-100).put("autoEnter", false).put("autoEnterDays", 3),
        400,
        "BAD_REQUEST",
        "autoEnterDays");
    refuseCreate(monthly(-100).put("autoEnterDays", 3), 400, "BAD_REQUEST", "autoEnterDays");
  }

  @Test
  void createWithNextDueOnGivenUsesIt() throws Exception {
    JsonNode d = create(monthly(-100).put("nextDueOn", "2025-03-15"));

    assertEquals("2025-01-15", d.get("startOn").asText());
    assertEquals("2025-03-15", d.get("nextDueOn").asText());
  }

  @Test
  void createReminderWithNoAccountHasNullAccountFields() throws Exception {
    JsonNode d = create(input(null, -700, "once", "2025-01-25"));

    assertTrue(isNull(d, "accountUid"));
    assertTrue(isNull(d, "accountName"));
    // Its amounts are in the book's base currency.
    assertEquals("AUD", d.get("currency").asText());
  }

  @Test
  void updateOfAReminderWithNoAccountKeepsItWithoutOne() throws Exception {
    JsonNode d = create(input(null, -700, "once", "2025-01-25"));
    String uid = d.get("uid").asText();

    JsonNode u =
        put(
            SCHEDULES + "/" + uid + "?version=" + d.get("version").asLong(),
            input(null, -900, "once", "2025-01-25"),
            200);

    assertTrue(isNull(u, "accountUid"));
    assertEquals(-900, u.get("amountCents").asLong());
    assertEquals("AUD", u.get("currency").asText());
  }

  @Test
  void createAverageScheduleKeepsEstimateCount() throws Exception {
    ObjectNode in = monthly(-900).put("amountMethod", "average").put("estimateCount", 3);

    JsonNode d = create(in);

    assertEquals("average", d.get("amountMethod").asText());
    assertEquals(3, d.get("estimateCount").asInt());
  }

  @Test
  void createdScheduleReadsBackTheSameOnGet() throws Exception {
    JsonNode d = create(monthly(-5_000).put("memo", "CANARY_MEMO"));

    assertEquals(d, detail(d.get("uid").asText()));
  }

  @Test
  void getOfAnUnknownScheduleIs404NotFound() throws Exception {
    create(monthly(-100)); // the route exists; only this uid is unknown
    assertError(get(SCHEDULES + "/" + Uid.next(), 404), "NOT_FOUND", null);
  }

  @Test
  void createdScheduleShowsInTheBillsList() throws Exception {
    JsonNode d = create(input(chq, -4_321, "monthly", "2025-01-20"));
    String uid = d.get("uid").asText();

    JsonNode b = billOf(uid, "2025-01-31", "2025-01-20");

    assertEquals(-4_321, b.get("amountCents").asLong());
    assertEquals("2025-01-20", b.get("dueOn").asText());
  }

  @Test
  void createdScheduleShowsInTheForecast() throws Exception {
    JsonNode d = create(input(chq, -4_321, "monthly", "2025-01-20"));

    assertEquals(
        List.of("2025-01-20:-4321:2025-01-20", "2025-02-20:-4321:2025-02-20"),
        forecastItems(chq, d.get("uid").asText(), "2025-02-28"));
  }

  @Test
  void semiMonthlySelectorsMustDifferAfterDefaultsButBeforeClamping() throws Exception {
    ObjectNode in = input(chq, -100, "semi_monthly", "2025-02-28");
    refuseCreate(in.deepCopy().put("monthDay2", 13), 400, "BAD_REQUEST", "monthDay2");
    refuseCreate(in.deepCopy().put("monthDay", -1), 400, "BAD_REQUEST", "monthDay2");

    JsonNode d = create(in.put("monthDay", 31).put("monthDay2", -1));
    assertEquals("2025-02-28", d.get("nextDueOn").asText());
  }

  @Test
  void lastDayOfMonthAndSemiMonthlyRulesAreAccepted() throws Exception {
    JsonNode a = create(input(chq, -100, "monthly", "2025-01-31").put("monthDay", -1));
    JsonNode b =
        create(
            input(chq, -100, "semi_monthly", "2025-01-15")
                .put("monthDay", 15)
                .put("monthDay2", 30));

    assertEquals(-1, a.get("monthDay").asInt());
    assertEquals(30, b.get("monthDay2").asInt());
  }

  // ---- create refusals -------------------------------------------------------------------------

  @Test
  void anUnknownPropertyIsBadRequestOnBodyAndWritesNothing() throws Exception {
    refuseCreate(monthly(-100).put("active", false), 400, "BAD_REQUEST", "body");
    refuseCreate(monthly(-100).put("occurrencesDone", 5), 400, "BAD_REQUEST", "body");
  }

  @Test
  void missingRequiredFieldsAreBadRequestNamingTheField() throws Exception {
    for (String f : List.of("amountCents", "amountMethod", "frequency", "startOn", "lines")) {
      ObjectNode in = monthly(-100);
      in.remove(f);
      refuseCreate(in, 400, "BAD_REQUEST", f);
    }
  }

  @Test
  void wrongJsonTypesAreBadRequestNamingTheFieldPath() throws Exception {
    refuseCreate(monthly(-100).put("amountCents", "-100"), 400, "BAD_REQUEST", "amountCents");
    refuseCreate(monthly(-100).put("amountCents", -100.5), 400, "BAD_REQUEST", "amountCents");
    refuseCreate(monthly(-100).put("autoEnter", "yes"), 400, "BAD_REQUEST", "autoEnter");
    ObjectNode days = monthly(-100).put("autoEnter", true);
    refuseCreate(days.deepCopy().put("autoEnterDays", "3"), 400, "BAD_REQUEST", "autoEnterDays");
    refuseCreate(days.deepCopy().put("autoEnterDays", 1.5), 400, "BAD_REQUEST", "autoEnterDays");
    ObjectNode in = monthly(-300);
    in.putArray("lines").add(lineNode(-100, null, null)).add(lineNode(-200, null, null));
    ((ObjectNode) in.get("lines").get(1)).put("amountCents", "-200");
    refuseCreate(in, 400, "BAD_REQUEST", "lines[1].amountCents");
  }

  @Test
  void noLinesOrTooManyLinesIsBadRequestOnLines() throws Exception {
    ObjectNode none = monthly(-100);
    none.putArray("lines");
    refuseCreate(none, 400, "BAD_REQUEST", "lines");
    ObjectNode many = monthly(-1_001);
    ArrayNode lines = many.putArray("lines");
    for (int i = 0; i < 1_001; i++) {
      lines.add(lineNode(-1, null, null));
    }
    refuseCreate(many, 400, "BAD_REQUEST", "lines");
  }

  @Test
  void anUnknownAmountMethodOrFrequencyIsBadRequest() throws Exception {
    refuseCreate(monthly(-100).put("amountMethod", "magic"), 400, "BAD_REQUEST", "amountMethod");
    refuseCreate(monthly(-100).put("frequency", "fortnightly"), 400, "BAD_REQUEST", "frequency");
  }

  @Test
  void estimateCountMustBeGivenExactlyWhenTheMethodIsAverage() throws Exception {
    refuseCreate(monthly(-100).put("estimateCount", 3), 400, "BAD_REQUEST", "estimateCount");
    ObjectNode missing = monthly(-100).put("amountMethod", "average");
    refuseCreate(missing, 400, "BAD_REQUEST", "estimateCount");
    ObjectNode nul = monthly(-100).put("amountMethod", "average");
    nul.putNull("estimateCount");
    refuseCreate(nul, 400, "BAD_REQUEST", "estimateCount");
    ObjectNode zero = monthly(-100).put("amountMethod", "average").put("estimateCount", 0);
    refuseCreate(zero, 400, "BAD_REQUEST", "estimateCount");
  }

  @Test
  void anIntervalCountBelowOneIsBadRequest() throws Exception {
    refuseCreate(monthly(-100).put("intervalCount", 0), 400, "BAD_REQUEST", "intervalCount");
    refuseCreate(monthly(-100).put("intervalCount", -2), 400, "BAD_REQUEST", "intervalCount");
  }

  @Test
  void aMonthDayOutsideOneToThirtyOneAndNotMinusOneIsBadRequest() throws Exception {
    for (int bad : new int[] {0, 32, -2}) {
      refuseCreate(monthly(-100).put("monthDay", bad), 400, "BAD_REQUEST", "monthDay");
    }
    for (int bad : new int[] {0, 32, -2}) {
      ObjectNode in =
          input(chq, -100, "semi_monthly", "2025-01-15").put("monthDay", 15).put("monthDay2", bad);
      refuseCreate(in, 400, "BAD_REQUEST", "monthDay2");
    }
  }

  @Test
  void aMonthDayOnOnceDailyOrWeeklyIsBadRequest() throws Exception {
    for (String f : List.of("once", "daily", "weekly")) {
      refuseCreate(
          input(chq, -100, f, "2025-01-15").put("monthDay", 15), 400, "BAD_REQUEST", "monthDay");
    }
  }

  @Test
  void aMonthDay2OnAnythingButSemiMonthlyIsBadRequest() throws Exception {
    for (String f : List.of("once", "daily", "weekly", "monthly", "yearly")) {
      refuseCreate(
          input(chq, -100, f, "2025-01-15").put("monthDay2", 20), 400, "BAD_REQUEST", "monthDay2");
    }
  }

  @Test
  void aMonthDay2EqualToMonthDayIsBadRequest() throws Exception {
    ObjectNode in =
        input(chq, -100, "semi_monthly", "2025-01-15").put("monthDay", 15).put("monthDay2", 15);
    refuseCreate(in, 400, "BAD_REQUEST", "monthDay2");
  }

  @Test
  void datesThatAreNotDatesAreBadRequestOnThatField() throws Exception {
    refuseCreate(monthly(-100).put("startOn", "2025-13-01"), 400, "BAD_REQUEST", "startOn");
    refuseCreate(monthly(-100).put("startOn", "CANARY_LINE"), 400, "BAD_REQUEST", "startOn");
    refuseCreate(monthly(-100).put("nextDueOn", "2025-02-30"), 400, "BAD_REQUEST", "nextDueOn");
    refuseCreate(monthly(-100).put("endOn", "soon"), 400, "BAD_REQUEST", "endOn");
  }

  @Test
  void aMaxOccurrencesBelowOneIsBadRequest() throws Exception {
    refuseCreate(monthly(-100).put("maxOccurrences", 0), 400, "BAD_REQUEST", "maxOccurrences");
  }

  @Test
  void aLineWithBothCategoryAndTransferIsBadRequestOnThatLine() throws Exception {
    String c = category("CANARY_BILLS", null, 0);
    ObjectNode in = monthly(-300);
    in.putArray("lines").add(lineNode(-100, null, null)).add(lineNode(-200, c, sav));
    refuseCreate(in, 400, "BAD_REQUEST", "lines[1]");
  }

  @Test
  void aLineUidOnCreateIsBadRequest() throws Exception {
    ObjectNode in = monthly(-100);
    ((ObjectNode) in.get("lines").get(0)).put("uid", Uid.next());
    refuseCreate(in, 400, "BAD_REQUEST", "lines[0].uid");
  }

  @Test
  void linesThatDoNotSumToTheAmountAreSplitsDoNotSum() throws Exception {
    ObjectNode in = monthly(-300);
    in.putArray("lines").add(lineNode(-100, null, null)).add(lineNode(-100, null, null));
    refuseCreate(in, 400, "SPLITS_DO_NOT_SUM", null);
  }

  @Test
  void referencesThatNameNothingAreUnknownReferenceWithTheFieldPath() throws Exception {
    refuseCreate(
        monthly(-100).put("accountUid", Uid.next()), 400, "UNKNOWN_REFERENCE", "accountUid");
    refuseCreate(monthly(-100).put("payeeUid", Uid.next()), 400, "UNKNOWN_REFERENCE", "payeeUid");
    ObjectNode cat = monthly(-100);
    cat.putArray("lines").add(lineNode(-100, Uid.next(), null));
    refuseCreate(cat, 400, "UNKNOWN_REFERENCE", "lines[0].categoryUid");
    ObjectNode xfer = monthly(-100);
    xfer.putArray("lines").add(lineNode(-100, null, Uid.next()));
    refuseCreate(xfer, 400, "UNKNOWN_REFERENCE", "lines[0].transferAccountUid");
  }

  @Test
  void aTransferLineToTheSchedulesOwnAccountIsTransferSameAccount() throws Exception {
    ObjectNode in = monthly(-100);
    in.putArray("lines").add(lineNode(-100, null, chq));
    refuseCreate(in, 400, "TRANSFER_SAME_ACCOUNT", "lines[0].transferAccountUid");
  }

  @Test
  void cardSpendingAndLoanMethodsAreRefusedOnCreate() throws Exception {
    refuseCreate(
        monthly(-100).put("amountMethod", "card_spending"),
        400,
        "SCHEDULE_METHOD_NOT_ALLOWED",
        "amountMethod");
    refuseCreate(
        monthly(-100).put("amountMethod", "loan"),
        400,
        "SCHEDULE_METHOD_NOT_ALLOWED",
        "amountMethod");
  }

  @Test
  void aScheduleWhoseNextDueIsAfterEndOnIsScheduleNoOccurrence() throws Exception {
    refuseCreate(monthly(-100).put("endOn", "2025-01-14"), 400, "SCHEDULE_NO_OCCURRENCE", null);
    refuseCreate(
        monthly(-100).put("nextDueOn", "2025-03-15").put("endOn", "2025-03-14"),
        400,
        "SCHEDULE_NO_OCCURRENCE",
        null);
  }

  // ---- update ----------------------------------------------------------------------------------

  @Test
  void updateChangesTheFieldsAndReadsBack() throws Exception {
    JsonNode d = create(monthly(-5_000));
    String uid = d.get("uid").asText();
    String p = payee("CANARY_PAYEE");
    ObjectNode in = inputOf(d, false);
    in.put("amountCents", -7_500)
        .put("payeeUid", p)
        .put("memo", "CANARY_MEMO")
        .put("number", "CANARY_NUMBER_2")
        .put("autoEnter", true)
        .put("autoEnterDays", 3)
        .put("endOn", "2026-01-31")
        .put("maxOccurrences", 20)
        .put("accountUid", sav);
    ((ObjectNode) in.get("lines").get(0)).put("amountCents", -7_500);

    JsonNode u = put(at(uid, version(d)), in, 200);

    assertEquals(uid, u.get("uid").asText());
    assertEquals(-7_500, u.get("amountCents").asLong());
    assertEquals(p, u.get("payeeUid").asText());
    assertEquals("CANARY_MEMO", u.get("memo").asText());
    assertEquals("CANARY_NUMBER_2", u.get("number").asText());
    assertTrue(u.get("autoEnter").asBoolean());
    assertEquals(3, u.get("autoEnterDays").asInt());
    assertEquals("2026-01-31", u.get("endOn").asText());
    assertEquals(20, u.get("maxOccurrences").asInt());
    assertEquals(sav, u.get("accountUid").asText());
    assertEquals("CANARY_SAVINGS", u.get("accountName").asText());
    assertNotEquals(version(d), version(u));
    assertEquals(u, detail(uid));
  }

  @Test
  void updateCanClearTheAccountPayeeMemoAndEndOn() throws Exception {
    String p = payee("CANARY_PAYEE");
    JsonNode d =
        create(
            monthly(-100).put("payeeUid", p).put("memo", "CANARY_MEMO").put("endOn", "2026-01-31"));
    ObjectNode in = inputOf(d, false);
    in.putNull("accountUid")
        .putNull("currencyCode")
        .putNull("payeeUid")
        .putNull("memo")
        .putNull("endOn");

    JsonNode u = put(at(d.get("uid").asText(), version(d)), in, 200);

    assertTrue(isNull(u, "accountUid"));
    assertTrue(isNull(u, "payeeUid"));
    assertTrue(isNull(u, "memo"));
    assertTrue(isNull(u, "endOn"));
  }

  @Test
  void updateKeepsALineByUidAndDropsLinesNotNamed() throws Exception {
    JsonNode d = create(monthly(-600));
    String uid = d.get("uid").asText();
    ObjectNode two = inputOf(d, false);
    two.putArray("lines").add(lineNode(-200, null, null)).add(lineNode(-400, null, null));
    JsonNode d2 = put(at(uid, version(d)), two, 200);
    String keep = d2.get("lines").get(1).get("uid").asText();
    String drop = d2.get("lines").get(0).get("uid").asText();

    ObjectNode in = inputOf(d2, false);
    ArrayNode lines = in.putArray("lines");
    lines.add(lineNode(-100, null, null)); // new
    lines.add(lineNode(-500, null, null).put("uid", keep)); // kept, new amount
    JsonNode u = put(at(uid, version(d2)), in, 200);

    assertEquals(2, u.get("lines").size());
    assertEquals(keep, u.get("lines").get(1).get("uid").asText(), "kept line keeps its uid");
    assertEquals(-500, u.get("lines").get(1).get("amountCents").asLong());
    assertEquals(-100, u.get("lines").get(0).get("amountCents").asLong(), "request order");
    assertNotEquals(drop, u.get("lines").get(0).get("uid").asText());
    assertNotEquals(keep, u.get("lines").get(0).get("uid").asText());
    assertEquals(0, queryLong("select count(*) from schedule_split where uid = ?", drop));
    assertEquals(2, count("schedule_split"));
  }

  @Test
  void updateWithFewerLinesRemovesTheRest() throws Exception {
    JsonNode d = create(monthly(-600));
    String uid = d.get("uid").asText();
    ObjectNode three = inputOf(d, false);
    three
        .putArray("lines")
        .add(lineNode(-100, null, null))
        .add(lineNode(-200, null, null))
        .add(lineNode(-300, null, null));
    JsonNode d3 = put(at(uid, version(d)), three, 200);
    assertEquals(3, count("schedule_split"));

    ObjectNode one = inputOf(d3, false);
    one.putArray("lines").add(lineNode(-600, null, null));
    JsonNode u = put(at(uid, version(d3)), one, 200);

    assertEquals(1, u.get("lines").size());
    assertEquals(1, count("schedule_split"));
  }

  @Test
  void aKeptLineKeepsItsLoanPartUntilItsCategoryOrTransferChanges() throws Exception {
    String catA = category("CANARY_BILLS", null, 0);
    String catB = category("CANARY_POWER", null, 0);
    String s = schedule(chq, -10_000, "monthly", 1, "2025-01-15", "2025-02-15");
    line(s, 0, -8_000, catA, null, "principal", null);
    line(s, 1, -2_000, null, null, "interest", null);
    JsonNode d = detail(s);
    String principal = d.get("lines").get(0).get("uid").asText();
    String interest = d.get("lines").get(1).get("uid").asText();
    assertEquals("principal", d.get("lines").get(0).get("loanPart").asText());

    // Unchanged category: loanPart kept.
    ObjectNode same = inputOf(d, false);
    ((ObjectNode) same.get("lines").get(0)).put("amountCents", -7_000);
    ((ObjectNode) same.get("lines").get(1)).put("amountCents", -3_000);
    JsonNode u1 = put(at(s, version(d)), same, 200);
    assertEquals(principal, u1.get("lines").get(0).get("uid").asText());
    assertEquals("principal", u1.get("lines").get(0).get("loanPart").asText());
    assertEquals("interest", u1.get("lines").get(1).get("loanPart").asText());

    // Category changed: loanPart cleared on that line only.
    ObjectNode otherCat = inputOf(u1, false);
    ((ObjectNode) otherCat.get("lines").get(0)).put("categoryUid", catB);
    JsonNode u2 = put(at(s, version(u1)), otherCat, 200);
    assertEquals(principal, u2.get("lines").get(0).get("uid").asText());
    assertTrue(isNull(u2.get("lines").get(0), "loanPart"));
    assertEquals(interest, u2.get("lines").get(1).get("uid").asText());
    assertEquals("interest", u2.get("lines").get(1).get("loanPart").asText());

    // Transfer account set on the interest line: its loanPart is cleared too.
    ObjectNode xfer = inputOf(u2, false);
    ((ObjectNode) xfer.get("lines").get(1)).put("transferAccountUid", sav);
    JsonNode u3 = put(at(s, version(u2)), xfer, 200);
    assertEquals(interest, u3.get("lines").get(1).get("uid").asText());
    assertTrue(isNull(u3.get("lines").get(1), "loanPart"));
  }

  @Test
  void aLineUidThatIsNotThisSchedulesIsBadRequestOnThatLine() throws Exception {
    JsonNode a = create(monthly(-100));
    JsonNode b = create(monthly(-100));
    ObjectNode other = inputOf(a, false);
    ((ObjectNode) other.get("lines").get(0)).put("uid", b.get("lines").get(0).get("uid").asText());
    refuseUpdate(a.get("uid").asText(), other, 400, "BAD_REQUEST", "lines[0].uid");
    ObjectNode unknown = inputOf(a, false);
    ((ObjectNode) unknown.get("lines").get(0)).put("uid", Uid.next());
    refuseUpdate(a.get("uid").asText(), unknown, 400, "BAD_REQUEST", "lines[0].uid");
  }

  @Test
  void theSameLineUidTwiceIsBadRequestOnTheSecond() throws Exception {
    JsonNode d = create(monthly(-100));
    String lineUid = d.get("lines").get(0).get("uid").asText();
    ObjectNode in = inputOf(d, false).put("amountCents", -200);
    in.putArray("lines")
        .add(lineNode(-100, null, null).put("uid", lineUid))
        .add(lineNode(-100, null, null).put("uid", lineUid));
    refuseUpdate(d.get("uid").asText(), in, 400, "BAD_REQUEST", "lines[1].uid");
  }

  @Test
  void whenTheMonthDayChangesNextDueIsTheFirstNewRuleDateOnOrAfterTheStoredOne() throws Exception {
    JsonNode d = create(monthly(-100).put("nextDueOn", "2025-02-15"));
    ObjectNode in = inputOf(d, false).put("monthDay", 20);
    in.remove("nextDueOn");

    JsonNode u = put(at(d.get("uid").asText(), version(d)), in, 200);

    assertEquals("2025-02-20", u.get("nextDueOn").asText());
  }

  @Test
  void whenTheFrequencyChangesToWeeklyNextDueCountsFromStartOn() throws Exception {
    JsonNode d = create(monthly(-100).put("nextDueOn", "2025-02-15"));
    ObjectNode in = inputOf(d, false).put("frequency", "weekly");
    in.putNull("monthDay");

    JsonNode u = put(at(d.get("uid").asText(), version(d)), in, 200);

    assertEquals("2025-02-19", u.get("nextDueOn").asText());
  }

  @Test
  void nextDueIsKeptWhenTheRuleIsUnchanged() throws Exception {
    JsonNode d = create(monthly(-100).put("nextDueOn", "2025-02-15"));
    String uid = d.get("uid").asText();
    ObjectNode absent = inputOf(d, false).put("amountCents", -250).put("memo", "CANARY_MEMO");
    ((ObjectNode) absent.get("lines").get(0)).put("amountCents", -250);

    JsonNode u = put(at(uid, version(d)), absent, 200);
    assertEquals("2025-02-15", u.get("nextDueOn").asText());

    ObjectNode nul = inputOf(u, false).put("memo", "CANARY_OTHER");
    nul.putNull("nextDueOn");
    JsonNode u2 = put(at(uid, version(u)), nul, 200);
    assertEquals("2025-02-15", u2.get("nextDueOn").asText());
  }

  @Test
  void nextDueIsTakenFromTheBodyWhenGiven() throws Exception {
    JsonNode d = create(monthly(-100));
    ObjectNode in = inputOf(d, false).put("nextDueOn", "2025-03-15");

    JsonNode u = put(at(d.get("uid").asText(), version(d)), in, 200);

    assertEquals("2025-03-15", u.get("nextDueOn").asText());
    assertEquals(0, u.get("occurrencesDone").asInt());
  }

  @Test
  void exceptionsTheNewRuleNoLongerGivesAreDeletedAndOthersKept() throws Exception {
    JsonNode d = create(monthly(-100));
    String uid = d.get("uid").asText();
    skipException(uid, "2024-12-15"); // before next due: kept
    skipException(uid, "2025-02-15"); // not a date of the new rule: deleted
    changeException(uid, "2025-02-20", "2025-02-22", null); // a date of the new rule: kept
    JsonNode cur = detail(uid);
    ObjectNode in = inputOf(cur, false).put("monthDay", 20);
    in.remove("nextDueOn");

    JsonNode u = put(at(uid, version(cur)), in, 200);

    assertEquals("2025-01-20", u.get("nextDueOn").asText());
    assertEquals(List.of("2024-12-15", "2025-02-20"), exceptionDates(u));
    assertEquals(2, count("schedule_exception"));
  }

  @Test
  void exceptionsPastANewEndOnAreDeleted() throws Exception {
    JsonNode d = create(monthly(-100));
    String uid = d.get("uid").asText();
    skipException(uid, "2025-02-15");
    skipException(uid, "2025-04-15");
    JsonNode cur = detail(uid);
    ObjectNode in = inputOf(cur, false).put("endOn", "2025-03-31");

    JsonNode u = put(at(uid, version(cur)), in, 200);

    assertEquals(List.of("2025-02-15"), exceptionDates(u));
  }

  @Test
  void anEditWhoseLinesCannotTakeAChangedAmountIsSplitsDoNotSumAndWritesNothing() throws Exception {
    JsonNode d = create(monthly(-10_000));
    String uid = d.get("uid").asText();
    JsonNode withChange = put(exAt(uid, "2025-02-15", version(d)), changeBody(null, -5_000L), 200);
    ObjectNode two = inputOf(withChange, false);
    two.putArray("lines").add(lineNode(-4_000, null, null)).add(lineNode(-6_000, null, null));

    refuseUpdate(uid, two, 400, "SPLITS_DO_NOT_SUM", "lines");

    // A changed date alone needs nothing from the lines.
    JsonNode undone = delete(exAt(uid, "2025-02-15", version(withChange)), 200);
    JsonNode moved =
        put(exAt(uid, "2025-02-15", version(undone)), changeBody("2025-02-17", null), 200);
    ObjectNode again = inputOf(moved, false);
    again.putArray("lines").add(lineNode(-4_000, null, null)).add(lineNode(-6_000, null, null));
    assertEquals(2, put(at(uid, version(moved)), again, 200).get("lines").size());
  }

  @Test
  void aChangedAmountAlreadyEnteredDoesNotBlockNewLinesAfterARewind() throws Exception {
    JsonNode d = create(monthly(-10_000).put("nextDueOn", "2025-02-15"));
    String uid = d.get("uid").asText();
    put(exAt(uid, "2025-02-15", version(d)), changeBody(null, -5_000L), 200);
    enter(uid, "2025-02-15", null, 201);
    ObjectNode two = inputOf(detail(uid), false).put("nextDueOn", "2025-01-15");
    two.putArray("lines").add(lineNode(-4_000, null, null)).add(lineNode(-6_000, null, null));

    JsonNode after = put(at(uid, version(detail(uid))), two, 200);

    assertEquals(2, after.get("lines").size());
    assertEquals(List.of("2025-02-15"), texts(after.get("exceptions"), "occurrenceOn"));
    assertEquals(
        List.of("2025-01-15", "2025-03-15"), texts(bills("?until=2025-03-31"), "occurrenceOn"));
  }

  @Test
  void aPutThatChangesNothingKeepsTheVersion() throws Exception {
    JsonNode d = create(monthly(-100).put("memo", "CANARY_MEMO"));
    String uid = d.get("uid").asText();

    JsonNode withoutNext = put(at(uid, version(d)), inputOf(d, false), 200);
    JsonNode withNext = put(at(uid, version(d)), inputOf(d, true), 200);

    assertEquals(version(d), version(withoutNext));
    assertEquals(version(d), version(withNext));
    assertEquals(d, withNext);
  }

  @Test
  void billsAndForecastFollowAnAmountEdit() throws Exception {
    JsonNode d = create(input(chq, -100, "monthly", "2025-01-20"));
    String uid = d.get("uid").asText();
    ObjectNode in = inputOf(d, false).put("amountCents", -250);
    ((ObjectNode) in.get("lines").get(0)).put("amountCents", -250);

    put(at(uid, version(d)), in, 200);

    assertEquals(-250, billOf(uid, "2025-01-31", "2025-01-20").get("amountCents").asLong());
    assertEquals(
        List.of("2025-01-20:-250:2025-01-20", "2025-02-20:-250:2025-02-20"),
        forecastItems(chq, uid, "2025-02-28"));
  }

  @Test
  void billsAndForecastFollowAFrequencyEdit() throws Exception {
    JsonNode d = create(input(chq, -100, "monthly", "2025-01-20"));
    String uid = d.get("uid").asText();
    ObjectNode in = inputOf(d, false).put("frequency", "weekly");

    put(at(uid, version(d)), in, 200);

    assertEquals(
        List.of("2025-01-20", "2025-01-27", "2025-02-03", "2025-02-10"),
        billDates(uid, "2025-02-10"));
    assertEquals(
        List.of(
            "2025-01-20:-100:2025-01-20",
            "2025-01-27:-100:2025-01-27",
            "2025-02-03:-100:2025-02-03"),
        forecastItems(chq, uid, "2025-02-05"));
  }

  @Test
  void updateOfAnUnknownScheduleIs404NotFound() throws Exception {
    create(monthly(-100)); // the route exists; only this uid is unknown
    assertError(put(at(Uid.next(), 1), monthly(-100), 404), "NOT_FOUND", null);
  }

  @Test
  void updateRefusalsWriteNothing() throws Exception {
    JsonNode d = create(monthly(-300));
    String uid = d.get("uid").asText();
    ObjectNode unbalanced = inputOf(d, false);
    unbalanced.putArray("lines").add(lineNode(-100, null, null));
    refuseUpdate(uid, unbalanced, 400, "SPLITS_DO_NOT_SUM", null);
    refuseUpdate(
        uid, inputOf(d, false).put("amountMethod", "x"), 400, "BAD_REQUEST", "amountMethod");
    refuseUpdate(
        uid, inputOf(d, false).put("payeeUid", Uid.next()), 400, "UNKNOWN_REFERENCE", "payeeUid");
    ObjectNode same = inputOf(d, false);
    ((ObjectNode) same.get("lines").get(0)).put("transferAccountUid", chq);
    refuseUpdate(uid, same, 400, "TRANSFER_SAME_ACCOUNT", "lines[0].transferAccountUid");
  }

  @Test
  void theDaysAreRefusedOnUpdateAsOnCreateAndGoWhenAutoEnterIsTurnedOff() throws Exception {
    JsonNode d = create(monthly(-300).put("autoEnter", true).put("autoEnterDays", 3));
    String uid = d.get("uid").asText();
    for (int days : new int[] {32, -1}) {
      refuseUpdate(
          uid, inputOf(d, false).put("autoEnterDays", days), 400, "BAD_REQUEST", "autoEnterDays");
    }
    refuseUpdate(
        uid, inputOf(d, false).put("autoEnter", false), 400, "BAD_REQUEST", "autoEnterDays");

    JsonNode off =
        put(
            at(uid, version(d)),
            inputOf(d, false).put("autoEnter", false).put("autoEnterDays", 0),
            200);

    assertFalse(off.get("autoEnter").asBoolean());
    assertEquals(0, off.get("autoEnterDays").asInt());
    assertNotEquals(version(d), version(off));
    assertEquals(off, detail(uid));
  }

  @Test
  void anUpdateOfOnlyTheDaysIsAChange() throws Exception {
    JsonNode d = create(monthly(-300).put("autoEnter", true));
    String uid = d.get("uid").asText();

    JsonNode u = put(at(uid, version(d)), inputOf(d, false).put("autoEnterDays", 2), 200);

    assertEquals(2, u.get("autoEnterDays").asInt());
    assertNotEquals(version(d), version(u));
    assertEquals(u, detail(uid));
  }

  @Test
  void anUpdateLeavingNoOccurrenceIsScheduleNoOccurrence() throws Exception {
    JsonNode d = create(monthly(-100).put("nextDueOn", "2025-02-15"));
    String uid = d.get("uid").asText();
    refuseUpdate(
        uid, inputOf(d, false).put("endOn", "2025-01-31"), 400, "SCHEDULE_NO_OCCURRENCE", null);

    setSchedule(uid, "occurrences_done", 3);
    JsonNode cur = detail(uid);
    refuseUpdate(
        uid, inputOf(cur, false).put("maxOccurrences", 3), 400, "SCHEDULE_NO_OCCURRENCE", null);
    JsonNode ok = put(at(uid, version(cur)), inputOf(cur, false).put("maxOccurrences", 4), 200);
    assertEquals(4, ok.get("maxOccurrences").asInt());
  }

  // ---- card_spending and loan methods ----------------------------------------------------------

  @Test
  void aCardSpendingScheduleKeepsItsMethodOnUpdate() throws Exception {
    String s = schedule(chq, -10_000, "monthly", 1, "2025-01-15", "2025-02-15");
    setSchedule(s, "amount_method", "card_spending");
    JsonNode d = detail(s);
    assertEquals("card_spending", d.get("amountMethod").asText());
    ObjectNode in = inputOf(d, false).put("memo", "CANARY_MEMO");
    in.putArray("lines").add(lineNode(-10_000, null, null));

    JsonNode u = put(at(s, version(d)), in, 200);

    assertEquals("card_spending", u.get("amountMethod").asText());
    assertEquals("CANARY_MEMO", u.get("memo").asText());
  }

  @Test
  void aCardSpendingScheduleMaySwitchToFixedOrAverage() throws Exception {
    String s = schedule(chq, -10_000, "monthly", 1, "2025-01-15", "2025-02-15");
    setSchedule(s, "amount_method", "card_spending");
    JsonNode d = detail(s);
    ObjectNode in = inputOf(d, false).put("amountMethod", "average").put("estimateCount", 2);
    in.putArray("lines").add(lineNode(-10_000, null, null));
    JsonNode avg = put(at(s, version(d)), in, 200);
    assertEquals("average", avg.get("amountMethod").asText());

    ObjectNode back = inputOf(avg, false).put("amountMethod", "fixed");
    back.putNull("estimateCount");
    JsonNode fixed = put(at(s, version(avg)), back, 200);
    assertEquals("fixed", fixed.get("amountMethod").asText());
  }

  @Test
  void aCardSpendingScheduleCannotSwitchToLoan() throws Exception {
    String s = schedule(chq, -10_000, "monthly", 1, "2025-01-15", "2025-02-15");
    setSchedule(s, "amount_method", "card_spending");
    line(s, 0, -10_000, null, null, "principal", null);
    ObjectNode in = inputOf(detail(s), false).put("amountMethod", "loan");

    refuseUpdate(s, in, 400, "SCHEDULE_METHOD_NOT_ALLOWED", "amountMethod");
  }

  @Test
  void aFixedScheduleCannotSwitchToLoanOrCardSpending() throws Exception {
    JsonNode d = create(monthly(-100));
    String uid = d.get("uid").asText();
    refuseUpdate(
        uid,
        inputOf(d, false).put("amountMethod", "loan"),
        400,
        "SCHEDULE_METHOD_NOT_ALLOWED",
        "amountMethod");
    refuseUpdate(
        uid,
        inputOf(d, false).put("amountMethod", "card_spending"),
        400,
        "SCHEDULE_METHOD_NOT_ALLOWED",
        "amountMethod");
  }

  @Test
  void aLoanScheduleKeepsItsMethodWhenItsPrincipalLineIsKept() throws Exception {
    String s = loanLikeSchedule("loan", null);
    JsonNode d = detail(s);

    JsonNode u = put(at(s, version(d)), inputOf(d, false).put("memo", "CANARY_MEMO"), 200);

    assertEquals("loan", u.get("amountMethod").asText());
    assertEquals("principal", u.get("lines").get(0).get("loanPart").asText());
  }

  @Test
  void aLoanScheduleMaySwitchToFixed() throws Exception {
    String s = loanLikeSchedule("loan", null);
    JsonNode d = detail(s);

    JsonNode u = put(at(s, version(d)), inputOf(d, false).put("amountMethod", "fixed"), 200);

    assertEquals("fixed", u.get("amountMethod").asText());
  }

  @Test
  void loanWithoutAKeptPrincipalLineIsRefused() throws Exception {
    String s = loanLikeSchedule("loan", null);
    JsonNode d = detail(s);
    ObjectNode newLines = inputOf(d, false);
    newLines.putArray("lines").add(lineNode(-10_000, null, null));
    refuseUpdate(s, newLines, 400, "SCHEDULE_METHOD_NOT_ALLOWED", null);

    String cat = category("CANARY_BILLS", null, 0);
    ObjectNode cleared = inputOf(d, false);
    ((ObjectNode) cleared.get("lines").get(0)).put("categoryUid", cat);
    refuseUpdate(s, cleared, 400, "SCHEDULE_METHOD_NOT_ALLOWED", null);
  }

  // ---- version ---------------------------------------------------------------------------------

  @Test
  void aStaleVersionIsRefusedOnEveryWriteRouteAndWritesNothing() throws Exception {
    JsonNode d = create(monthly(-100));
    String uid = d.get("uid").asText();
    skipException(uid, "2025-02-15");
    long v = version(detail(uid));
    long old = v - 1;
    String before = snapshot();

    assertError(
        put(at(uid, old), inputOf(d, false).put("memo", "CANARY_MEMO"), 409), "STALE", null);
    assertError(post(endAt(uid, old), null, 409), "STALE", null);
    assertError(delete(at(uid, old), 409), "STALE", null);
    assertError(
        put(exAt(uid, "2025-03-15", old), json.createObjectNode().put("action", "skip"), 409),
        "STALE",
        null);
    assertError(delete(exAt(uid, "2025-02-15", old), 409), "STALE", null);

    assertEquals(before, snapshot());
    assertEquals(v, version(detail(uid)));
  }

  @Test
  void aMissingOrNonNumericVersionIsBadRequestOnVersion() throws Exception {
    JsonNode d = create(monthly(-100));
    String uid = d.get("uid").asText();
    String before = snapshot();
    ObjectNode skip = json.createObjectNode().put("action", "skip");
    for (String q : List.of("", "?version=", "?version=abc", "?version=1.5")) {
      assertError(
          send("PUT", SCHEDULES + "/" + uid + q, inputOf(d, false).toString(), 400),
          "BAD_REQUEST",
          "version");
      assertError(
          send("POST", SCHEDULES + "/" + uid + "/end" + q, null, 400), "BAD_REQUEST", "version");
      assertError(send("DELETE", SCHEDULES + "/" + uid + q, null, 400), "BAD_REQUEST", "version");
      assertError(
          send("PUT", SCHEDULES + "/" + uid + "/exceptions/2025-02-15" + q, skip.toString(), 400),
          "BAD_REQUEST",
          "version");
      assertError(
          send("DELETE", SCHEDULES + "/" + uid + "/exceptions/2025-02-15" + q, null, 400),
          "BAD_REQUEST",
          "version");
    }
    assertEquals(before, snapshot());
  }

  @Test
  void theVersionFitsInAJavaScriptNumberAcrossWrites() throws Exception {
    JsonNode d = create(monthly(-100));
    String uid = d.get("uid").asText();
    JsonNode u = put(at(uid, version(d)), inputOf(d, false).put("memo", "CANARY_MEMO"), 200);

    assertTrue(version(d) >= 0 && version(d) < (1L << 53));
    assertTrue(version(u) >= 0 && version(u) < (1L << 53));
  }

  @Test
  void enteringABillMovesTheVersionSoAnOldOneIsStale() throws Exception {
    JsonNode d = create(input(chq, -100, "monthly", "2025-01-05"));
    String uid = d.get("uid").asText();

    enter(uid, "2025-01-05", null, 201);

    JsonNode after = detail(uid);
    assertNotEquals(version(d), version(after));
    assertEquals("2025-02-05", after.get("nextDueOn").asText());
    assertEquals(1, after.get("occurrencesDone").asInt());
    assertTrue(after.get("hasEntries").asBoolean());
    assertError(put(at(uid, version(d)), inputOf(d, false), 409), "STALE", null);
  }

  @Test
  void rewindingToAnUnbookedDatePassesOverAnEnteredOccurrence() throws Exception {
    JsonNode d = create(monthly(-100).put("nextDueOn", "2025-02-15").put("maxOccurrences", 3));
    String uid = d.get("uid").asText();
    enter(uid, "2025-02-15", null, 201);
    JsonNode after = detail(uid);

    refuseUpdate(
        uid, inputOf(after, false).put("nextDueOn", "2025-02-15"), 400, "BAD_REQUEST", "nextDueOn");
    put(at(uid, version(after)), inputOf(after, false).put("nextDueOn", "2025-01-15"), 200);

    assertEquals(
        List.of("2025-01-15", "2025-03-15"), texts(bills("?until=2025-03-31"), "occurrenceOn"));
    JsonNode entered = enter(uid, "2025-01-15", null, 201);
    assertEquals("2025-03-15", entered.get("nextDueOn").asText());
    assertError(enter(uid, "2025-02-15", null, 409), "BILL_NOT_DUE", null);
    enter(uid, "2025-03-15", null, 201);
    assertEquals(3, detail(uid).get("occurrencesDone").asInt());
    assertEquals(3, count("txn"));
  }

  @Test
  void aRewindPastAnEnteredOccurrenceKeepsTheChangeOnTheLastOccurrence() throws Exception {
    JsonNode d = create(monthly(-100).put("nextDueOn", "2025-02-15").put("maxOccurrences", 3));
    String uid = d.get("uid").asText();
    enter(uid, "2025-02-15", null, 201);
    JsonNode changed =
        put(exAt(uid, "2025-03-15", version(detail(uid))), changeBody(null, -250L), 200);

    JsonNode after =
        put(at(uid, version(changed)), inputOf(changed, false).put("nextDueOn", "2025-01-15"), 200);

    assertEquals(List.of("2025-03-15"), texts(after.get("exceptions"), "occurrenceOn"));
    assertEquals(
        List.of("2025-01-15", "2025-03-15"), texts(bills("?until=2025-03-31"), "occurrenceOn"));
    put(exAt(uid, "2025-03-15", version(after)), changeBody(null, -300L), 200);
    assertError(
        send("PUT", exAt(uid, "2025-02-15", version(detail(uid))), skipBody().toString(), 400),
        "NOT_AN_OCCURRENCE",
        "occurrenceOn");
  }

  @Test
  void skippingABillMovesTheVersion() throws Exception {
    JsonNode d = create(input(chq, -100, "monthly", "2025-01-05"));
    String uid = d.get("uid").asText();

    skip(uid, "2025-01-05", 200);

    assertNotEquals(version(d), version(detail(uid)));
  }

  @Test
  void aLineOrExceptionChangeByAnotherWriterMovesTheVersion() throws Exception {
    JsonNode d = create(monthly(-100));
    String uid = d.get("uid").asText();

    exec(
        "update schedule_split set memo = 'CANARY_LINE' where schedule_id = ?",
        id("schedule", uid));
    long afterLine = version(detail(uid));
    skipException(uid, "2025-02-15");
    long afterException = version(detail(uid));

    assertNotEquals(version(d), afterLine);
    assertNotEquals(afterLine, afterException);
  }

  // ---- end -------------------------------------------------------------------------------------

  @Test
  void endMakesItInactiveWithNoNextDueAndKeepsTheRowLinesAndExceptions() throws Exception {
    JsonNode d = create(monthly(-100));
    String uid = d.get("uid").asText();
    skipException(uid, "2025-02-15");
    JsonNode cur = detail(uid);

    JsonNode e = post(endAt(uid, version(cur)), null, 200);

    assertFalse(e.get("active").asBoolean());
    assertTrue(isNull(e, "nextDueOn"));
    assertEquals(1, e.get("lines").size());
    assertEquals(1, e.get("exceptions").size());
    assertNotEquals(version(cur), version(e));
    assertEquals(e, detail(uid));
    assertEquals(1, count("schedule"));
    assertEquals(1, count("schedule_split"));
    assertEquals(1, count("schedule_exception"));
  }

  @Test
  void anEndedScheduleIsGoneFromBillsAndForecast() throws Exception {
    JsonNode d = create(input(chq, -100, "monthly", "2025-01-20"));
    String uid = d.get("uid").asText();
    assertEquals(List.of("2025-01-20"), billDates(uid, "2025-01-31"));

    post(endAt(uid, version(d)), null, 200);

    assertEquals(List.of(), billDates(uid, "2025-12-31"));
    assertEquals(List.of(), forecastItems(chq, uid, "2025-12-31"));
  }

  @Test
  void endingAnEndedScheduleIsScheduleEnded() throws Exception {
    JsonNode d = create(monthly(-100));
    String uid = d.get("uid").asText();
    JsonNode e = post(endAt(uid, version(d)), null, 200);
    String before = snapshot();

    assertError(post(endAt(uid, version(e)), null, 409), "SCHEDULE_ENDED", null);

    assertEquals(before, snapshot());
  }

  @Test
  void updateOfAnEndedScheduleIsScheduleEnded() throws Exception {
    JsonNode d = create(monthly(-100));
    String uid = d.get("uid").asText();
    JsonNode e = post(endAt(uid, version(d)), null, 200);
    String before = snapshot();

    assertError(
        put(at(uid, version(e)), inputOf(d, false).put("memo", "CANARY_MEMO"), 409),
        "SCHEDULE_ENDED",
        null);

    assertEquals(before, snapshot());
  }

  @Test
  void endOfAnUnknownScheduleIs404NotFound() throws Exception {
    create(monthly(-100)); // the route exists; only this uid is unknown
    assertError(post(endAt(Uid.next(), 1), null, 404), "NOT_FOUND", null);
  }

  // ---- delete ----------------------------------------------------------------------------------

  @Test
  void deleteRemovesTheScheduleItsLinesAndItsExceptions() throws Exception {
    JsonNode d = create(monthly(-100));
    String uid = d.get("uid").asText();
    skipException(uid, "2025-02-15");

    delete(at(uid, version(detail(uid))), 204);

    assertEquals(0, count("schedule"));
    assertEquals(0, count("schedule_split"));
    assertEquals(0, count("schedule_exception"));
    assertError(get(SCHEDULES + "/" + uid, 404), "NOT_FOUND", null);
    assertEquals(List.of(), billDates(uid, "2025-12-31"));
  }

  @Test
  void anEndedScheduleWithNoEntriesCanBeDeleted() throws Exception {
    JsonNode d = create(monthly(-100));
    String uid = d.get("uid").asText();
    JsonNode e = post(endAt(uid, version(d)), null, 200);

    delete(at(uid, version(e)), 204);

    assertEquals(0, count("schedule"));
  }

  @Test
  void deleteAfterABillWasEnteredIsScheduleHasEntriesAndChangesNothing() throws Exception {
    JsonNode d = create(input(chq, -100, "monthly", "2025-01-05"));
    String uid = d.get("uid").asText();
    enter(uid, "2025-01-05", null, 201);
    JsonNode cur = detail(uid);
    String before = snapshot();

    assertError(delete(at(uid, version(cur)), 409), "SCHEDULE_HAS_ENTRIES", null);

    assertEquals(before, snapshot());
    assertEquals(version(cur), version(detail(uid)));
  }

  @Test
  void deleteOfAnUnknownScheduleIs404NotFound() throws Exception {
    create(monthly(-100)); // the route exists; only this uid is unknown
    assertError(delete(at(Uid.next(), 1), 404), "NOT_FOUND", null);
  }

  // ---- exceptions ------------------------------------------------------------------------------

  private JsonNode bill() throws Exception {
    return create(input(chq, -10_000, "monthly", "2025-01-15").put("monthDay", 15));
  }

  private ObjectNode skipBody() {
    return json.createObjectNode().put("action", "skip");
  }

  private ObjectNode changeBody(String movedToOn, Long amountCents) {
    ObjectNode n = json.createObjectNode().put("action", "change");
    if (movedToOn == null) {
      n.putNull("movedToOn");
    } else {
      n.put("movedToOn", movedToOn);
    }
    if (amountCents == null) {
      n.putNull("amountCents");
    } else {
      n.put("amountCents", amountCents);
    }
    return n;
  }

  @Test
  void skippingAnOccurrenceRemovesItFromBillsAndForecast() throws Exception {
    JsonNode d = bill();
    String uid = d.get("uid").asText();

    JsonNode u = put(exAt(uid, "2025-02-15", version(d)), skipBody(), 200);

    assertEquals(1, u.get("exceptions").size());
    assertEquals("2025-02-15", u.get("exceptions").get(0).get("occurrenceOn").asText());
    assertEquals("skip", u.get("exceptions").get(0).get("action").asText());
    assertTrue(isNull(u.get("exceptions").get(0), "movedToOn"));
    assertNotEquals(version(d), version(u));
    assertEquals(List.of("2025-01-15", "2025-03-15"), billDates(uid, "2025-03-31"));
    assertEquals(
        List.of("2025-01-15:-10000:2025-01-15", "2025-03-15:-10000:2025-03-15"),
        forecastItems(chq, uid, "2025-03-31"));
  }

  @Test
  void skippingTheNextOccurrenceMakesTheBillsListShowTheFollowingOne() throws Exception {
    JsonNode d = create(input(chq, -100, "monthly", "2025-01-11").put("monthDay", 11));
    String uid = d.get("uid").asText();

    put(exAt(uid, "2025-01-11", version(d)), skipBody(), 200);

    List<String> occ = texts(bills(""), "occurrenceOn");
    assertEquals(List.of("2025-02-11"), occ);
  }

  @Test
  void movingAnOccurrenceDuesItOnTheNewDateWithTheRuleDateAsOccurrenceOn() throws Exception {
    JsonNode d = bill();
    String uid = d.get("uid").asText();

    JsonNode u = put(exAt(uid, "2025-02-15", version(d)), changeBody("2025-02-18", null), 200);

    JsonNode ex = u.get("exceptions").get(0);
    assertEquals("change", ex.get("action").asText());
    assertEquals("2025-02-18", ex.get("movedToOn").asText());
    assertTrue(isNull(ex, "amountCents"));
    JsonNode b = billOf(uid, "2025-02-28", "2025-02-15");
    assertEquals("2025-02-18", b.get("dueOn").asText());
    assertEquals(-10_000, b.get("amountCents").asLong());
    assertEquals(
        List.of("2025-01-15:-10000:2025-01-15", "2025-02-18:-10000:2025-02-15"),
        forecastItems(chq, uid, "2025-02-28"));
  }

  @Test
  void changingTheAmountOfOneOccurrenceShowsInBillsAndForecast() throws Exception {
    JsonNode d = bill();
    String uid = d.get("uid").asText();

    JsonNode u = put(exAt(uid, "2025-02-15", version(d)), changeBody(null, -5_000L), 200);

    assertEquals(-5_000, u.get("exceptions").get(0).get("amountCents").asLong());
    assertTrue(isNull(u.get("exceptions").get(0), "movedToOn"));
    assertEquals(-5_000, billOf(uid, "2025-02-28", "2025-02-15").get("amountCents").asLong());
    assertEquals(-10_000, billOf(uid, "2025-02-28", "2025-01-15").get("amountCents").asLong());
    assertEquals(
        List.of("2025-01-15:-10000:2025-01-15", "2025-02-15:-5000:2025-02-15"),
        forecastItems(chq, uid, "2025-02-28"));
    assertEquals(-10_000, u.get("amountCents").asLong(), "the series amount is unchanged");
  }

  @Test
  void changingBothDateAndAmountApplyTogether() throws Exception {
    JsonNode d = bill();
    String uid = d.get("uid").asText();

    put(exAt(uid, "2025-02-15", version(d)), changeBody("2025-02-20", -4_000L), 200);

    assertEquals(
        List.of("2025-01-15:-10000:2025-01-15", "2025-02-20:-4000:2025-02-15"),
        forecastItems(chq, uid, "2025-02-28"));
  }

  @Test
  void aSecondExceptionOnTheSameDateReplacesTheFirst() throws Exception {
    JsonNode d = bill();
    String uid = d.get("uid").asText();
    JsonNode skipped = put(exAt(uid, "2025-02-15", version(d)), skipBody(), 200);

    JsonNode u =
        put(exAt(uid, "2025-02-15", version(skipped)), changeBody("2025-02-17", null), 200);

    assertEquals(1, u.get("exceptions").size());
    assertEquals("change", u.get("exceptions").get(0).get("action").asText());
    assertEquals(1, count("schedule_exception"));
  }

  @Test
  void exceptionsAreListedByOccurrenceDate() throws Exception {
    JsonNode d = bill();
    String uid = d.get("uid").asText();
    JsonNode a = put(exAt(uid, "2025-03-15", version(d)), skipBody(), 200);

    JsonNode b = put(exAt(uid, "2025-02-15", version(a)), skipBody(), 200);

    assertEquals(List.of("2025-02-15", "2025-03-15"), exceptionDates(b));
  }

  @Test
  void undoingAnExceptionBringsTheOccurrenceBack() throws Exception {
    JsonNode d = bill();
    String uid = d.get("uid").asText();
    JsonNode skipped = put(exAt(uid, "2025-02-15", version(d)), skipBody(), 200);

    JsonNode u = delete(exAt(uid, "2025-02-15", version(skipped)), 200);

    assertEquals(0, u.get("exceptions").size());
    assertNotEquals(version(skipped), version(u));
    assertEquals(0, count("schedule_exception"));
    assertEquals(List.of("2025-01-15", "2025-02-15"), billDates(uid, "2025-02-28"));
    assertEquals(
        List.of("2025-01-15:-10000:2025-01-15", "2025-02-15:-10000:2025-02-15"),
        forecastItems(chq, uid, "2025-02-28"));
  }

  @Test
  void undoingASkipTheScheduleHasPassedOverIsRefusedAndWritesNothing() throws Exception {
    JsonNode d = bill();
    String uid = d.get("uid").asText();
    put(exAt(uid, "2025-02-15", version(d)), skipBody(), 200);
    enter(uid, "2025-01-15", null, 201);
    JsonNode cur = detail(uid);
    assertEquals("2025-03-15", cur.get("nextDueOn").asText());

    refuseUndo(uid, "2025-02-15", version(cur));
  }

  @Test
  void undoingAChangeOnAnEnteredDateAfterARewindIsRefusedAndWritesNothing() throws Exception {
    JsonNode d = create(monthly(-100).put("nextDueOn", "2025-02-15"));
    String uid = d.get("uid").asText();
    put(exAt(uid, "2025-02-15", version(d)), changeBody(null, -250L), 200);
    enter(uid, "2025-02-15", null, 201);
    JsonNode after = detail(uid);
    JsonNode rewound =
        put(at(uid, version(after)), inputOf(after, false).put("nextDueOn", "2025-01-15"), 200);
    assertEquals(List.of("2025-02-15"), exceptionDates(rewound));

    refuseUndo(uid, "2025-02-15", version(rewound));
  }

  @Test
  void undoingAChangeOnTheNextDueDateIsAllowed() throws Exception {
    JsonNode d = bill();
    String uid = d.get("uid").asText();
    JsonNode skipped = put(exAt(uid, "2025-01-15", version(d)), skipBody(), 200);

    JsonNode u = delete(exAt(uid, "2025-01-15", version(skipped)), 200);

    assertEquals(0, u.get("exceptions").size());
  }

  private void refuseUndo(String uid, String on, long version) throws Exception {
    String before = snapshot();

    assertError(delete(exAt(uid, on, version), 409), "SCHEDULE_OCCURRENCE_PASSED", "occurrenceOn");

    assertEquals(before, snapshot());
    assertEquals(version, version(detail(uid)));
  }

  @Test
  void undoingADateWithNoExceptionIs404NotFoundAndWritesNothing() throws Exception {
    JsonNode d = bill();
    String uid = d.get("uid").asText();
    String before = snapshot();

    assertError(delete(exAt(uid, "2025-02-15", version(d)), 404), "NOT_FOUND", null);

    assertEquals(before, snapshot());
  }

  @Test
  void aDateTheRuleDoesNotGiveIsNotAnOccurrence() throws Exception {
    JsonNode d = bill();
    String uid = d.get("uid").asText();
    String before = snapshot();

    for (String on : List.of("2025-02-16", "2025-02-14")) {
      assertError(
          put(exAt(uid, on, version(d)), skipBody(), 400), "NOT_AN_OCCURRENCE", "occurrenceOn");
    }

    assertEquals(before, snapshot());
  }

  @Test
  void aRuleDateBeforeTheNextDueDateIsNotAnOccurrence() throws Exception {
    JsonNode d = create(monthly(-100).put("nextDueOn", "2025-02-15"));

    assertError(
        put(exAt(d.get("uid").asText(), "2025-01-15", version(d)), skipBody(), 400),
        "NOT_AN_OCCURRENCE",
        "occurrenceOn");
    assertEquals(0, count("schedule_exception"));
  }

  @Test
  void aRuleDatePastEndOnIsNotAnOccurrence() throws Exception {
    JsonNode d = create(monthly(-100).put("endOn", "2025-03-31"));
    String uid = d.get("uid").asText();

    put(exAt(uid, "2025-03-15", version(d)), skipBody(), 200);
    JsonNode cur = detail(uid);
    assertError(
        put(exAt(uid, "2025-04-15", version(cur)), skipBody(), 400),
        "NOT_AN_OCCURRENCE",
        "occurrenceOn");
  }

  @Test
  void aRuleDatePastMaxOccurrencesIsNotAnOccurrence() throws Exception {
    JsonNode d = create(monthly(-100).put("maxOccurrences", 2));
    String uid = d.get("uid").asText();

    put(exAt(uid, "2025-02-15", version(d)), skipBody(), 200);
    JsonNode cur = detail(uid);
    assertError(
        put(exAt(uid, "2025-03-15", version(cur)), skipBody(), 400),
        "NOT_AN_OCCURRENCE",
        "occurrenceOn");
  }

  @Test
  void anOccurrenceDateThatIsNotADateIsBadRequestOnOccurrenceOn() throws Exception {
    JsonNode d = bill();
    String uid = d.get("uid").asText();

    for (String on : List.of("tomorrow", "2025-02-30", "15-02-2025")) {
      assertError(put(exAt(uid, on, version(d)), skipBody(), 400), "BAD_REQUEST", "occurrenceOn");
      assertError(delete(exAt(uid, on, version(d)), 400), "BAD_REQUEST", "occurrenceOn");
    }
  }

  @Test
  void aBadExceptionBodyIsBadRequestNamingTheField() throws Exception {
    JsonNode d = bill();
    String uid = d.get("uid").asText();
    String path = exAt(uid, "2025-02-15", version(d));
    String before = snapshot();

    assertError(put(path, json.createObjectNode(), 400), "BAD_REQUEST", "action");
    assertError(
        put(path, json.createObjectNode().put("action", "move"), 400), "BAD_REQUEST", "action");
    assertError(
        put(path, skipBody().put("movedToOn", "2025-02-18"), 400), "BAD_REQUEST", "movedToOn");
    assertError(put(path, skipBody().put("amountCents", -1), 400), "BAD_REQUEST", "amountCents");
    assertError(put(path, changeBody(null, null), 400), "BAD_REQUEST", "body");
    assertError(put(path, changeBody("soon", null), 400), "BAD_REQUEST", "movedToOn");

    assertEquals(before, snapshot());
  }

  @Test
  void transferAmountsMustHaveARepresentableOppositeSide() throws Exception {
    ObjectNode invalid = monthly(Long.MIN_VALUE);
    invalid.putArray("lines").add(lineNode(Long.MIN_VALUE, null, sav));
    refuseCreate(invalid, 400, "BAD_REQUEST", "lines[0].amountCents");

    ObjectNode valid = monthly(-100);
    valid.putArray("lines").add(lineNode(-100, null, sav));
    JsonNode d = create(valid);
    String uid = d.get("uid").asText();
    refuseUpdate(uid, invalid, 400, "BAD_REQUEST", "lines[0].amountCents");

    String path = exAt(uid, "2025-01-15", version(d));
    assertError(put(path, changeBody(null, Long.MIN_VALUE), 400), "BAD_REQUEST", "amountCents");
    assertEquals(0, detail(uid).get("exceptions").size());
    put(path, changeBody(null, -150L), 200);
    enter(uid, "2025-01-15", null, 201);
  }

  @Test
  void anAmountChangeOnATwoLineScheduleIsSplitsDoNotSum() throws Exception {
    JsonNode d = create(monthly(-300));
    String uid = d.get("uid").asText();
    ObjectNode two = inputOf(d, false);
    two.putArray("lines").add(lineNode(-100, null, null)).add(lineNode(-200, null, null));
    JsonNode d2 = put(at(uid, version(d)), two, 200);
    String before = snapshot();

    assertError(
        put(exAt(uid, "2025-02-15", version(d2)), changeBody(null, -500L), 400),
        "SPLITS_DO_NOT_SUM",
        "amountCents");

    assertEquals(before, snapshot());
    JsonNode moved = put(exAt(uid, "2025-02-15", version(d2)), changeBody("2025-02-17", null), 200);
    assertEquals(1, moved.get("exceptions").size());
  }

  @Test
  void anAmountChangeOnALoanPaymentIsAllowedBecauseThePrincipalTakesTheDifference()
      throws Exception {
    // A loan payment: the principal line transfers to a loan account that has a loan row.
    String loanAccount = account("CANARY_LOAN", "loan");
    loan(loanAccount, "manual", null, 0);
    String s = schedule(chq, -10_000, "monthly", 1, "2025-01-15", "2025-02-15");
    setSchedule(s, "amount_method", "loan");
    line(s, 0, -8_000, null, loanAccount, "principal", null);
    line(s, 1, -2_000, null, null, "interest", null);
    JsonNode d = detail(s);

    JsonNode u = put(exAt(s, "2025-02-15", version(d)), changeBody(null, -10_500L), 200);

    assertEquals(-10_500, u.get("exceptions").get(0).get("amountCents").asLong());
    JsonNode b = billOf(s, "2025-02-28", "2025-02-15");
    assertEquals(-10_500, b.get("amountCents").asLong());
    assertTrue(b.get("linesMatch").asBoolean());
  }

  @Test
  void exceptionRoutesOnAnEndedScheduleAreScheduleEnded() throws Exception {
    JsonNode d = bill();
    String uid = d.get("uid").asText();
    JsonNode withEx = put(exAt(uid, "2025-02-15", version(d)), skipBody(), 200);
    JsonNode e = post(endAt(uid, version(withEx)), null, 200);

    assertError(put(exAt(uid, "2025-03-15", version(e)), skipBody(), 409), "SCHEDULE_ENDED", null);
    assertError(delete(exAt(uid, "2025-02-15", version(e)), 409), "SCHEDULE_ENDED", null);
  }

  @Test
  void exceptionRoutesOnAnUnknownScheduleAre404NotFound() throws Exception {
    create(monthly(-100)); // the route exists; only this uid is unknown
    assertError(put(exAt(Uid.next(), "2025-02-15", 1), skipBody(), 404), "NOT_FOUND", null);
    assertError(delete(exAt(Uid.next(), "2025-02-15", 1), 404), "NOT_FOUND", null);
  }

  // ---- change events ---------------------------------------------------------------------------

  @Test
  void createSendsACreatedEventCarryingOnlyTheUid() throws Exception {
    connect();

    JsonNode d = create(monthly(-100).put("memo", "CANARY_MEMO"));

    awaitChange(1, d.get("uid").asText(), "created");
    JsonNode c = changes().get(0);
    assertEquals(List.of("action", "entity", "type", "uid"), sortedNames(c));
  }

  private static List<String> sortedNames(JsonNode n) {
    List<String> names = new ArrayList<>();
    n.fieldNames().forEachRemaining(names::add);
    names.sort(null);
    return names;
  }

  @Test
  void updateEndAndDeleteSendUpdatedUpdatedAndDeletedEvents() throws Exception {
    JsonNode d = create(monthly(-100));
    String uid = d.get("uid").asText();
    connect();

    JsonNode u = put(at(uid, version(d)), inputOf(d, false).put("memo", "CANARY_MEMO"), 200);
    awaitChange(1, uid, "updated");
    JsonNode e = post(endAt(uid, version(u)), null, 200);
    awaitChange(2, uid, "updated");
    delete(at(uid, version(e)), 204);
    awaitChange(3, uid, "deleted");
  }

  @Test
  void exceptionPutAndUndoSendUpdatedEvents() throws Exception {
    JsonNode d = bill();
    String uid = d.get("uid").asText();
    connect();

    JsonNode u = put(exAt(uid, "2025-02-15", version(d)), skipBody(), 200);
    awaitChange(1, uid, "updated");
    delete(exAt(uid, "2025-02-15", version(u)), 200);
    awaitChange(2, uid, "updated");
  }

  @Test
  void enteringAndSkippingABillSendUpdatedEvents() throws Exception {
    JsonNode d = create(input(chq, -100, "daily", "2025-01-05"));
    String uid = d.get("uid").asText();
    connect();

    skip(uid, "2025-01-05", 200);
    awaitChange(1, uid, "updated");
    enter(uid, "2025-01-06", null, 201);
    awaitChange(2, uid, "updated");
  }

  @Test
  void aRefusedRequestSendsNoEvent() throws Exception {
    JsonNode d = create(monthly(-100));
    String uid = d.get("uid").asText();
    connect();

    post(SCHEDULES, monthly(-100).put("frequency", "x").toString(), 400);
    put(at(uid, version(d) + 1000), inputOf(d, false), 409);
    post(endAt(Uid.next(), 1), null, 404);
    delete(exAt(uid, "2025-02-15", version(d)), 404);
    // A real write after the refusals: its event must be the first and only one.
    put(at(uid, version(d)), inputOf(d, false).put("memo", "CANARY_MEMO"), 200);

    awaitChange(1, uid, "updated");
    assertEquals(1, changes().size(), "only the successful write sent an event");
  }

  @Test
  void aPutThatChangesNothingSendsNoEvent() throws Exception {
    JsonNode d = create(monthly(-100));
    String uid = d.get("uid").asText();
    connect();

    put(at(uid, version(d)), inputOf(d, false), 200);
    put(at(uid, version(d)), inputOf(d, true), 200);
    // A real write after the no-ops: its event must be the first and only one.
    put(at(uid, version(d)), inputOf(d, false).put("memo", "CANARY_MEMO"), 200);

    awaitChange(1, uid, "updated");
    assertEquals(1, changes().size(), "no event for a PUT that changed nothing");
  }

  // ---- privacy ---------------------------------------------------------------------------------

  @Test
  void noCanaryAppearsInLogsOrErrorBodiesAcrossTheWholeLifecycle() throws Exception {
    String p = payee(CANARIES[0]);
    String top = category(CANARIES[3], null, 0);
    JsonNode d =
        create(
            monthly(-300)
                .put("payeeUid", p)
                .put("memo", CANARIES[1])
                .put("number", CANARIES[2])
                .put("endOn", "2026-12-31"));
    String uid = d.get("uid").asText();
    ObjectNode in = inputOf(d, false).put("memo", CANARIES[10]);
    in.putArray("lines")
        .add(lineNode(-100, top, null).put("memo", CANARIES[10]))
        .add(lineNode(-200, null, sav).put("memo", CANARIES[1]));
    JsonNode u = put(at(uid, version(d)), in, 200);

    // Refusals whose request carries canary text must not echo it.
    post(SCHEDULES, monthly(-100).put("memo", CANARIES[1]).put(CANARIES[8], 1).toString(), 400);
    post(SCHEDULES, monthly(-100).put("startOn", CANARIES[9]).toString(), 400);
    put(
        at(uid, version(u)),
        inputOf(u, false).put("memo", CANARIES[1]).put("frequency", CANARIES[4]),
        400);
    put(at(uid, version(u) + 1), inputOf(u, false).put("memo", CANARIES[1]), 409);
    JsonNode ex = put(exAt(uid, "2025-02-15", version(u)), skipBody(), 200);
    put(exAt(uid, "2025-02-16", version(ex)), skipBody().put("memo", CANARIES[1]), 400);
    delete(exAt(uid, "2025-02-15", version(ex)), 200);
    JsonNode cur = detail(uid);
    JsonNode e = post(endAt(uid, version(cur)), null, 200);
    post(endAt(uid, version(e)), null, 409);
    delete(at(uid, version(e)), 204);
    assertLogHasNoCanary();
  }

  // ---- currency (D21) --------------------------------------------------------------------------

  @Test
  void aBillMadeInACurrencyItsAccountIsNoLongerInIsRefused() throws Exception {
    account("CANARY_USD", "bank", "USD");
    String empty = account("CANARY_OTHER", "bank");
    String uid = create(monthly(-100)).get("uid").asText();
    ObjectNode moved = inputOf(detail(uid), false).put("accountUid", empty);
    exec("update account set currency_code = 'USD' where uid = ?", empty);

    refuseCreate(
        input(empty, -100, "monthly", "2025-01-15"),
        409,
        "ACCOUNT_CURRENCY_CHANGED",
        "currencyCode");
    refuseUpdate(uid, moved, 409, "ACCOUNT_CURRENCY_CHANGED", "currencyCode");

    put(at(uid, version(detail(uid))), moved.put("currencyCode", "USD"), 200);
  }

  @Test
  void aBillNamesItsCurrencyExactlyWhenItHasAnAccount() throws Exception {
    ObjectNode none = monthly(-100);
    none.remove("currencyCode");
    refuseCreate(none, 400, "BAD_REQUEST", "currencyCode");
    refuseCreate(
        input(null, -100, "monthly", "2025-01-15").put("currencyCode", "AUD"),
        400,
        "BAD_REQUEST",
        "currencyCode");
  }

  @Test
  void anAccountsCurrencyIsFixedWhileABillRefersToIt() throws Exception {
    account("CANARY_USD", "bank", "USD");
    String from = account("CANARY_OTHER", "bank");
    String to = account("CANARY_WALLET", "bank");
    ObjectNode in = input(from, -100, "monthly", "2025-01-15");
    in.putArray("lines").add(lineNode(-100, null, to));
    JsonNode bill = create(in);

    for (String uid : List.of(from, to)) {
      JsonNode a = get("/api/accounts/" + uid, 200);
      assertTrue(a.get("currencyLocked").asBoolean());
      assertError(
          put(accountAt(a), accountBody(a, "USD"), 400), "ACCOUNT_CURRENCY_LOCKED", "currencyCode");
      // The rest of the account can still be edited.
      put(accountAt(a), accountBody(a, "AUD"), 200);
    }

    delete(at(bill.get("uid").asText(), version(detail(bill.get("uid").asText()))), 204);
    for (String uid : List.of(from, to)) {
      JsonNode a = get("/api/accounts/" + uid, 200);
      assertFalse(a.get("currencyLocked").asBoolean());
      put(accountAt(a), accountBody(a, "USD"), 200);
    }
  }

  private static String accountAt(JsonNode account) {
    return "/api/accounts/" + account.get("uid").asText() + "?version=" + version(account);
  }

  private ObjectNode accountBody(JsonNode account, String currency) {
    ObjectNode n = json.createObjectNode().put("currencyCode", currency);
    for (String f :
        List.of("name", "kind", "openedOn", "favourite", "includeInForecast", "sortOrder")) {
      n.set(f, account.get(f));
    }
    return n;
  }
}
