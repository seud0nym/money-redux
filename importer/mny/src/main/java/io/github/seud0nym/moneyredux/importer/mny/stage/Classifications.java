package io.github.seud0nym.moneyredux.importer.mny.stage;

import io.github.seud0nym.moneyredux.importer.mny.Reason;
import io.github.seud0nym.moneyredux.importer.mny.Step;
import io.github.seud0nym.moneyredux.importer.mny.StepFailure;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** CT rows to staging classifications, and CAT classification-value rows linked to them. Pure. */
public final class Classifications {

    public record Row(long hct, String name, Long fldTrn) { }

    public record Classification(long id, String name, Long srcFld) { }

    public record Value(long id, Long classificationId, String name) { }

    public record Result(List<Classification> classifications, List<Value> values, int sourceRows, Tally tally) { }

    private Classifications() {
    }

    public static Result transform(List<Row> rows, List<Categories.ClassValue> classValues) {
        List<Row> sorted = new ArrayList<>(rows);
        sorted.sort(Comparator.comparingLong(Row::hct));
        Set<Long> ids = new HashSet<>();
        Tally tally = new Tally();
        List<Classification> out = new ArrayList<>();
        for (Row r : sorted) {
            if (!ids.add(r.hct())) {
                throw StepFailure.of(Step.TRANSFORM, Reason.DUPLICATE_ID).id(r.hct());
            }
            String name = MoneyValues.clean(r.name());
            if (name == null) {
                name = "Classification " + r.hct();
                tally.add(Adjustment.NAME_MISSING);
            }
            out.add(new Classification(r.hct(), name, r.fldTrn()));
        }
        List<Value> values = new ArrayList<>();
        for (Categories.ClassValue v : classValues) {
            Long cls = v.hct() != null && ids.contains(v.hct()) ? v.hct() : null;
            if (cls == null) {
                tally.add(Adjustment.CLASSIFICATION_UNKNOWN);
            }
            values.add(new Value(v.id(), cls, v.name()));
        }
        return new Result(out, values, rows.size(), tally);
    }
}
