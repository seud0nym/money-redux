package io.github.seud0nym.moneyredux.importer.mny.stage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.seud0nym.moneyredux.importer.mny.Reason;
import io.github.seud0nym.moneyredux.importer.mny.Step;
import io.github.seud0nym.moneyredux.importer.mny.StepFailure;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Institutions, and the institution, favourite, limit and notes rules of accounts. Synthetic. */
class InstitutionsTest {

  static final LocalDate RUN = LocalDate.of(2026, 1, 1);

  static Institutions.Row fi(long hfi, String name, boolean hidden, String comment) {
    return new Institutions.Row(hfi, name, hidden, comment);
  }

  // Money AT codes used by the fixture: 0 bank, 1 credit card, 2 cash.
  static Accounts.Row acct(long id, long at, Long hfi, String limit) {
    return new Accounts.Row(
        id, "CANARY Acct " + id, at, null, "0", false, null, hfi, false, limit, null);
  }

  static Accounts.Result accounts(Set<Long> institutionIds, Accounts.Row... rows) {
    return Accounts.transform(List.of(rows), Map.of(), null, RUN, institutionIds);
  }

  // ---- Institutions.transform

  @Test
  void institutionsAreSortedByIdAndEveryRowIsStaged() {
    var r =
        Institutions.transform(
            List.of(fi(3, "CANARY C", false, null), fi(1, "CANARY A", true, "CANARY note")));
    assertEquals(2, r.sourceRows());
    assertEquals(
        List.of(
            new Institutions.Institution(1, "CANARY A", "CANARY note", true),
            new Institutions.Institution(3, "CANARY C", null, false)),
        r.institutions());
  }

  @Test
  void noInstitutionsGivesAnEmptyResult() {
    var r = Institutions.transform(List.of());
    assertEquals(0, r.sourceRows());
    assertEquals(List.of(), r.institutions());
  }

  @Test
  void blankOrNullNameGetsAStandInAndIsCounted() {
    var r = Institutions.transform(List.of(fi(5, null, false, null), fi(6, "   ", false, null)));
    assertEquals(
        List.of("Institution 5", "Institution 6"),
        r.institutions().stream().map(Institutions.Institution::name).toList());
    assertEquals(2, r.tally().get(Adjustment.NAME_MISSING));
  }

  @Test
  void paddedNameIsTrimmedAndCounted() {
    var r = Institutions.transform(List.of(fi(1, "  CANARY Padded ", false, null)));
    assertEquals("CANARY Padded", r.institutions().get(0).name());
    assertEquals(1, r.tally().get(Adjustment.NAME_TRIMMED));
  }

  @Test
  void duplicateNamesIgnoringCaseAreRenamedInIdOrder() {
    var r =
        Institutions.transform(
            List.of(
                fi(3, "canary bank", false, null),
                fi(1, "CANARY Bank", false, null),
                fi(2, "CANARY BANK ", false, null)));
    assertEquals(
        List.of("CANARY Bank", "CANARY BANK (2)", "canary bank (3)"),
        r.institutions().stream().map(Institutions.Institution::name).toList());
    assertEquals(2, r.tally().get(Adjustment.NAME_DUPLICATE_RENAMED));
  }

  @Test
  void notesAreKeptAsStoredWithoutTrimming() {
    var r = Institutions.transform(List.of(fi(1, "CANARY A", false, "  CANARY note \n")));
    assertEquals("  CANARY note \n", r.institutions().get(0).notes());
  }

  @Test
  void duplicateInstitutionIdStops() {
    StepFailure f =
        assertThrows(
            StepFailure.class,
            () ->
                Institutions.transform(
                    List.of(fi(1, "CANARY A", false, null), fi(1, "CANARY B", false, null))));
    assertEquals(Step.TRANSFORM, f.step());
    assertEquals(Reason.DUPLICATE_ID, f.reason());
  }

  // ---- Accounts: institution

  @Test
  void noInstitutionAndMinusOneGiveNullWithoutAnAdjustment() {
    var r = accounts(Set.of(1L), acct(1, 0, null, null), acct(2, 0, -1L, null));
    assertNull(r.accounts().get(0).institutionId());
    assertNull(r.accounts().get(1).institutionId());
    assertEquals(0, r.tally().get(Adjustment.INSTITUTION_DANGLING));
  }

