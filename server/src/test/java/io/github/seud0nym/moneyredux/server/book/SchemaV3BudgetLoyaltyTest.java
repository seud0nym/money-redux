package io.github.seud0nym.moneyredux.server.book;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Flyway V3, part 2: budget groups, lines and month amounts, savings goals, and loyalty programs.
 * Schedules are in {@link SchemaV3Test}.
 */
class SchemaV3BudgetLoyaltyTest extends SchemaV3Support {

  // ---- budget_group ----

  @Test
  void budgetGroupKindMustBeKnown() throws Exception {
    String ins = "insert into budget_group(uid, kind, name) values (?, ?, 'CANARY_BG')";
    assertRejected(ins, uid(), "CANARY_KIND");
    assertRejected(ins, uid(), null);
    for (String kind : List.of("income", "expense", "debt", "transfer_in", "transfer_out")) {
      exec(ins, uid(), kind);
    }
    assertEquals(5, count("select count(*) from budget_group"));
  }

  @Test
  void budgetGroupNameIsRequiredNeedNotBeUniqueAndSortOrderDefaultsToZero() throws Exception {
    assertRejected("insert into budget_group(uid, kind, name) values (?, 'income', null)", uid());
    long a = budgetGroup("income", "CANARY_BG_DUP");
    budgetGroup("income", "canary_bg_dup");
    assertEquals(2, count("select count(*) from budget_group where name = 'CANARY_BG_DUP'"));
    exec(
        "insert into budget_group(uid, kind, name) values (?, 'expense', 'CANARY_BG_DEFAULT')",
        uid());
    assertEquals(
        0, scalarLong("select sort_order from budget_group where name = 'CANARY_BG_DEFAULT'"));
    assertRejected("update budget_group set sort_order = null where id = ?", a);
  }

  @Test
  void budgetGroupMnyIdIsUnique() throws Exception {
    long a = budgetGroup("income", "CANARY_BG_MNY_1");
    long b = budgetGroup("income", "CANARY_BG_MNY_2");
    exec("update budget_group set mny_id = 77 where id = ?", a);
    assertRejected("update budget_group set mny_id = 77 where id = ?", b);
  }

  @Test
  void deletingABudgetGroupSetsItsLinesGroupIdToNull() throws Exception {
    long g = budgetGroup("expense", "CANARY_BG_DELETE");
    long cat = category(null, 0, "expense", "CANARY_CAT_BG_DELETE");
    long line = budgetLine(g, cat, null, -10_000);
    exec("delete from budget_group where id = ?", g);
    assertEquals(1, count("select count(*) from budget_line where id = ?", line));
    assertNull(scalar("select group_id from budget_line where id = ?", line));
  }

  // ---- budget_line ----

  @Test
  void budgetLineNeedsACategoryOrAName() throws Exception {
    long cat = category(null, 0, "expense", "CANARY_CAT_LINE_NAME");
    String ins =
        "insert into budget_line(uid, category_id, name, amount_cents, frequency, interval_count)"
            + " values (?, ?, ?, -100, 'monthly', 1)";
    assertRejected(ins, uid(), null, null);
    exec(ins, uid(), cat, null);
    exec(ins, uid(), null, "CANARY_LINE_NAME");
    exec(ins, uid(), cat, "CANARY_LINE_BOTH");
  }

  @Test
  void twoBudgetLinesMayShareOneCategory() throws Exception {
    long cat = category(null, 0, "expense", "CANARY_CAT_LINE_TWICE");
    budgetLine(null, cat, null, -100);
    budgetLine(null, cat, null, -200);
    assertEquals(2, count("select count(*) from budget_line where category_id = ?", cat));
  }

  @Test
  void budgetLineAmountIsRequiredUnlessTheLineIsCustom() throws Exception {
    long cat = category(null, 0, "expense", "CANARY_CAT_LINE_AMT");
    String ins =
        "insert into budget_line(uid, category_id, amount_cents, frequency, interval_count,"
            + " is_custom) values (?, ?, ?, 'monthly', 1, ?)";
    assertRejected(ins, uid(), cat, null, 0);
    exec(ins, uid(), cat, null, 1);
    exec(ins, uid(), cat, -500, 0);
    exec(ins, uid(), cat, 0, 0);
    exec(ins, uid(), cat, 700, 1);
  }

