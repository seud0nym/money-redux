package io.github.seud0nym.moneyredux.server.imports;

import static io.github.seud0nym.moneyredux.server.db.Tables.BOOK;
import static io.github.seud0nym.moneyredux.server.db.Tables.BUDGET_GROUP;
import static io.github.seud0nym.moneyredux.server.db.Tables.BUDGET_LINE;
import static io.github.seud0nym.moneyredux.server.db.Tables.BUDGET_LINE_MONTH;
import static io.github.seud0nym.moneyredux.server.db.Tables.SAVINGS_GOAL;

import io.github.seud0nym.moneyredux.server.book.Uid;
import io.github.seud0nym.moneyredux.server.imports.ImportException.Reason;
import io.github.seud0nym.moneyredux.server.imports.StagedPlanning.BudgetItem;
import io.github.seud0nym.moneyredux.server.imports.StagedPlanning.BudgetMonth;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The live budget (its start month, groups, lines and custom months) and the savings goals
 * (docs/schema-design.md, 3.7 and 6.1). Leftover budgets, from switching between Essential and
 * Advanced, hold nothing a user sees: they and their groups and lines are counted and dropped. Each
 * line's monthly figure, worked out with Money's rule, must equal staging's.
 */
final class BudgetWriter {

  private final Ctx c;
  private final StagedPlanning p;
  private final Map<Long, Long> categories;
  private final Groupings groupings;

  private final Map<Long, Long> groups = new HashMap<>();
  private Long liveId;

  BudgetWriter(Ctx c, Staged s, Map<Long, Long> categories) {
    this.c = c;
    this.p = s.planning();
    this.categories = categories;
    this.groupings = s.groupings();
  }

  void write() {
    budget();
    groups();
    lines();
    goals();
  }

  private void budget() {
    for (StagedPlanning.Budget b : p.budgets()) {
      if (!b.live()) {
        c.add(ImportCount.BUDGET_LEFTOVER);
        continue;
      }
      // Staging allows one live budget only (a unique index).
      liveId = b.id();
      c.add(ImportCount.BUDGET_SETTINGS_DROPPED);
      if (b.startsOn() != null) {
        LocalDate start = date(b.startsOn(), b.id());
        c.db.update(BOOK).set(BOOK.BUDGET_START_MONTH, (long) start.getMonthValue()).execute();
      }
    }
  }

  private void groups() {
    long order = 0;
    for (StagedPlanning.BudgetGroup g : p.budgetGroups()) {
      if (!Objects.equals(g.budgetId(), liveId)) {
        c.add(ImportCount.BUDGET_LEFTOVER_GROUP);
        continue;
      }
      if ("other".equals(g.kind())) {
        throw Ctx.stop(Reason.BUDGET_GROUP_OTHER, g.id());
      }
      long id =
          c.db
              .insertInto(BUDGET_GROUP)
              .set(BUDGET_GROUP.UID, Uid.next())
              .set(BUDGET_GROUP.KIND, g.kind())
              .set(BUDGET_GROUP.NAME, g.name())
              .set(BUDGET_GROUP.SORT_ORDER, order++)
              .set(BUDGET_GROUP.MNY_ID, g.id())
              .returning(BUDGET_GROUP.ID)
              .fetchOne(BUDGET_GROUP.ID);
      groups.put(g.id(), id);
      c.add(ImportCount.BUDGET_GROUP);
    }
  }

