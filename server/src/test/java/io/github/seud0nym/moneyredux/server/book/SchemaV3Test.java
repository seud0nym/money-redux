package io.github.seud0nym.moneyredux.server.book;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.SQLException;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/**
 * Flyway V3, part 1: schedules, their splits and exceptions, and the txn link and check views.
 * Budgets, savings goals and loyalty programs are in {@link SchemaV3BudgetLoyaltyTest}.
 */
class SchemaV3Test extends SchemaV3Support {

  static final Set<String> V3_TABLES =
      Set.of(
          "schedule",
          "schedule_split",
          "schedule_exception",
          "budget_group",
          "budget_line",
          "budget_line_month",
          "savings_goal",
          "loyalty_program",
          "loyalty_program_payee",
          "loyalty_award");

  private static final String SCHEDULE_INSERT =
      "insert into schedule(uid, amount_cents, amount_method, estimate_count, frequency,"
          + " interval_count, month_day, month_day_2, start_on) values (?, 100, ?, ?, ?, ?, ?, ?,"
          + " '2024-01-01')";

  private void scheduleWith(
      String method, Object estimate, String frequency, Object interval, Object d1, Object d2)
      throws SQLException {
    exec(SCHEDULE_INSERT, uid(), method, estimate, frequency, interval, d1, d2);
  }

  private void assertScheduleRejected(
      String method, Object estimate, String frequency, Object interval, Object d1, Object d2) {
    assertRejected(SCHEDULE_INSERT, uid(), method, estimate, frequency, interval, d1, d2);
  }

  // ---- conventions ----

  @Test
  void migrationCreatesExactlyTheV1V2V3V7V11V12AndV13TablesAndEveryOneIsStrict() throws Exception {
    List<List<Object>> tables =
        rows(
            "select name, strict from pragma_table_list where schema = 'main' and type = 'table'"
                + " and name not like 'sqlite\\_%' escape '\\' and name != 'flyway_schema_history'");
    Set<String> names = new TreeSet<>();
    for (List<Object> t : tables) {
      names.add((String) t.get(0));
      assertEquals(1, ((Number) t.get(1)).intValue(), "not STRICT: " + t.get(0));
    }
    Set<String> expected = new TreeSet<>(SchemaV1Test.V1_TABLES);
    expected.addAll(SchemaV2Test.V2_TABLES);
    expected.addAll(V3_TABLES);
    expected.addAll(SchemaV7Test.V7_TABLES);
    expected.addAll(SchemaV11Test.V11_TABLES);
    expected.addAll(SchemaV12Test.V12_TABLES);
    expected.addAll(SchemaV13Test.V13_TABLES);
    assertEquals(expected, names);
  }

  @Test
  void v3CheckViewsExist() throws Exception {
    for (String view : List.of("v_chk_schedule_totals", "v_chk_schedule_transfers")) {
      assertEquals(
          1,
          count("select count(*) from sqlite_schema where type = 'view' and name = ?", view),
          view);
    }
  }

  // ---- schedule: enums ----

  @Test
  void scheduleAmountMethodMustBeKnown() throws Exception {
    assertScheduleRejected("CANARY_METHOD", null, "monthly", 1, null, null);
    assertScheduleRejected(null, null, "monthly", 1, null, null);
    scheduleWith("fixed", null, "monthly", 1, null, null);
    scheduleWith("average", 3, "monthly", 1, null, null);
    scheduleWith("card_spending", null, "monthly", 1, null, null);
    scheduleWith("loan", null, "monthly", 1, null, null);
    assertEquals(4, count("select count(*) from schedule"));
  }

  @Test
  void scheduleFrequencyMustBeKnown() throws Exception {
    assertScheduleRejected("fixed", null, "CANARY_FREQ", 1, null, null);
    assertScheduleRejected("fixed", null, null, 1, null, null);
    for (String f : List.of("once", "daily", "weekly", "monthly", "yearly")) {
      scheduleWith("fixed", null, f, 1, null, null);
    }
    scheduleWith("fixed", null, "semi_monthly", 1, 1, 15);
    assertEquals(6, count("select count(*) from schedule"));
  }

