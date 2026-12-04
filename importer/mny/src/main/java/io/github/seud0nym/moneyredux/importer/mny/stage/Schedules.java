package io.github.seud0nym.moneyredux.importer.mny.stage;

import io.github.seud0nym.moneyredux.importer.mny.Reason;
import io.github.seud0nym.moneyredux.importer.mny.Step;
import io.github.seud0nym.moneyredux.importer.mny.StepFailure;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * BILL head rows plus their template transactions to staging schedules and schedule splits. Pure.
 *
 * <p>One schedule per head ({@code hbillHead}). A schedule's rows are its head row ({@code hbill == hbillHead},
 * {@code iinst} 0) and later rows recording edits; the <b>latest</b> row (highest {@code iinst}) holds the current
 * status, frequency, end markers and template. Rules found on the real file (2026-12-01), matching the real file's 33 bills
 * exactly by frequency:
 * <ul>
 *   <li>frequency from the latest row's {@code frq} and {@code cFrqInst} ({@link ScheduleRules});</li>
 *   <li>next due (segment rule): the row with the greatest {@code iinst} not above the head's
 *       {@code iinstNextUnpaid} carries the date of that occurrence; advance from it by the remaining occurrences.
 *       Matches 32 of the real file's 33 bills (Money records a date change as a new row from that occurrence on);</li>
 *   <li>ended: {@code cInstMax} set and reached, or {@code dtMax} before today;</li>
 *   <li>active: not ended and next due no more than {@link #OVERDUE_DAYS} days ago (abandoned schedules are years
 *       overdue; live ones are in the future).</li>
 * </ul>
 * Account, payee, amount, memo and category come from the template transaction ({@code lHtrn}, an excluded TRN
 * row); its split children become schedule splits; a TRN_XFER partner gives the transfer account.
 */
public final class Schedules {

    /** How far in the past a next due date may be for the schedule to count as active (overdue but live). */
    public static final int OVERDUE_DAYS = 90;

    public record Schedule(long id, Long accountId, Long transferAccountId, Long payeeId, String memo,
                           long amountCents, String frequency, int intervalCount, Integer monthDay,
                           Integer monthDay2, LocalDate startOn, LocalDate nextDueOn, LocalDate endOn,
                           Integer maxOccurrences, int occurrencesDone, boolean autoEnter, boolean active,
                           Long srcFrq, Double srcFrqInst) { }

    public record Split(long scheduleId, int splitNo, Long categoryId, long amountCents, String memo) { }

    public record Result(List<Schedule> schedules, List<Split> splits, int heads, int skipped, Tally tally,
                         Map<String, Integer> activeByFrequency) { }

    private Schedules() {
    }

    public static Result transform(List<BillProfile.Row> bills, List<Transactions.Row> trn,
                                   List<Transactions.SplitLink> splitLinks, List<Transactions.XferLink> xferLinks,
                                   Set<Long> accountIds, Set<Long> payeeIds, Set<Long> categoryIds,
                                   LocalDate today) {
        return transform(bills, trn, splitLinks, xferLinks, accountIds, Set.of(), payeeIds, categoryIds, today);
    }

    /** As above; a schedule on a closed account (or transferring to one) is staged but not active. */
    public static Result transform(List<BillProfile.Row> bills, List<Transactions.Row> trn,
                                   List<Transactions.SplitLink> splitLinks, List<Transactions.XferLink> xferLinks,
                                   Set<Long> accountIds, Set<Long> closedAccountIds, Set<Long> payeeIds,
                                   Set<Long> categoryIds, LocalDate today) {
        return transform(bills, trn, splitLinks, xferLinks, accountIds, closedAccountIds, payeeIds, categoryIds,
                List.of(), today);
    }