  private void lines() {
    Map<Long, List<BudgetMonth>> byItem = new HashMap<>();
    for (BudgetMonth m : p.budgetMonths()) {
      byItem.computeIfAbsent(m.itemId(), k -> new ArrayList<>()).add(m);
    }
    long wrongMonthly = 0;
    Long firstWrong = null;
    for (BudgetItem item : p.budgetItems()) {
      if (!Objects.equals(item.budgetId(), liveId)) {
        c.add(ImportCount.BUDGET_LEFTOVER_ITEM);
        continue;
      }
      if (!item.custom()
          && (item.amountCents() == null
              || item.frequency() == null
              || item.intervalCount() == null)) {
        throw Ctx.stop(Reason.BUDGET_LINE_INCOMPLETE, item.id());
      }
      if (item.startsOn() != null) {
        date(item.startsOn(), item.id());
      }
      Long category = null;
      if (groupings.contains(item.categoryId())) {
        c.add(ImportCount.BUDGET_LINE_CATEGORY_GROUPING);
      } else if (item.categoryId() != null) {
        category = categories.get(item.categoryId());
        if (category == null) {
          throw Ctx.stop(Reason.CATEGORY_SKIPPED_IN_USE, item.id());
        }
      }
      String name = item.name();
      if (category == null && name == null) {
        name = standIn(item.id());
        c.add(ImportCount.BUDGET_LINE_NAME_STAND_IN);
      }
      if (item.linkedItemId() != null) {
        c.add(ImportCount.BUDGET_LINE_LINK_DROPPED);
      }
      Long group = item.groupId() == null ? null : groups.get(item.groupId());
      if (item.groupId() != null && group == null) {
        throw Ctx.stop(Reason.BUDGET_LINE_GROUP_MISSING, item.id());
      }
      List<BudgetMonth> own = byItem.getOrDefault(item.id(), List.of());
      if (item.monthlyCents() != null && !item.monthlyCents().equals(monthlyCents(item, own))) {
        wrongMonthly++;
        firstWrong = firstWrong == null ? item.id() : firstWrong;
      }
      long id =
          c.db
              .insertInto(BUDGET_LINE)
              .set(BUDGET_LINE.UID, Uid.next())
              .set(BUDGET_LINE.GROUP_ID, group)
              .set(BUDGET_LINE.CATEGORY_ID, category)
              .set(BUDGET_LINE.NAME, name)
              .set(BUDGET_LINE.AMOUNT_CENTS, item.amountCents())
              .set(BUDGET_LINE.FREQUENCY, item.frequency())
              .set(BUDGET_LINE.INTERVAL_COUNT, item.intervalCount())
              .set(BUDGET_LINE.STARTS_ON, item.startsOn())
              .set(BUDGET_LINE.IS_CUSTOM, item.custom() ? 1L : 0L)
              .set(BUDGET_LINE.ALERT_CENTS, item.alertCents())
              .set(BUDGET_LINE.MNY_ID, item.id())
              .returning(BUDGET_LINE.ID)
              .fetchOne(BUDGET_LINE.ID);
      c.add(ImportCount.BUDGET_LINE);
      for (BudgetMonth m : own) {
        c.db
            .insertInto(BUDGET_LINE_MONTH)
            .set(BUDGET_LINE_MONTH.LINE_ID, id)
            .set(BUDGET_LINE_MONTH.MONTH, m.month())
            .set(BUDGET_LINE_MONTH.AMOUNT_CENTS, m.amountCents())
            .execute();
        c.add(ImportCount.BUDGET_LINE_MONTH);
      }
    }
    if (wrongMonthly > 0) {
      throw c.checkFailed(
          "budget_item.monthly_cents", wrongMonthly, firstWrong, Reason.BUDGET_MONTHLY_MISMATCH);
    }
  }

  private void goals() {
    for (StagedPlanning.Goal g : p.goals()) {
      if (g.targetOn() != null) {
        date(g.targetOn(), g.id());
      }
      String name = g.name();
      if (name == null) {
        name = standIn(g.id());
        c.add(ImportCount.SAVINGS_GOAL_NAME_STAND_IN);
      }
      Long target = g.amountCents();
      if (target != null && target <= 0) {
        target = null;
        c.add(ImportCount.SAVINGS_GOAL_TARGET_DROPPED);
      }
      c.db
          .insertInto(SAVINGS_GOAL)
          .set(SAVINGS_GOAL.UID, Uid.next())
          .set(SAVINGS_GOAL.NAME, name)
          .set(SAVINGS_GOAL.TARGET_CENTS, target)
          .set(SAVINGS_GOAL.TARGET_ON, g.targetOn())
          .set(SAVINGS_GOAL.MNY_ID, g.id())
          .execute();
      c.add(ImportCount.SAVINGS_GOAL);
    }
  }