  // ---- schedule: checks ----

  @Test
  void estimateCountIsSetIfAndOnlyIfTheMethodIsAverage() throws Exception {
    assertScheduleRejected("average", null, "monthly", 1, null, null);
    assertScheduleRejected("fixed", 3, "monthly", 1, null, null);
    assertScheduleRejected("card_spending", 3, "monthly", 1, null, null);
    assertScheduleRejected("loan", 3, "monthly", 1, null, null);
    scheduleWith("average", 3, "monthly", 1, null, null);
  }

  @Test
  void estimateCountMustBeAtLeastOne() throws Exception {
    assertScheduleRejected("average", 0, "monthly", 1, null, null);
    assertScheduleRejected("average", -1, "monthly", 1, null, null);
    scheduleWith("average", 1, "monthly", 1, null, null);
  }

  @Test
  void intervalCountMustBeAtLeastOneAndDefaultsToOne() throws Exception {
    assertScheduleRejected("fixed", null, "monthly", 0, null, null);
    assertScheduleRejected("fixed", null, "monthly", -2, null, null);
    scheduleWith("fixed", null, "weekly", 2, null, null);
    long s =
        insert(
            "insert into schedule(uid, amount_cents, amount_method, frequency, start_on)"
                + " values (?, 1, 'fixed', 'daily', '2024-01-01')",
            uid());
    assertEquals(1, scalarLong("select interval_count from schedule where id = ?", s));
  }

  @Test
  void monthDayMustBeOneToThirtyOneOrMinusOne() throws Exception {
    assertScheduleRejected("fixed", null, "monthly", 1, 0, null);
    assertScheduleRejected("fixed", null, "monthly", 1, 32, null);
    assertScheduleRejected("fixed", null, "monthly", 1, -2, null);
    assertScheduleRejected("fixed", null, "semi_monthly", 1, 1, 0);
    assertScheduleRejected("fixed", null, "semi_monthly", 1, 1, 32);
    scheduleWith("fixed", null, "monthly", 1, 1, null);
    scheduleWith("fixed", null, "monthly", 1, 31, null);
    scheduleWith("fixed", null, "monthly", 1, -1, null);
    scheduleWith("fixed", null, "semi_monthly", 1, 15, -1);
  }

  @Test
  void monthDayTwoIsOnlyAllowedForSemiMonthly() throws Exception {
    assertScheduleRejected("fixed", null, "monthly", 1, 1, 15);
    assertScheduleRejected("fixed", null, "weekly", 1, null, 15);
    assertScheduleRejected("fixed", null, "yearly", 1, 1, 15);
    scheduleWith("fixed", null, "semi_monthly", 1, 1, 15);
  }

  @Test
  void scheduleDatesMustBeRealDatesAndStartIsRequired() throws Exception {
    long s = schedule(null, 100);
    for (String col : List.of("start_on", "next_due_on", "end_on")) {
      assertRejected("update schedule set " + col + " = '2023-02-29' where id = ?", s);
      assertRejected("update schedule set " + col + " = '2024-13-01' where id = ?", s);
      exec("update schedule set " + col + " = '2024-02-29' where id = ?", s);
    }
    assertRejected("update schedule set start_on = null where id = ?", s);
    exec("update schedule set next_due_on = null, end_on = null where id = ?", s);
    exec("update schedule set next_due_on = '2024-12-31' where id = ?", s);
  }