    /** As above; {@code payments} (bill payments, TRN.hbillHead) give estimated bills their amount. */
    public static Result transform(List<BillProfile.Row> bills, List<Transactions.Row> trn,
                                   List<Transactions.SplitLink> splitLinks, List<Transactions.XferLink> xferLinks,
                                   Set<Long> accountIds, Set<Long> closedAccountIds, Set<Long> payeeIds,
                                   Set<Long> categoryIds, List<ScheduleCheck.Payment> payments, LocalDate today) {
        return transform(bills, trn, splitLinks, xferLinks, accountIds, closedAccountIds, payeeIds, categoryIds,
                payments, Map.of(), today);
    }

    /**
     * As above; {@code cardSpending} (ACCT.amtSpending in cents, by hacct: the Debt Reduction Planner's "Estimated
     * spending") gives a transfer bill whose template holds 0.00 its amount, as Money's bill list shows for a credit
     * card payment with "Pay balance each period".
     */
    public static Result transform(List<BillProfile.Row> bills, List<Transactions.Row> trn,
                                   List<Transactions.SplitLink> splitLinks, List<Transactions.XferLink> xferLinks,
                                   Set<Long> accountIds, Set<Long> closedAccountIds, Set<Long> payeeIds,
                                   Set<Long> categoryIds, List<ScheduleCheck.Payment> payments,
                                   Map<Long, Long> cardSpending, LocalDate today) {
        return transform(bills, trn, splitLinks, xferLinks, accountIds, closedAccountIds, payeeIds, categoryIds,
                payments, cardSpending, Map.of(), (acct, on) -> 0L, today);
    }