  /**
   * The name given to a line or goal Money left unnamed: its Money id, so the user can find it in
   * Money. Not words, so nothing to translate.
   */
  static String standIn(long mnyId) {
    return "#" + mnyId;
  }

  /** A staged date that must be a real one (staging checks only its shape). */
  private static LocalDate date(String text, long mnyId) {
    try {
      return LocalDate.parse(text);
    } catch (DateTimeParseException e) {
      throw Ctx.stop(Reason.BUDGET_DATE_INVALID, mnyId);
    }
  }

  /**
   * Money's monthly figure for a line, rounded half-up (importer/mny/docs/staging-schema.md,
   * budget_item): custom, the sum of its months / 12; otherwise, for every n periods, daily x
   * 365.25 / n / 12, weekly x 365.25 / (7 n) / 12, twice a month x 2, monthly / n, yearly / (12 n).
   * Null when Money has no figure (once).
   */
  static Long monthlyCents(BudgetItem item, List<BudgetMonth> months) {
    if (item.custom()) {
      long sum = 0;
      for (BudgetMonth m : months) {
        sum = Math.addExact(sum, m.amountCents());
      }
      return div(BigDecimal.valueOf(sum), BigDecimal.valueOf(12));
    }
    BigDecimal a = BigDecimal.valueOf(item.amountCents());
    BigDecimal n = BigDecimal.valueOf(item.intervalCount());
    BigDecimal year = new BigDecimal("365.25");
    return switch (item.frequency()) {
      case "daily" -> div(a.multiply(year), n.multiply(BigDecimal.valueOf(12)));
      case "weekly" -> div(a.multiply(year), n.multiply(BigDecimal.valueOf(84)));
      case "semi_monthly" ->
          item.intervalCount() == 1 ? Math.multiplyExact(item.amountCents(), 2L) : null;
      case "monthly" -> div(a, n);
      case "yearly" -> div(a, n.multiply(BigDecimal.valueOf(12)));
      default -> null;
    };
  }

  private static long div(BigDecimal a, BigDecimal b) {
    return a.divide(b, 0, RoundingMode.HALF_UP).longValueExact();
  }

  // Checks (design 6.2) --------------------------------------------------------------------------

  boolean counts() {
    long stagedGroups =
        p.budgetGroups().stream().filter(g -> Objects.equals(g.budgetId(), liveId)).count();
    List<Long> liveItems =
        p.budgetItems().stream()
            .filter(i -> Objects.equals(i.budgetId(), liveId))
            .map(BudgetItem::id)
            .toList();
    long stagedMonths =
        p.budgetMonths().stream().filter(m -> liveItems.contains(m.itemId())).count();
    return c.same(
            BUDGET_GROUP,
            stagedGroups,
            c.db.fetchCount(BUDGET_GROUP, BUDGET_GROUP.MNY_ID.isNotNull()))
        & c.same(
            BUDGET_LINE,
            liveItems.size(),
            c.db.fetchCount(BUDGET_LINE, BUDGET_LINE.MNY_ID.isNotNull()))
        & c.same(
            BUDGET_LINE_MONTH,
            stagedMonths,
            c.db.fetchCount(
                BUDGET_LINE_MONTH
                    .join(BUDGET_LINE)
                    .on(BUDGET_LINE.ID.eq(BUDGET_LINE_MONTH.LINE_ID)),
                BUDGET_LINE.MNY_ID.isNotNull()))
        & c.same(
            SAVINGS_GOAL,
            p.goals().size(),
            c.db.fetchCount(SAVINGS_GOAL, SAVINGS_GOAL.MNY_ID.isNotNull()));
  }
}
