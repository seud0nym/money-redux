package io.github.seud0nym.moneyredux.importer.mny.stage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.seud0nym.moneyredux.importer.mny.StepFailure;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Money budgets to staging. Synthetic rows only. */
class BudgetsTest {

  private static List<String> noSlots() {
    return Collections.nCopies(12, null);
  }

  private static Budgets.ItemRow item(
      long id, Long hcat, Long bkt, String amt, List<String> slots) {
    return new Budgets.ItemRow(
        id, 1L, hcat, "CANARY Item", 0L, amt, slots, bkt, 3L, 1.0, null, -1L, "0.0000", 0L);
  }

  @Test
  void essentialAndAdvancedBudgetsWithGroupsItemsAndGoals() {
    var budgets =
        List.of(new Budgets.BudgetRow(1, 6L, "+10000-02-28T00:00:00", null, 3L, 1.0, 0L, 191L));
    var groups =
        List.of(
            new Budgets.GroupRow(4, 1L, 0L, "CANARY Income"),
            new Budgets.GroupRow(9, 1L, 1L, "CANARY Food"),
            new Budgets.GroupRow(3, 1L, 4L, "CANARY Debt"),
            new Budgets.GroupRow(1, 1L, 5L, "CANARY In"),
            new Budgets.GroupRow(2, 1L, 6L, "CANARY Out"),
            new Budgets.GroupRow(7, 1L, 2L, "CANARY Unseen"),
            new Budgets.GroupRow(8, 99L, 1L, "CANARY Orphan"));
    List<String> slots = new ArrayList<>(noSlots());
    slots.set(11, "-500.0000");
    var items =
        List.of(
            item(1, 137L, 4L, "10723.0000", noSlots()),
            item(8, 176L, 9L, "-300.0000", slots),
            item(9, 555L, 77L, "-1.00", noSlots()));
    var goals =
        List.of(new Budgets.GoalRow(1, "CANARY Goal", "2027-06-30T00:00:00", "5000.0000", 1L));
    var r = Budgets.transform(budgets, groups, items, goals, Set.of(137L, 176L));

    Budgets.Budget b = r.budgets().get(0);
    assertEquals("advanced", b.mode());
    assertEquals(true, b.live(), "bf 6 has the live bit (2)");
    var three =
        Budgets.transform(
            List.of(
                new Budgets.BudgetRow(1, 1L, null, null, 3L, 1.0, 0L, 255L),
                new Budgets.BudgetRow(2, 14L, null, null, 3L, 1.0, 1L, null),
                new Budgets.BudgetRow(3, 12L, null, null, 3L, 1.0, 0L, null)),
            List.of(),
            List.of(),
            List.of(),
            Set.of());
    assertEquals(
        List.of(false, true, false), three.budgets().stream().map(Budgets.Budget::live).toList());
    assertEquals("monthly", b.frequency());
    assertNull(b.startsOn(), "Money's far-future placeholder date is not a date");
    assertEquals(
        "essential",
        Budgets.transform(
                List.of(new Budgets.BudgetRow(1, 2L, null, null, 3L, 1.0, 1L, 934L)),
                List.of(),
                List.of(),
                List.of(),
                Set.of())
            .budgets()
            .get(0)
            .mode());

    assertEquals(
        List.of("income", "expense", "debt", "transfer_in", "transfer_out", "other"),
        r.groups().stream().map(Budgets.Group::kind).toList());
    assertEquals(1, r.groupsSkipped());
    assertEquals(1, r.tally().get(Adjustment.BUDGET_GROUP_TYPE_UNKNOWN));

    assertEquals(1_072_300L, r.items().get(0).amountCents());
    assertEquals(-30_000L, r.items().get(1).amountCents());
    assertEquals(176L, r.items().get(1).categoryId());
    assertNull(r.items().get(0).linkedItemId());
    assertNull(r.items().get(2).categoryId());
    assertNull(r.items().get(2).groupId());
    assertEquals(1, r.tally().get(Adjustment.BUDGET_CATEGORY_MISSING));
    assertEquals(1, r.tally().get(Adjustment.BUDGET_GROUP_MISSING));
    assertEquals(List.of(new Budgets.Month(8, 12, -50_000L)), r.months());

    assertEquals(
        new Budgets.Goal(1, 1L, "CANARY Goal", LocalDate.of(2027, 6, 30), 500_000L),
        r.goals().get(0));
  }