    /**
     * As above; {@code loans} and {@code loanBalances} work out a loan payment's principal and interest for its next
     * due date ({@link Loans}), where the template holds a 0.00 interest line.
     */
    public static Result transform(List<BillProfile.Row> bills, List<Transactions.Row> trn,
                                   List<Transactions.SplitLink> splitLinks, List<Transactions.XferLink> xferLinks,
                                   Set<Long> accountIds, Set<Long> closedAccountIds, Set<Long> payeeIds,
                                   Set<Long> categoryIds, List<ScheduleCheck.Payment> payments,
                                   Map<Long, Long> cardSpending, Map<Long, Loans.Loan> loans,
                                   Loans.Balances loanBalances, LocalDate today) {
        Map<Long, List<ScheduleCheck.Payment>> paidByHead = new HashMap<>();
        payments.forEach(p -> paidByHead.computeIfAbsent(p.head(), k -> new ArrayList<>()).add(p));
        Map<Long, Transactions.Row> trnById = new HashMap<>();
        trn.forEach(r -> trnById.put(r.htrn(), r));
        Map<Long, List<Transactions.SplitLink>> children = new HashMap<>();
        for (Transactions.SplitLink l : splitLinks) {
            children.computeIfAbsent(l.parent(), k -> new ArrayList<>()).add(l);
        }
        Map<Long, Long> partner = new HashMap<>();
        for (Transactions.XferLink x : xferLinks) {
            partner.putIfAbsent(x.from(), x.link());
            partner.putIfAbsent(x.link(), x.from());
        }

        Tally tally = new Tally();
        List<Schedule> out = new ArrayList<>();
        List<Split> splits = new ArrayList<>();
        Map<String, Integer> active = new TreeMap<>();
        Set<Long> seen = new HashSet<>();
        int heads = 0;
        int skipped = 0;
        Map<Long, BillProfile.Row> latestRow = new HashMap<>();
        Map<Long, List<BillProfile.Row>> rowsByHead = new HashMap<>();
        for (BillProfile.Row b : bills) {
            if (b.hbillHead() == null) {
                continue;
            }
            rowsByHead.computeIfAbsent(b.hbillHead(), k -> new ArrayList<>()).add(b);
            BillProfile.Row prev = latestRow.get(b.hbillHead());
            if (prev == null || nz(b.iinst()) > nz(prev.iinst())) {
                latestRow.put(b.hbillHead(), b);
            }
        }
        List<BillProfile.Row> sorted = new ArrayList<>(bills);
        sorted.sort(Comparator.comparingLong(BillProfile.Row::hbill));
        for (BillProfile.Row head : sorted) {
            if (head.hbillHead() == null || head.hbill() != head.hbillHead()) {
                continue;
            }
            heads++;
            if (!seen.add(head.hbill())) {
                throw StepFailure.of(Step.TRANSFORM, Reason.DUPLICATE_ID).id(head.hbill());
            }
            BillProfile.Row b = latestRow.getOrDefault(head.hbill(), head);
            ScheduleRules.Frequency f = ScheduleRules.frequency(b.frq(), b.cFrqInst());
            LocalDate start = MoneyValues.usableDate(head.dt());
            Transactions.Row t = b.lHtrn() == null ? null : trnById.get(b.lHtrn());
            if (t == null && head.lHtrn() != null) {
                t = trnById.get(head.lHtrn());
            }
            Adjustment skip = null;
            if (f == null) {
                skip = Adjustment.SCHEDULE_FREQUENCY_UNSUPPORTED;
            } else if (start == null) {
                skip = Adjustment.SKIPPED_DATE_UNUSABLE;
            } else if (t == null) {
                skip = Adjustment.SCHEDULE_TEMPLATE_MISSING;
            } else if (t.hacct() != null && t.hacct() != -1 && !accountIds.contains(t.hacct())) {
                skip = Adjustment.SKIPPED_ACCOUNT_NOT_STAGED;
            }
            if (skip != null) {
                tally.add(skip);
                skipped++;
                continue;
            }

            // A template with no account is a bill with no "pay from" account chosen (Money's list shows it, e.g. a
            // card payment reminder): staged with no account.
            Long account = t.hacct() == null || t.hacct() == -1 ? null : t.hacct();
            if (account == null) {
                tally.add(Adjustment.SCHEDULE_NO_ACCOUNT);
            }
            long st = b.st() == null ? -1 : b.st();
            // Segment rule (matches 32 of the real file's 33 bills): the row with the greatest iinst not above the head's
            // next unpaid instance holds the date of that occurrence; advance from it by the remaining occurrences.
            long nextInst = nz(head.iinstNextUnpaid());
            BillProfile.Row seg = head;
            for (BillProfile.Row r : rowsByHead.getOrDefault(head.hbill(), List.of(head))) {
                if (nz(r.iinst()) <= nextInst && nz(r.iinst()) >= nz(seg.iinst())
                        && MoneyValues.usableDate(r.dt()) != null) {
                    seg = r;
                }
            }
            ScheduleRules.Frequency segFreq = ScheduleRules.frequency(seg.frq(), seg.cFrqInst());
            if (segFreq == null) {
                segFreq = f;
            }
            LocalDate next = ScheduleRules.advance(MoneyValues.usableDate(seg.dt()), segFreq,
                    (int) Math.max(0, nextInst - nz(seg.iinst())));
            LocalDate end = MoneyValues.usableDate(b.dtMax());
            Integer max = nz(b.cInstMax()) > 0 ? (int) nz(b.cInstMax()) : null;
            boolean ended = (max != null && nz(b.iinstNextUnpaid()) >= max) || (end != null && end.isBefore(today));
            boolean isActive = !ended && !next.isBefore(today.minusDays(OVERDUE_DAYS));
            if (f.frequency().equals("once")) {
                isActive = !ended && st == 3 && !next.isBefore(today.minusDays(OVERDUE_DAYS));
            }
            if (end != null && end.isBefore(start)) {
                end = null;
                tally.add(Adjustment.SCHEDULE_END_BEFORE_START);
            }

            long amount = expectedCents(t.amt(), head.hbill(), tally);
            long est = nz(b.cEstInst()) > 0 ? nz(b.cEstInst()) : nz(head.cEstInst());
            Long estimate = estimatedAmount(amount, est, paidByHead.getOrDefault(head.hbill(), List.of()));
            if (estimate != null) {
                amount = estimate;
                tally.add(Adjustment.SCHEDULE_AMOUNT_ESTIMATED);
            }
            Long payee = t.lHpay() != null && payeeIds.contains(t.lHpay()) ? t.lHpay() : null;
            Long transferAccount = null;
            Long p = partner.get(t.htrn());
            if (p != null) {
                Transactions.Row pr = trnById.get(p);
                Long spend = amount != 0 || pr == null ? null : cardAmount(cardSpending, t.hacct(), pr.hacct());
                if (spend != null) {
                    amount = spend;
                    tally.add(Adjustment.SCHEDULE_AMOUNT_CARD_SPENDING);
                }
                if (pr != null && pr.hacct() != null && accountIds.contains(pr.hacct())
                        && !pr.hacct().equals(t.hacct())) {
                    transferAccount = pr.hacct();
                    tally.add(Adjustment.SCHEDULE_TRANSFER);
                } else {
                    tally.add(Adjustment.TRANSFER_SIDE_NOT_STAGED);
                }
            }

            if (isActive && (closedAccountIds.contains(t.hacct())
                    || (transferAccount != null && closedAccountIds.contains(transferAccount)))) {
                isActive = false;
                tally.add(Adjustment.SCHEDULE_ACCOUNT_CLOSED);
            }

            Integer monthDay = null;
            Integer monthDay2 = null;
            if (f.frequency().equals("monthly")) {
                monthDay = start.getDayOfMonth() == start.lengthOfMonth() ? -1 : start.getDayOfMonth();
            } else if (f.frequency().equals("semi_monthly")) {
                int first = start.getDayOfMonth() <= 15 ? start.getDayOfMonth() : start.getDayOfMonth() - 15;
                monthDay = first;
                monthDay2 = first == 15 ? -1 : first + 15;
            }

            Schedule s = new Schedule(head.hbill(), account, transferAccount, payee, t.memo(), amount, f.frequency(),
                    f.intervalCount(), monthDay, monthDay2, start, next.isBefore(start) ? start : next, end, max,
                    (int) Math.max(0, nz(b.iinstNextUnpaid())), nz(b.cDaysAutoEnter()) != -1, isActive, b.frq(),
                    b.cFrqInst());
            out.add(s);
            if (isActive) {
                active.merge(f.frequency() + "x" + f.intervalCount(), 1, Integer::sum);
            }

            // Splits: template children in iSplit order, else one split with the template's own category.
            if (transferAccount == null) {
                List<Transactions.SplitLink> kids = children.getOrDefault(t.htrn(), List.of());
                kids = new ArrayList<>(kids);
                kids.sort(Comparator.comparingLong(Transactions.SplitLink::iSplit)
                        .thenComparingLong(Transactions.SplitLink::child));
                long sum = 0;
                int no = 0;
                List<Long> cents = new ArrayList<>();
                List<Transactions.Row> rows = new ArrayList<>();
                int principal = -1;
                Loans.Loan loan = null;
                for (Transactions.SplitLink l : kids) {
                    Transactions.Row c = trnById.get(l.child());
                    if (c == null) {
                        continue;
                    }
                    Long cp = partner.get(c.htrn());
                    Transactions.Row cpr = cp == null ? null : trnById.get(cp);
                    if (cpr != null && cpr.hacct() != null && loans.containsKey(cpr.hacct()) && loan == null) {
                        loan = loans.get(cpr.hacct());
                        principal = rows.size();
                    }
                    rows.add(c);
                    cents.add(expectedCents(c.amt(), head.hbill(), tally));
                }
                int interest = -1;
                for (int i = 0; loan != null && i < rows.size(); i++) {
                    if (i != principal && cents.get(i) == 0 && loan.interestCategoryId() != null
                            && loan.interestCategoryId().equals(rows.get(i).hcat())) {
                        interest = i;
                    }
                }
                if (loan != null && interest >= 0) {
                    List<Long> worked = Loans.split(cents, principal, interest, loan,
                            loanBalances.before(loan.accountId(), s.nextDueOn()), f.frequency(), f.intervalCount());
                    if (worked == null) {
                        tally.add(Adjustment.LOAN_SPLIT_UNSUPPORTED);
                    } else {
                        cents = worked;
                        tally.add(Adjustment.LOAN_INTEREST_COMPUTED);
                    }
                }
                for (int i = 0; i < rows.size(); i++) {
                    Transactions.Row c = rows.get(i);
                    splits.add(new Split(head.hbill(), no++, category(c.hcat(), categoryIds), cents.get(i), c.memo()));
                    sum += cents.get(i);
                }
                if (no == 0) {
                    splits.add(new Split(head.hbill(), 0, category(t.hcat(), categoryIds), amount, null));
                } else if (sum != amount) {
                    splits.add(new Split(head.hbill(), no, null, amount - sum, null));
                    tally.add(Adjustment.SPLIT_REMAINDER_ADDED);
                }
            }
        }
        return new Result(out, splits, heads, skipped, tally, active);
    }

