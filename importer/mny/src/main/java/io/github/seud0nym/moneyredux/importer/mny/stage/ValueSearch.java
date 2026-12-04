package io.github.seud0nym.moneyredux.importer.mny.stage;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Finds the quantity effect of each investment activity code, and how each security type is priced, from Money's
 * account values, without amounts leaving the private side. Pure.
 *
 * <p>It tries every combination of:
 * <ul>
 *   <li>an effect per activity code in use: add (+1), remove (-1) or none (0);</li>
 *   <li>a price source: Money's price list only, or the price list plus transaction prices (latest date wins);</li>
 *   <li>per security type code (SEC.sct) held in the compared accounts: priced per unit, or per 100 of face value
 *       (as bonds and term deposits are), i.e. value = quantity x price / 100.</li>
 * </ul>
 * For each, it computes every compared account's value (cash plus holdings at the latest price) and counts those equal
 * to Money's exactly. A negative holding makes its account fail: a sold-out account must come to exactly zero shares.
 */
public final class ValueSearch {

    private static final int MAX_CODES = 10;
    private static final int MAX_TYPES = 6;

    public enum PriceSource { PRICE_LIST, PRICE_LIST_AND_TRANSACTIONS }

    public record Rule(Map<Long, Integer> signs, PriceSource prices, Set<Long> per100Types,
                       List<Long> matchedAccounts, int compared, boolean isDefault) { }

    private ValueSearch() {
    }

    /** Latest price per security from the price list, optionally overridden by a later (or same-day) transaction price. */
    public static Map<Long, Long> latestPrices(List<Investments.Price> prices, Map<Long, LocalDate> txnDates,
                                               Map<Long, Long> txnPrices, PriceSource source) {
        Map<Long, LocalDate> dates = new TreeMap<>();
        Map<Long, Long> out = new TreeMap<>();
        for (Investments.Price p : prices) {
            LocalDate prev = dates.get(p.securityId());
            if (prev == null || p.asOf().isAfter(prev)) {
                dates.put(p.securityId(), p.asOf());
                out.put(p.securityId(), p.priceMicros());
            }
        }
        if (source == PriceSource.PRICE_LIST_AND_TRANSACTIONS) {
            txnPrices.forEach((sec, price) -> {
                LocalDate d = txnDates.get(sec);
                LocalDate prev = dates.get(sec);
                if (prev == null || !d.isBefore(prev)) {
                    out.put(sec, price);
                }
            });
        }
        return out;
    }

    /** Account value in cents; null if a holding is negative or a positive holding has no price. */
    public static Long value(long cash, Map<Long, Long> holdings, Map<Long, Long> prices) {
        return value(cash, holdings, prices, Map.of(), Set.of());
    }

    /** As above; securities whose type is in {@code per100Types} are valued per 100 of face value. */
    public static Long value(long cash, Map<Long, Long> holdings, Map<Long, Long> prices, Map<Long, Long> secTypes,
                             Set<Long> per100Types) {
        long total = cash;
        for (Map.Entry<Long, Long> h : holdings.entrySet()) {
            long q = h.getValue();
            if (q < 0) {
                return null;
            }
            if (q == 0) {
                continue;
            }
            Long p = prices.get(h.getKey());
            if (p == null) {
                return null;
            }
            double divisor = per100Types.contains(secTypes.getOrDefault(h.getKey(), -1L)) ? 1e12 : 1e10;
            total += Math.round(q * 1.0 * p / divisor);
        }
        return total;
    }

    /**
     * @param money    Money's value per compared account
     * @param cash     staged cash per account
     * @param secTypes SEC.sct per security
     * @return the default rule's result first (marked), then the best other rules, at most {@code top} of them
     */
    public static List<Rule> search(Map<Investments.QtyKey, Long> quantities, Map<Long, Long> money,
                                    Map<Long, Long> cash, List<Investments.Price> prices,
                                    Map<Long, LocalDate> txnDates, Map<Long, Long> txnPrices,
                                    Map<Long, Integer> defaults, Map<Long, Long> secTypes, int top) {
        TreeSet<Long> codes = new TreeSet<>();
        TreeSet<Long> types = new TreeSet<>();
        quantities.keySet().forEach(k -> {
            codes.add(k.act());
            if (money.containsKey(k.accountId())) {
                types.add(secTypes.getOrDefault(k.securityId(), -1L));
            }
        });
        List<Long> codeList = new ArrayList<>(codes);
        List<Long> typeList = new ArrayList<>(types);
        Map<PriceSource, Map<Long, Long>> priceSets = new TreeMap<>();
        for (PriceSource s : PriceSource.values()) {
            priceSets.put(s, latestPrices(prices, txnDates, txnPrices, s));
        }
        Map<Long, Integer> def = new TreeMap<>();
        codeList.forEach(c -> def.put(c, defaults.getOrDefault(c, 0)));
        List<Rule> out = new ArrayList<>();
        out.add(evaluate(def, Investments.holdings(quantities, def), PriceSource.PRICE_LIST, Set.of(), money, cash,
                priceSets, secTypes, true));
        if (codeList.size() > MAX_CODES || typeList.size() > MAX_TYPES) {
            return out;
        }
        List<Rule> found = new ArrayList<>();
        int combos = (int) Math.pow(3, codeList.size());
        for (int n = 0; n < combos; n++) {
            Map<Long, Integer> signs = new TreeMap<>();
            int x = n;
            for (Long c : codeList) {
                signs.put(c, x % 3 - 1);
                x /= 3;
            }
            Map<Long, Map<Long, Long>> held = Investments.holdings(quantities, signs);
            for (int mask = 0; mask < (1 << typeList.size()); mask++) {
                Set<Long> per100 = new TreeSet<>();
                for (int i = 0; i < typeList.size(); i++) {
                    if ((mask & (1 << i)) != 0) {
                        per100.add(typeList.get(i));
                    }
                }
                for (PriceSource s : PriceSource.values()) {
                    Rule r = evaluate(signs, held, s, per100, money, cash, priceSets, secTypes, false);
                    if (!r.matchedAccounts().isEmpty()) {
                        found.add(r);
                    }
                }
            }
        }
        found.sort(Comparator.<Rule>comparingInt(r -> -r.matchedAccounts().size())
                .thenComparingInt(r -> distanceFromDefault(r.signs(), defaults) + r.per100Types().size())
                .thenComparing(Rule::prices));
        out.addAll(found.subList(0, Math.min(top, found.size())));
        return out;
    }

    private static Rule evaluate(Map<Long, Integer> signs, Map<Long, Map<Long, Long>> held, PriceSource source,
                                 Set<Long> per100, Map<Long, Long> money, Map<Long, Long> cash,
                                 Map<PriceSource, Map<Long, Long>> priceSets, Map<Long, Long> secTypes,
                                 boolean isDefault) {
        List<Long> matched = new ArrayList<>();
        for (Map.Entry<Long, Long> m : new TreeMap<>(money).entrySet()) {
            Long v = value(cash.getOrDefault(m.getKey(), 0L), held.getOrDefault(m.getKey(), Map.of()),
                    priceSets.get(source), secTypes, per100);
            if (v != null && v.longValue() == m.getValue()) {
                matched.add(m.getKey());
            }
        }
        return new Rule(signs, source, per100, matched, money.size(), isDefault);
    }

    private static int distanceFromDefault(Map<Long, Integer> signs, Map<Long, Integer> defaults) {
        int d = 0;
        for (Map.Entry<Long, Integer> e : signs.entrySet()) {
            if (!e.getValue().equals(defaults.getOrDefault(e.getKey(), 0))) {
                d++;
            }
        }
        return d;
    }
}
