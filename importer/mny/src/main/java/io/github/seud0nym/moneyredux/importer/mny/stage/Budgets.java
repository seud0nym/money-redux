package io.github.seud0nym.moneyredux.importer.mny.stage;

import io.github.seud0nym.moneyredux.importer.mny.Reason;
import io.github.seud0nym.moneyredux.importer.mny.Step;
import io.github.seud0nym.moneyredux.importer.mny.StepFailure;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * BGT, BGT_BKT, BGT_ITM and SAV_GOAL rows to staging budgets, budget groups, items, item slots and savings goals.
 * Pure. Verified on synthetic samples (2026-12-04): the Essential and Advanced set-ups differ only in
 * {@code BGT.fSimple} (1 Essential, 0 Advanced); the items are the same rows. {@code BGT_ITM.bif} bit 16 marks a custom
 * item whose amounts are by calendar month in {@code amt1..amt12} (1 = January); bit 8 marks a subcategory line.
 * Money's monthly figure for an item was matched to the cent against its budget screens (see {@link #monthlyCents}).
 */
public final class Budgets {

    public record BudgetRow(long hbgt, Long bf, String dtStart, String dtEnd, Long frq, Double cFrqInst, Long fSimple,
                            Long grfBgtStep) { }

    public record GroupRow(long hbgtbkt, Long hbgt, Long bbt, String name) { }

    /** {@code slots}: BGT_ITM.amt1..amt12 as stored (12 entries, any null). */
    public record ItemRow(long hbgtitm, Long hbgt, Long hcat, String name, Long bif, String amtPerFrq,
                          List<String> slots, Long hbgtbkt, Long frq, Double cFrqInst, String dt, Long hbgtitmLink,
                          String amtAlert, Long grfFlags) { }

    public record GoalRow(long hsavgoal, String name, String dt, String amt, Long hbgt) { }

    public record Budget(long id, String mode, boolean live, String frequency, Integer intervalCount, LocalDate startsOn,
                         LocalDate endsOn, Long srcFlags, Long srcSteps, Long srcFrq, Double srcFrqInst) { }

    public record Group(long id, long budgetId, String kind, String name, Long srcType) { }

    public record Item(long id, long budgetId, Long groupId, Long categoryId, String name, Long amountCents,
                       boolean custom, Long monthlyCents, String frequency, Integer intervalCount, LocalDate startsOn,
                       Long alertCents, Long linkedItemId, Long srcType, Long srcFlags, Long srcFrq,
                       Double srcFrqInst) { }

    /** {@code month}: calendar month, 1 = January. */
    public record Month(long itemId, int month, long amountCents) { }

    /** BGT.bf bit: the live budget (one per file; others are left over from switching Essential and Advanced). */
    public static final long BF_LIVE = 2;

    /** BGT_ITM.bif bit: the item's amounts are entered by month. */
    public static final long BIF_CUSTOM = 16;

    public record Goal(long id, Long budgetId, String name, LocalDate targetOn, Long amountCents) { }

    public record Result(List<Budget> budgets, List<Group> groups, List<Item> items, List<Month> months,
                         List<Goal> goals, int groupsSkipped, int itemsSkipped, Tally tally) { }

    private Budgets() {
    }

    /** Group kind for BGT_BKT.bbt; codes 2 and 3 have not been seen and stage as 'other'. */
    static String groupKind(Long bbt) {
        if (bbt == null) {
            return "other";
        }
        return switch (bbt.intValue()) {
            case 0 -> "income";
            case 1 -> "expense";
            case 4 -> "debt";
            case 5 -> "transfer_in";
            case 6 -> "transfer_out";
            default -> "other";
        };
    }

