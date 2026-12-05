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
 * TRN, TRN_SPLIT and TRN_XFER rows to staging transactions and splits. Pure: no I/O, no logging.
 *
 * <ul>
 *   <li>Split children (TRN_SPLIT.htrn) become {@code txn_split} rows of their parent, never {@code txn} rows.</li>
 *   <li>Other rows are skipped, and counted by reason, when excluded by {@code grftt}, without an account, in an
 *       account that was not staged, or without a usable date. Voided rows are kept with {@code is_void = 1}.</li>
 *   <li>TRN_XFER pairs are linked both ways through {@code transfer_txn_id} when both sides are staged
 *       transactions and neither side is linked to anything else.</li>
 *   <li>A staged non-transfer transaction without children gets one implicit split carrying its own category.</li>
 * </ul>
 */
public final class Transactions {

    /** One TRN row, as read from the raw archive. */
    public record Row(long htrn, Long hacct, String dt, String amt, String szId, Long lHpay, String memo,
                      long grftt, Long cs, Long hcat, Long lHcls1, Long lHcls2, Long act, Long hsec) {
        public Row(long htrn, Long hacct, String dt, String amt, String szId, Long lHpay, String memo,
                   long grftt, Long cs, Long hcat, Long lHcls1, Long lHcls2, Long act) {
            this(htrn, hacct, dt, amt, szId, lHpay, memo, grftt, cs, hcat, lHcls1, lHcls2, act, null);
        }

        public Row(long htrn, Long hacct, String dt, String amt, String szId, Long lHpay, String memo,
                   long grftt, Long cs, Long hcat, Long lHcls1, Long lHcls2) {
            this(htrn, hacct, dt, amt, szId, lHpay, memo, grftt, cs, hcat, lHcls1, lHcls2, -1L, null);
        }

        public Row(long htrn, Long hacct, String dt, String amt, String szId, Long lHpay, String memo,
                   long grftt, Long cs, Long hcat) {
            this(htrn, hacct, dt, amt, szId, lHpay, memo, grftt, cs, hcat, -1L, -1L, -1L, null);
        }
    }

    public record SplitLink(long child, long parent, long iSplit) { }

    public record XferLink(long from, long link) { }

    public record Txn(long id, long accountId, LocalDate postedOn, String number, Long payeeId, String memo,
                      long amountCents, Long transferTxnId, String clearedState, boolean isVoid, long srcFlags) { }

    public record Split(long txnId, int splitNo, Long categoryId, long amountCents, String memo) { }

    public record TxnClassification(long txnId, int slot, long valueId) { }

    public record SplitTransfer(long txnId, int splitNo, long transferTxnId) { }

    public record SplitClassification(long txnId, int splitNo, int slot, long valueId) { }

    /** grftt bit 4: investment transaction (set on exactly the rows with a security in the real file). */
    public static final long GRFTT_INVESTMENT = 1L << 4;

    /** An investment transaction: not cash in its own account; staged in investment_txn. */
    public record InvestmentTxn(long id, long accountId, LocalDate postedOn, Long securityId, Long act,
                                long amountCents, Long payeeId, String memo, Long transferTxnId,
                                Long transferInvestmentId, boolean isVoid, long srcFlags) {
        InvestmentTxn withTransferTxn(Long txn) {
            return new InvestmentTxn(id, accountId, postedOn, securityId, act, amountCents, payeeId, memo, txn,
                    transferInvestmentId, isVoid, srcFlags);
        }

        InvestmentTxn withTransferInvestment(Long inv) {
            return new InvestmentTxn(id, accountId, postedOn, securityId, act, amountCents, payeeId, memo,
                    transferTxnId, inv, isVoid, srcFlags);
        }
    }

    /**
     * A split transaction whose children do not sum to it. {@code diff} is children minus parent (private use only;
     * logged as sign and digit count). {@code matchesWithoutVoid}: the sum of non-void children equals the parent.
     */
    public record SplitMismatch(long txnId, int children, int voidChildren, long diff, boolean matchesWithoutVoid) { }

