package io.github.seud0nym.moneyredux.server.book;

import java.sql.SQLException;

/**
 * Shared plumbing for the V3 schema tests (schedules, budgets, savings goals, loyalty): insert
 * helpers on top of the V2 ones. Synthetic data only: every name is an obvious canary.
 */
abstract class SchemaV3Support extends SchemaV2Support {

  /** A monthly, every-1, fixed-amount schedule starting 2024-01-01; accountId may be null. */
  long schedule(Long accountId, long amountCents) throws SQLException {
    return insert(
        "insert into schedule(uid, account_id, amount_cents, amount_method, frequency,"
            + " interval_count, start_on) values (?, ?, ?, 'fixed', 'monthly', 1, '2024-01-01')",
        uid(),
        accountId,
        amountCents);
  }

  long scheduleSplit(
      long scheduleId, int lineNo, long amountCents, Long categoryId, Long transferAccountId)
      throws SQLException {
    return insert(
        "insert into schedule_split(uid, schedule_id, line_no, amount_cents, category_id,"
            + " transfer_account_id) values (?, ?, ?, ?, ?, ?)",
        uid(),
        scheduleId,
        lineNo,
        amountCents,
        categoryId,
        transferAccountId);
  }

  void scheduleException(
      long scheduleId, String occurrenceOn, String action, String movedToOn, Long amountCents)
      throws SQLException {
    exec(
        "insert into schedule_exception(schedule_id, occurrence_on, action, moved_to_on,"
            + " amount_cents) values (?, ?, ?, ?, ?)",
        scheduleId,
        occurrenceOn,
        action,
        movedToOn,
        amountCents);
  }

  long budgetGroup(String kind, String name) throws SQLException {
    return insert(
        "insert into budget_group(uid, kind, name, sort_order) values (?, ?, ?, 0)",
        uid(),
        kind,
        name);
  }

  /** A fixed monthly budget line (amount, frequency monthly, every 1). */
  long budgetLine(Long groupId, Long categoryId, String name, long amountCents)
      throws SQLException {
    return insert(
        "insert into budget_line(uid, group_id, category_id, name, amount_cents, frequency,"
            + " interval_count, is_custom) values (?, ?, ?, ?, ?, 'monthly', 1, 0)",
        uid(),
        groupId,
        categoryId,
        name,
        amountCents);
  }

  void budgetLineMonth(long lineId, int month, long amountCents) throws SQLException {
    exec(
        "insert into budget_line_month(line_id, month, amount_cents) values (?, ?, ?)",
        lineId,
        month,
        amountCents);
  }

  long savingsGoal(String name) throws SQLException {
    return insert("insert into savings_goal(uid, name) values (?, ?)", uid(), name);
  }

  long loyaltyProgram(String name) throws SQLException {
    return insert(
        "insert into loyalty_program(uid, name, unit) values (?, ?, 'points')", uid(), name);
  }

  long loyaltyProgramPayee(long programId, long payeeId, long unitsE6, long spendCents)
      throws SQLException {
    return insert(
        "insert into loyalty_program_payee(uid, program_id, payee_id, units_e6, spend_cents)"
            + " values (?, ?, ?, ?, ?)",
        uid(),
        programId,
        payeeId,
        unitsE6,
        spendCents);
  }

  long loyaltyAward(long programId, Long accountId, Long txnId, long unitsE6) throws SQLException {
    return insert(
        "insert into loyalty_award(uid, program_id, account_id, txn_id, awarded_on, units_e6)"
            + " values (?, ?, ?, ?, '2024-03-10', ?)",
        uid(),
        programId,
        accountId,
        txnId,
        unitsE6);
  }
}