  @Test
  void budgetLineFrequencyAndIntervalAreRequiredUnlessTheLineIsCustom() throws Exception {
    long cat = category(null, 0, "expense", "CANARY_CAT_LINE_FREQ");
    String ins =
        "insert into budget_line(uid, category_id, amount_cents, frequency, interval_count,"
            + " is_custom) values (?, ?, -100, ?, ?, ?)";
    assertRejected(ins, uid(), cat, null, 1, 0);
    assertRejected(ins, uid(), cat, "monthly", null, 0);
    assertRejected(ins, uid(), cat, null, null, 0);
    exec(ins, uid(), cat, null, null, 1);
    exec(ins, uid(), cat, "yearly", 1, 0);
  }

  @Test
  void budgetLineFrequencyMustBeKnownAndIntervalAtLeastOne() throws Exception {
    long cat = category(null, 0, "expense", "CANARY_CAT_LINE_ENUM");
    String ins =
        "insert into budget_line(uid, category_id, amount_cents, frequency, interval_count)"
            + " values (?, ?, -100, ?, ?)";
    assertRejected(ins, uid(), cat, "CANARY_FREQ", 1);
    assertRejected(ins, uid(), cat, "monthly", 0);
    assertRejected(ins, uid(), cat, "monthly", -1);
    for (String f : List.of("once", "daily", "weekly", "semi_monthly", "monthly", "yearly")) {
      exec(ins, uid(), cat, f, 1);
    }
    exec(ins, uid(), cat, "monthly", 3);
  }

  @Test
  void budgetLineStartsOnMustBeARealDateAndIsCustomMustBeAFlag() throws Exception {
    long cat = category(null, 0, "expense", "CANARY_CAT_LINE_DATE");
    long line = budgetLine(null, cat, null, -100);
    assertRejected("update budget_line set starts_on = '2023-02-29' where id = ?", line);
    exec("update budget_line set starts_on = '2024-02-29' where id = ?", line);
    exec("update budget_line set starts_on = null where id = ?", line);
    assertRejected("update budget_line set is_custom = 2 where id = ?", line);
    assertRejected("update budget_line set is_custom = null where id = ?", line);
    exec("update budget_line set alert_cents = 5000 where id = ?", line);
    exec("update budget_line set alert_cents = null where id = ?", line);
  }

  @Test
  void budgetLineMnyIdIsUnique() throws Exception {
    long cat = category(null, 0, "expense", "CANARY_CAT_LINE_MNY");
    long a = budgetLine(null, cat, null, -1);
    long b = budgetLine(null, cat, null, -2);
    exec("update budget_line set mny_id = 88 where id = ?", a);
    assertRejected("update budget_line set mny_id = 88 where id = ?", b);
  }

  @Test
  void deletingACategoryUsedByABudgetLineIsRefused() throws Exception {
    long cat = category(null, 0, "expense", "CANARY_CAT_LINE_RESTRICT");
    budgetLine(null, cat, null, -100);
    assertRejected("delete from category where id = ?", cat);
    assertEquals(1, count("select count(*) from category where id = ?", cat));
  }

  @Test
  void budgetLineRequiresAnExistingGroupAndCategory() throws Exception {
    long cat = category(null, 0, "expense", "CANARY_CAT_LINE_FK");
    String ins =
        "insert into budget_line(uid, group_id, category_id, amount_cents, frequency,"
            + " interval_count) values (?, ?, ?, -1, 'monthly', 1)";
    assertRejected(ins, uid(), 999999, cat);
    assertRejected(ins, uid(), null, 999999);
    exec(ins, uid(), null, cat);
  }

  @Test
  void deletingABudgetLineRecordsItsUidAndCascadesMonthsWithoutMonthTombstones() throws Exception {
    long cat = category(null, 0, "expense", "CANARY_CAT_LINE_TOMB");
    long line = budgetLine(null, cat, null, -100);
    budgetLineMonth(line, 3, -50);
    String key = uidOf("budget_line", line);
    exec("delete from budget_line where id = ?", line);
    assertEquals(0, count("select count(*) from budget_line_month"));
    assertEquals(List.of(key), tombstones("budget_line"));
    assertEquals(List.of(), tombstones("budget_line_month"));
  }

