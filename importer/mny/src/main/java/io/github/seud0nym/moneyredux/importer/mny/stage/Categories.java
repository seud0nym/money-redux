package io.github.seud0nym.moneyredux.importer.mny.stage;

import io.github.seud0nym.moneyredux.importer.mny.Reason;
import io.github.seud0nym.moneyredux.importer.mny.Step;
import io.github.seud0nym.moneyredux.importer.mny.StepFailure;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** CAT rows to staging categories. Pure: no I/O, no logging. */
public final class Categories {

    public enum Kind {
        INCOME, EXPENSE;

        public String sql() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    /** One CAT row, as read from the raw archive. */
    public record Row(long hcat, Long parent, String name, Long lType, boolean hidden, Long hct) {
        public Row(long hcat, Long parent, String name, Long lType, boolean hidden) {
            this(hcat, parent, name, lType, hidden, null);
        }
    }

    /**
     * A CAT row that is a classification value, not a category: top level, no income/expense type, no children.
     * {@code hct} is CAT.hct when the column exists.
     */
    public record ClassValue(long id, String name, Long hct) { }

    /** One staging category. {@code depth} is 0 for top level. */
    public record Category(long id, Long parentId, String name, Kind kind, int depth, boolean hidden,
                           List<Adjustment> notes) { }

    /** Count of categories with one raw lType code (-1 for null) at one depth. */
    public record TypeCount(int depth, long lType) { }

    /** Categories in insertion order (parents before children). */
    public record Result(List<Category> categories, List<ClassValue> classValues, int sourceRows, Tally tally,
                         Map<TypeCount, Integer> typeCounts) {
        /** CAT rows not staged as categories (they are classification values). */
        public int skipped() {
            return classValues.size();
        }
    }

    private Categories() {
    }

    /**
     * Money's {@code CAT.lType} to a kind: 0 necessary and 1 discretionary are expenses, 2 and 3 are income.
     * <b>(unverified)</b>, from the old importer. Null for anything else.
     */
    static Kind kindOf(Long lType) {
        if (lType == null) {
            return null;
        }
        return switch (lType.intValue()) {
            case 0, 1 -> Kind.EXPENSE;
            case 2, 3 -> Kind.INCOME;
            default -> null;
        };
    }