  @Test
  void scheduleCountersAreBoundedAndDefaulted() throws Exception {
    long s = schedule(null, 100);
    assertEquals(0, scalarLong("select occurrences_done from schedule where id = ?", s));
    assertEquals(0, scalarLong("select auto_enter from schedule where id = ?", s));
    assertEquals(1, scalarLong("select is_active from schedule where id = ?", s));
    assertRejected("update schedule set max_occurrences = 0 where id = ?", s);
    assertRejected("update schedule set max_occurrences = -1 where id = ?", s);
    exec("update schedule set max_occurrences = 12 where id = ?", s);
    exec("update schedule set max_occurrences = null where id = ?", s);
    assertRejected("update schedule set occurrences_done = -1 where id = ?", s);
    exec("update schedule set occurrences_done = 0 where id = ?", s);
    exec("update schedule set occurrences_done = 5 where id = ?", s);
    assertRejected("update schedule set occurrences_done = null where id = ?", s);
  }

  @Test
  void scheduleFlagsMustBeZeroOrOne() throws Exception {
    long s = schedule(null, 100);
    for (String col : List.of("auto_enter", "is_active")) {
      assertRejected("update schedule set " + col + " = 2 where id = ?", s);
      assertRejected("update schedule set " + col + " = null where id = ?", s);
      exec("update schedule set " + col + " = 0 where id = ?", s);
      exec("update schedule set " + col + " = 1 where id = ?", s);
    }
  }

  @Test
  void scheduleAmountMayBeZeroOrNegativeButNotNull() throws Exception {
    long s = schedule(null, -4_550);
    exec("update schedule set amount_cents = 0 where id = ?", s);
    exec("update schedule set amount_cents = 123456 where id = ?", s);
    assertRejected("update schedule set amount_cents = null where id = ?", s);
  }

  @Test
  void scheduleAccountAndPayeeAreOptionalAndMnyIdIsUnique() throws Exception {
    long a = schedule(null, 100);
    long b = schedule(null, 200);
    exec("update schedule set mny_id = 4242 where id = ?", a);
    assertRejected("update schedule set mny_id = 4242 where id = ?", b);
    exec("update schedule set mny_id = 4243 where id = ?", b);
    assertRejected(
        "update schedule set account_id = 999999 where id = ?", a); // foreign key must exist
    assertRejected("update schedule set payee_id = 999999 where id = ?", a);
  }

  // ---- schedule: foreign keys ----

  @Test
  void deletingAnAccountCascadesItsSchedulesSplitsAndExceptions() throws Exception {
    long acct = account("CANARY_ACCT_SCHED_CASCADE", "bank");
    long s = schedule(acct, -1_000);
    scheduleSplit(s, 0, -1_000, null, null);
    scheduleException(s, "2024-02-01", "skip", null, null);
    String acctUid = uidOf("account", acct);
    exec("delete from account where id = ?", acct);
    assertEquals(0, count("select count(*) from schedule"));
    assertEquals(0, count("select count(*) from schedule_split"));
    assertEquals(0, count("select count(*) from schedule_exception"));
    assertEquals(List.of(acctUid), tombstones("account"));
    assertEquals(List.of(), tombstones("schedule_exception"));
  }

  @Test
  void deletingAPayeeSetsScheduleAndNotTheScheduleItselfToNull() throws Exception {
    long p = payee("CANARY_PAYEE_SCHED");
    long s = schedule(null, 100);
    exec("update schedule set payee_id = ? where id = ?", p, s);
    exec("delete from payee where id = ?", p);
    assertEquals(1, count("select count(*) from schedule where id = ?", s));
    assertNull(scalar("select payee_id from schedule where id = ?", s));
  }

  @Test
  void deletingAScheduleSetsTxnScheduleIdNullAndKeepsTheOccurrenceDate() throws Exception {
    long acct = account("CANARY_ACCT_SCHED_TXN", "bank");
    long s = schedule(acct, -500);
    long t = standardTxn(acct, "2024-02-01", -500);
    exec(
        "update txn set schedule_id = ?, schedule_occurrence_on = '2024-02-01' where id = ?", s, t);
    exec("delete from schedule where id = ?", s);
    assertEquals(1, count("select count(*) from txn where id = ?", t));
    assertNull(scalar("select schedule_id from txn where id = ?", t));
    assertEquals(
        "2024-02-01", scalarText("select schedule_occurrence_on from txn where id = ?", t));
  }

