package io.github.seud0nym.moneyredux.importer.mny.stage;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Money securities to staging. Synthetic rows only. */
class InvestmentsTest {

  private static Investments.Result securities(List<Long> codes) {
    List<Investments.SecRow> rows = new ArrayList<>();
    for (Long sct : codes) {
      rows.add(new Investments.SecRow(rows.size() + 1, "CANARY Security", null, sct, false));
    }
    return Investments.transform(
        rows, List.of(), List.of(), List.of(), List.of(), Set.of(), Investments.DEFAULT_SIGNS);
  }

  @Test
  void everyKnownTypeCodeHasItsKindAndKeepsTheRawCode() {
    var r = securities(List.of(1L, 2L, 3L, 4L, 5L, 7L, 9L, 10L));
    assertEquals(
        List.of("share", "managed_fund", "bond", "cash", "bond", "index", "cash", "other"),
        r.securities().stream().map(Investments.Security::kind).toList());
    assertEquals(
        List.of(1L, 2L, 3L, 4L, 5L, 7L, 9L, 10L),
        r.securities().stream().map(Investments.Security::srcType).toList());
    assertEquals(
        0, r.tally().get(Adjustment.SECURITY_TYPE_UNKNOWN), "10 is Money's own 'other', not a gap");
  }

  @Test
  void unknownAndMissingTypeCodesAreOtherAndCounted() {
    // The last is 1 in its low 32 bits: it must not be read as a share.
    long wide = (1L << 32) + 1;
    var r = securities(Arrays.asList(6L, 8L, 8L, 0L, null, wide));
    assertEquals(
        List.of("other", "other", "other", "other", "other", "other"),
        r.securities().stream().map(Investments.Security::kind).toList());
    assertEquals(
        Arrays.asList(6L, 8L, 8L, 0L, null, wide),
        r.securities().stream().map(Investments.Security::srcType).toList());
    assertEquals(6, r.tally().get(Adjustment.SECURITY_TYPE_UNKNOWN));
    assertEquals(Map.of(-1L, 1, 0L, 1, 6L, 1, 8L, 2, wide, 1), r.typeCounts());
  }
}