    /**
     * @param splitChildren TRN rows that became splits
     * @param skipped       TRN rows neither staged as a transaction nor as a split
     * @param flagBits      number of TRN rows with each grftt bit set (all rows)
     * @param clearedCodes  number of TRN rows with each raw cs value (-1 for null; all rows)
     */
    public record Result(List<Txn> txns, List<Split> splits, int sourceRows, int splitChildren, int skipped,
                         Tally tally, Map<Integer, Integer> flagBits, Map<Long, Integer> clearedCodes,
                         int transferPairs, List<TxnClassification> classifications,
                         List<SplitTransfer> splitTransfers, List<SplitMismatch> splitMismatches,
                         Map<Adjustment, Integer> orphanParentReasons,
                         List<SplitClassification> splitClassifications, List<InvestmentTxn> investments) { }

    private Transactions() {
    }

    /** Money's {@code TRN.cs}: 0 uncleared, 1 cleared, 2 reconciled. <b>(unverified)</b>. Null for anything else. */
    static String clearedState(Long cs) {
        if (cs == null) {
            return null;
        }
        return switch (cs.intValue()) {
            case 0 -> "uncleared";
            case 1 -> "cleared";
            case 2 -> "reconciled";
            default -> null;
        };
    }

    public static Result transform(List<Row> rows, List<SplitLink> splitLinks, List<XferLink> xferLinks,
                                   Set<Long> accountIds, Set<Long> payeeIds, Set<Long> categoryIds) {
        return transform(rows, splitLinks, xferLinks, accountIds, payeeIds, categoryIds, Set.of());
    }