    /**
     * Money's monthly figure for an item, in cents, rounded half-up; null when not known. Custom: the sum of the
     * months / 12. Otherwise from the amount per period, for every n periods: daily: x 365.25 / n / 12; weekly:
     * x 365.25 / (7 n) / 12; twice a month: x 2; monthly (quarterly is monthly x 3, twice a year monthly x 6): / n;
     * yearly: / (12 n). Matched to the cent against Money's budget screen and Annual Budget report on the user's
     * synthetic samples (2026-12-04): daily, weekly, every other week, every four weeks, monthly, every other month,
     * quarterly, every four months, twice a year, yearly, every other year and custom budget lines; twice a month on a
     * bill line.
     */
    public static Long monthlyCents(boolean custom, Long amountCents, List<Long> monthCents, String frequency,
                                    Integer intervalCount) {
        if (custom) {
            long sum = 0;
            for (Long m : monthCents) {
                sum += m == null ? 0 : m;
            }
            return div(BigDecimal.valueOf(sum), BigDecimal.valueOf(12));
        }
        if (amountCents == null || frequency == null || intervalCount == null) {
            return null;
        }
        if (intervalCount < 1) {
            return null;
        }
        BigDecimal a = BigDecimal.valueOf(amountCents);
        BigDecimal n = BigDecimal.valueOf(intervalCount);
        BigDecimal days = new BigDecimal("365.25");
        return switch (frequency) {
            case "daily" -> div(a.multiply(days), n.multiply(BigDecimal.valueOf(12)));
            case "weekly" -> div(a.multiply(days), n.multiply(BigDecimal.valueOf(84)));
            case "semi_monthly" -> intervalCount == 1 ? amountCents * 2 : null;
            case "monthly" -> div(a, n);
            case "yearly" -> div(a, n.multiply(BigDecimal.valueOf(12)));
            default -> null;
        };
    }

    private static long div(BigDecimal a, BigDecimal b) {
        return a.divide(b, 0, RoundingMode.HALF_UP).longValueExact();
    }