    /**
     * Amount of a transfer bill whose template holds 0.00, from the card account's planner "Estimated spending":
     * negative when the template's partner is the card (paying it), positive when the template sits on the card.
     * Null when neither account has one.
     */
    static Long cardAmount(Map<Long, Long> cardSpending, Long ownAccount, Long partnerAccount) {
        Long toCard = partnerAccount == null ? null : cardSpending.get(partnerAccount);
        if (toCard != null && toCard != 0) {
            return -Math.abs(toCard);
        }
        Long fromCard = ownAccount == null ? null : cardSpending.get(ownAccount);
        if (fromCard != null && fromCard != 0) {
            return Math.abs(fromCard);
        }
        return null;
    }

    /**
     * Money's estimated amount for a bill whose template holds none: the average of its last {@code est} payments,
     * half-even to cents. Null when the template has an amount, the bill is not estimated, or it has no payments.
     * (Matches the one such bill in the real file's list; the other 32 use their template amount.)
     */
    static Long estimatedAmount(long templateCents, long est, List<ScheduleCheck.Payment> payments) {
        if (templateCents != 0 || est <= 0 || payments.isEmpty()) {
            return null;
        }
        List<ScheduleCheck.Payment> ps = new ArrayList<>(payments);
        ps.sort(Comparator.comparing(ScheduleCheck.Payment::date).thenComparingLong(ScheduleCheck.Payment::htrn));
        List<ScheduleCheck.Payment> last = ps.subList(Math.max(0, ps.size() - (int) est), ps.size());
        long sum = 0;
        for (ScheduleCheck.Payment p : last) {
            sum += p.cents();
        }
        return java.math.BigDecimal.valueOf(sum).divide(java.math.BigDecimal.valueOf(last.size()), 0,
                java.math.RoundingMode.HALF_EVEN).longValueExact();
    }

    /**
     * A schedule amount in cents. Money can set a bill's amount to an estimate (the average of recent payments), which
     * may have fractional cents; those are rounded half-even and counted. Unparseable amounts still stop the run.
     */
    static long expectedCents(String amt, long hbill, Tally tally) {
        if (amt == null) {
            return 0;
        }
        try {
            return MoneyValues.cents(amt);
        } catch (ArithmeticException e) {
            tally.add(Adjustment.SCHEDULE_AMOUNT_ROUNDED);
            return new java.math.BigDecimal(amt).movePointRight(2).setScale(0, java.math.RoundingMode.HALF_EVEN)
                    .longValueExact();
        } catch (NumberFormatException e) {
            throw StepFailure.of(Step.TRANSFORM, Reason.AMOUNT_NOT_WHOLE_CENTS).id(hbill);
        }
    }

    private static Long category(Long hcat, Set<Long> categoryIds) {
        return hcat != null && categoryIds.contains(hcat) ? hcat : null;
    }

    private static long nz(Long v) {
        return v == null ? -1 : v;
    }
}
