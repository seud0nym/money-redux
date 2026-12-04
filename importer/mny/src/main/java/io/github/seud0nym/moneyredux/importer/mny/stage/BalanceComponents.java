package io.github.seud0nym.moneyredux.importer.mny.stage;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Explains balance differences without showing amounts. For each account, TRN rows are grouped into components that a
 * mapping rule could wrongly include or leave out (voided rows, excluded rows by flag bit, staged rows by flag bit,
 * orphaned split lines, split lines posted to another account, future-dated rows, ...). A component explains an
 * account's difference when removing it (if staging includes it) or adding it (if staging leaves it out) would make
 * the staged balance equal Money's. Only component names, counts and explains/does-not-explain are logged; sums go to
 * the private report.
 */
public final class BalanceComponents {

    public enum Component {
        /** The account's opening balance (ACCT.amtOpen). Included in the staged balance. */
        OPENING_BALANCE(true),
        /** Staged, non-void transactions with flag bit {@code bit} set. Included in the staged balance. */
        STAGED_WITH_BIT(true),
        /** Staged transactions dated after the run date. Included. */
        FUTURE_DATED(true),
        /** Staged transactions linked to a split line in another account. Included. */
        TRANSFER_TO_SPLIT(true),
        /** Voided transactions. Not included. */
        VOID(false),
        /** Investment transactions (staged in investment_txn, not cash). Not included. */
        INVESTMENT(false),
        /** Rows skipped as excluded. Not included. */
        SKIPPED_EXCLUDED(false),
        /** Excluded rows with flag bit {@code bit} set. Not included. */
        SKIPPED_EXCLUDED_WITH_BIT(false),
        /** Rows skipped for an unusable date. Not included. */
        SKIPPED_DATE_UNUSABLE(false),
        /** Split lines whose parent was not staged, counted in the split line's own account. Not included. */
        SKIPPED_SPLIT_ORPHAN(false),
        /** Split lines whose own account differs from their parent's, counted in the line's account. Not included there. */
        SPLIT_LINE_OTHER_ACCOUNT(false);

        public final boolean included;

        Component(boolean included) {
            this.included = included;
        }
    }

    /** Whether a component explains an account's difference. */
    public enum Explains { NO, REMOVE, ADD }

    public record Key(Component component, int bit) { }

    public static final class Sum {
        public long cents;
        public int count;
    }

    private BalanceComponents() {
    }

    /** One Money row as the balance sees it: its account, amount, whether staging includes it, and why. */
    public record RowView(long htrn, long accountId, long cents, String date, long grftt, Long act, boolean included,
                          Component component) { }

    /**
     * Classifies every Money row that has an account and an amount. {@code component} is the row's main group:
     * STAGED_WITH_BIT (bit groups are added separately), VOID, SKIPPED_*, SPLIT_LINE_OTHER_ACCOUNT, or null for split
     * lines in their parent's account (which count through the parent).
     */
    public static List<RowView> rowViews(List<Transactions.Row> rows, List<Transactions.SplitLink> links,
                                         Transactions.Result result) {
        Map<Long, Transactions.Txn> staged = new HashMap<>();
        result.txns().forEach(t -> staged.put(t.id(), t));
        Map<Long, Long> parentOf = new HashMap<>();
        links.forEach(l -> parentOf.putIfAbsent(l.child(), l.parent()));
        Set<Long> investments = new HashSet<>();
        result.investments().forEach(i -> {
            if (!i.isVoid()) {
                investments.add(i.id());
            }
        });
        List<RowView> out = new ArrayList<>();
        for (Transactions.Row r : rows) {
            if (r.hacct() == null || r.hacct() == -1 || r.amt() == null) {
                continue;
            }
            long cents;
            try {
                cents = MoneyValues.cents(r.amt());
            } catch (ArithmeticException | NumberFormatException e) {
                continue;
            }
            Transactions.Txn t = staged.get(r.htrn());
            Component c = null;
            boolean included = false;
            if (t != null) {
                included = !t.isVoid();
                c = t.isVoid() ? Component.VOID : Component.STAGED_WITH_BIT;
            } else if (investments.contains(r.htrn())) {
                c = Component.INVESTMENT;
            } else if (parentOf.containsKey(r.htrn())) {
                Transactions.Txn parent = staged.get(parentOf.get(r.htrn()));
                if (parent == null) {
                    c = Component.SKIPPED_SPLIT_ORPHAN;
                } else if (parent.accountId() != r.hacct()) {
                    c = Component.SPLIT_LINE_OTHER_ACCOUNT;
                }
            } else if ((r.grftt() & MoneyValues.GRFTT_EXCLUDED) != 0) {
                c = Component.SKIPPED_EXCLUDED;
            } else if (MoneyValues.usableDate(r.dt()) == null) {
                c = Component.SKIPPED_DATE_UNUSABLE;
            }
            out.add(new RowView(r.htrn(), r.hacct(), cents, r.dt(), r.grftt(), r.act(), included, c));
        }
        return out;
    }

