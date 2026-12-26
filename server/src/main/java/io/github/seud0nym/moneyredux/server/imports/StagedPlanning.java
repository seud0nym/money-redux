package io.github.seud0nym.moneyredux.server.imports;

import static io.github.seud0nym.moneyredux.server.imports.Staged.rows;
import static io.github.seud0nym.moneyredux.server.imports.StagedInvestments.bool;
import static io.github.seud0nym.moneyredux.server.imports.StagedInvestments.lng;
import static io.github.seud0nym.moneyredux.server.imports.StagedInvestments.opt;
import static io.github.seud0nym.moneyredux.server.imports.StagedInvestments.str;

import java.util.List;
import org.jooq.DSLContext;

/**
 * The loans, schedules, budgets and savings goals of a staging file
 * (importer/mny/docs/staging-schema.md), in Money id order. Fixed plain-SQL queries without
 * parameters, as in {@link Staged}.
 */
record StagedPlanning(
    List<Loan> loans,
    List<Schedule> schedules,
    List<ScheduleSplit> scheduleSplits,
    List<Budget> budgets,
    List<BudgetGroup> budgetGroups,
    List<BudgetItem> budgetItems,
    List<BudgetMonth> budgetMonths,
    List<Goal> goals) {

  record Loan(
      long accountId,
      Long annualRateE6,
      Long paymentCents,
      Long balloonCents,
      Long paymentCount,
      Long interestCategoryId) {}

  record Schedule(
      long id,
      Long accountId,
      Long transferAccountId,
      Long payeeId,
      String memo,
      long amountCents,
      String frequency,
      long intervalCount,
      Long monthDay,
      Long monthDay2,
      String startOn,
      String nextDueOn,
      String endOn,
      Long maxOccurrences,
      long occurrencesDone,
      boolean autoEnter,
      boolean active,
      String amountMethod,
      Long estimateCount,
      long autoEnterDays) {}

  record ScheduleSplit(
      long scheduleId,
      long splitNo,
      Long categoryId,
      long amountCents,
      String memo,
      Long transferAccountId) {}

  record Budget(long id, boolean live, String startsOn) {}

  record BudgetGroup(long id, long budgetId, String kind, String name) {}

  record BudgetItem(
      long id,
      long budgetId,
      Long groupId,
      Long categoryId,
      String name,
      Long amountCents,
      boolean custom,
      Long monthlyCents,
      String frequency,
      Long intervalCount,
      String startsOn,
      Long alertCents,
      Long linkedItemId) {}

  record BudgetMonth(long itemId, long month, long amountCents) {}

  record Goal(long id, String name, String targetOn, Long amountCents) {}

  static StagedPlanning read(DSLContext db, Groupings groupings) {
    return new StagedPlanning(
        rows(
                db,
                "LLLLLL",
                "select account_id, annual_rate_e6, payment_cents, balloon_cents, payment_count,"
                    + " interest_category_id from loan order by account_id")
            .map(
                r ->
                    new Loan(
                        lng(r, 0),
                        opt(r, 1),
                        opt(r, 2),
                        opt(r, 3),
                        opt(r, 4),
                        groupings.drop(opt(r, 5), ImportCount.LOAN_CATEGORY_GROUPING))),
        rows(
                db,
                "LLLLSLSLLLSSSLLLLSLL",
                "select id, account_id, transfer_account_id, payee_id, memo, amount_cents,"
                    + " frequency, interval_count, month_day, month_day_2, start_on, next_due_on,"
                    + " end_on, max_occurrences, occurrences_done, auto_enter, is_active,"
                    + " amount_method, estimate_count, auto_enter_days from schedule order by id")
            .map(
                r ->
                    new Schedule(
                        lng(r, 0),
                        opt(r, 1),
                        opt(r, 2),
                        opt(r, 3),
                        str(r, 4),
                        lng(r, 5),
                        str(r, 6),
                        lng(r, 7),
                        opt(r, 8),
                        opt(r, 9),
                        str(r, 10),
                        str(r, 11),
                        str(r, 12),
                        opt(r, 13),
                        lng(r, 14),
                        bool(r, 15),
                        bool(r, 16),
                        str(r, 17),
                        opt(r, 18),
                        lng(r, 19))),
        rows(
                db,
                "LLLLSL",
                "select schedule_id, split_no, category_id, amount_cents, memo, transfer_account_id"
                    + " from schedule_split order by schedule_id, split_no")
            .map(
                r ->
                    new ScheduleSplit(
                        lng(r, 0),
                        lng(r, 1),
                        groupings.drop(opt(r, 2), ImportCount.SCHEDULE_SPLIT_CATEGORY_GROUPING),
                        lng(r, 3),
                        str(r, 4),
                        opt(r, 5))),
        rows(db, "LLS", "select id, is_live, starts_on from budget order by id")
            .map(r -> new Budget(lng(r, 0), bool(r, 1), str(r, 2))),
        rows(db, "LLSS", "select id, budget_id, kind, name from budget_group order by id")
            .map(r -> new BudgetGroup(lng(r, 0), lng(r, 1), str(r, 2), str(r, 3))),
        rows(
                db,
                "LLLLSLLLSLSLL",
                "select id, budget_id, group_id, category_id, name, amount_cents, is_custom,"
                    + " monthly_cents, frequency, interval_count, starts_on, alert_cents,"
                    + " linked_item_id from budget_item order by id")
            .map(
                r ->
                    new BudgetItem(
                        lng(r, 0),
                        lng(r, 1),
                        opt(r, 2),
                        opt(r, 3),
                        str(r, 4),
                        opt(r, 5),
                        bool(r, 6),
                        opt(r, 7),
                        str(r, 8),
                        opt(r, 9),
                        str(r, 10),
                        opt(r, 11),
                        opt(r, 12))),
        rows(
                db,
                "LLL",
                "select item_id, month, amount_cents from budget_item_month order by item_id, month")
            .map(r -> new BudgetMonth(lng(r, 0), lng(r, 1), lng(r, 2))),
        rows(db, "LSSL", "select id, name, target_on, amount_cents from savings_goal order by id")
            .map(r -> new Goal(lng(r, 0), str(r, 1), str(r, 2), opt(r, 3))));
  }
}