    public static Result transform(List<BudgetRow> budgetRows, List<GroupRow> groupRows, List<ItemRow> itemRows,
                                   List<GoalRow> goalRows, Set<Long> categoryIds) {
        Tally tally = new Tally();
        List<Budget> budgets = new ArrayList<>();
        Set<Long> budgetIds = new HashSet<>();
        for (BudgetRow r : budgetRows) {
            if (!budgetIds.add(r.hbgt())) {
                throw StepFailure.of(Step.TRANSFORM, Reason.DUPLICATE_ID).id(r.hbgt());
            }
            ScheduleRules.Frequency f = ScheduleRules.frequency(r.frq(), r.cFrqInst());
            if (f == null) {
                tally.add(Adjustment.BUDGET_FREQUENCY_UNKNOWN);
            }
            String mode = r.fSimple() != null && r.fSimple() != 0 ? "essential" : "advanced";
            boolean live = r.bf() != null && (r.bf() & BF_LIVE) != 0;
            budgets.add(new Budget(r.hbgt(), mode, live, f == null ? null : f.frequency(),
                    f == null ? null : f.intervalCount(), MoneyValues.usableDate(r.dtStart()),
                    MoneyValues.usableDate(r.dtEnd()), r.bf(), r.grfBgtStep(), r.frq(), r.cFrqInst()));
        }

        List<Group> groups = new ArrayList<>();
        Set<Long> groupIds = new HashSet<>();
        int groupsSkipped = 0;
        for (GroupRow r : groupRows) {
            if (r.hbgt() == null || !budgetIds.contains(r.hbgt())) {
                tally.add(Adjustment.BUDGET_ORPHAN);
                groupsSkipped++;
                continue;
            }
            if (!groupIds.add(r.hbgtbkt())) {
                throw StepFailure.of(Step.TRANSFORM, Reason.DUPLICATE_ID).id(r.hbgtbkt());
            }
            String kind = groupKind(r.bbt());
            if (kind.equals("other")) {
                tally.add(Adjustment.BUDGET_GROUP_TYPE_UNKNOWN);
            }
            String name = MoneyValues.clean(r.name());
            groups.add(new Group(r.hbgtbkt(), r.hbgt(), kind, name == null ? "" : name, r.bbt()));
        }

        List<Item> items = new ArrayList<>();
        List<Month> months = new ArrayList<>();
        Set<Long> itemIds = new HashSet<>();
        int itemsSkipped = 0;
        for (ItemRow r : itemRows) {
            if (r.hbgt() == null || !budgetIds.contains(r.hbgt())) {
                tally.add(Adjustment.BUDGET_ORPHAN);
                itemsSkipped++;
                continue;
            }
            if (!itemIds.add(r.hbgtitm())) {
                throw StepFailure.of(Step.TRANSFORM, Reason.DUPLICATE_ID).id(r.hbgtitm());
            }
            Long cat = null;
            if (r.hcat() != null && r.hcat() >= 0) {
                if (categoryIds.contains(r.hcat())) {
                    cat = r.hcat();
                } else {
                    tally.add(Adjustment.BUDGET_CATEGORY_MISSING);
                }
            }
            Long group = null;
            if (r.hbgtbkt() != null && r.hbgtbkt() >= 0) {
                if (groupIds.contains(r.hbgtbkt())) {
                    group = r.hbgtbkt();
                } else {
                    tally.add(Adjustment.BUDGET_GROUP_MISSING);
                }
            }
            ScheduleRules.Frequency f = ScheduleRules.frequency(r.frq(), r.cFrqInst());
            if (f == null) {
                tally.add(Adjustment.BUDGET_FREQUENCY_UNKNOWN);
            }
            Long link = r.hbgtitmLink() != null && r.hbgtitmLink() >= 0 ? r.hbgtitmLink() : null;
            boolean custom = r.bif() != null && (r.bif() & BIF_CUSTOM) != 0;
            List<Long> monthCents = new ArrayList<>();
            for (int i = 0; i < r.slots().size(); i++) {
                Long v = cents(r.slots().get(i), r.hbgtitm());
                monthCents.add(v);
                if (v != null) {
                    months.add(new Month(r.hbgtitm(), i + 1, v));
                }
            }
            if (custom) {
                tally.add(Adjustment.BUDGET_CUSTOM);
            }
            Long amount = cents(r.amtPerFrq(), r.hbgtitm());
            String freq = f == null ? null : f.frequency();
            Integer n = f == null ? null : f.intervalCount();
            Long monthly = monthlyCents(custom, amount, monthCents, freq, n);
            if (monthly == null) {
                tally.add(Adjustment.BUDGET_MONTHLY_UNKNOWN);
            }
            items.add(new Item(r.hbgtitm(), r.hbgt(), group, cat, MoneyValues.clean(r.name()), amount, custom,
                    monthly, freq, n, MoneyValues.usableDate(r.dt()), cents(r.amtAlert(), r.hbgtitm()), link,
                    r.bif(), r.grfFlags(), r.frq(), r.cFrqInst()));
        }

        List<Goal> goals = new ArrayList<>();
        for (GoalRow r : goalRows) {
            Long b = r.hbgt() != null && budgetIds.contains(r.hbgt()) ? r.hbgt() : null;
            goals.add(new Goal(r.hsavgoal(), b, MoneyValues.clean(r.name()), MoneyValues.usableDate(r.dt()),
                    cents(r.amt(), r.hsavgoal())));
        }
        return new Result(budgets, groups, items, months, goals, groupsSkipped, itemsSkipped, tally);
    }

    private static Long cents(String decimal, long id) {
        if (decimal == null) {
            return null;
        }
        try {
            return MoneyValues.cents(decimal);
        } catch (ArithmeticException | NumberFormatException e) {
            throw StepFailure.of(Step.TRANSFORM, Reason.AMOUNT_NOT_WHOLE_CENTS).id(id);
        }
    }
}
