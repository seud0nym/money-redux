package io.github.seud0nym.moneyredux.importer.mny.stage;

import io.github.seud0nym.moneyredux.importer.mny.Reason;
import io.github.seud0nym.moneyredux.importer.mny.Step;
import io.github.seud0nym.moneyredux.importer.mny.StepFailure;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * PAY rows to staging payees. Pure: no I/O, no logging. Duplicate names are allowed (the loader
 * merges them). Money keeps a payee's name variations as hidden rows whose {@code hpayParent} is
 * that payee (verified on the synthetic sample); parent and hidden flag are staged as they are.
 */
public final class Payees {

  /** One PAY row. {@code parent} is {@code hpayParent} (null or -1: none). */
  public record Row(long hpay, String name, Long parent, boolean hidden) {
    public Row(long hpay, String name) {
      this(hpay, name, null, false);
    }
  }

  public record Payee(
      long id, String name, Long parentId, boolean hidden, List<Adjustment> notes) {}

  public record Result(List<Payee> payees, int sourceRows, Tally tally) {}

  private Payees() {}

  public static Result transform(List<Row> rows) {
    List<Row> sorted = new ArrayList<>(rows);
    sorted.sort(Comparator.comparingLong(Row::hpay));
    Set<Long> seen = new HashSet<>();
    for (Row r : sorted) {
      if (!seen.add(r.hpay())) {
        throw StepFailure.of(Step.TRANSFORM, Reason.DUPLICATE_ID).id(r.hpay());
      }
    }
    Tally tally = new Tally();
    List<Payee> out = new ArrayList<>(sorted.size());
    for (Row r : sorted) {
      List<Adjustment> notes = new ArrayList<>();
      String name = MoneyValues.clean(r.name());
      if (name == null) {
        name = "Payee " + r.hpay();
        notes.add(Adjustment.NAME_MISSING);
      } else if (!name.equals(r.name())) {
        notes.add(Adjustment.NAME_TRIMMED);
      }
      Long parent = r.parent();
      if (parent != null && parent == -1) {
        parent = null;
      }
      if (parent != null && (parent == r.hpay() || !seen.contains(parent))) {
        parent = null;
        notes.add(Adjustment.PARENT_DANGLING);
      }
      if (r.hidden()) {
        notes.add(Adjustment.HIDDEN_KEPT);
      }
      notes.forEach(tally::add);
      out.add(new Payee(r.hpay(), name, parent, r.hidden(), List.copyOf(notes)));
    }
    return new Result(out, rows.size(), tally);
  }
}