  @Test
  void txnWithAScheduleIdButNoOccurrenceDateIsRefused() throws Exception {
    long acct = account("CANARY_ACCT_SCHED_NODATE", "bank");
    long s = schedule(acct, -500);
    long t = standardTxn(acct, "2024-02-01", -500);
    assertRejected("update txn set schedule_id = ? where id = ?", s, t);
    assertRejected(
        "insert into txn(uid, account_id, posted_on, kind, amount_cents, cleared_state, is_void,"
            + " schedule_id) values (?, ?, '2024-02-01', 'standard', 1, 'uncleared', 0, ?)",
        uid(),
        acct,
        s);
    exec(
        "update txn set schedule_id = ?, schedule_occurrence_on = '2024-02-01' where id = ?", s, t);
  }

  @Test
  void txnOccurrenceDateAloneIsAllowedAndMustBeARealDate() throws Exception {
    long acct = account("CANARY_ACCT_SCHED_DATEONLY", "bank");
    long t = standardTxn(acct, "2024-02-01", -500);
    exec("update txn set schedule_occurrence_on = '2024-02-01' where id = ?", t);
    assertRejected("update txn set schedule_occurrence_on = '2024-02-30' where id = ?", t);
    exec("update txn set schedule_occurrence_on = null where id = ?", t);
  }

  @Test
  void manyTxnsMayShareAScheduleAndOccurrence() throws Exception {
    long acct = account("CANARY_ACCT_SCHED_SHARE", "bank");
    long s = schedule(acct, -500);
    long t1 = standardTxn(acct, "2024-02-01", -500);
    long t2 = standardTxn(acct, "2024-02-01", -500);
    String upd =
        "update txn set schedule_id = ?, schedule_occurrence_on = '2024-02-01' where id = ?";
    exec(upd, s, t1);
    exec(upd, s, t2);
    assertEquals(2, count("select count(*) from txn where schedule_id = ?", s));
  }

  @Test
  void txnScheduleIndexExistsAndIsNotUnique() throws Exception {
    List<List<Object>> idx =
        rows(
            "select il.name, il.\"unique\" from pragma_index_list('txn') il"
                + " where (select group_concat(name) from pragma_index_info(il.name))"
                + " = 'schedule_id,schedule_occurrence_on'");
    assertEquals(1, idx.size(), "one index on txn (schedule_id, schedule_occurrence_on)");
    assertEquals(0, ((Number) idx.get(0).get(1)).intValue());
  }

  // ---- schedule_split ----

  @Test
  void scheduleSplitLineNumbersAreUniquePerScheduleAndNotNegative() throws Exception {
    long a = schedule(null, 100);
    long b = schedule(null, 100);
    scheduleSplit(a, 0, 50, null, null);
    assertRejected(
        "insert into schedule_split(uid, schedule_id, line_no, amount_cents) values (?, ?, 0, 1)",
        uid(),
        a);
    scheduleSplit(a, 1, 50, null, null);
    scheduleSplit(b, 0, 100, null, null);
    assertRejected(
        "insert into schedule_split(uid, schedule_id, line_no, amount_cents) values (?, ?, -1, 1)",
        uid(),
        b);
  }

  @Test
  void scheduleSplitRequiresAnExistingSchedule() throws Exception {
    assertRejected(
        "insert into schedule_split(uid, schedule_id, line_no, amount_cents) values (?, 999999, 0, 1)",
        uid());
    assertRejected(
        "insert into schedule_split(uid, schedule_id, line_no, amount_cents) values (?, null, 0, 1)",
        uid());
  }

