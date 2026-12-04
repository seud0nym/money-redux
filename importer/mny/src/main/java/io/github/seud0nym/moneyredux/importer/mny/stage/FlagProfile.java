package io.github.seud0nym.moneyredux.importer.mny.stage;

import java.time.LocalDate;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Structure of TRN rows carrying a {@code grftt} bit whose meaning is not known (17, 18, 19): what else is true of
 * them, as counts only, so the bit can be named without reading a row. Pure.
 */
public final class FlagProfile {

    /** Bits profiled. */
    public static final List<Integer> BITS = List.of(17, 18, 19);

    /** A structural property of a row. */
    public enum Feature {
        NO_ACCOUNT, UNSTAGED_ACCOUNT, NO_DATE, FUTURE, ZERO_AMOUNT, POSITIVE, NEGATIVE, HAS_PAYEE, HAS_CATEGORY,
        HAS_MEMO, HAS_NUMBER, HAS_SECURITY, CLEARED, RECONCILED, SPLIT_PARENT, SPLIT_CHILD, TRANSFER,
        TRANSFER_PARTNER_SAME_BIT, BILL_TEMPLATE, BILL_PAYMENT
    }

    /**
     * @param features per bit, rows with each feature
     * @param coBits   per bit, rows also carrying each other bit
     */
    public record Result(Map<Integer, Map<Feature, Integer>> features, Map<Integer, Map<Integer, Integer>> coBits) { }

    private FlagProfile() {
    }

    public static Result profile(List<Transactions.Row> rows, List<Transactions.SplitLink> splitLinks,
                                 List<Transactions.XferLink> xferLinks, Set<Long> stagedAccountIds,
                                 Collection<Long> billTemplateTxnIds, Set<Long> billPaymentTxnIds, LocalDate today) {
        Set<Long> parents = new HashSet<>();
        Set<Long> children = new HashSet<>();
        for (Transactions.SplitLink l : splitLinks) {
            parents.add(l.parent());
            children.add(l.child());
        }
        Map<Long, Long> partner = new HashMap<>();
        for (Transactions.XferLink l : xferLinks) {
            partner.put(l.from(), l.link());
            partner.put(l.link(), l.from());
        }
        Map<Long, Long> flags = new HashMap<>();
        rows.forEach(r -> flags.put(r.htrn(), r.grftt()));
        Set<Long> templates = new HashSet<>(billTemplateTxnIds);

        Map<Integer, Map<Feature, Integer>> features = new TreeMap<>();
        Map<Integer, Map<Integer, Integer>> coBits = new TreeMap<>();
        for (Transactions.Row r : rows) {
            for (int bit : BITS) {
                if ((r.grftt() & (1L << bit)) == 0) {
                    continue;
                }
                Map<Feature, Integer> f = features.computeIfAbsent(bit, k -> new EnumMap<>(Feature.class));
                Map<Integer, Integer> co = coBits.computeIfAbsent(bit, k -> new TreeMap<>());
                for (int other = 0; other < 63; other++) {
                    if (other != bit && (r.grftt() & (1L << other)) != 0) {
                        co.merge(other, 1, Integer::sum);
                    }
                }
                if (r.hacct() == null || r.hacct() < 0) {
                    add(f, Feature.NO_ACCOUNT);
                } else if (!stagedAccountIds.contains(r.hacct())) {
                    add(f, Feature.UNSTAGED_ACCOUNT);
                }
                LocalDate d = date(r.dt());
                if (d == null) {
                    add(f, Feature.NO_DATE);
                } else if (d.isAfter(today)) {
                    add(f, Feature.FUTURE);
                }
                int sign = r.amt() == null ? 0 : MoneyValues.cents(r.amt()) == 0 ? 0
                        : Long.signum(MoneyValues.cents(r.amt()));
                add(f, sign == 0 ? Feature.ZERO_AMOUNT : sign > 0 ? Feature.POSITIVE : Feature.NEGATIVE);
                if (r.lHpay() != null && r.lHpay() >= 0) {
                    add(f, Feature.HAS_PAYEE);
                }
                if (r.hcat() != null && r.hcat() >= 0) {
                    add(f, Feature.HAS_CATEGORY);
                }
                if (r.memo() != null && !r.memo().isEmpty()) {
                    add(f, Feature.HAS_MEMO);
                }
                if (r.szId() != null && r.szId().length() > 1) {
                    add(f, Feature.HAS_NUMBER);
                }
                if (r.hsec() != null && r.hsec() >= 0) {
                    add(f, Feature.HAS_SECURITY);
                }
                if (r.cs() != null && r.cs() == 1) {
                    add(f, Feature.CLEARED);
                } else if (r.cs() != null && r.cs() == 2) {
                    add(f, Feature.RECONCILED);
                }
                if (parents.contains(r.htrn())) {
                    add(f, Feature.SPLIT_PARENT);
                }
                if (children.contains(r.htrn())) {
                    add(f, Feature.SPLIT_CHILD);
                }
                Long p = partner.get(r.htrn());
                if (p != null) {
                    add(f, Feature.TRANSFER);
                    Long pf = flags.get(p);
                    if (pf != null && (pf & (1L << bit)) != 0) {
                        add(f, Feature.TRANSFER_PARTNER_SAME_BIT);
                    }
                }
                if (templates.contains(r.htrn())) {
                    add(f, Feature.BILL_TEMPLATE);
                }
                if (billPaymentTxnIds.contains(r.htrn())) {
                    add(f, Feature.BILL_PAYMENT);
                }
            }
        }
        return new Result(features, coBits);
    }

    private static void add(Map<Feature, Integer> f, Feature x) {
        f.merge(x, 1, Integer::sum);
    }

    private static LocalDate date(String dt) {
        if (dt == null || dt.length() < 10 || dt.startsWith("+")) {
            return null;
        }
        try {
            return LocalDate.parse(dt.substring(0, 10));
        } catch (java.time.format.DateTimeParseException e) {
            return null;
        }
    }
}