  @Test
  void budgetLineRowTimesBehaveLikeV1() throws Exception {
    long cat = category(null, 0, "expense", "CANARY_CAT_LINE_TIMES");
    long before = System.currentTimeMillis();
    long line = budgetLine(null, cat, null, -100);
    long after = System.currentTimeMillis();
    long created = scalarLong("select created_at_ms from budget_line where id = ?", line);
    long updated = scalarLong("select updated_at_ms from budget_line where id = ?", line);
    assertEquals(created, updated);
    assertTrue(created >= before && created <= after);
    exec("update budget_line set name = 'CANARY_RENAMED' where id = ?", line);
    assertTrue(scalarLong("select updated_at_ms from budget_line where id = ?", line) > updated);
  }

  // ---- budget_line_month ----

  @Test
  void budgetLineMonthMustBeOneToTwelveAndUniquePerLine() throws Exception {
    long cat = category(null, 0, "expense", "CANARY_CAT_MONTH");
    long line = budgetLine(null, cat, null, -100);
    String ins = "insert into budget_line_month(line_id, month, amount_cents) values (?, ?, ?)";
    assertRejected(ins, line, 0, 1);
    assertRejected(ins, line, 13, 1);
    assertRejected(ins, line, -1, 1);
    assertRejected(ins, line, 1, null);
    assertRejected(ins, 999999, 1, 1);
    budgetLineMonth(line, 1, -100);
    budgetLineMonth(line, 12, 0);
    assertRejected(ins, line, 1, 5);
    assertEquals(2, count("select count(*) from budget_line_month where line_id = ?", line));
  }

  @Test
  void budgetLineMonthKeyColumnsCannotBeUpdatedButAmountCan() throws Exception {
    long cat = category(null, 0, "expense", "CANARY_CAT_MONTH_KEY");
    long line = budgetLine(null, cat, null, -100);
    long other = budgetLine(null, cat, null, -200);
    budgetLineMonth(line, 3, -50);
    assertRejected("update budget_line_month set month = 4 where line_id = ?", line);
    assertRejected("update budget_line_month set line_id = ? where line_id = ?", other, line);
    exec("update budget_line_month set amount_cents = -75 where line_id = ?", line);
    assertEquals(
        -75, scalarLong("select amount_cents from budget_line_month where line_id = ?", line));
  }

  @Test
  void budgetLineMonthRowTimeIsSetAndAdvancesOnUpdate() throws Exception {
    long cat = category(null, 0, "expense", "CANARY_CAT_MONTH_TIME");
    long line = budgetLine(null, cat, null, -100);
    long before = System.currentTimeMillis();
    budgetLineMonth(line, 6, -50);
    long after = System.currentTimeMillis();
    long t = scalarLong("select updated_at_ms from budget_line_month where line_id = ?", line);
    assertTrue(t >= before && t <= after);
    exec("update budget_line_month set amount_cents = -60 where line_id = ?", line);
    assertTrue(
        scalarLong("select updated_at_ms from budget_line_month where line_id = ?", line) > t);
  }

  @Test
  void deletingABudgetLineMonthRecordsAJsonArrayKeyWithTheMonthAsANumber() throws Exception {
    long cat = category(null, 0, "expense", "CANARY_CAT_MONTH_TOMB");
    long line = budgetLine(null, cat, null, -100);
    budgetLineMonth(line, 3, -50);
    String key = uidOf("budget_line", line);
    exec("delete from budget_line_month where line_id = ?", line);
    assertEquals(List.of("[\"" + key + "\",3]"), tombstones("budget_line_month"));
  }

  // ---- savings_goal ----

  @Test
  void savingsGoalNeedsANameAndAPositiveTargetWhenOneIsGiven() throws Exception {
    assertRejected("insert into savings_goal(uid, name) values (?, null)", uid());
    long g = savingsGoal("CANARY_GOAL");
    assertRejected("update savings_goal set target_cents = 0 where id = ?", g);
    assertRejected("update savings_goal set target_cents = -100 where id = ?", g);
    exec("update savings_goal set target_cents = 1 where id = ?", g);
    exec("update savings_goal set target_cents = 5000000 where id = ?", g);
    exec("update savings_goal set target_cents = null where id = ?", g);
  }