  @Test
  void scheduleSplitCannotHaveBothACategoryAndATransferAccount() throws Exception {
    long acct = account("CANARY_ACCT_SPLIT_FROM", "bank");
    long other = account("CANARY_ACCT_SPLIT_TO", "bank");
    long cat = category(null, 0, "expense", "CANARY_CAT_SPLIT_BOTH");
    long s = schedule(acct, -100);
    assertRejected(
        "insert into schedule_split(uid, schedule_id, line_no, amount_cents, category_id,"
            + " transfer_account_id) values (?, ?, 0, -100, ?, ?)",
        uid(),
        s,
        cat,
        other);
    scheduleSplit(s, 0, -50, cat, null);
    scheduleSplit(s, 1, -50, null, other);
    scheduleSplit(s, 2, 0, null, null);
  }

  @Test
  void scheduleSplitLoanPartMustBeKnownOrNull() throws Exception {
    long s = schedule(null, 100);
    long sp = scheduleSplit(s, 0, 100, null, null);
    assertRejected("update schedule_split set loan_part = 'CANARY_PART' where id = ?", sp);
    for (String part : List.of("principal", "interest", "extra")) {
      exec("update schedule_split set loan_part = ? where id = ?", part, sp);
    }
    exec("update schedule_split set loan_part = null where id = ?", sp);
  }

  @Test
  void deletingACategoryClearsItInScheduleSplits() throws Exception {
    long cat = category(null, 0, "expense", "CANARY_CAT_SPLIT_CLEAR");
    long s = schedule(null, -100);
    long sp = scheduleSplit(s, 0, -100, cat, null);
    exec("delete from category where id = ?", cat);
    assertEquals(1, count("select count(*) from schedule_split where id = ?", sp));
    assertNull(scalar("select category_id from schedule_split where id = ?", sp));
  }

  @Test
  void deletingAnAccountUsedAsAScheduleSplitTransferTargetIsRefused() throws Exception {
    long acct = account("CANARY_ACCT_XFER_SRC", "bank");
    long target = account("CANARY_ACCT_XFER_TARGET", "bank");
    long s = schedule(acct, -100);
    scheduleSplit(s, 0, -100, null, target);
    assertRejected("delete from account where id = ?", target);
    assertEquals(1, count("select count(*) from account where id = ?", target));
  }

  @Test
  void deletingAScheduleCascadesItsSplitsWithTheirOwnUidTombstones() throws Exception {
    long s = schedule(null, 100);
    long sp = scheduleSplit(s, 0, 100, null, null);
    String sKey = uidOf("schedule", s);
    String spKey = uidOf("schedule_split", sp);
    scheduleException(s, "2024-02-01", "skip", null, null);
    exec("delete from schedule where id = ?", s);
    assertEquals(0, count("select count(*) from schedule_split"));
    assertEquals(0, count("select count(*) from schedule_exception"));
    assertEquals(List.of(sKey), tombstones("schedule"));
    assertEquals(List.of(spKey), tombstones("schedule_split"));
    assertEquals(List.of(), tombstones("schedule_exception"));
  }

  // ---- schedule_exception ----

  @Test
  void scheduleExceptionActionMustBeSkipOrChange() throws Exception {
    long s = schedule(null, 100);
    assertRejected(
        "insert into schedule_exception(schedule_id, occurrence_on, action) values (?, '2024-02-01', 'CANARY_ACTION')",
        s);
    assertRejected(
        "insert into schedule_exception(schedule_id, occurrence_on, action) values (?, '2024-02-01', null)",
        s);
    scheduleException(s, "2024-02-01", "skip", null, null);
    scheduleException(s, "2024-03-01", "change", "2024-03-05", null);
  }

  @Test
  void aSkipHasNoMovedDateAndNoAmount() throws Exception {
    long s = schedule(null, 100);
    assertRejected(
        "insert into schedule_exception(schedule_id, occurrence_on, action, moved_to_on)"
            + " values (?, '2024-02-01', 'skip', '2024-02-02')",
        s);
    assertRejected(
        "insert into schedule_exception(schedule_id, occurrence_on, action, amount_cents)"
            + " values (?, '2024-02-01', 'skip', 5)",
        s);
    scheduleException(s, "2024-02-01", "skip", null, null);
  }