    public static Result transform(List<Row> rows) {
        Map<Long, Row> byId = new TreeMap<>();
        for (Row r : rows) {
            if (byId.put(r.hcat(), r) != null) {
                throw StepFailure.of(Step.TRANSFORM, Reason.DUPLICATE_ID).id(r.hcat());
            }
        }
        Map<Long, List<Adjustment>> notes = new HashMap<>();
        for (Long id : byId.keySet()) {
            notes.put(id, new ArrayList<>());
        }

        // Resolve parents: none, dangling, or a real row.
        Map<Long, Long> parent = new HashMap<>();
        for (Row r : byId.values()) {
            Long p = r.parent();
            if (p == null || p == -1) {
                continue;
            }
            if (!byId.containsKey(p)) {
                notes.get(r.hcat()).add(Adjustment.PARENT_DANGLING);
                continue;
            }
            parent.put(r.hcat(), p);
        }

        // Break cycles: make the lowest id in each cycle top-level.
        for (Long start : byId.keySet()) {
            Set<Long> path = new LinkedHashSet<>();
            Long cur = start;
            while (cur != null && path.add(cur)) {
                cur = parent.get(cur);
            }
            if (cur != null) {
                List<Long> cycle = new ArrayList<>();
                boolean in = false;
                for (Long id : path) {
                    in |= id.equals(cur);
                    if (in) {
                        cycle.add(id);
                    }
                }
                Long cut = cycle.stream().min(Long::compare).orElseThrow();
                parent.remove(cut);
                notes.get(cut).add(Adjustment.PARENT_CYCLE);
            }
        }

        // Depth, then insertion order (depth, id).
        Map<Long, Integer> depth = new HashMap<>();
        for (Long id : byId.keySet()) {
            int d = 0;
            for (Long p = parent.get(id); p != null; p = parent.get(p)) {
                d++;
            }
            depth.put(id, d);
        }
        List<Row> ordered = new ArrayList<>(byId.values());
        ordered.sort(Comparator.<Row>comparingInt(r -> depth.get(r.hcat())).thenComparingLong(Row::hcat));

        // Kinds the direct children declare themselves, for top-level rows that declare none.
        Map<Long, Set<Kind>> childKinds = new HashMap<>();
        for (Row r : byId.values()) {
            Long p = parent.get(r.hcat());
            Kind k = kindOf(r.lType());
            if (p != null && k != null) {
                childKinds.computeIfAbsent(p, x -> new HashSet<>()).add(k);
            }
        }

        Map<TypeCount, Integer> typeCounts = new TreeMap<>(
                Comparator.comparingInt(TypeCount::depth).thenComparingLong(TypeCount::lType));
        Set<Long> hasChildren = new HashSet<>(parent.values());
        List<ClassValue> classValues = new ArrayList<>();
        Tally tally = new Tally();
        Map<Long, Kind> kinds = new HashMap<>();
        Map<Long, Set<String>> siblingNames = new HashMap<>();
        List<Category> out = new ArrayList<>(ordered.size());
        for (Row r : ordered) {
            List<Adjustment> n = notes.get(r.hcat());
            Long p = parent.get(r.hcat());

            typeCounts.merge(new TypeCount(depth.get(r.hcat()), r.lType() == null ? -1 : r.lType()), 1, Integer::sum);
            Kind own = kindOf(r.lType());
            if (p == null && own == null && !hasChildren.contains(r.hcat())) {
                String name = MoneyValues.clean(r.name());
                classValues.add(new ClassValue(r.hcat(), name == null ? "Classification value " + r.hcat() : name,
                        r.hct()));
                tally.add(Adjustment.MOVED_TO_CLASSIFICATION_VALUE);
                continue;
            }
            Kind kind;
            if (own == null) {
                Set<Kind> fromChildren = childKinds.getOrDefault(r.hcat(), Set.of());
                if (p != null) {
                    kind = kinds.get(p);
                    n.add(Adjustment.KIND_FROM_PARENT);
                } else if (fromChildren.size() == 1) {
                    kind = fromChildren.iterator().next();
                    n.add(Adjustment.KIND_FROM_CHILDREN);
                } else {
                    kind = Kind.EXPENSE;
                    n.add(Adjustment.KIND_DEFAULT_EXPENSE);
                }
            } else {
                kind = own;
                if (p != null && kinds.get(p) != own) {
                    n.add(Adjustment.KIND_DIFFERS_FROM_PARENT);
                }
            }
            kinds.put(r.hcat(), kind);

            String name = MoneyValues.clean(r.name());
            if (name == null) {
                name = "Category " + r.hcat();
                n.add(Adjustment.NAME_MISSING);
            } else {
                if (!name.equals(r.name())) {
                    n.add(Adjustment.NAME_TRIMMED);
                }
                String parentRaw = p == null ? null : MoneyValues.clean(byId.get(p).name());
                if (parentRaw != null && name.length() > parentRaw.length() && name.startsWith(parentRaw)) {
                    String rest = name.substring(parentRaw.length()).replaceFirst("^[\\s:]+", "");
                    if (!rest.isEmpty() && rest.length() < name.length() - parentRaw.length()) {
                        name = rest;
                        n.add(Adjustment.LEAF_FROM_PATH);
                    }
                }
            }

            Set<String> used = siblingNames.computeIfAbsent(p == null ? Long.MIN_VALUE : p, k -> new HashSet<>());
            String candidate = name;
            int k = 1;
            while (!used.add(Names.fold(candidate))) {
                k++;
                candidate = name + " (" + k + ")";
            }
            if (k > 1) {
                n.add(Adjustment.NAME_DUPLICATE_RENAMED);
            }
            if (r.hidden()) {
                n.add(Adjustment.HIDDEN_KEPT);
            }
            n.forEach(tally::add);
            out.add(new Category(r.hcat(), p, candidate, kind, depth.get(r.hcat()), r.hidden(), List.copyOf(n)));
        }
        return new Result(out, classValues, rows.size(), tally, typeCounts);
    }
}
