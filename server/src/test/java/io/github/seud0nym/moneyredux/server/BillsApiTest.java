package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.seud0nym.moneyredux.server.book.Uid;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The bills endpoints: GET /api/bills, POST /api/bills/{scheduleUid}/enter and .../skip, over a
 * seeded book with a fixed clock (today 2025-01-10). Synthetic data, canary strings.
 */
class BillsApiTest extends ScheduleApiTestBase {

  private static final String BILLS = "/api/bills";

  private static String enterPath(String scheduleUid) {
    return BILLS + "/" + scheduleUid + "/enter";
  }

  private static String skipPath(String scheduleUid) {
    return BILLS + "/" + scheduleUid + "/skip";
  }

  private JsonNode bills(String query) throws Exception {
    return get(BILLS + query, 200).get("bills");
  }

  private List<String> dueDates(String query) throws Exception {
    return texts(bills(query), "dueOn");
  }

  private void assertError(JsonNode e, String code) {
    assertEquals(code, e.get("code").asText());
    assertNotNull(e.get("params"));
  }

  private void assertCheckViewsEmpty() throws Exception {
    assertEquals(0, count("v_chk_split_totals"), "v_chk_split_totals");
    assertEquals(0, count("v_chk_transfers"), "v_chk_transfers");
  }

  private long doneCount(String scheduleUid) throws Exception {
    return queryLong("select occurrences_done from schedule where uid = ?", scheduleUid);
  }

  private String nextDue(String scheduleUid) throws Exception {
    return queryString("select next_due_on from schedule where uid = ?", scheduleUid);
  }

  private long isActive(String scheduleUid) throws Exception {
    return queryLong("select is_active from schedule where uid = ?", scheduleUid);
  }

  // ---- 1. list without until -------------------------------------------------------------------

  @Test
  void emptyBookGivesAnEmptyList() throws Exception {
    assertEquals(0, bills("").size());
  }

  @Test
  void withoutUntilEachScheduleShowsItsFirstOccurrenceOrderedByDueOn() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String later = schedule(a, -300, "monthly", 1, "2025-02-01", "2025-02-01");
    String middle = schedule(a, -200, "weekly", 1, "2025-01-15", "2025-01-15");
    String overdue = schedule(a, -100, "daily", 1, "2025-01-05", "2025-01-05");

    JsonNode list = bills("");