  @Test
  void aChangeNeedsAMovedDateOrAnAmountOrBoth() throws Exception {
    long s = schedule(null, 100);
    assertRejected(
        "insert into schedule_exception(schedule_id, occurrence_on, action)"
            + " values (?, '2024-02-01', 'change')",
        s);
    scheduleException(s, "2024-02-01", "change", "2024-02-03", null);
    scheduleException(s, "2024-03-01", "change", null, -250L);
    scheduleException(s, "2024-04-01", "change", "2024-04-02", 0L);
    assertEquals(3, count("select count(*) from schedule_exception where schedule_id = ?", s));
  }

  @Test
  void scheduleExceptionKeyIsUniqueAndDatesMustBeReal() throws Exception {
    long s = schedule(null, 100);
    scheduleException(s, "2024-02-29", "skip", null, null);
    assertRejected(
        "insert into schedule_exception(schedule_id, occurrence_on, action) values (?, '2024-02-29', 'skip')",
        s);
    assertRejected(
        "insert into schedule_exception(schedule_id, occurrence_on, action) values (?, '2023-02-29', 'skip')",
        s);
    assertRejected(
        "insert into schedule_exception(schedule_id, occurrence_on, action, moved_to_on)"
            + " values (?, '2024-03-01', 'change', '2024-02-30')",
        s);
    assertRejected(
        "insert into schedule_exception(schedule_id, occurrence_on, action) values (999999, '2024-03-01', 'skip')");
  }

  @Test
  void scheduleExceptionKeyColumnsCannotBeUpdatedButOthersCan() throws Exception {
    long s = schedule(null, 100);
    long other = schedule(null, 200);
    scheduleException(s, "2024-02-01", "change", "2024-02-03", null);
    assertRejected(
        "update schedule_exception set occurrence_on = '2024-02-02' where schedule_id = ?", s);
    assertRejected("update schedule_exception set schedule_id = ? where schedule_id = ?", other, s);
    exec("update schedule_exception set moved_to_on = '2024-02-04' where schedule_id = ?", s);
    exec("update schedule_exception set amount_cents = 77 where schedule_id = ?", s);
    assertEquals(
        "2024-02-04",
        scalarText("select moved_to_on from schedule_exception where schedule_id = ?", s));
  }

  @Test
  void deletingAScheduleExceptionRecordsAJsonArrayKeyOfScheduleAndDate() throws Exception {
    long s = schedule(null, 100);
    scheduleException(s, "2024-02-01", "skip", null, null);
    String key = uidOf("schedule", s);
    exec("delete from schedule_exception where schedule_id = ?", s);
    assertEquals(List.of("[\"" + key + "\",\"2024-02-01\"]"), tombstones("schedule_exception"));
  }

  // ---- row times and tombstones ----

  @Test
  void scheduleRowTimesBehaveLikeV1() throws Exception {
    long before = System.currentTimeMillis();
    long s = schedule(null, 100);
    long after = System.currentTimeMillis();
    long created = scalarLong("select created_at_ms from schedule where id = ?", s);
    long updated = scalarLong("select updated_at_ms from schedule where id = ?", s);
    assertEquals(created, updated);
    assertTrue(created >= before && created <= after);
    exec("update schedule set memo = 'CANARY_MEMO' where id = ?", s);
    assertTrue(scalarLong("select updated_at_ms from schedule where id = ?", s) > updated);
    assertEquals(created, scalarLong("select created_at_ms from schedule where id = ?", s));
    exec("update schedule set updated_at_ms = 12345 where id = ?", s);
    assertEquals(12345, scalarLong("select updated_at_ms from schedule where id = ?", s));
  }

  @Test
  void scheduleSplitRowTimesAdvanceOnUpdate() throws Exception {
    long s = schedule(null, 100);
    long sp = scheduleSplit(s, 0, 100, null, null);
    long created = scalarLong("select created_at_ms from schedule_split where id = ?", sp);
    assertTrue(created > 0);
    exec("update schedule_split set memo = 'CANARY_MEMO' where id = ?", sp);
    assertTrue(scalarLong("select updated_at_ms from schedule_split where id = ?", sp) > created);
  }