  @Test
  void savingsGoalTargetDateMustBeARealDateAndMnyIdUnique() throws Exception {
    long g = savingsGoal("CANARY_GOAL_DATE");
    long h = savingsGoal("CANARY_GOAL_DATE_2");
    assertRejected("update savings_goal set target_on = '2024-02-30' where id = ?", g);
    exec("update savings_goal set target_on = '2024-12-31' where id = ?", g);
    exec("update savings_goal set target_on = null where id = ?", g);
    exec("update savings_goal set mny_id = 99 where id = ?", g);
    assertRejected("update savings_goal set mny_id = 99 where id = ?", h);
  }

  @Test
  void deletingAnAccountClearsSavingsGoalAccount() throws Exception {
    long acct = account("CANARY_ACCT_GOAL", "bank");
    long g = savingsGoal("CANARY_GOAL_ACCT");
    exec("update savings_goal set account_id = ? where id = ?", acct, g);
    assertRejected("update savings_goal set account_id = 999999 where id = ?", g);
    exec("delete from account where id = ?", acct);
    assertEquals(1, count("select count(*) from savings_goal where id = ?", g));
    assertNull(scalar("select account_id from savings_goal where id = ?", g));
  }

  @Test
  void savingsGoalRowTimesAndTombstone() throws Exception {
    long g = savingsGoal("CANARY_GOAL_TIMES");
    long created = scalarLong("select created_at_ms from savings_goal where id = ?", g);
    long updated = scalarLong("select updated_at_ms from savings_goal where id = ?", g);
    assertTrue(created > 0);
    assertEquals(created, updated);
    exec("update savings_goal set notes = 'CANARY_NOTE' where id = ?", g);
    assertTrue(scalarLong("select updated_at_ms from savings_goal where id = ?", g) > updated);
    String key = uidOf("savings_goal", g);
    exec("delete from savings_goal where id = ?", g);
    assertEquals(List.of(key), tombstones("savings_goal"));
  }

  // ---- loyalty_program ----

  @Test
  void loyaltyProgramUnitMustBeKnown() throws Exception {
    String ins = "insert into loyalty_program(uid, name, unit) values (?, ?, ?)";
    assertRejected(ins, uid(), "CANARY_LP_UNIT_BAD", "CANARY_UNIT");
    assertRejected(ins, uid(), "CANARY_LP_UNIT_NULL", null);
    exec(ins, uid(), "CANARY_LP_POINTS", "points");
    exec(ins, uid(), "CANARY_LP_MILES", "miles");
    exec(ins, uid(), "CANARY_LP_OTHER", "other");
  }

  @Test
  void loyaltyProgramNameIsRequiredAndUniqueIgnoringCase() throws Exception {
    assertRejected(
        "insert into loyalty_program(uid, name, unit) values (?, null, 'points')", uid());
    loyaltyProgram("CANARY_LP_UNIQUE");
    assertRejected(
        "insert into loyalty_program(uid, name, unit) values (?, 'canary_lp_unique', 'points')",
        uid());
    assertRejected(
        "insert into loyalty_program(uid, name, unit) values (?, 'CANARY_LP_UNIQUE', 'miles')",
        uid());
  }

  @Test
  void loyaltyProgramExpiryMonthsAndFlagsAndMnyId() throws Exception {
    long p = loyaltyProgram("CANARY_LP_COLS");
    long q = loyaltyProgram("CANARY_LP_COLS_2");
    assertEquals(0, scalarLong("select is_closed from loyalty_program where id = ?", p));
    assertRejected("update loyalty_program set expiry_months = 0 where id = ?", p);
    assertRejected("update loyalty_program set expiry_months = -3 where id = ?", p);
    exec("update loyalty_program set expiry_months = 1 where id = ?", p);
    exec("update loyalty_program set expiry_months = null where id = ?", p);
    assertRejected("update loyalty_program set is_closed = 2 where id = ?", p);
    assertRejected("update loyalty_program set is_closed = null where id = ?", p);
    exec("update loyalty_program set is_closed = 1 where id = ?", p);
    exec("update loyalty_program set member_number = 'CANARY_MEMBER_000' where id = ?", p);
    exec("update loyalty_program set mny_id = 55 where id = ?", p);
    assertRejected("update loyalty_program set mny_id = 55 where id = ?", q);
  }