    assertEquals(3, list.size());
    assertEquals(List.of(overdue, middle, later), texts(list, "scheduleUid"));
    assertEquals(List.of("2025-01-05", "2025-01-15", "2025-02-01"), texts(list, "dueOn"));
    assertEquals(List.of("2025-01-05", "2025-01-15", "2025-02-01"), texts(list, "occurrenceOn"));
    assertTrue(list.get(0).get("overdue").asBoolean());
    assertFalse(list.get(1).get("overdue").asBoolean());
    assertFalse(list.get(2).get("overdue").asBoolean());
    assertEquals(-100, list.get(0).get("amountCents").asLong());
  }

  @Test
  void aBillDueTodayIsNotOverdueAndOneDueYesterdayIs() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    schedule(a, -100, "monthly", 1, "2025-01-09", "2025-01-09");
    schedule(a, -100, "monthly", 1, "2025-01-10", "2025-01-10");

    JsonNode list = bills("");

    assertEquals("2025-01-09", list.get(0).get("dueOn").asText());
    assertTrue(list.get(0).get("overdue").asBoolean());
    assertEquals("2025-01-10", list.get(1).get("dueOn").asText());
    assertFalse(list.get(1).get("overdue").asBoolean());
  }

  @Test
  void inactiveSchedulesAndSchedulesWithNoNextDueDateAreLeftOut() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String shown = schedule(a, -100, "monthly", 1, "2025-01-15", "2025-01-15");
    String inactive = schedule(a, -100, "monthly", 1, "2025-01-16", "2025-01-16");
    setSchedule(inactive, "is_active", 0);
    String noNext = schedule(a, -100, "monthly", 1, "2025-01-17", null);

    assertEquals(List.of(shown), texts(bills(""), "scheduleUid"));
    assertEquals(
        List.of(shown),
        List.copyOf(
            new java.util.LinkedHashSet<>(texts(bills("?until=2025-12-31"), "scheduleUid"))));
    assertNotNull(noNext);
  }

  @Test
  void aBillCarriesItsAccountPayeeMemoNumberMethodAndFrequency() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String p = payee("CANARY_PAYEE");
    String s = schedule(a, -12_345, "monthly", 3, "2025-01-05", "2025-01-05");
    setSchedule(s, "payee_id", id("payee", p));
    setSchedule(s, "memo", "CANARY_MEMO");
    setSchedule(s, "number", "CANARY_NUMBER_1");
    setSchedule(s, "auto_enter", 1);

    JsonNode b = bills("").get(0);

    assertEquals(s, b.get("scheduleUid").asText());
    assertEquals(a, b.get("accountUid").asText());
    assertEquals("CANARY_CHEQUE", b.get("accountName").asText());
    assertEquals("AUD", b.get("currency").asText());
    assertEquals(p, b.get("payeeUid").asText());
    assertEquals("CANARY_PAYEE", b.get("payeeName").asText());
    assertEquals("CANARY_MEMO", b.get("memo").asText());
    assertEquals("CANARY_NUMBER_1", b.get("number").asText());
    assertEquals(-12_345, b.get("amountCents").asLong());
    assertEquals("fixed", b.get("amountMethod").asText());
    assertEquals("monthly", b.get("frequency").asText());
    assertEquals(3, b.get("intervalCount").asInt());
    assertTrue(b.get("autoEnter").asBoolean());
  }

  @Test
  void aBareBillIsInTheBaseCurrencyWithOneUncategorisedLine() throws Exception {
    exec(
        "insert or ignore into currency(code, minor_units, is_historic, is_enabled)"
            + " values ('AUD', 2, 0, 1)");
    exec(
        "insert into book(id, uid, name, base_currency_code) values (1, ?, 'Synthetic', 'AUD')",
        Uid.next());
    schedule(null, -777, "monthly", 1, "2025-01-15", "2025-01-15");

    JsonNode b = bills("").get(0);

    assertTrue(isNull(b, "accountUid"));
    assertTrue(isNull(b, "accountName"));
    assertEquals("AUD", b.get("currency").asText());
    assertTrue(isNull(b, "payeeUid"));
    assertTrue(isNull(b, "payeeName"));
    assertTrue(isNull(b, "memo"));
    assertTrue(isNull(b, "number"));
    assertFalse(b.get("autoEnter").asBoolean());
    assertTrue(b.get("linesMatch").asBoolean());
    assertEquals(1, b.get("lines").size());
    JsonNode l = b.get("lines").get(0);
    assertEquals(0, l.get("lineNo").asInt());
    assertEquals(-777, l.get("amountCents").asLong());
    assertTrue(isNull(l, "categoryUid"));
    assertEquals(0, l.get("categoryPath").size());
    assertTrue(isNull(l, "transferAccountUid"));
    assertTrue(isNull(l, "transferAccountName"));
    assertTrue(isNull(l, "loanPart"));
    assertTrue(isNull(l, "memo"));
  }

  @Test
  void linesComeInLineOrderWithCategoryPathAndTransferAccount() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String sav = account("CANARY_SAVINGS", "bank");
    String top = category("CANARY_BILLS", null, 0);
    String power = category("CANARY_POWER", top, 1);
    String s = schedule(a, -12_345, "monthly", 1, "2025-01-15", "2025-01-15");
    // Inserted out of order on purpose.
    line(s, 2, -2_345, null, sav, null, null);
    line(s, 0, -9_000, power, null, null, "CANARY_LINE");
    line(s, 1, -1_000, top, null, null, null);

    JsonNode b = bills("").get(0);
    JsonNode lines = b.get("lines");

    assertTrue(b.get("linesMatch").asBoolean());
    assertEquals(3, lines.size());
    assertEquals(List.of("0", "1", "2"), texts(lines, "lineNo"));
    assertEquals(-9_000, lines.get(0).get("amountCents").asLong());
    assertEquals(power, lines.get(0).get("categoryUid").asText());
    assertEquals(List.of("CANARY_BILLS", "CANARY_POWER"), pathOf(lines.get(0)));
    assertEquals("CANARY_LINE", lines.get(0).get("memo").asText());
    assertEquals(List.of("CANARY_BILLS"), pathOf(lines.get(1)));
    assertEquals(-1_000, lines.get(1).get("amountCents").asLong());
    assertEquals(-2_345, lines.get(2).get("amountCents").asLong());
    assertTrue(isNull(lines.get(2), "categoryUid"));
    assertEquals(sav, lines.get(2).get("transferAccountUid").asText());
    assertEquals("CANARY_SAVINGS", lines.get(2).get("transferAccountName").asText());
  }

  private static List<String> pathOf(JsonNode line) {
    java.util.ArrayList<String> out = new java.util.ArrayList<>();
    for (JsonNode n : line.get("categoryPath")) {
      out.add(n.asText());
    }
    return out;
  }

  @Test
  void linesMatchIsFalseWhenTheLinesDoNotSumToTheAmount() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = schedule(a, -1_000, "monthly", 1, "2025-01-15", "2025-01-15");
    line(s, 0, -600, null, null, null, null);
    line(s, 1, -300, null, null, null, null);

    JsonNode b = bills("").get(0);

    assertFalse(b.get("linesMatch").asBoolean());
    assertEquals(-1_000, b.get("amountCents").asLong());
  }

  // ---- 2. list with until ----------------------------------------------------------------------

  @Test
  void untilGivesEveryDailyOccurrenceUpToAndIncludingTheUntilDate() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    schedule(a, -100, "daily", 1, "2025-01-10", "2025-01-10");

    assertEquals(
        List.of("2025-01-10", "2025-01-11", "2025-01-12", "2025-01-13"),
        dueDates("?until=2025-01-13"));
    assertEquals(List.of("2025-01-10"), dueDates("?until=2025-01-10"));
  }

  @Test
  void untilBeforeEveryDueDateGivesAnEmptyList() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    schedule(a, -100, "monthly", 1, "2025-01-15", "2025-01-15");

    assertEquals(0, bills("?until=2025-01-14").size());
    assertEquals(0, bills("?until=2025-01-01").size());
  }

  @Test
  void untilListsOverdueOccurrencesWithTheOverdueFlag() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    schedule(a, -100, "daily", 1, "2025-01-08", "2025-01-08");

    JsonNode list = bills("?until=2025-01-11");

    assertEquals(
        List.of("2025-01-08", "2025-01-09", "2025-01-10", "2025-01-11"), texts(list, "dueOn"));
    assertTrue(list.get(0).get("overdue").asBoolean());
    assertTrue(list.get(1).get("overdue").asBoolean());
    assertFalse(list.get(2).get("overdue").asBoolean());
    assertFalse(list.get(3).get("overdue").asBoolean());
  }

  @Test
  void untilListsWeeklyAndFortnightlyOccurrences() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String weekly = schedule(a, -100, "weekly", 1, "2025-01-10", "2025-01-10");
    String fortnightly = schedule(a, -200, "weekly", 2, "2025-01-11", "2025-01-11");

    JsonNode list = bills("?until=2025-02-07");

    List<String> weeklyDates = new java.util.ArrayList<>();
    List<String> fortnightlyDates = new java.util.ArrayList<>();
    for (JsonNode b : list) {
      (b.get("scheduleUid").asText().equals(weekly) ? weeklyDates : fortnightlyDates)
          .add(b.get("dueOn").asText());
    }
    assertEquals(
        List.of("2025-01-10", "2025-01-17", "2025-01-24", "2025-01-31", "2025-02-07"), weeklyDates);
    // 2025-02-08 is a day after until.
    assertEquals(List.of("2025-01-11", "2025-01-25"), fortnightlyDates);
    List<String> inclusive = new java.util.ArrayList<>();
    for (JsonNode b : bills("?until=2025-02-08")) {
      if (b.get("scheduleUid").asText().equals(fortnightly)) {
        inclusive.add(b.get("dueOn").asText());
      }
    }
    assertEquals(List.of("2025-01-11", "2025-01-25", "2025-02-08"), inclusive);
  }

  @Test
  void untilListsSemiMonthlyOccurrencesOnTheFirstAndSixteenth() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    schedule(a, -100, "semi_monthly", 1, "2025-01-01", "2025-01-16");

    assertEquals(List.of("2025-01-16", "2025-02-01", "2025-02-16"), dueDates("?until=2025-02-20"));
  }

  @Test
  void untilListsSemiMonthlyFifteenthAndLastDayAcrossFebruary() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = schedule(a, -100, "semi_monthly", 1, "2025-01-15", "2025-01-15");
    setSchedule(s, "month_day", 15);
    setSchedule(s, "month_day_2", -1);

    assertEquals(
        List.of("2025-01-15", "2025-01-31", "2025-02-15", "2025-02-28", "2025-03-15"),
        dueDates("?until=2025-03-15"));
  }

  @Test
  void untilListsMonthlyOccurrencesAnchoredOnThe31stWithoutDrift() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    schedule(a, -100, "monthly", 1, "2025-01-31", "2025-01-31");

    assertEquals(
        List.of("2025-01-31", "2025-02-28", "2025-03-31", "2025-04-30"),
        dueDates("?until=2025-04-30"));
  }

  @Test
  void untilListsEveryThreeMonthsOccurrences() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    schedule(a, -100, "monthly", 3, "2025-01-15", "2025-01-15");

    assertEquals(
        List.of("2025-01-15", "2025-04-15", "2025-07-15", "2025-10-15", "2026-01-15"),
        dueDates("?until=2026-01-15"));
    assertEquals(List.of("2025-01-15", "2025-04-15"), dueDates("?until=2025-07-14"));
  }

  @Test
  void untilListsYearlyAndEveryTwoYearsOccurrences() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    schedule(a, -100, "yearly", 2, "2025-03-15", "2025-03-15");

    assertEquals(List.of("2025-03-15", "2027-03-15", "2029-03-15"), dueDates("?until=2030-01-01"));
  }

  @Test
  void aOnceScheduleHasExactlyOneOccurrenceWhateverTheUntil() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    schedule(a, -100, "once", 1, "2025-02-01", "2025-02-01");

    assertEquals(List.of("2025-02-01"), dueDates("?until=2030-01-01"));
  }

  @Test
  void endOnStopsTheOccurrencesAndIsInclusive() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = schedule(a, -100, "daily", 1, "2025-01-10", "2025-01-10");
    setSchedule(s, "end_on", "2025-01-12");

    assertEquals(List.of("2025-01-10", "2025-01-11", "2025-01-12"), dueDates("?until=2025-01-31"));
  }

  @Test
  void maxOccurrencesLessOccurrencesDoneStopsTheOccurrences() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = schedule(a, -100, "daily", 1, "2025-01-01", "2025-01-10");
    setSchedule(s, "max_occurrences", 5);
    setSchedule(s, "occurrences_done", 3);

    assertEquals(List.of("2025-01-10", "2025-01-11"), dueDates("?until=2025-01-31"));
  }

  @Test
  void aSkipExceptionDropsThatOccurrence() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = schedule(a, -100, "daily", 1, "2025-01-10", "2025-01-10");
    skipException(s, "2025-01-11");

    assertEquals(List.of("2025-01-10", "2025-01-12", "2025-01-13"), dueDates("?until=2025-01-13"));
  }

  @Test
  void aSkipExceptionOnTheNextDueDateMakesTheNextOneTheFirstBill() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = schedule(a, -100, "daily", 1, "2025-01-10", "2025-01-10");
    skipException(s, "2025-01-10");

    JsonNode list = bills("");

    assertEquals(1, list.size());
    assertEquals("2025-01-11", list.get(0).get("dueOn").asText());
    assertEquals("2025-01-11", list.get(0).get("occurrenceOn").asText());
  }

  @Test
  void aChangeExceptionMovesTheDueDateAndChangesTheAmountKeepingTheRuleDate() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = schedule(a, -100, "weekly", 1, "2025-01-10", "2025-01-10");
    changeException(s, "2025-01-17", "2025-01-20", -999L);

    JsonNode list = bills("?until=2025-01-31");

    assertEquals(
        List.of("2025-01-10", "2025-01-20", "2025-01-24", "2025-01-31"), texts(list, "dueOn"));
    JsonNode moved = list.get(1);
    assertEquals("2025-01-17", moved.get("occurrenceOn").asText());
    assertEquals(-999, moved.get("amountCents").asLong());
    assertEquals(1, moved.get("lines").size());
    assertEquals(-999, moved.get("lines").get(0).get("amountCents").asLong());
    assertEquals(-100, list.get(0).get("amountCents").asLong());
    assertEquals(-100, list.get(2).get("amountCents").asLong());
    // The filter is on the due date, not the rule date.
    assertEquals(List.of("2025-01-10"), dueDates("?until=2025-01-19"));
  }

  @Test
  void aChangeExceptionWithOnlyAnAmountKeepsTheRuleDate() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = schedule(a, -100, "weekly", 1, "2025-01-10", "2025-01-10");
    changeException(s, "2025-01-17", null, -555L);

    JsonNode second = bills("?until=2025-01-17").get(1);

    assertEquals("2025-01-17", second.get("dueOn").asText());
    assertEquals(-555, second.get("amountCents").asLong());
  }

  @Test
  void aChangeExceptionWithOnlyADateKeepsTheScheduleAmount() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = schedule(a, -100, "weekly", 1, "2025-01-10", "2025-01-10");
    changeException(s, "2025-01-17", "2025-01-18", null);

    JsonNode second = bills("?until=2025-01-18").get(1);

    assertEquals("2025-01-18", second.get("dueOn").asText());
    assertEquals(-100, second.get("amountCents").asLong());
  }

  @Test
  void occurrencesOfSeveralSchedulesAreOrderedByDueOn() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String weekly = schedule(a, -100, "weekly", 1, "2025-01-10", "2025-01-10");
    String monthly = schedule(a, -200, "monthly", 1, "2025-01-12", "2025-01-12");

    JsonNode list = bills("?until=2025-01-20");

    assertEquals(List.of("2025-01-10", "2025-01-12", "2025-01-17"), texts(list, "dueOn"));
    assertEquals(List.of(weekly, monthly, weekly), texts(list, "scheduleUid"));
  }

  // ---- 3. until validation ---------------------------------------------------------------------

  @Test
  void aBadUntilIsABadRequestNamingTheField() throws Exception {
    for (String bad :
        new String[] {"2025-13-01", "2025-02-30", "tomorrow", "20250115", "2035-01-19"}) {
      JsonNode e = get(BILLS + "?until=" + bad, 400);
      assertEquals("BAD_REQUEST", e.get("code").asText(), bad);
      assertEquals("until", e.get("params").get("field").asText(), bad);
    }
  }

  @Test
  void untilExactly3660DaysAfterTodayIsAccepted() throws Exception {
    // 2025-01-10 + 3660 days (two leap days in between) is 2035-01-18.
    JsonNode ok = get(BILLS + "?until=2035-01-18", 200);
    assertEquals(0, ok.get("bills").size());
  }

  // ---- 4. enter --------------------------------------------------------------------------------

  /** A monthly bill on the cheque account: two category lines, payee, memo and number. */
  private String richBill(String a) throws Exception {
    String p = payee("CANARY_PAYEE");
    String top = category("CANARY_BILLS", null, 0);
    String power = category("CANARY_POWER", top, 1);
    String s = schedule(a, -12_345, "monthly", 1, "2025-01-05", "2025-01-05");
    setSchedule(s, "payee_id", id("payee", p));
    setSchedule(s, "memo", "CANARY_MEMO");
    setSchedule(s, "number", "CANARY_NUMBER_1");
    line(s, 0, -10_000, power, null, null, "CANARY_LINE");
    line(s, 1, -2_345, top, null, null, null);
    return s;
  }

  @Test
  void enterCreatesTheTransactionWithItsSplitsAndAdvancesTheSchedule() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = richBill(a);

    JsonNode r = enter(s, "2025-01-05", null, 201);

    assertEquals(s, r.get("scheduleUid").asText());
    assertEquals("2025-02-05", r.get("nextDueOn").asText());
    assertTrue(r.get("active").asBoolean());
    String txnUid = r.get("txnUid").asText();
    assertEquals(1, count("txn"));
    assertEquals("2025-01-05", queryString("select posted_on from txn where uid = ?", txnUid));
    assertEquals("standard", queryString("select kind from txn where uid = ?", txnUid));
    assertEquals("uncleared", queryString("select cleared_state from txn where uid = ?", txnUid));
    assertEquals("CANARY_NUMBER_1", queryString("select number from txn where uid = ?", txnUid));
    assertEquals("CANARY_MEMO", queryString("select memo from txn where uid = ?", txnUid));
    assertEquals(-12_345, queryLong("select amount_cents from txn where uid = ?", txnUid));
    assertEquals(id("account", a), queryLong("select account_id from txn where uid = ?", txnUid));
    assertEquals(
        queryLong("select id from payee where name = 'CANARY_PAYEE'"),
        queryLong("select payee_id from txn where uid = ?", txnUid));
    assertEquals(id("schedule", s), queryLong("select schedule_id from txn where uid = ?", txnUid));
    assertEquals(
        "2025-01-05", queryString("select schedule_occurrence_on from txn where uid = ?", txnUid));

    long txnId = id("txn", txnUid);
    assertEquals(2, queryLong("select count(*) from txn_split where txn_id = ?", txnId));
    assertEquals(
        -10_000,
        queryLong("select amount_cents from txn_split where txn_id = ? and line_no = 0", txnId));
    assertEquals(
        "CANARY_POWER",
        queryString(
            "select c.name from txn_split s join category c on c.id = s.category_id"
                + " where s.txn_id = ? and s.line_no = 0",
            txnId));
    assertEquals(
        "CANARY_LINE",
        queryString("select memo from txn_split where txn_id = ? and line_no = 0", txnId));
    assertEquals(
        -2_345,
        queryLong("select amount_cents from txn_split where txn_id = ? and line_no = 1", txnId));
    assertEquals(
        "CANARY_BILLS",
        queryString(
            "select c.name from txn_split s join category c on c.id = s.category_id"
                + " where s.txn_id = ? and s.line_no = 1",
            txnId));

    assertEquals("2025-02-05", nextDue(s));
    assertEquals(1, doneCount(s));
    assertEquals(1, isActive(s));
    assertCheckViewsEmpty();
  }

  @Test
  void afterEnterTheBillListShowsTheNextOccurrence() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = richBill(a);

    enter(s, "2025-01-05", null, 201);
    JsonNode list = bills("");

    assertEquals(1, list.size());
    assertEquals("2025-02-05", list.get(0).get("dueOn").asText());
    // Entering the same occurrence again is no longer the next occurrence.
    assertError(enter(s, "2025-01-05", null, 409), "BILL_NOT_DUE");
    assertEquals(1, count("txn"));
  }

  @Test
  void enterOnAScheduleWithNoLinesWritesOneUncategorisedSplit() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = schedule(a, -4_200, "monthly", 1, "2025-01-05", "2025-01-05");

    JsonNode r = enter(s, "2025-01-05", null, 201);

    long txnId = id("txn", r.get("txnUid").asText());
    assertEquals(1, queryLong("select count(*) from txn_split where txn_id = ?", txnId));
    assertEquals(-4_200, queryLong("select amount_cents from txn_split where txn_id = ?", txnId));
    assertEquals(0, queryLong("select line_no from txn_split where txn_id = ?", txnId));
    assertNull(queryString("select category_id from txn_split where txn_id = ?", txnId));
    assertCheckViewsEmpty();
  }

  @Test
  void enterOfATransferLineCreatesThePairedTransactionLinkedBothWays() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String sav = account("CANARY_SAVINGS", "bank");
    String p = payee("CANARY_PAYEE");
    String top = category("CANARY_BILLS", null, 0);
    String s = schedule(a, -6_000, "monthly", 1, "2025-01-05", "2025-01-05");
    setSchedule(s, "payee_id", id("payee", p));
    line(s, 0, -1_000, top, null, null, null);
    line(s, 1, -5_000, null, sav, null, null);

    JsonNode r = enter(s, "2025-01-05", null, 201);

    long mainTxn = id("txn", r.get("txnUid").asText());
    assertEquals(2, count("txn"));
    long otherTxn =
        queryLong(
            "select id from txn where account_id = ? and schedule_id is not null",
            id("account", sav));
    assertEquals(5_000, queryLong("select amount_cents from txn where id = ?", otherTxn));
    assertEquals("2025-01-05", queryString("select posted_on from txn where id = ?", otherTxn));
    assertEquals(
        id("schedule", s), queryLong("select schedule_id from txn where id = ?", otherTxn));
    assertEquals(
        "2025-01-05", queryString("select schedule_occurrence_on from txn where id = ?", otherTxn));
    assertEquals(id("payee", p), queryLong("select payee_id from txn where id = ?", otherTxn));
    assertEquals(1, queryLong("select count(*) from txn_split where txn_id = ?", otherTxn));
    assertEquals(5_000, queryLong("select amount_cents from txn_split where txn_id = ?", otherTxn));

    long mainSplit =
        queryLong("select id from txn_split where txn_id = ? and line_no = 1", mainTxn);
    long otherSplit = queryLong("select id from txn_split where txn_id = ?", otherTxn);
    assertEquals(
        otherSplit, queryLong("select transfer_split_id from txn_split where id = ?", mainSplit));
    assertEquals(
        mainSplit, queryLong("select transfer_split_id from txn_split where id = ?", otherSplit));
    assertNull(
        queryString(
            "select transfer_split_id from txn_split where txn_id = ? and line_no = 0", mainTxn));
    assertCheckViewsEmpty();
  }

  @Test
  void enterWithPostedOnUsesItAsTheDateButKeepsTheRuleDateAsTheOccurrence() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String sav = account("CANARY_SAVINGS", "bank");
    String s = schedule(a, -5_000, "monthly", 1, "2025-01-05", "2025-01-05");
    line(s, 0, -5_000, null, sav, null, null);

    JsonNode r = enter(s, "2025-01-05", "2025-01-09", 201);

    String txnUid = r.get("txnUid").asText();
    assertEquals("2025-01-09", queryString("select posted_on from txn where uid = ?", txnUid));
    assertEquals(
        "2025-01-05", queryString("select schedule_occurrence_on from txn where uid = ?", txnUid));
    assertEquals(
        "2025-01-09",
        queryString("select posted_on from txn where account_id = ?", id("account", sav)));
    assertEquals("2025-02-05", r.get("nextDueOn").asText());
  }

  @Test
  void enterOfAMovedOccurrencePostsOnTheMovedDateWithTheChangedAmount() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = schedule(a, -100, "weekly", 1, "2025-01-10", "2025-01-10");
    changeException(s, "2025-01-10", "2025-01-12", -777L);

    JsonNode r = enter(s, "2025-01-10", null, 201);

    String txnUid = r.get("txnUid").asText();
    assertEquals("2025-01-12", queryString("select posted_on from txn where uid = ?", txnUid));
    assertEquals(-777, queryLong("select amount_cents from txn where uid = ?", txnUid));
    assertEquals(
        "2025-01-10", queryString("select schedule_occurrence_on from txn where uid = ?", txnUid));
    assertEquals(
        -777, queryLong("select amount_cents from txn_split where txn_id = ?", id("txn", txnUid)));
    assertEquals("2025-01-17", r.get("nextDueOn").asText());
  }

  @Test
  void enterOfAOnceScheduleEndsIt() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = schedule(a, -100, "once", 1, "2025-01-05", "2025-01-05");

    JsonNode r = enter(s, "2025-01-05", null, 201);

    assertTrue(isNull(r, "nextDueOn"));
    assertFalse(r.get("active").asBoolean());
    assertNull(nextDue(s));
    assertEquals(0, isActive(s));
    assertEquals(1, doneCount(s));
    assertEquals(0, bills("?until=2030-01-01").size());
    assertError(enter(s, "2025-01-05", null, 409), "BILL_ENDED");
    assertEquals(1, count("txn"));
  }

  @Test
  void enterOfTheLastOccurrenceBeforeEndOnEndsTheSchedule() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = schedule(a, -100, "daily", 1, "2025-01-10", "2025-01-10");
    setSchedule(s, "end_on", "2025-01-11");

    JsonNode first = enter(s, "2025-01-10", null, 201);
    assertEquals("2025-01-11", first.get("nextDueOn").asText());
    assertTrue(first.get("active").asBoolean());

    JsonNode second = enter(s, "2025-01-11", null, 201);
    assertTrue(isNull(second, "nextDueOn"));
    assertFalse(second.get("active").asBoolean());
    assertEquals(0, isActive(s));
    assertNull(nextDue(s));
  }

  @Test
  void enterOfTheLastOccurrenceUnderMaxOccurrencesEndsTheSchedule() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = schedule(a, -100, "daily", 1, "2025-01-01", "2025-01-10");
    setSchedule(s, "max_occurrences", 2);
    setSchedule(s, "occurrences_done", 1);

    JsonNode r = enter(s, "2025-01-10", null, 201);

    assertTrue(isNull(r, "nextDueOn"));
    assertFalse(r.get("active").asBoolean());
    assertEquals(2, doneCount(s));
    assertEquals(0, isActive(s));
    assertNull(nextDue(s));
  }

  @Test
  void enterCountsAndStepsOverOccurrencesSkippedByExceptionBeforeAndAfter() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = schedule(a, -100, "daily", 1, "2025-01-10", "2025-01-10");
    skipException(s, "2025-01-10");
    skipException(s, "2025-01-12");
    skipException(s, "2025-01-13");

    // The first occurrence is 2025-01-11 (the 10th is skipped).
    assertEquals(List.of("2025-01-11"), texts(bills(""), "occurrenceOn"));
    JsonNode r = enter(s, "2025-01-11", null, 201);

    assertEquals("2025-01-14", r.get("nextDueOn").asText());
    assertEquals("2025-01-14", nextDue(s));
    // 10th skipped, 11th entered, 12th and 13th skipped.
    assertEquals(4, doneCount(s));
  }

  @Test
  void enterUsesTheChangedAmountOfTheOccurrence() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = schedule(a, -100, "weekly", 1, "2025-01-10", "2025-01-10");
    changeException(s, "2025-01-10", null, -333L);

    JsonNode r = enter(s, "2025-01-10", null, 201);

    assertEquals(
        -333, queryLong("select amount_cents from txn where uid = ?", r.get("txnUid").asText()));
  }

  // ---- 5. enter errors -------------------------------------------------------------------------

  @Test
  void enterOfAnOccurrenceThatIsNotTheNextIsRefusedAndWritesNothing() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String sav = account("CANARY_SAVINGS", "bank");
    String s = schedule(a, -100, "weekly", 1, "2025-01-10", "2025-01-10");
    line(s, 0, -100, null, sav, null, null);

    // The second occurrence, then a date the rule never gives.
    for (String on : new String[] {"2025-01-17", "2025-01-11"}) {
      assertError(enter(s, on, null, 409), "BILL_NOT_DUE");
    }

    assertEquals(0, count("txn"));
    assertEquals(0, count("txn_split"));
    assertEquals("2025-01-10", nextDue(s));
    assertEquals(0, doneCount(s));
    assertEquals(1, isActive(s));
  }

  @Test
  void enterOnAScheduleWithNoAccountIsRefusedAndWritesNothing() throws Exception {
    String s = schedule(null, -100, "monthly", 1, "2025-01-05", "2025-01-05");

    assertError(enter(s, "2025-01-05", null, 409), "BILL_NO_ACCOUNT");

    assertEquals(0, count("txn"));
    assertEquals("2025-01-05", nextDue(s));
    assertEquals(0, doneCount(s));
  }

  @Test
  void enterWhenTheLinesDoNotSumToTheAmountIsRefusedAndWritesNothing() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = schedule(a, -200, "monthly", 1, "2025-01-05", "2025-01-05");
    line(s, 0, -100, null, null, null, null);

    assertError(enter(s, "2025-01-05", null, 409), "BILL_SPLITS_MISMATCH");

    assertEquals(0, count("txn"));
    assertEquals(0, count("txn_split"));
    assertEquals("2025-01-05", nextDue(s));
    assertEquals(0, doneCount(s));
  }

  @Test
  void enterOfATransferToAnAccountInAnotherCurrencyIsRefusedAndWritesNothing() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String usd = account("CANARY_USD", "bank", "USD");
    String s = schedule(a, -500, "monthly", 1, "2025-01-05", "2025-01-05");
    line(s, 0, -500, null, usd, null, null);

    assertError(enter(s, "2025-01-05", null, 409), "BILL_TRANSFER_CURRENCY");

    assertEquals(0, count("txn"));
    assertEquals(0, count("txn_split"));
    assertEquals("2025-01-05", nextDue(s));
    assertEquals(0, doneCount(s));
  }

  @Test
  void enterRefusesATransferToTheSchedulesOwnAccount() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = schedule(a, -500, "monthly", 1, "2025-01-05", "2025-01-05");
    line(s, 0, -500, null, a, null, null);

    assertError(enter(s, "2025-01-05", null, 409), "TRANSFER_SAME_ACCOUNT");

    assertEquals(0, count("txn"));
    assertEquals(0, count("txn_split"));
    assertEquals("2025-01-05", nextDue(s));
    assertEquals(0, doneCount(s));
  }

  @Test
  void enterOnAnInactiveScheduleOrOneWithNoOccurrenceLeftIsBillEnded() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String inactive = schedule(a, -100, "monthly", 1, "2025-01-05", "2025-01-05");
    setSchedule(inactive, "is_active", 0);
    String pastEnd = schedule(a, -100, "monthly", 1, "2025-01-05", "2025-01-05");
    setSchedule(pastEnd, "end_on", "2025-01-01");

    assertError(enter(inactive, "2025-01-05", null, 409), "BILL_ENDED");
    assertError(enter(pastEnd, "2025-01-05", null, 409), "BILL_ENDED");

    assertEquals(0, count("txn"));
  }

  @Test
  void enterOnAnUnknownScheduleIsNotFound() throws Exception {
    assertError(
        post(
            enterPath(io.github.seud0nym.moneyredux.server.book.Uid.next()),
            billBody("2025-01-05", null, 1),
            404),
        "NOT_FOUND");
    assertError(enter("not-a-uid", "2025-01-05", null, 404), "NOT_FOUND");
  }

  @Test
  void enterWithABadBodyOrBadDatesIsABadRequestNamingTheField() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = schedule(a, -100, "monthly", 1, "2025-01-05", "2025-01-05");
    String[][] cases = {
      {null, "body"},
      {"", "body"},
      {"not json", "body"},
      {"[]", "body"},
      {"{}", "occurrenceOn"},
      {"{\"occurrenceOn\":\"2025-02-30\"}", "occurrenceOn"},
      {"{\"occurrenceOn\":\"yesterday\"}", "occurrenceOn"},
      {"{\"occurrenceOn\":\"2025-01-05\",\"postedOn\":\"2025-13-01\"}", "postedOn"},
      {"{\"occurrenceOn\":\"2025-01-05\",\"postedOn\":\"later\"}", "postedOn"},
      {"{\"occurrenceOn\":\"2025-01-05\",\"postedOn\":5}", "postedOn"},
      {"{\"occurrenceOn\":\"2025-01-05\",\"version\":1,\"CANARY_FIELD\":1}", "body"},
      {"{\"occurrenceOn\":\"2025-01-05\",\"occurrenceOn\":\"2025-01-05\",\"version\":1}", "body"},
      {"{\"occurrenceOn\":\"2025-01-05\",\"version\":1,\"version\":1}", "body"},
      {billBody("2025-01-05", null, 1) + " {}", "body"},
      {"{\"occurrenceOn\":\"2025-01-05\"}", "version"},
      {"{\"occurrenceOn\":\"2025-01-05\",\"version\":null}", "version"},
      {"{\"occurrenceOn\":\"2025-01-05\",\"version\":\"1\"}", "version"},
      {"{\"occurrenceOn\":\"2025-01-05\",\"version\":\"CANARY_MEMO\"}", "version"},
      {"{\"occurrenceOn\":\"2025-01-05\",\"version\":1.5}", "version"},
      {"{\"occurrenceOn\":\"2025-01-05\",\"version\":1.0}", "version"},
      {"{\"occurrenceOn\":\"2025-01-05\",\"version\":true}", "version"},
      // The dates are checked before the version.
      {"{\"occurrenceOn\":\"2025-02-30\",\"version\":\"1\"}", "occurrenceOn"},
      {"{\"occurrenceOn\":\"2025-01-05\",\"postedOn\":\"later\",\"version\":\"1\"}", "postedOn"}
    };
    for (String[] c : cases) {
      JsonNode e = post(enterPath(s), c[0], 400);
      assertEquals("BAD_REQUEST", e.get("code").asText(), String.valueOf(c[0]));
      assertEquals(
          "body".equals(c[1]) ? "body" : c[1],
          e.get("params").get("field").asText(),
          String.valueOf(c[0]));
    }
    assertEquals(0, count("txn"));
    assertEquals("2025-01-05", nextDue(s));
  }

  @Test
  void enterAndSkipAcceptOnlyAJsonBody() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = schedule(a, -100, "monthly", 1, "2025-01-05", "2025-01-05");
    for (String path : List.of(enterPath(s), skipPath(s))) {
      for (String type : new String[] {"text/plain", "application/x-www-form-urlencoded", null}) {
        HttpRequest.Builder b =
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path))
                .POST(
                    HttpRequest.BodyPublishers.ofString(
                        billBody("2025-01-05", null, billVersion(s))));
        if (type != null) {
          b.header("Content-Type", type);
        }
        HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(415, r.statusCode(), path + " " + type);
        assertEquals("UNSUPPORTED_MEDIA_TYPE", json.readTree(r.body()).get("code").asText());
        assertErrorBodyHasNoCanary(r);
      }
    }
    assertLogHasNoCanary();
    assertEquals(0, count("txn"));
    assertEquals("2025-01-05", nextDue(s));
  }

  @Test
  void enterAndSkipRefuseTrailingContentAndDuplicateProperties() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = schedule(a, -100, "monthly", 1, "2025-01-05", "2025-01-05");
    String ok = billBody("2025-01-05", null, billVersion(s));
    for (String path : List.of(enterPath(s), skipPath(s))) {
      for (String bad :
          new String[] {
            ok + " CANARY_TRAILING", ok + "{}", ok.replace("{", "{\"occurrenceOn\":\"2025-01-05\",")
          }) {
        JsonNode e = post(path, bad, 400);
        assertEquals("BAD_REQUEST", e.get("code").asText(), bad);
        assertEquals("body", e.get("params").get("field").asText(), bad);
      }
    }
    assertLogHasNoCanary();
    assertEquals(0, count("txn"));
    assertEquals("2025-01-05", nextDue(s));
  }

  // ---- 6. skip ---------------------------------------------------------------------------------

  @Test
  void skipAdvancesTheScheduleAndWritesNoTransaction() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = richBill(a);

    JsonNode r = skip(s, "2025-01-05", 200);

    assertEquals(s, r.get("scheduleUid").asText());
    assertTrue(isNull(r, "txnUid"));
    assertEquals("2025-02-05", r.get("nextDueOn").asText());
    assertTrue(r.get("active").asBoolean());
    assertEquals(0, count("txn"));
    assertEquals(0, count("txn_split"));
    assertEquals("2025-02-05", nextDue(s));
    assertEquals(1, doneCount(s));
    assertEquals("2025-02-05", bills("").get(0).get("dueOn").asText());
  }

  @Test
  void skipWorksOnAScheduleWithNoAccount() throws Exception {
    String s = schedule(null, -100, "weekly", 1, "2025-01-10", "2025-01-10");

    JsonNode r = skip(s, "2025-01-10", 200);

    assertEquals("2025-01-17", r.get("nextDueOn").asText());
    assertEquals("2025-01-17", nextDue(s));
    assertEquals(0, count("txn"));
  }

  @Test
  void skipWorksWhenTheLinesSumBeyondTheLongRange() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = schedule(a, -100, "monthly", 1, "2025-01-05", "2025-01-05");
    line(s, 0, Long.MAX_VALUE, null, null, null, null);
    line(s, 1, Long.MAX_VALUE, null, null, null, null);

    // Listed as not matching; entering is refused, not failed; skip moves the schedule on.
    assertFalse(bills("").get(0).get("linesMatch").asBoolean());
    assertError(enter(s, "2025-01-05", null, 409), "BILL_SPLITS_MISMATCH");
    JsonNode r = skip(s, "2025-01-05", 200);

    assertEquals("2025-02-05", r.get("nextDueOn").asText());
    assertEquals(0, count("txn"));
  }

  @Test
  void aOneLineAmountChangeToTheLargestLongIsTakenAsIs() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = schedule(a, -100, "monthly", 1, "2025-01-05", "2025-01-05");
    line(s, 0, -100, null, null, null, null);
    changeException(s, "2025-01-05", null, Long.MAX_VALUE);

    JsonNode b = bills("").get(0);

    assertEquals(Long.MAX_VALUE, b.get("amountCents").asLong());
    assertEquals(Long.MAX_VALUE, b.get("lines").get(0).get("amountCents").asLong());
    assertTrue(b.get("linesMatch").asBoolean());
  }

  @Test
  void aRangeTakesOccurrencesMovedIntoItAndLeavesThoseMovedOut() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = schedule(a, -100, "daily", 1, "2025-01-10", "2025-01-10");
    line(s, 0, -100, null, null, null, null);
    changeException(s, "2025-01-11", "2025-01-20", Long.MAX_VALUE);
    changeException(s, "2025-01-12", "2025-01-10", null);

    JsonNode list = bills("?until=2025-01-11");

    assertEquals(List.of("2025-01-10", "2025-01-12"), texts(list, "occurrenceOn"));
    assertEquals(List.of("2025-01-10", "2025-01-10"), texts(list, "dueOn"));
  }

  @Test
  void skipOfTheLastOccurrenceEndsTheSchedule() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = schedule(a, -100, "once", 1, "2025-01-05", "2025-01-05");

    JsonNode r = skip(s, "2025-01-05", 200);

    assertTrue(isNull(r, "nextDueOn"));
    assertFalse(r.get("active").asBoolean());
    assertNull(nextDue(s));
    assertEquals(0, isActive(s));
    assertError(skip(s, "2025-01-05", 409), "BILL_ENDED");
  }

  @Test
  void skipStepsOverOccurrencesSkippedByExceptionToo() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = schedule(a, -100, "daily", 1, "2025-01-10", "2025-01-10");
    skipException(s, "2025-01-11");

    JsonNode r = skip(s, "2025-01-10", 200);

    assertEquals("2025-01-12", r.get("nextDueOn").asText());
    assertEquals(2, doneCount(s));
  }

  @Test
  void skipErrorsMatchEnterErrors() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = schedule(a, -100, "weekly", 1, "2025-01-10", "2025-01-10");
    String inactive = schedule(a, -100, "weekly", 1, "2025-01-10", "2025-01-10");
    setSchedule(inactive, "is_active", 0);

    assertError(skip(s, "2025-01-17", 409), "BILL_NOT_DUE");
    assertError(skip(inactive, "2025-01-10", 409), "BILL_ENDED");
    assertError(
        post(
            skipPath(io.github.seud0nym.moneyredux.server.book.Uid.next()),
            billBody("2025-01-10", null, 0),
            404),
        "NOT_FOUND");
    JsonNode bad = post(skipPath(s), "{\"occurrenceOn\":\"2025-02-30\"}", 400);
    assertEquals("BAD_REQUEST", bad.get("code").asText());
    assertEquals("occurrenceOn", bad.get("params").get("field").asText());
    JsonNode noBody = post(skipPath(s), null, 400);
    assertEquals("body", noBody.get("params").get("field").asText());
    JsonNode badPosted = post(skipPath(s), body("2025-01-10", "later"), 400);
    assertEquals("postedOn", badPosted.get("params").get("field").asText());
    assertEquals("2025-01-10", nextDue(s));
    assertEquals(0, doneCount(s));
  }

  // ---- 7. loan payments ------------------------------------------------------------------------

  /**
   * A 100,000.00 loan at 6% (balance -10,000,000 cents) paid monthly from the cheque account: the
   * schedule's stored lines are principal -100,000 to the loan and interest 0 in a category.
   */
  private String loanPayment(String a, String interestRule) throws Exception {
    String loanAccount = account("CANARY_LOAN", "loan");
    String opening = txn(loanAccount, "2024-12-01", -10_000_000);
    // Every transaction has a split (v_chk_split_totals): one uncategorised line.
    exec(
        "insert into txn_split(uid, txn_id, line_no, amount_cents) values (?, ?, 0, -10000000)",
        io.github.seud0nym.moneyredux.server.book.Uid.next(),
        id("txn", opening));
    loan(loanAccount, interestRule, "2024-01-01", 6_000_000);
    String interestCategory = category("CANARY_BILLS", null, 0);
    String s = schedule(a, -100_000, "monthly", 1, "2025-01-15", "2025-01-15");
    line(s, 0, -100_000, null, loanAccount, "principal", null);
    line(s, 1, 0, interestCategory, null, "interest", null);
    return s;
  }

  private static long[] parts(JsonNode bill) {
    return new long[] {
      bill.get("lines").get(0).get("amountCents").asLong(),
      bill.get("lines").get(1).get("amountCents").asLong()
    };
  }

  @Test
  void aLoanPaymentSplitIsRecomputedForEachOccurrenceInTheBillList() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    loanPayment(a, "monthly_rate");

    JsonNode list = bills("?until=2025-03-15");

    assertEquals(3, list.size());
    // 10,000,000 x 6% / 12 = 50,000; then 9,950,000 -> 49,750; then 9,899,750 -> 49,498.75.
    assertEquals(-50_000, parts(list.get(0))[0]);
    assertEquals(-50_000, parts(list.get(0))[1]);
    assertEquals(-50_250, parts(list.get(1))[0]);
    assertEquals(-49_750, parts(list.get(1))[1]);
    assertEquals(-50_501, parts(list.get(2))[0]);
    assertEquals(-49_499, parts(list.get(2))[1]);
    for (JsonNode b : list) {
      assertEquals(-100_000, b.get("amountCents").asLong());
      assertTrue(b.get("linesMatch").asBoolean());
      assertEquals("principal", b.get("lines").get(0).get("loanPart").asText());
      assertEquals("interest", b.get("lines").get(1).get("loanPart").asText());
    }
  }

  @Test
  void aLoanPaymentMovedLaterDoesNotReduceTheBalanceOfAnEarlierPayment() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = loanPayment(a, "monthly_rate");
    changeException(s, "2025-01-15", "2025-03-15", null);

    JsonNode list = bills("?until=2025-02-15");

    // Only the 15 February payment is due by then, and nothing has reduced the loan before it.
    assertEquals(1, list.size());
    assertEquals("2025-02-15", list.get(0).get("occurrenceOn").asText());
    assertEquals(-50_000, parts(list.get(0))[0]);
    assertEquals(-50_000, parts(list.get(0))[1]);
  }

  @Test
  void twoPaymentsDueTheSameDayUseTheBalanceBeforeThatDayInPreviewAndEntry() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = loanPayment(a, "monthly_rate");
    changeException(s, "2025-01-15", "2025-02-15", null);

    JsonNode list = bills("?until=2025-02-15");
    assertEquals(List.of("2025-01-15", "2025-02-15"), texts(list, "occurrenceOn"));
    assertEquals(-50_000, parts(list.get(1))[0]);
    assertEquals(-50_000, parts(list.get(1))[1]);

    enter(s, "2025-01-15", null, 201);

    // The entered payment is booked on 15 February, so it is not before the next one either.
    JsonNode next = bills("").get(0);
    assertEquals("2025-02-15", next.get("occurrenceOn").asText());
    assertEquals(-50_000, parts(next)[0]);
    assertEquals(-50_000, parts(next)[1]);

    // Entered, the second payment also uses the balance before that day.
    JsonNode r = enter(s, "2025-02-15", null, 201);
    assertEquals(-50_000, enteredLine(r, 0));
    assertEquals(-50_000, enteredLine(r, 1));
  }

  @Test
  void anotherSchedulesTransferIntoTheLoanCountsBeforeTheNextPayment() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = loanPayment(a, "monthly_rate");
    long loanAccountId = queryLong("select id from account where name = 'CANARY_LOAN'");
    String extra = schedule(a, -1_000_000, "once", 1, "2025-02-01", "2025-02-01");
    exec(
        "insert into schedule_split(uid, schedule_id, line_no, amount_cents, transfer_account_id,"
            + " loan_part) values (?, ?, 0, -1000000, ?, 'extra')",
        io.github.seud0nym.moneyredux.server.book.Uid.next(),
        id("schedule", extra),
        loanAccountId);

    JsonNode list = bills("?until=2025-02-15");
    JsonNode february = null;
    for (JsonNode b : list) {
      if (b.get("scheduleUid").asText().equals(s) && b.get("dueOn").asText().equals("2025-02-15")) {
        february = b;
      }
    }

    // Before 15 February: -10,000,000 + 50,000 (January principal) + 1,000,000 = -8,950,000.
    assertNotNull(february);
    assertEquals(-55_250, parts(february)[0]);
    assertEquals(-44_750, parts(february)[1]);
  }

  /** A loan payment and a one-off extra transfer of 1,000,000 into the loan on 1 February. */
  private String[] loanPaymentAndExtra(String a) throws Exception {
    String s = loanPayment(a, "monthly_rate");
    long loanAccountId = queryLong("select id from account where name = 'CANARY_LOAN'");
    String extra = schedule(a, -1_000_000, "once", 1, "2025-02-01", "2025-02-01");
    exec(
        "insert into schedule_split(uid, schedule_id, line_no, amount_cents, transfer_account_id,"
            + " loan_part) values (?, ?, 0, -1000000, ?, 'extra')",
        io.github.seud0nym.moneyredux.server.book.Uid.next(),
        id("schedule", extra),
        loanAccountId);
    return new String[] {s, extra};
  }

  private long enteredLine(JsonNode result, int lineNo) throws Exception {
    return queryLong(
        "select amount_cents from txn_split where txn_id = ? and line_no = ?",
        id("txn", result.get("txnUid").asText()),
        lineNo);
  }

  @Test
  void enteringALoanPaymentUsesOnlyBookedMoneyNotAPendingTransfer() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = loanPaymentAndExtra(a)[0];
    enter(s, "2025-01-15", null, 201);

    JsonNode r = enter(s, "2025-02-15", null, 201);

    // The extra transfer is still only scheduled: -10,000,000 + 50,000 = -9,950,000 is booked.
    assertEquals(-50_250, enteredLine(r, 0));
    assertEquals(-49_750, enteredLine(r, 1));
  }

  @Test
  void enteringALoanPaymentCountsAnEarlierTransferOnceItIsEntered() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String[] uids = loanPaymentAndExtra(a);
    enter(uids[0], "2025-01-15", null, 201);
    enter(uids[1], "2025-02-01", null, 201);

    JsonNode r = enter(uids[0], "2025-02-15", null, 201);

    // -10,000,000 + 50,000 + 1,000,000 = -8,950,000, as the bill list projected.
    assertEquals(-55_250, enteredLine(r, 0));
    assertEquals(-44_750, enteredLine(r, 1));
  }

  @Test
  void aLoanPaymentWithAHugeStoredIntervalKeepsItsStoredSplit() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = loanPayment(a, "monthly_rate");
    setSchedule(s, "interval_count", Long.MAX_VALUE);

    // The interest is beyond the long range, more than the payment: the stored lines stay.
    JsonNode b = bills("").get(0);
    assertEquals(-100_000, parts(b)[0]);
    assertEquals(0, parts(b)[1]);

    JsonNode r = enter(s, "2025-01-15", null, 201);
    assertEquals(-100_000, enteredLine(r, 0));
    assertEquals(0, enteredLine(r, 1));
  }

  /** The schedule's bill in the list for {@code query}, or null. */
  private JsonNode billOf(String query, String scheduleUid) throws Exception {
    JsonNode found = null;
    for (JsonNode b : bills(query)) {
      if (b.get("scheduleUid").asText().equals(scheduleUid)) {
        found = b;
      }
    }
    return found;
  }

  @Test
  void aBillWithAnyForeignCurrencyTransferDoesNotMoveTheLoanBalance() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = loanPayment(a, "monthly_rate");
    String loanAccount = texts(bills("").get(0).get("lines"), "transferAccountUid").get(0);
    String usd = account("CANARY_USD", "bank", "USD");
    // A same-currency transfer into the loan beside one in USD: entry refuses the whole bill.
    String mixed = schedule(a, -2_000_000, "once", 1, "2025-01-12", "2025-01-12");
    line(mixed, 0, -1_000_000, null, loanAccount, "extra", null);
    line(mixed, 1, -1_000_000, null, usd, null, null);

    JsonNode payment = billOf("?until=2025-01-15", s);

    assertNotNull(payment);
    assertEquals(-50_000, parts(payment)[0]);
    assertEquals(-50_000, parts(payment)[1]);
    assertError(enter(mixed, "2025-01-12", null, 409), "BILL_TRANSFER_CURRENCY");
  }

  @Test
  void aBillWhoseLinesDoNotAddUpDoesNotMoveTheLoanBalance() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = loanPayment(a, "monthly_rate");
    String loanAccount = texts(bills("").get(0).get("lines"), "transferAccountUid").get(0);
    String extra = schedule(a, -1_000_000, "once", 1, "2025-01-12", "2025-01-12");
    line(extra, 0, -900_000, null, loanAccount, "extra", null);
    line(extra, 1, -100_000, null, null, null, null);
    // The amount changes but no single line can take the difference: entry refuses it.
    changeException(extra, "2025-01-12", null, -2_000_000L);

    JsonNode payment = billOf("?until=2025-01-15", s);

    assertNotNull(payment);
    assertEquals(-50_000, parts(payment)[0]);
    assertEquals(-50_000, parts(payment)[1]);
    assertFalse(billOf("?until=2025-01-15", extra).get("linesMatch").asBoolean());
  }

  @Test
  void loanMovementsBeyondTheLongRangeInBetweenDoNotFailTheList() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = loanPayment(a, "monthly_rate");
    String loanAccount = texts(bills("").get(0).get("lines"), "transferAccountUid").get(0);
    // The loan's one booked transaction becomes Long.MAX_VALUE - 5.
    long loanId = id("account", loanAccount);
    exec(
        "update txn_split set amount_cents = ? where txn_id in"
            + " (select id from txn where account_id = ?)",
        Long.MAX_VALUE - 5,
        loanId);
    exec("update txn set amount_cents = ? where account_id = ?", Long.MAX_VALUE - 5, loanId);
    // +10 then -20 into the loan: the running sum passes Long.MAX_VALUE, the net does not.
    String in = schedule(a, -10, "once", 1, "2025-01-11", "2025-01-11");
    line(in, 0, -10, null, loanAccount, "extra", null);
    String out = schedule(a, 20, "once", 1, "2025-01-12", "2025-01-12");
    line(out, 0, 20, null, loanAccount, "extra", null);

    JsonNode payment = billOf("?until=2025-01-15", s);

    // The interest is far more than the payment: the stored lines stay.
    assertNotNull(payment);
    assertEquals(-100_000, parts(payment)[0]);
    assertEquals(0, parts(payment)[1]);
  }

  @Test
  void oversizedLoanLinesAreAMismatchNotAFailure() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = loanPayment(a, "monthly_rate");
    exec(
        "update schedule_split set amount_cents = ? where schedule_id = ?",
        -Long.MAX_VALUE,
        id("schedule", s));

    JsonNode b = bills("").get(0);
    assertFalse(b.get("linesMatch").asBoolean());
    assertEquals(-Long.MAX_VALUE, parts(b)[0]);
    assertEquals(-Long.MAX_VALUE, parts(b)[1]);

    // A later date is not due, whatever its amounts; the due one is refused, not failed.
    assertError(enter(s, "2025-02-15", null, 409), "BILL_NOT_DUE");
    assertError(enter(s, "2025-01-15", null, 409), "BILL_SPLITS_MISMATCH");
    skip(s, "2025-01-15", 200);
    assertEquals("2025-02-15", nextDue(s));
  }

  @Test
  void aLoanPaymentOfTheSmallestLongIsStillSplit() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = loanPayment(a, "monthly_rate");
    setSchedule(s, "amount_cents", Long.MIN_VALUE);
    exec(
        "update schedule_split set amount_cents = ? where schedule_id = ? and line_no = 0",
        Long.MIN_VALUE,
        id("schedule", s));

    JsonNode b = bills("").get(0);

    // 10,000,000 x 6% / 12 = 50,000 interest; the principal takes the rest.
    assertTrue(b.get("linesMatch").asBoolean());
    assertEquals(Long.MIN_VALUE + 50_000, parts(b)[0]);
    assertEquals(-50_000, parts(b)[1]);
  }

  @Test
  void transfersThatCannotBeEnteredDoNotMoveTheLoanBalance() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = loanPayment(a, "monthly_rate");
    String loanAccount = texts(bills("").get(0).get("lines"), "transferAccountUid").get(0);
    // A reminder with no account, and a schedule in another currency, both before the payment.
    String reminder = schedule(null, -1_000_000, "once", 1, "2025-01-12", "2025-01-12");
    line(reminder, 0, -1_000_000, null, loanAccount, "extra", null);
    String usd = account("CANARY_USD", "bank", "USD");
    String foreign = schedule(usd, -1_000_000, "once", 1, "2025-01-13", "2025-01-13");
    line(foreign, 0, -1_000_000, null, loanAccount, "extra", null);

    JsonNode payment = null;
    for (JsonNode b : bills("?until=2025-01-15")) {
      if (b.get("scheduleUid").asText().equals(s)) {
        payment = b;
      }
    }

    assertNotNull(payment);
    assertEquals(-50_000, parts(payment)[0]);
    assertEquals(-50_000, parts(payment)[1]);
    JsonNode r = enter(s, "2025-01-15", null, 201);
    assertEquals(
        -50_000,
        queryLong(
            "select amount_cents from txn_split where txn_id = ? and line_no = 1",
            id("txn", r.get("txnUid").asText())));
  }

  @Test
  void aOnceScheduleWithAHugeStoredIntervalIsStillListed() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String once = schedule(a, -100, "once", 1, "2025-01-15", "2025-01-15");
    setSchedule(once, "interval_count", 3_000_000_000L);
    String yearly = schedule(a, -200, "yearly", 1, "2025-01-20", "2025-01-20");
    setSchedule(yearly, "interval_count", 3_000_000_000L);

    JsonNode list = bills("?until=2035-01-01");

    assertEquals(List.of(once, yearly), texts(list, "scheduleUid"));
    assertEquals(3_000_000_000L, list.get(0).get("intervalCount").asLong());
  }

  @Test
  void aLoanPaymentWithoutUntilShowsTheFirstOccurrenceRecomputed() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    loanPayment(a, "monthly_rate");

    long[] p = parts(bills("").get(0));

    assertEquals(-50_000, p[0]);
    assertEquals(-50_000, p[1]);
  }

  @Test
  void enteringALoanPaymentWritesTheRecomputedSplitsAndTheLoanSide() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = loanPayment(a, "monthly_rate");
    long loanAccountId = queryLong("select id from account where name = 'CANARY_LOAN'");

    JsonNode r = enter(s, "2025-01-15", null, 201);

    long txnId = id("txn", r.get("txnUid").asText());
    assertEquals(-100_000, queryLong("select amount_cents from txn where id = ?", txnId));
    assertEquals(
        -50_000,
        queryLong("select amount_cents from txn_split where txn_id = ? and line_no = 0", txnId));
    assertEquals(
        -50_000,
        queryLong("select amount_cents from txn_split where txn_id = ? and line_no = 1", txnId));
    long loanTxn =
        queryLong(
            "select id from txn where account_id = ? and schedule_id is not null", loanAccountId);
    assertEquals(50_000, queryLong("select amount_cents from txn where id = ?", loanTxn));
    assertEquals("2025-01-15", queryString("select posted_on from txn where id = ?", loanTxn));
    assertEquals(
        "CANARY_BILLS",
        queryString(
            "select c.name from txn_split s join category c on c.id = s.category_id"
                + " where s.txn_id = ? and s.line_no = 1",
            txnId));
    assertCheckViewsEmpty();

    // The loan balance now includes the principal paid, so the next payment is recomputed from it.
    long[] next = parts(bills("").get(0));
    assertEquals("2025-02-15", bills("").get(0).get("dueOn").asText());
    assertEquals(-50_250, next[0]);
    assertEquals(-49_750, next[1]);
  }

  @Test
  void aLoanWithManualInterestKeepsTheStoredLines() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    loanPayment(a, "manual");

    long[] p = parts(bills("").get(0));

    assertEquals(-100_000, p[0]);
    assertEquals(0, p[1]);
  }

  @Test
  void aLoanWithNoRateYetOnTheDueDateKeepsTheStoredLines() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String loanAccount = account("CANARY_LOAN", "loan");
    txn(loanAccount, "2024-12-01", -10_000_000);
    loan(loanAccount, "monthly_rate", "2025-06-01", 6_000_000);
    String s = schedule(a, -100_000, "monthly", 1, "2025-01-15", "2025-01-15");
    line(s, 0, -100_000, null, loanAccount, "principal", null);
    line(s, 1, 0, category("CANARY_BILLS", null, 0), null, "interest", null);

    long[] p = parts(bills("").get(0));

    assertEquals(-100_000, p[0]);
    assertEquals(0, p[1]);
  }

  @Test
  void aLoanPaymentSmallerThanTheInterestKeepsTheStoredLines() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String loanAccount = account("CANARY_LOAN", "loan");
    txn(loanAccount, "2024-12-01", -10_000_000);
    loan(loanAccount, "monthly_rate", "2024-01-01", 6_000_000);
    String s = schedule(a, -10_000, "monthly", 1, "2025-01-15", "2025-01-15");
    line(s, 0, -10_000, null, loanAccount, "principal", null);
    line(s, 1, 0, category("CANARY_BILLS", null, 0), null, "interest", null);

    long[] p = parts(bills("").get(0));

    // Interest would be 50,000, more than the whole payment.
    assertEquals(-10_000, p[0]);
    assertEquals(0, p[1]);
  }

  // ---- 8. enter only what was reviewed (issue 130) ---------------------------------------------

  /** The first listed bill of the schedule for {@code query}; fails when there is none. */
  private JsonNode firstBill(String query, String scheduleUid) throws Exception {
    for (JsonNode b : bills(query)) {
      if (b.get("scheduleUid").asText().equals(scheduleUid)) {
        return b;
      }
    }
    throw new AssertionError("not listed for " + query);
  }

  private static long versionOf(JsonNode bill) {
    JsonNode v = bill.get("version");
    assertNotNull(v, "a listed bill has a version");
    assertTrue(v.isIntegralNumber(), "a JSON integer: " + v);
    assertTrue(v.asLong() >= 0 && v.asLong() < (1L << 53), "53 bits: " + v);
    return v.asLong();
  }

  /** What entering could write: unchanged by a refused request. */
  private List<Object> written(String scheduleUid) throws Exception {
    return List.of(
        count("txn"),
        count("txn_split"),
        nextDue(scheduleUid),
        doneCount(scheduleUid),
        isActive(scheduleUid));
  }

  private void assertRefusedAsChanged(String scheduleUid, String on, long reviewed)
      throws Exception {
    List<Object> before = written(scheduleUid);

    assertError(post(enterPath(scheduleUid), billBody(on, null, reviewed), 409), "BILL_CHANGED");

    assertEquals(before, written(scheduleUid), "a refused request writes nothing");
  }

  /**
   * Refuses the version read before a change, then enters with the one read after it: the entered
   * transaction's uid.
   */
  private String refusedThenEntered(String scheduleUid, String on, long reviewed) throws Exception {
    assertRefusedAsChanged(scheduleUid, on, reviewed);
    long fresh = billVersion(scheduleUid);
    assertNotEquals(reviewed, fresh);
    JsonNode r = post(enterPath(scheduleUid), billBody(on, null, fresh), 201);
    return r.get("txnUid").asText();
  }

  private long txnLong(String column, String txnUid) throws Exception {
    return queryLong("select " + column + " from txn where uid = ?", txnUid);
  }

  private String txnString(String column, String txnUid) throws Exception {
    return queryString("select " + column + " from txn where uid = ?", txnUid);
  }

  @Test
  void aBillsVersionIsTheSameOnEveryReadAndWithAndWithoutUntil() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = richBill(a);

    long version = versionOf(firstBill("", s));

    assertEquals(version, versionOf(firstBill("", s)));
    assertEquals(version, versionOf(firstBill("?until=2025-01-05", s)));
    assertEquals(version, versionOf(firstBill("?until=2025-12-31", s)));
  }

  @Test
  void eachOccurrenceOfABillHasItsOwnVersion() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    schedule(a, -100, "monthly", 1, "2025-01-31", "2025-01-31");

    JsonNode list = bills("?until=2025-03-31");

    assertEquals(List.of("2025-01-31", "2025-02-28", "2025-03-31"), texts(list, "occurrenceOn"));
    assertNotEquals(versionOf(list.get(0)), versionOf(list.get(1)));
    assertNotEquals(versionOf(list.get(1)), versionOf(list.get(2)));
    assertNotEquals(versionOf(list.get(0)), versionOf(list.get(2)));
  }

  @Test
  void zeroAndExtremeAmountsStillHaveAVersionWithin53Bits() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String zero = schedule(a, 0, "monthly", 1, "2025-01-15", "2025-01-15");
    String largest = schedule(a, Long.MAX_VALUE, "monthly", 1, "2025-01-15", "2025-01-15");
    String smallest = schedule(a, Long.MIN_VALUE, "monthly", 1, "2025-01-15", "2025-01-15");

    for (String s : List.of(zero, largest, smallest)) {
      versionOf(firstBill("", s));
    }
  }

  @Test
  void aLoanPaymentsVersionDoesNotDependOnUntil() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = loanPaymentAndExtra(a)[0];

    long version = versionOf(firstBill("", s));

    assertEquals(version, versionOf(firstBill("?until=2025-01-15", s)));
    assertEquals(version, versionOf(firstBill("?until=2025-06-30", s)));
  }

  /** A card paid its statement balance, closing on the 20th, owing 50,000 at its last close. */
  private String statementCard() throws Exception {
    String card = account("CANARY_CARD", "credit_card");
    exec(
        "update account set statement_day = 20, payment_rule = 'statement_balance' where uid = ?",
        card);
    txn(card, "2024-12-10", -50_000);
    return card;
  }

  private String cardPayment(String bank, String card) throws Exception {
    String s = schedule(bank, -99, "monthly", 1, "2025-01-15", "2025-01-15");
    line(s, 0, -99, null, card, null, null);
    return s;
  }

  @Test
  void aStatementBalancePaymentsVersionDoesNotDependOnUntil() throws Exception {
    String bank = account("CANARY_CHEQUE", "bank");
    String s = cardPayment(bank, statementCard());

    JsonNode bill = firstBill("", s);

    assertEquals(-50_000, bill.get("amountCents").asLong());
    assertEquals(versionOf(bill), versionOf(firstBill("?until=2025-01-15", s)));
    assertEquals(versionOf(bill), versionOf(firstBill("?until=2025-06-30", s)));
  }

  @Test
  void enteringWithTheReviewedVersionPostsTheListedBill() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = richBill(a);
    long reviewed = versionOf(firstBill("?until=2025-06-30", s));

    JsonNode r = post(enterPath(s), billBody("2025-01-05", null, reviewed), 201);

    String txnUid = r.get("txnUid").asText();
    assertEquals(-12_345, txnLong("amount_cents", txnUid));
    assertEquals("2025-02-05", r.get("nextDueOn").asText());
    assertEquals(1, count("txn"));
  }

  @Test
  void aVersionThatIsNotTheNextBillsIsBillChanged() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = richBill(a);
    long reviewed = billVersion(s);

    for (long wrong : new long[] {reviewed ^ 1, -1, Long.MAX_VALUE}) {
      assertRefusedAsChanged(s, "2025-01-05", wrong);
    }
  }

  @Test
  void aChangedAccountIsRefusedAndTheFreshVersionPostsToTheNewOne() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String other = account("CANARY_SAVINGS", "bank");
    String s = richBill(a);
    long reviewed = billVersion(s);
    setSchedule(s, "account_id", id("account", other));

    String txnUid = refusedThenEntered(s, "2025-01-05", reviewed);

    assertEquals(id("account", other), txnLong("account_id", txnUid));
  }

  @Test
  void aChangedCurrencyOfTheAccountIsRefused() throws Exception {
    account("CANARY_USD", "bank", "USD");
    String a = account("CANARY_CHEQUE", "bank");
    String s = richBill(a);
    long reviewed = billVersion(s);
    exec("update account set currency_code = 'USD' where uid = ?", a);

    refusedThenEntered(s, "2025-01-05", reviewed);
  }

  @Test
  void aChangedFixedAmountIsRefusedAndTheFreshVersionPostsTheNewAmount() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = schedule(a, -12_345, "monthly", 1, "2025-01-05", "2025-01-05");
    long reviewed = billVersion(s);
    setSchedule(s, "amount_cents", -12_346L);

    String txnUid = refusedThenEntered(s, "2025-01-05", reviewed);

    assertEquals(-12_346, txnLong("amount_cents", txnUid));
  }

  @Test
  void anAmountChangedWithoutItsLinesIsBillChangedBeforeSplitsMismatch() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = richBill(a);
    long reviewed = billVersion(s);
    setSchedule(s, "amount_cents", -99_999L);

    assertRefusedAsChanged(s, "2025-01-05", reviewed);
    assertError(enter(s, "2025-01-05", null, 409), "BILL_SPLITS_MISMATCH");
  }

  @Test
  void aRemovedAccountIsBillChangedBeforeBillNoAccount() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = richBill(a);
    long reviewed = billVersion(s);
    setSchedule(s, "account_id", null);

    assertRefusedAsChanged(s, "2025-01-05", reviewed);
    assertError(enter(s, "2025-01-05", null, 409), "BILL_NO_ACCOUNT");
  }

  @Test
  void aChangedPayeeIsRefusedAndTheFreshVersionPostsTheNewOne() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = richBill(a);
    String other = payee("CANARY_PAYEE_TWO");
    long reviewed = billVersion(s);
    setSchedule(s, "payee_id", id("payee", other));

    String txnUid = refusedThenEntered(s, "2025-01-05", reviewed);

    assertEquals(id("payee", other), txnLong("payee_id", txnUid));
  }

  @Test
  void aChangedNumberIsRefusedAndTheFreshVersionPostsTheNewOne() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = richBill(a);
    long reviewed = billVersion(s);
    setSchedule(s, "number", "CANARY_NUMBER_2");

    String txnUid = refusedThenEntered(s, "2025-01-05", reviewed);

    assertEquals("CANARY_NUMBER_2", txnString("number", txnUid));
  }

  @Test
  void aChangedMemoIsRefusedAndTheFreshVersionPostsTheNewOne() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = richBill(a);
    long reviewed = billVersion(s);
    setSchedule(s, "memo", "CANARY_MEMO_TWO");

    String txnUid = refusedThenEntered(s, "2025-01-05", reviewed);

    assertEquals("CANARY_MEMO_TWO", txnString("memo", txnUid));
  }

  @Test
  void aChangedLineMemoIsRefused() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = richBill(a);
    long reviewed = billVersion(s);
    exec(
        "update schedule_split set memo = 'CANARY_LINE_TWO' where schedule_id = ? and line_no = 0",
        id("schedule", s));

    String txnUid = refusedThenEntered(s, "2025-01-05", reviewed);

    assertEquals(
        "CANARY_LINE_TWO",
        queryString(
            "select memo from txn_split where txn_id = ? and line_no = 0", id("txn", txnUid)));
  }

  @Test
  void aChangedLineAmountUnderTheSameTotalIsRefused() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = richBill(a);
    long reviewed = billVersion(s);
    exec(
        "update schedule_split set amount_cents = case line_no when 0 then -10001 else -2344 end"
            + " where schedule_id = ?",
        id("schedule", s));

    String txnUid = refusedThenEntered(s, "2025-01-05", reviewed);

    assertEquals(
        -10_001,
        queryLong(
            "select amount_cents from txn_split where txn_id = ? and line_no = 0",
            id("txn", txnUid)));
  }

  @Test
  void aChangedLineCategoryIsRefusedAndTheFreshVersionPostsTheNewOne() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = richBill(a);
    String other = category("CANARY_OTHER", null, 0);
    long reviewed = billVersion(s);
    exec(
        "update schedule_split set category_id = ? where schedule_id = ? and line_no = 1",
        id("category", other),
        id("schedule", s));

    String txnUid = refusedThenEntered(s, "2025-01-05", reviewed);

    assertEquals(
        id("category", other),
        queryLong(
            "select category_id from txn_split where txn_id = ? and line_no = 1",
            id("txn", txnUid)));
  }

  @Test
  void aChangedTransferAccountIsRefusedAndTheFreshVersionPostsBothSides() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String sav = account("CANARY_SAVINGS", "bank");
    String other = account("CANARY_WALLET", "cash");
    String s = schedule(a, -5_000, "monthly", 1, "2025-01-05", "2025-01-05");
    line(s, 0, -5_000, null, sav, null, null);
    long reviewed = billVersion(s);
    exec(
        "update schedule_split set transfer_account_id = ? where schedule_id = ?",
        id("account", other),
        id("schedule", s));

    refusedThenEntered(s, "2025-01-05", reviewed);

    assertEquals(
        5_000,
        queryLong("select amount_cents from txn where account_id = ?", id("account", other)));
    assertEquals(0, queryLong("select count(*) from txn where account_id = ?", id("account", sav)));
    assertCheckViewsEmpty();
  }

  @Test
  void anExceptionThatMovesTheOccurrenceIsRefusedAndTheFreshVersionPostsOnTheNewDate()
      throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = richBill(a);
    long reviewed = billVersion(s);
    changeException(s, "2025-01-05", "2025-01-07", null);

    String txnUid = refusedThenEntered(s, "2025-01-05", reviewed);

    assertEquals("2025-01-07", txnString("posted_on", txnUid));
  }

  @Test
  void anExceptionThatRePricesTheOccurrenceIsRefusedAndTheFreshVersionPostsTheNewAmount()
      throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = schedule(a, -100, "monthly", 1, "2025-01-05", "2025-01-05");
    long reviewed = billVersion(s);
    changeException(s, "2025-01-05", null, -101L);

    String txnUid = refusedThenEntered(s, "2025-01-05", reviewed);

    assertEquals(-101, txnLong("amount_cents", txnUid));
  }

  @Test
  void aTransactionBookedOnTheCardThatChangesWhatIsOwedIsRefused() throws Exception {
    String bank = account("CANARY_CHEQUE", "bank");
    String card = statementCard();
    String s = cardPayment(bank, card);
    long reviewed = billVersion(s);
    txn(card, "2024-12-15", -1_000);

    String txnUid = refusedThenEntered(s, "2025-01-15", reviewed);

    assertEquals(-51_000, txnLong("amount_cents", txnUid));
  }

  @Test
  void changesToWhatEnteringDoesNotWriteKeepTheVersion() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = richBill(a);
    long reviewed = billVersion(s);
    setSchedule(s, "auto_enter", 1);
    setSchedule(s, "end_on", "2030-12-31");
    exec("update payee set name = 'CANARY_PAYEE_RENAMED' where name = 'CANARY_PAYEE'");

    assertEquals(reviewed, billVersion(s));
    post(enterPath(s), billBody("2025-01-05", null, reviewed), 201);
    assertEquals(1, count("txn"));
  }

  @Test
  void anOccurrenceThatIsNotTheNextIsBillNotDueWhateverTheVersion() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = richBill(a);
    long reviewed = billVersion(s);
    setSchedule(s, "memo", "CANARY_MEMO_TWO");
    List<Object> before = written(s);

    for (long version : new long[] {reviewed, billVersion(s), 0}) {
      assertError(post(enterPath(s), billBody("2025-02-05", null, version), 409), "BILL_NOT_DUE");
    }

    assertEquals(before, written(s));
  }

  private void assertSkipRefusedAsChanged(String scheduleUid, String on, long reviewed)
      throws Exception {
    List<Object> before = written(scheduleUid);

    assertError(post(skipPath(scheduleUid), billBody(on, null, reviewed), 409), "BILL_CHANGED");

    assertEquals(before, written(scheduleUid), "a refused request writes nothing");
  }

  @Test
  void skippingABillEditedSinceItWasReadIsRefusedAndTheFreshVersionSkipsIt() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = schedule(a, -100, "monthly", 1, "2025-01-05", "2025-01-05");
    long reviewed = billVersion(s);
    setSchedule(s, "amount_cents", -101L);

    assertSkipRefusedAsChanged(s, "2025-01-05", reviewed);
    skip(s, "2025-01-05", 200);

    assertEquals("2025-02-05", nextDue(s));
  }

  @Test
  void skippingAnOccurrenceChangedSinceItWasReadIsRefused() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = richBill(a);
    long reviewed = billVersion(s);
    changeException(s, "2025-01-05", "2025-01-07", null);

    assertSkipRefusedAsChanged(s, "2025-01-05", reviewed);
  }

  @Test
  void skippingWithoutAVersionIsABadRequestNamingIt() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = richBill(a);

    JsonNode e = post(skipPath(s), body("2025-01-05", null), 400);

    assertEquals("BAD_REQUEST", e.get("code").asText());
    assertEquals("version", e.get("params").get("field").asText());
    assertEquals("2025-01-05", nextDue(s));
    assertEquals(0, doneCount(s));
  }

  @Test
  void aListedLoanPaymentCountingAnUnenteredTransferIsAcceptedAndPostsBookedMoneyOnly()
      throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = loanPaymentAndExtra(a)[0];
    enter(s, "2025-01-15", null, 201);
    JsonNode listed = firstBill("", s);
    // The listing counts the extra transfer that is only scheduled.
    assertEquals(-55_250, parts(listed)[0]);
    assertEquals(-44_750, parts(listed)[1]);

    JsonNode r = post(enterPath(s), billBody("2025-02-15", null, versionOf(listed)), 201);

    assertEquals(-50_250, enteredLine(r, 0));
    assertEquals(-49_750, enteredLine(r, 1));
  }

  @Test
  void aListedCardPaymentCountingAnUnenteredChargeIsAcceptedAndPostsBookedMoneyOnly()
      throws Exception {
    String bank = account("CANARY_CHEQUE", "bank");
    String card = statementCard();
    // Overdue and not entered: in the projection, but not booked.
    schedule(card, -3_000, "once", 1, "2024-12-18", "2024-12-18");
    String s = cardPayment(bank, card);
    JsonNode listed = firstBill("", s);
    assertEquals(-53_000, listed.get("amountCents").asLong());

    JsonNode r = post(enterPath(s), billBody("2025-01-15", null, versionOf(listed)), 201);

    assertEquals(-50_000, txnLong("amount_cents", r.get("txnUid").asText()));
  }

  @Test
  void anEnteredOccurrenceCannotBeEnteredAgainAfterTheNextDateIsSetBack() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = richBill(a);
    long reviewed = billVersion(s);
    post(enterPath(s), billBody("2025-01-05", null, reviewed), 201);
    // As a re-import does: the schedule's next date and count go back to Money's.
    setSchedule(s, "next_due_on", "2025-01-05");
    setSchedule(s, "occurrences_done", 0);

    assertEquals(List.of("2025-02-05"), texts(bills(""), "occurrenceOn"));
    for (long version : new long[] {reviewed, billVersion(s)}) {
      assertError(post(enterPath(s), billBody("2025-01-05", null, version), 409), "BILL_NOT_DUE");
    }

    assertEquals(1, count("txn"));
  }

  // ---- 9. isolation, log and OpenAPI -----------------------------------------------------------

  @Test
  void nothingSensitiveIsLoggedWhileServingBills() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = richBill(a);
    bills("?until=2025-06-01");
    enter(s, "2025-01-05", null, 201);
    skip(s, "2025-02-05", 200);
    post(enterPath(s), "garbage CANARY_MEMO", 400);

    assertLogHasNoCanary();
  }

  @Test
  void theOpenApiDescriptionListsTheBillsRoutes() throws Exception {
    JsonNode paths = get("/api/openapi.json", 200).get("paths");

    assertTrue(paths.has("/api/bills"));
    assertTrue(paths.has("/api/bills/{uid}/enter"));
    assertTrue(paths.has("/api/bills/{uid}/skip"));
    assertTrue(paths.get("/api/bills/{uid}/enter").has("post"));
    assertTrue(paths.get("/api/bills/{uid}/skip").has("post"));
    assertTrue(paths.has("/api/forecast"));
  }

  @Test
  void theOpenApiDescriptionRequiresTheVersionToEnterOrSkipAndGivesItOnABill() throws Exception {
    JsonNode api = get("/api/openapi.json", 200);
    JsonNode schemas = api.get("components").get("schemas");

    for (JsonNode schema :
        List.of(schemas.get("Bill"), requestSchema(api, "enter"), requestSchema(api, "skip"))) {
      assertTrue(schema.get("properties").has("version"), "version property: " + schema);
      List<String> required = new java.util.ArrayList<>();
      schema.get("required").forEach(n -> required.add(n.asText()));
      assertTrue(required.contains("version"), "version is required: " + required);
    }
  }

  /** The schema of the JSON body of POST /api/bills/{uid}/{action}. */
  private static JsonNode requestSchema(JsonNode api, String action) {
    String ref =
        api.get("paths")
            .get("/api/bills/{uid}/" + action)
            .get("post")
            .get("requestBody")
            .get("content")
            .get("application/json")
            .get("schema")
            .get("$ref")
            .asText();
    return api.get("components").get("schemas").get(ref.substring(ref.lastIndexOf('/') + 1));
  }
}