  @Test
  void scheduleExceptionRowTimeIsSetAndAdvancesOnUpdate() throws Exception {
    long before = System.currentTimeMillis();
    long s = schedule(null, 100);
    scheduleException(s, "2024-02-01", "change", "2024-02-03", null);
    long after = System.currentTimeMillis();
    long t = scalarLong("select updated_at_ms from schedule_exception where schedule_id = ?", s);
    assertTrue(t >= before && t <= after);
    exec("update schedule_exception set amount_cents = 5 where schedule_id = ?", s);
    assertTrue(
        scalarLong("select updated_at_ms from schedule_exception where schedule_id = ?", s) > t);
  }

  @Test
  void deletingAScheduleRecordsItsUidAndATimestamp() throws Exception {
    long s = schedule(null, 100);
    String key = uidOf("schedule", s);
    long before = System.currentTimeMillis();
    exec("delete from schedule where id = ?", s);
    long at =
        scalarLong(
            "select deleted_at_ms from deleted_row where table_name = 'schedule' and row_key = ?",
            key);
    assertTrue(at >= before && at <= System.currentTimeMillis());
    assertEquals(List.of(key), tombstones("schedule"));
  }

  // ---- check views ----

  @Test
  void scheduleTotalsViewReportsSplitsThatDoNotSumToTheAmount() throws Exception {
    long bad = schedule(null, -1_000);
    scheduleSplit(bad, 0, -600, null, null);
    scheduleSplit(bad, 1, -300, null, null);
    List<List<Object>> r =
        rowsLong(
            "select schedule_id, amount_cents, split_count, split_total_cents"
                + " from v_chk_schedule_totals");
    assertEquals(List.of(List.of(bad, -1_000L, 2L, -900L)), r);
  }

  @Test
  void scheduleTotalsViewIgnoresBalancedSchedulesAndSchedulesWithoutSplits() throws Exception {
    long good = schedule(null, -1_000);
    scheduleSplit(good, 0, -600, null, null);
    scheduleSplit(good, 1, -400, null, null);
    schedule(null, -555);
    assertEquals(0, count("select count(*) from v_chk_schedule_totals"));
  }

  @Test
  void scheduleTotalsViewCatchesOffByOneCentAndNegativeParts() throws Exception {
    long s = schedule(null, 1_000);
    scheduleSplit(s, 0, 1_500, null, null);
    scheduleSplit(s, 1, -501, null, null);
    assertEquals(1, count("select count(*) from v_chk_schedule_totals where schedule_id = ?", s));
    exec("update schedule_split set amount_cents = -500 where schedule_id = ? and line_no = 1", s);
    assertEquals(0, count("select count(*) from v_chk_schedule_totals"));
  }

  @Test
  void scheduleTransfersViewReportsASplitTransferringToItsOwnAccount() throws Exception {
    long acct = account("CANARY_ACCT_SAME", "bank");
    long s = schedule(acct, -100);
    long sp = scheduleSplit(s, 0, -100, null, acct);
    List<List<Object>> r =
        rowsLong("select split_id, schedule_id, problem from v_chk_schedule_transfers");
    assertEquals(List.of(List.of(sp, s, "same_account")), r);
  }

  @Test
  void scheduleTransfersViewIgnoresTransfersToAnotherAccountAndSchedulesWithoutAnAccount()
      throws Exception {
    long acct = account("CANARY_ACCT_DIFF_A", "bank");
    long other = account("CANARY_ACCT_DIFF_B", "bank");
    long s = schedule(acct, -100);
    scheduleSplit(s, 0, -100, null, other);
    long noAcct = schedule(null, -100);
    scheduleSplit(noAcct, 0, -100, null, other);
    assertEquals(0, count("select count(*) from v_chk_schedule_transfers"));
  }
}