  @Test
  void deletingALoyaltyProgramCascadesPayeesAndAwardsAndClearsAccountLink() throws Exception {
    long prog = loyaltyProgram("CANARY_LP_CASCADE");
    long payee = payee("CANARY_PAYEE_LP_CASCADE");
    long acct = account("CANARY_ACCT_LP_CASCADE", "bank");
    exec("update account set loyalty_program_id = ? where id = ?", prog, acct);
    long lpp = loyaltyProgramPayee(prog, payee, 1_000_000, 100);
    long award = loyaltyAward(prog, acct, null, 5_000_000);
    String progKey = uidOf("loyalty_program", prog);
    String lppKey = uidOf("loyalty_program_payee", lpp);
    String awardKey = uidOf("loyalty_award", award);
    exec("delete from loyalty_program where id = ?", prog);
    assertEquals(0, count("select count(*) from loyalty_program_payee"));
    assertEquals(0, count("select count(*) from loyalty_award"));
    assertEquals(1, count("select count(*) from account where id = ?", acct));
    assertNull(scalar("select loyalty_program_id from account where id = ?", acct));
    assertEquals(1, count("select count(*) from payee where id = ?", payee));
    assertEquals(List.of(progKey), tombstones("loyalty_program"));
    assertEquals(List.of(lppKey), tombstones("loyalty_program_payee"));
    assertEquals(List.of(awardKey), tombstones("loyalty_award"));
  }

  @Test
  void accountLoyaltyProgramMustExist() throws Exception {
    long acct = account("CANARY_ACCT_LP_FK", "bank");
    assertRejected("update account set loyalty_program_id = 999999 where id = ?", acct);
  }

  // ---- loyalty_program_payee ----

  @Test
  void loyaltyProgramPayeeUnitsAndSpendMustBePositive() throws Exception {
    long prog = loyaltyProgram("CANARY_LP_PAYEE_POS");
    long payee = payee("CANARY_PAYEE_LP_POS");
    String ins =
        "insert into loyalty_program_payee(uid, program_id, payee_id, units_e6, spend_cents)"
            + " values (?, ?, ?, ?, ?)";
    assertRejected(ins, uid(), prog, payee, 0, 100);
    assertRejected(ins, uid(), prog, payee, -1, 100);
    assertRejected(ins, uid(), prog, payee, 1, 0);
    assertRejected(ins, uid(), prog, payee, 1, -100);
    assertRejected(ins, uid(), prog, payee, null, 100);
    assertRejected(ins, uid(), prog, payee, 1, null);
    exec(ins, uid(), prog, payee, 1, 1);
  }

  @Test
  void loyaltyProgramPayeeIsUniquePerProgramAndPayee() throws Exception {
    long p1 = loyaltyProgram("CANARY_LP_PAYEE_UNIQ_1");
    long p2 = loyaltyProgram("CANARY_LP_PAYEE_UNIQ_2");
    long y1 = payee("CANARY_PAYEE_UNIQ_1");
    long y2 = payee("CANARY_PAYEE_UNIQ_2");
    loyaltyProgramPayee(p1, y1, 1, 1);
    assertRejected(
        "insert into loyalty_program_payee(uid, program_id, payee_id, units_e6, spend_cents)"
            + " values (?, ?, ?, 1, 1)",
        uid(),
        p1,
        y1);
    loyaltyProgramPayee(p1, y2, 1, 1);
    loyaltyProgramPayee(p2, y1, 1, 1);
  }

  @Test
  void deletingAPayeeCascadesLoyaltyProgramPayeeRows() throws Exception {
    long prog = loyaltyProgram("CANARY_LP_PAYEE_DEL");
    long payee = payee("CANARY_PAYEE_LP_DEL");
    long lpp = loyaltyProgramPayee(prog, payee, 1, 1);
    String key = uidOf("loyalty_program_payee", lpp);
    exec("delete from payee where id = ?", payee);
    assertEquals(0, count("select count(*) from loyalty_program_payee"));
    assertEquals(1, count("select count(*) from loyalty_program where id = ?", prog));
    assertEquals(List.of(key), tombstones("loyalty_program_payee"));
  }

  // ---- loyalty_award ----

