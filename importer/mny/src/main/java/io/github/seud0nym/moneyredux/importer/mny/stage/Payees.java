package io.github.seud0nym.moneyredux.importer.mny.stage;

import io.github.seud0nym.moneyredux.importer.mny.Reason;
import io.github.seud0nym.moneyredux.importer.mny.Step;
import io.github.seud0nym.moneyredux.importer.mny.StepFailure;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** PAY rows to staging payees. Pure: no I/O, no logging. Duplicate names are allowed (the loader merges them). */
public final class Payees {

    public record Row(long hpay, String name) { }

    public record Payee(long id, String name, List<Adjustment> notes) { }

    public record Result(List<Payee> payees, int sourceRows, Tally tally) { }

    private Payees() {
    }

    public static Result transform(List<Row> rows) {
        List<Row> sorted = new ArrayList<>(rows);
        sorted.sort(Comparator.comparingLong(Row::hpay));
        Set<Long> seen = new HashSet<>();
        Tally tally = new Tally();
        List<Payee> out = new ArrayList<>(sorted.size());
        for (Row r : sorted) {
            if (!seen.add(r.hpay())) {
                throw StepFailure.of(Step.TRANSFORM, Reason.DUPLICATE_ID).id(r.hpay());
            }
            List<Adjustment> notes = new ArrayList<>();
            String name = MoneyValues.clean(r.name());
            if (name == null) {
                name = "Payee " + r.hpay();
                notes.add(Adjustment.NAME_MISSING);
            } else if (!name.equals(r.name())) {
                notes.add(Adjustment.NAME_TRIMMED);
            }
            notes.forEach(tally::add);
            out.add(new Payee(r.hpay(), name, List.copyOf(notes)));
        }
        return new Result(out, rows.size(), tally);
    }
}