  @Test
  void fractionalCentsFailLoudly() {
    var budgets = List.of(new Budgets.BudgetRow(1, null, null, null, 3L, 1.0, 1L, null));
    assertThrows(
        StepFailure.class,
        () ->
            Budgets.transform(
                budgets,
                List.of(),
                List.of(item(1, null, null, "1.005", noSlots())),
                List.of(),
                Set.of()));
  }

  @Test
  void monthlyFigureMatchesMoneysBudgetScreen() {
    // Synthetic lines as on the sample's Advanced budget screen, with Money's monthly figures.
    assertEquals(-173_929L, Budgets.monthlyCents(false, -40_000L, List.of(), "weekly", 1));
    assertEquals(-27_937L, Budgets.monthlyCents(false, -12_850L, List.of(), "weekly", 2));
    // Every frequency on the later sample, with the monthly figures from Money's screen and Annual
    // Budget report.
    assertEquals(-15_219L, Budgets.monthlyCents(false, -500L, List.of(), "daily", 1));
    assertEquals(-43_482L, Budgets.monthlyCents(false, -20_000L, List.of(), "weekly", 2));
    assertEquals(-21_741L, Budgets.monthlyCents(false, -10_000L, List.of(), "weekly", 2));
    assertEquals(-43_482L, Budgets.monthlyCents(false, -40_000L, List.of(), "weekly", 4));
    assertEquals(-86_964L, Budgets.monthlyCents(false, -20_000L, List.of(), "weekly", 1));
    assertEquals(-100_000L, Budgets.monthlyCents(false, -200_000L, List.of(), "monthly", 2));
    assertEquals(-333_333L, Budgets.monthlyCents(false, -1_000_000L, List.of(), "monthly", 3));
    assertEquals(-50_000L, Budgets.monthlyCents(false, -200_000L, List.of(), "monthly", 4));
    assertEquals(-8_333L, Budgets.monthlyCents(false, -50_000L, List.of(), "monthly", 6));
    assertEquals(-41_667L, Budgets.monthlyCents(false, -500_000L, List.of(), "yearly", 1));
    assertEquals(-41_667L, Budgets.monthlyCents(false, -1_000_000L, List.of(), "yearly", 2));
    assertEquals(-43_000L, Budgets.monthlyCents(false, -21_500L, List.of(), "semi_monthly", 1));
    assertEquals(8_333L, Budgets.monthlyCents(false, 100_000L, List.of(), "yearly", 1));
    assertEquals(-1_000L, Budgets.monthlyCents(false, -1_000L, List.of(), "monthly", 1));
    List<Long> months = new ArrayList<>(Collections.nCopies(12, 0L));
    months.set(0, -200_000L);
    months.set(11, -500_000L);
    assertEquals(
        -58_333L,
        Budgets.monthlyCents(true, -50_000L, months, "monthly", 1),
        "custom ignores the amount");
    assertNull(Budgets.monthlyCents(false, -1_000L, List.of(), "once", 1));
  }

  @Test
  void customItemsAreFlaggedFromBif() {
    var budgets = List.of(new Budgets.BudgetRow(1, 6L, null, null, 3L, 1.0, 0L, 191L));
    List<String> slots = new ArrayList<>(Collections.nCopies(12, "0.0000"));
    slots.set(11, "10000.0000");
    var custom =
        new Budgets.ItemRow(
            35, 1L, null, "CANARY Bonus", 24L, "0.0000", slots, null, 3L, 1.0, null, -1L, null, 0L);
    var r =
        Budgets.transform(
            budgets,
            List.of(),
            List.of(custom, item(1, null, null, "-10.0000", noSlots())),
            List.of(),
            Set.of());
    assertEquals(true, r.items().get(0).custom());
    assertEquals(83_333L, r.items().get(0).monthlyCents());
    assertEquals(12, r.months().size(), "every month that is set, zeros included");
    assertEquals(false, r.items().get(1).custom());
    assertEquals(1, r.tally().get(Adjustment.BUDGET_CUSTOM));
  }
}
