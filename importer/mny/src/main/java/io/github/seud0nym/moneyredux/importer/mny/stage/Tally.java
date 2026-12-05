package io.github.seud0nym.moneyredux.importer.mny.stage;

import java.util.EnumMap;
import java.util.Map;

/** Adjustment counts for one entity. */
public final class Tally {
    private final Map<Adjustment, Integer> counts = new EnumMap<>(Adjustment.class);

    public void add(Adjustment a) {
        counts.merge(a, 1, Integer::sum);
    }

    public int get(Adjustment a) {
        return counts.getOrDefault(a, 0);
    }

    public Map<Adjustment, Integer> asMap() {
        return counts;
    }
}