    /** Components per account id. */
    public static Map<Long, Map<Key, Sum>> compute(List<Transactions.Row> rows, List<Transactions.SplitLink> links,
                                                   Transactions.Result result, LocalDate today) {
        return compute(rows, links, result, today, Map.of());
    }

    /** As above, plus each account's opening balance as its own component. */
    public static Map<Long, Map<Key, Sum>> compute(List<Transactions.Row> rows, List<Transactions.SplitLink> links,
                                                   Transactions.Result result, LocalDate today,
                                                   Map<Long, Long> openings) {
        Map<Long, Transactions.Txn> staged = new HashMap<>();
        result.txns().forEach(t -> staged.put(t.id(), t));
        Set<Long> toSplit = new HashSet<>();
        result.splitTransfers().forEach(s -> toSplit.add(s.transferTxnId()));
        Map<Long, Map<Key, Sum>> out = new TreeMap<>();
        for (RowView v : rowViews(rows, links, result)) {
            if (v.component() == null) {
                continue;
            }
            List<Key> keys = new ArrayList<>();
            switch (v.component()) {
                case STAGED_WITH_BIT -> {
                    bits(v.grftt(), Component.STAGED_WITH_BIT, keys);
                    Transactions.Txn t = staged.get(v.htrn());
                    if (today != null && t.postedOn().isAfter(today)) {
                        keys.add(new Key(Component.FUTURE_DATED, -1));
                    }
                    if (toSplit.contains(v.htrn())) {
                        keys.add(new Key(Component.TRANSFER_TO_SPLIT, -1));
                    }
                }
                case SKIPPED_EXCLUDED -> {
                    keys.add(new Key(Component.SKIPPED_EXCLUDED, -1));
                    bits(v.grftt(), Component.SKIPPED_EXCLUDED_WITH_BIT, keys);
                }
                default -> keys.add(new Key(v.component(), -1));
            }
            for (Key k : keys) {
                Sum s = out.computeIfAbsent(v.accountId(), x -> new TreeMap<>(
                        java.util.Comparator.comparing(Key::component).thenComparingInt(Key::bit)))
                        .computeIfAbsent(k, x -> new Sum());
                s.cents += v.cents();
                s.count++;
            }
        }
        openings.forEach((acct, cents) -> {
            if (cents != 0) {
                Sum s = out.computeIfAbsent(acct, x -> new TreeMap<>(
                        java.util.Comparator.comparing(Key::component).thenComparingInt(Key::bit)))
                        .computeIfAbsent(new Key(Component.OPENING_BALANCE, -1), x -> new Sum());
                s.cents += cents;
                s.count = 1;
            }
        });
        return out;
    }

    /** Does this component explain a difference of {@code diff} (staged minus Money)? */
    public static Explains explains(Key k, Sum s, long diff) {
        if (diff == 0) {
            return Explains.NO;
        }
        if (k.component().included && s.cents == diff) {
            return Explains.REMOVE;
        }
        if (!k.component().included && s.cents == -diff) {
            return Explains.ADD;
        }
        return Explains.NO;
    }

    private static void bits(long grftt, Component c, List<Key> keys) {
        for (int bit = 0; bit < 63; bit++) {
            if ((grftt & (1L << bit)) != 0) {
                keys.add(new Key(c, bit));
            }
        }
    }
}