  @Test
  void loyaltyAwardAllowsNegativeUnitsForRedemptionsAndZero() throws Exception {
    long prog = loyaltyProgram("CANARY_LP_AWARD_SIGN");
    loyaltyAward(prog, null, null, 5_000_000);
    loyaltyAward(prog, null, null, -2_000_000);
    loyaltyAward(prog, null, null, 0);
    assertEquals(
        3_000_000,
        scalarLong("select sum(units_e6) from loyalty_award where program_id = ?", prog));
    assertRejected(
        "insert into loyalty_award(uid, program_id, awarded_on, units_e6)"
            + " values (?, ?, '2024-03-10', null)",
        uid(),
        prog);
  }

  @Test
  void loyaltyAwardDatesMustBeRealAndAwardedOnIsRequired() throws Exception {
    long prog = loyaltyProgram("CANARY_LP_AWARD_DATE");
    long a = loyaltyAward(prog, null, null, 1);
    assertRejected("update loyalty_award set awarded_on = '2024-02-30' where id = ?", a);
    assertRejected("update loyalty_award set awarded_on = null where id = ?", a);
    assertRejected("update loyalty_award set expires_on = '2023-02-29' where id = ?", a);
    exec("update loyalty_award set expires_on = '2024-02-29' where id = ?", a);
    exec("update loyalty_award set expires_on = null where id = ?", a);
    assertEquals(0, scalarLong("select is_expiry_entered from loyalty_award where id = ?", a));
    assertRejected("update loyalty_award set is_expiry_entered = 2 where id = ?", a);
    exec("update loyalty_award set is_expiry_entered = 1 where id = ?", a);
  }

  @Test
  void loyaltyAwardRequiresAnExistingProgramAndMnyIdIsUnique() throws Exception {
    long prog = loyaltyProgram("CANARY_LP_AWARD_FK");
    assertRejected(
        "insert into loyalty_award(uid, program_id, awarded_on, units_e6)"
            + " values (?, 999999, '2024-03-10', 1)",
        uid());
    assertRejected(
        "insert into loyalty_award(uid, program_id, awarded_on, units_e6)"
            + " values (?, null, '2024-03-10', 1)",
        uid());
    long a = loyaltyAward(prog, null, null, 1);
    long b = loyaltyAward(prog, null, null, 2);
    exec("update loyalty_award set mny_id = 66 where id = ?", a);
    assertRejected("update loyalty_award set mny_id = 66 where id = ?", b);
  }

  @Test
  void deletingATxnSetsLoyaltyAwardTxnIdToNull() throws Exception {
    long prog = loyaltyProgram("CANARY_LP_AWARD_TXN");
    long acct = account("CANARY_ACCT_AWARD_TXN", "bank");
    long t = standardTxn(acct, "2024-03-10", -1_000);
    long a = loyaltyAward(prog, acct, t, 10_000_000);
    exec("delete from txn where id = ?", t);
    assertEquals(1, count("select count(*) from loyalty_award where id = ?", a));
    assertNull(scalar("select txn_id from loyalty_award where id = ?", a));
    assertEquals(acct, scalarLong("select account_id from loyalty_award where id = ?", a));
  }

  @Test
  void deletingAnAccountSetsLoyaltyAwardAccountIdToNull() throws Exception {
    long prog = loyaltyProgram("CANARY_LP_AWARD_ACCT");
    long acct = account("CANARY_ACCT_AWARD_ACCT", "bank");
    long a = loyaltyAward(prog, acct, null, 1);
    exec("delete from account where id = ?", acct);
    assertEquals(1, count("select count(*) from loyalty_award where id = ?", a));
    assertNull(scalar("select account_id from loyalty_award where id = ?", a));
  }

  @Test
  void loyaltyAwardRowTimesAndTombstone() throws Exception {
    long prog = loyaltyProgram("CANARY_LP_AWARD_TIMES");
    long a = loyaltyAward(prog, null, null, 1);
    long created = scalarLong("select created_at_ms from loyalty_award where id = ?", a);
    long updated = scalarLong("select updated_at_ms from loyalty_award where id = ?", a);
    assertTrue(created > 0);
    assertEquals(created, updated);
    exec("update loyalty_award set memo = 'CANARY_MEMO' where id = ?", a);
    assertTrue(scalarLong("select updated_at_ms from loyalty_award where id = ?", a) > updated);
    String key = uidOf("loyalty_award", a);
    exec("delete from loyalty_award where id = ?", a);
    assertEquals(List.of(key), tombstones("loyalty_award"));
  }
}