  @Test
  void knownInstitutionIsKept() {
    var r = accounts(Set.of(1L, 2L), acct(1, 0, 2L, null));
    assertEquals(2L, r.accounts().get(0).institutionId());
    assertEquals(0, r.tally().get(Adjustment.INSTITUTION_DANGLING));
  }

  @Test
  void danglingInstitutionIsNulledAndCounted() {
    var r = accounts(Set.of(1L), acct(1, 0, 99L, null));
    assertNull(r.accounts().get(0).institutionId());
    assertEquals(1, r.tally().get(Adjustment.INSTITUTION_DANGLING));
    assertTrue(r.accounts().get(0).notes().contains(Adjustment.INSTITUTION_DANGLING));
  }

  // ---- Accounts: favourite, notes

  @Test
  void favouriteAndCommentAreCopiedAsStored() {
    var row =
        new Accounts.Row(
            1, "CANARY A", 0L, null, "0", false, null, null, true, null, " CANARY note ");
    var a = Accounts.transform(List.of(row), Map.of(), null, RUN, Set.of()).accounts().get(0);
    assertEquals(true, a.favourite());
    assertEquals(" CANARY note ", a.comment());
  }

  // ---- Accounts: limits

  @Test
  void creditCardLimitIsTheNegatedStoredLimit() {
    var a = accounts(Set.of(), acct(1, 1, null, "-5000.0000")).accounts().get(0);
    assertEquals(-500000L, a.srcLimitCents());
    assertEquals(500000L, a.creditLimitCents());
  }

  @Test
  void zeroLimitOnACardIsAZeroCreditLimit() {
    var a = accounts(Set.of(), acct(1, 1, null, "0.0000")).accounts().get(0);
    assertEquals(0L, a.srcLimitCents());
    assertEquals(0L, a.creditLimitCents());
  }

  @Test
  void noLimitGivesNullsAndNoAdjustment() {
    var r = accounts(Set.of(), acct(1, 1, null, null), acct(2, 0, null, null));
    for (var a : r.accounts()) {
      assertNull(a.srcLimitCents());
      assertNull(a.creditLimitCents());
    }
    assertEquals(0, r.tally().get(Adjustment.LIMIT_NOT_CREDIT_CARD));
    assertEquals(0, r.tally().get(Adjustment.CREDIT_LIMIT_POSITIVE_IN_MONEY));
  }

  @Test
  void positiveLimitOnACardIsKeptRawButNotACreditLimit() {
    var r = accounts(Set.of(), acct(1, 1, null, "100.0000"));
    var a = r.accounts().get(0);
    assertEquals(10000L, a.srcLimitCents());
    assertNull(a.creditLimitCents());
    assertEquals(1, r.tally().get(Adjustment.CREDIT_LIMIT_POSITIVE_IN_MONEY));
  }

  @Test
  void limitOnANonCardIsKeptRawWithSignAndCounted() {
    var r = accounts(Set.of(), acct(1, 0, null, "-1000.0000"), acct(2, 2, null, "250.0000"));
    assertEquals(-100000L, r.accounts().get(0).srcLimitCents());
    assertNull(r.accounts().get(0).creditLimitCents());
    assertEquals(25000L, r.accounts().get(1).srcLimitCents());
    assertNull(r.accounts().get(1).creditLimitCents());
    assertEquals(2, r.tally().get(Adjustment.LIMIT_NOT_CREDIT_CARD));
  }

  @Test
  void zeroLimitOnANonCardHasNoAdjustment() {
    var r = accounts(Set.of(), acct(1, 0, null, "0.0000"));
    assertEquals(0L, r.accounts().get(0).srcLimitCents());
    assertNull(r.accounts().get(0).creditLimitCents());
    assertEquals(0, r.tally().get(Adjustment.LIMIT_NOT_CREDIT_CARD));
  }

  @Test
  void fractionalCentLimitStopsWithTheAccountId() {
    StepFailure f =
        assertThrows(StepFailure.class, () -> accounts(Set.of(), acct(7, 1, null, "-1.2345")));
    assertEquals(Step.TRANSFORM, f.step());
    assertEquals(Reason.AMOUNT_NOT_WHOLE_CENTS, f.reason());
  }
}
