package io.github.seud0nym.moneyredux.importer.mny.stage;

import io.github.seud0nym.moneyredux.importer.mny.Reason;
import io.github.seud0nym.moneyredux.importer.mny.Step;
import io.github.seud0nym.moneyredux.importer.mny.StepFailure;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * CT rows to staging classifications, and CAT classification-value rows linked to them. Pure.
 *
 * <p>Verified on the synthetic sample: CT.ctid is the slot. ctid 0 is Money's category dimension
 * (every category's CAT.hct names it); the values used in TRN.lHcls1 belong to the CT row with ctid
 * 1, those in lHcls2 to ctid 2. CT.fldTrn is not the slot.
 */
public final class Classifications {

  /** One CT row. {@code ctid} is null when the column is absent or empty. */
  public record Row(long hct, String name, Long fldTrn, Long ctid) {
    public Row(long hct, String name, Long fldTrn) {
      this(hct, name, fldTrn, null);
    }
  }

  /** {@code slot} is 1 or 2, or null for a CT row that is not a classification slot. */
  public record Classification(long id, String name, Long srcFld, Long slot, Long srcCtid) {}

  public record Value(long id, Long classificationId, String name, Long parentId) {}

  public record Result(
      List<Classification> classifications, List<Value> values, int sourceRows, Tally tally) {}

  private Classifications() {}

  /**
   * The slot of each CT row that is one: its ctid when that is 1 or 2, the first row (by hct) for
   * each slot. Keyed by hct.
   */
  public static Map<Long, Long> slots(List<Row> rows) {
    Map<Long, Long> out = new TreeMap<>();
    Set<Long> taken = new HashSet<>();
    List<Row> sorted = new ArrayList<>(rows);
    sorted.sort(Comparator.comparingLong(Row::hct));
    for (Row r : sorted) {
      Long c = r.ctid();
      if (c != null && (c == 1 || c == 2) && taken.add(c)) {
        out.put(r.hct(), c);
      }
    }
    return out;
  }

  /**
   * Every CT row that is a classification (ctid 1 or 2), whether or not it got the slot: the CAT
   * rows of a second classification with the same ctid are still classification values, not
   * categories. It gets no slot, so the app import stops on its values rather than losing them.
   */
  public static Set<Long> classificationIds(List<Row> rows) {
    Set<Long> out = new TreeSet<>();
    for (Row r : rows) {
      Long c = r.ctid();
      if (c != null && (c == 1 || c == 2)) {
        out.add(r.hct());
      }
    }
    return out;
  }

  public static Result transform(List<Row> rows, List<Categories.ClassValue> classValues) {
    List<Row> sorted = new ArrayList<>(rows);
    sorted.sort(Comparator.comparingLong(Row::hct));
    Set<Long> ids = new HashSet<>();
    Map<Long, Long> slots = slots(rows);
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
      Long slot = slots.get(r.hct());
      Long c = r.ctid();
      if (slot == null && c != null && (c == 1 || c == 2)) {
        tally.add(Adjustment.CLASSIFICATION_SLOT_DUPLICATE);
      }
      out.add(new Classification(r.hct(), name, r.fldTrn(), slot, r.ctid()));
    }
    List<Value> values = new ArrayList<>();
    for (Categories.ClassValue v : classValues) {
      Long cls = v.hct() != null && ids.contains(v.hct()) ? v.hct() : null;
      if (cls == null) {
        tally.add(Adjustment.CLASSIFICATION_UNKNOWN);
      }
      values.add(new Value(v.id(), cls, v.name(), v.parentId()));
    }
    return new Result(out, values, rows.size(), tally);
  }
}