    public static Result transform(List<Row> rows, List<SplitLink> splitLinks, List<XferLink> xferLinks,
                                   Set<Long> accountIds, Set<Long> payeeIds, Set<Long> categoryIds,
                                   Set<Long> classValueIds) {
        Map<Long, Row> byId = new TreeMap<>();
        Map<Integer, Integer> flagBits = new TreeMap<>();
        Map<Long, Integer> cleared = new TreeMap<>();
        for (Row r : rows) {
            if (byId.put(r.htrn(), r) != null) {
                throw StepFailure.of(Step.TRANSFORM, Reason.DUPLICATE_ID).id(r.htrn());
            }
            for (int bit = 0; bit < 63; bit++) {
                if ((r.grftt() & (1L << bit)) != 0) {
                    flagBits.merge(bit, 1, Integer::sum);
                }
            }
            cleared.merge(r.cs() == null ? -1L : r.cs(), 1, Integer::sum);
        }
        Tally tally = new Tally();

        // Split children.
        Map<Long, SplitLink> childLink = new HashMap<>();
        for (SplitLink l : splitLinks) {
            if (!byId.containsKey(l.child())) {
                tally.add(Adjustment.SPLIT_LINK_DANGLING);
            } else if (childLink.putIfAbsent(l.child(), l) != null) {
                tally.add(Adjustment.SPLIT_LINK_CONFLICT);
            }
        }

        // Transactions.
        Map<Long, Txn> txns = new TreeMap<>();
        Map<Long, InvestmentTxn> investments = new TreeMap<>();
        Map<Long, Adjustment> skipReason = new HashMap<>();
        int skipped = 0;
        for (Row r : byId.values()) {
            if (childLink.containsKey(r.htrn())) {
                continue;
            }
            Adjustment skip = null;
            LocalDate date = MoneyValues.usableDate(r.dt());
            if ((r.grftt() & MoneyValues.GRFTT_EXCLUDED) != 0) {
                skip = Adjustment.SKIPPED_EXCLUDED;
            } else if (r.hacct() == null || r.hacct() == -1) {
                skip = Adjustment.SKIPPED_NO_ACCOUNT;
            } else if (!accountIds.contains(r.hacct())) {
                skip = Adjustment.SKIPPED_ACCOUNT_NOT_STAGED;
            } else if (date == null) {
                skip = Adjustment.SKIPPED_DATE_UNUSABLE;
            }
            if (skip != null) {
                tally.add(skip);
                skipReason.put(r.htrn(), skip);
                skipped++;
                continue;
            }
            long cents = amount(r.amt(), r.htrn(), tally);
            Long payee = null;
            if (r.lHpay() != null && r.lHpay() != -1) {
                if (payeeIds.contains(r.lHpay())) {
                    payee = r.lHpay();
                } else {
                    tally.add(Adjustment.PAYEE_DANGLING);
                }
            }
            boolean isVoidRow = (r.grftt() & MoneyValues.GRFTT_VOID) != 0;
            if ((r.grftt() & GRFTT_INVESTMENT) != 0) {
                investments.put(r.htrn(), new InvestmentTxn(r.htrn(), r.hacct(), date, r.hsec(), r.act(), cents, payee,
                        r.memo(), null, null, isVoidRow, r.grftt()));
                tally.add(Adjustment.MOVED_TO_INVESTMENT);
                continue;
            }
            String state = clearedState(r.cs());
            if (state == null) {
                state = "uncleared";
                tally.add(Adjustment.CLEARED_STATE_UNKNOWN);
            }
            boolean isVoid = (r.grftt() & MoneyValues.GRFTT_VOID) != 0;
            if (isVoid) {
                tally.add(Adjustment.VOID_KEPT);
            }
            txns.put(r.htrn(), new Txn(r.htrn(), r.hacct(), date, MoneyValues.clean(r.szId()), payee,
                    r.memo(), cents, null, state, isVoid, r.grftt()));
        }

        // Splits from children, numbered 0.. per parent in (iSplit, htrn) order.
        List<SplitLink> links = new ArrayList<>(childLink.values());
        links.sort(Comparator.comparingLong(SplitLink::parent).thenComparingLong(SplitLink::iSplit)
                .thenComparingLong(SplitLink::child));
        List<Split> splits = new ArrayList<>();
        Map<Long, Integer> nextNo = new HashMap<>();
        Map<Long, Split> childSplit = new HashMap<>();
        Map<Adjustment, Integer> orphanReasons = new TreeMap<>();
        List<SplitClassification> splitClasses = new ArrayList<>();
        int children = 0;
        for (SplitLink l : links) {
            if (!txns.containsKey(l.parent())) {
                tally.add(Adjustment.SKIPPED_SPLIT_ORPHAN);
                Adjustment why = !byId.containsKey(l.parent()) ? Adjustment.SPLIT_PARENT_MISSING
                        : childLink.containsKey(l.parent()) ? Adjustment.SPLIT_PARENT_IS_CHILD
                        : skipReason.getOrDefault(l.parent(), Adjustment.SPLIT_PARENT_MISSING);
                orphanReasons.merge(why, 1, Integer::sum);
                skipped++;
                continue;
            }
            Row child = byId.get(l.child());
            int no = nextNo.merge(l.parent(), 1, Integer::sum) - 1;
            if (no != l.iSplit()) {
                tally.add(Adjustment.SPLIT_RENUMBERED);
            }
            tally.add(Adjustment.TXN_MOVED_TO_SPLIT);
            children++;
            Split sp = new Split(l.parent(), no, category(child.hcat(), categoryIds, tally),
                    amount(child.amt(), child.htrn(), tally), child.memo());
            splits.add(sp);
            childSplit.put(l.child(), sp);
            Long[] childSlots = {child.lHcls1(), child.lHcls2()};
            for (int i = 0; i < 2; i++) {
                if (!isSet(childSlots[i])) {
                    continue;
                }
                if (classValueIds.contains(childSlots[i])) {
                    splitClasses.add(new SplitClassification(l.parent(), no, i + 1, childSlots[i]));
                } else {
                    tally.add(Adjustment.CLASSIFICATION_DANGLING);
                }
            }
        }

        // Split totals that do not match: structure for diagnosis (void children are the usual suspect).
        Map<Long, long[]> sums = new HashMap<>();
        for (Map.Entry<Long, Split> e : childSplit.entrySet()) {
            Split sp = e.getValue();
            boolean v = (byId.get(e.getKey()).grftt() & MoneyValues.GRFTT_VOID) != 0;
            long[] acc = sums.computeIfAbsent(sp.txnId(), k -> new long[4]);
            acc[0] += sp.amountCents();
            acc[1]++;
            if (v) {
                acc[2]++;
            } else {
                acc[3] += sp.amountCents();
            }
        }

        // Transfers.
        Map<Long, Long> partner = new HashMap<>();
        Set<Long> conflicted = new HashSet<>();
        for (XferLink x : xferLinks) {
            if (x.from() == x.link()) {
                conflicted.add(x.from());
                continue;
            }
            link(partner, conflicted, x.from(), x.link());
            link(partner, conflicted, x.link(), x.from());
        }
        int linkedSides = 0;
        List<SplitTransfer> splitTransfers = new ArrayList<>();
        Set<Long> linkedChildren = new HashSet<>();
        for (XferLink x : xferLinks) {
            if (childLink.containsKey(x.from()) && childLink.containsKey(x.link())) {
                tally.add(Adjustment.TRANSFER_BETWEEN_SPLIT_CHILDREN);
            }
        }
        for (Map.Entry<Long, Txn> e : new ArrayList<>(txns.entrySet())) {
            long id = e.getKey();
            Long other = partner.get(id);
            if (other == null && !conflicted.contains(id)) {
                continue;
            }
            if (conflicted.contains(id) || (other != null && conflicted.contains(other))) {
                tally.add(Adjustment.TRANSFER_CONFLICT);
            } else if (investments.containsKey(other)) {
                InvestmentTxn inv = investments.get(other);
                if (inv.transferTxnId() != null) {
                    tally.add(Adjustment.TRANSFER_CONFLICT);
                } else {
                    investments.put(other, inv.withTransferTxn(id));
                    tally.add(Adjustment.TRANSFER_TO_INVESTMENT_LINKED);
                }
            } else if (childLink.containsKey(other)) {
                Split sp = childSplit.get(other);
                if (sp == null) {
                    tally.add(Adjustment.TRANSFER_SIDE_NOT_STAGED);
                } else if (!linkedChildren.add(other)) {
                    tally.add(Adjustment.TRANSFER_CONFLICT);
                } else {
                    splitTransfers.add(new SplitTransfer(sp.txnId(), sp.splitNo(), id));
                    tally.add(Adjustment.TRANSFER_TO_SPLIT_LINKED);
                }
            } else if (!txns.containsKey(other)) {
                tally.add(Adjustment.TRANSFER_SIDE_NOT_STAGED);
            } else {
                Txn t = e.getValue();
                txns.put(id, new Txn(t.id(), t.accountId(), t.postedOn(), t.number(), t.payeeId(), t.memo(),
                        t.amountCents(), other, t.clearedState(), t.isVoid(), t.srcFlags()));
                linkedSides++;
            }
        }

        // Investment rows linked to each other (both sides carry a security), or to nothing staged.
        for (Map.Entry<Long, InvestmentTxn> e : new ArrayList<>(investments.entrySet())) {
            long id = e.getKey();
            Long other = partner.get(id);
            if (other == null || conflicted.contains(id) || txns.containsKey(other)) {
                continue; // no link, already counted as a conflict, or linked from the cash side above
            }
            if (investments.containsKey(other)) {
                investments.put(id, investments.get(id).withTransferInvestment(other));
                tally.add(Adjustment.TRANSFER_BETWEEN_INVESTMENTS);
            } else {
                tally.add(Adjustment.TRANSFER_SIDE_NOT_STAGED);
            }
        }

        // Implicit splits for non-transfer transactions without children.
        Set<Long> hasChildren = new HashSet<>(nextNo.keySet());
        for (Txn t : txns.values()) {
            if (t.transferTxnId() == null && !hasChildren.contains(t.id())) {
                Row r = byId.get(t.id());
                splits.add(new Split(t.id(), 0, category(r.hcat(), categoryIds, tally), t.amountCents(), null));
                tally.add(Adjustment.IMPLICIT_SPLIT);
            }
        }
        List<SplitMismatch> mismatches = new ArrayList<>();
        for (Map.Entry<Long, long[]> e : new TreeMap<>(sums).entrySet()) {
            Txn t = txns.get(e.getKey());
            long[] a = e.getValue();
            if (t.isVoid() || t.transferTxnId() != null || a[0] == t.amountCents()) {
                continue;
            }
            mismatches.add(new SplitMismatch(t.id(), (int) a[1], (int) a[2], a[0] - t.amountCents(),
                    a[3] == t.amountCents()));
            // Money keeps the transaction total (and the balance) and shows the gap as unassigned:
            // carry it as one more, uncategorised split so the parts add up.
            int no = nextNo.merge(t.id(), 1, Integer::sum) - 1;
            splits.add(new Split(t.id(), no, null, t.amountCents() - a[0], null));
            tally.add(Adjustment.SPLIT_REMAINDER_ADDED);
        }
        splits.sort(Comparator.comparingLong(Split::txnId).thenComparingInt(Split::splitNo));

        // Classifications of staged transactions (investment rows carry none in staging: counted).
        for (InvestmentTxn inv : investments.values()) {
            Row r = byId.get(inv.id());
            if (isSet(r.lHcls1()) || isSet(r.lHcls2())) {
                tally.add(Adjustment.CLASSIFICATION_ON_INVESTMENT);
            }
        }
        List<TxnClassification> classes = new ArrayList<>();
        for (Txn t : txns.values()) {
            Row r = byId.get(t.id());
            Long[] slots = {r.lHcls1(), r.lHcls2()};
            for (int i = 0; i < 2; i++) {
                if (!isSet(slots[i])) {
                    continue;
                }
                if (classValueIds.contains(slots[i])) {
                    classes.add(new TxnClassification(t.id(), i + 1, slots[i]));
                } else {
                    tally.add(Adjustment.CLASSIFICATION_DANGLING);
                }
            }
        }
        return new Result(new ArrayList<>(txns.values()), splits, rows.size(), children, skipped, tally, flagBits,
                cleared, linkedSides / 2, classes, splitTransfers, mismatches, orphanReasons, splitClasses,
                new ArrayList<>(investments.values()));
    }

    private static boolean isSet(Long handle) {
        return handle != null && handle != -1;
    }

    private static void link(Map<Long, Long> partner, Set<Long> conflicted, long a, long b) {
        Long existing = partner.putIfAbsent(a, b);
        if (existing != null && existing != b) {
            conflicted.add(a);
        }
    }

    private static long amount(String amt, long htrn, Tally tally) {
        if (amt == null) {
            tally.add(Adjustment.AMOUNT_NULL);
            return 0;
        }
        try {
            return MoneyValues.cents(amt);
        } catch (ArithmeticException | NumberFormatException e) {
            throw StepFailure.of(Step.TRANSFORM, Reason.AMOUNT_NOT_WHOLE_CENTS).id(htrn);
        }
    }

    private static Long category(Long hcat, Set<Long> categoryIds, Tally tally) {
        if (hcat == null || hcat == -1) {
            return null;
        }
        if (categoryIds.contains(hcat)) {
            return hcat;
        }
        tally.add(Adjustment.CATEGORY_DANGLING);
        return null;
    }
}
