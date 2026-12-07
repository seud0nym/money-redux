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
 * FI rows to staging institutions. Pure: no I/O, no logging. Every row is staged, used by an
 * account or not; names are made unique ignoring case, as account names are.
 */
public final class Institutions {

  /** One FI row, as read from the raw archive. */
  public record Row(long hfi, String name, boolean hidden, String comment) {}

  public record Institution(long id, String name, String notes, boolean hidden) {}

  public record Result(List<Institution> institutions, int sourceRows, Tally tally) {}

  private Institutions() {}

  public static Result transform(List<Row> rows) {
    List<Row> sorted = new ArrayList<>(rows);
    sorted.sort(Comparator.comparingLong(Row::hfi));
    Set<Long> seen = new HashSet<>();
    Names names = new Names();
    Tally tally = new Tally();
    List<Institution> out = new ArrayList<>(sorted.size());
    for (Row r : sorted) {
      if (!seen.add(r.hfi())) {
        throw StepFailure.of(Step.TRANSFORM, Reason.DUPLICATE_ID).id(r.hfi());
      }
      String name = MoneyValues.clean(r.name());
      if (name == null) {
        name = "Institution " + r.hfi();
        tally.add(Adjustment.NAME_MISSING);
      } else if (!name.equals(r.name())) {
        tally.add(Adjustment.NAME_TRIMMED);
      }
      boolean[] renamed = new boolean[1];
      name = names.claim(name, renamed);
      if (renamed[0]) {
        tally.add(Adjustment.NAME_DUPLICATE_RENAMED);
      }
      out.add(new Institution(r.hfi(), name, r.comment(), r.hidden()));
    }
    return new Result(out, rows.size(), tally);
  }
}
