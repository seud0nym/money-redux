package io.github.seud0nym.moneyredux.importer.mny.stage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** How cards are paid, and the closing day from the last statement. Synthetic. */
class CardPaymentsTest {

  /** Money's "no date". */
  static final String NO_DATE = "+10000-02-28T00:00:00";

  static Accounts.Account account(long id, AccountKind kind) {
    return new Accounts.Account(
        id,
        "CANARY Acct " + id,
        kind,
        1,
        null,
        null,
        0,
        null,
        List.of(),
        null,
        false,
        null,
        null,
        null);
  }

  static CardPayments.Result cards(Map<Long, Long> spending, CardPayments.Row... rows) {
    return CardPayments.transform(
        List.of(rows),
        List.of(rows).stream().map(r -> account(r.hacct(), AccountKind.CREDIT_CARD)).toList(),
        spending);
  }

  static Integer day(String start, String end) {
    return cards(Map.of(), new CardPayments.Row(1, 1L, start, end)).cards().get(1L).statementDay();
  }

  @Test
  void oneIsPaidInFullAndZeroIsNot() {
    var r =
        cards(
            Map.of(),
            new CardPayments.Row(1, 1L, "2026-02-16T00:00:00", "2026-03-15T00:00:00"),
            new CardPayments.Row(2, 0L, NO_DATE, NO_DATE));
    assertEquals(new CardPayments.Card(true, 15, LocalDate.of(2026, 3, 15), 1L), r.cards().get(1L));
    assertEquals(new CardPayments.Card(false, null, null, 0L), r.cards().get(2L));
    assertEquals(Map.of(), r.tally().asMap());
  }

  @Test
  void anUnknownCodeIsNotGuessedAndIsCounted() {
    var r =
        cards(
            Map.of(),
            new CardPayments.Row(1, 2L, NO_DATE, NO_DATE),
            new CardPayments.Row(2, null, null, null));
    assertNull(r.cards().get(1L).paidInFull());
    assertEquals(2L, r.cards().get(1L).srcCpm());
    assertNull(r.cards().get(2L).paidInFull());
    assertEquals(Map.of(Adjustment.CARD_PAYMENT_CODE_UNKNOWN, 1), r.tally().asMap());
  }

  @Test
  void aCardPaidInFullButNeverBalancedIsCounted() {
    var r = cards(Map.of(), new CardPayments.Row(1, 1L, NO_DATE, NO_DATE));
    assertEquals(true, r.cards().get(1L).paidInFull());
    assertNull(r.cards().get(1L).statementDay());
    assertEquals(Map.of(Adjustment.CARD_STATEMENT_DAY_UNKNOWN, 1), r.tally().asMap());
  }

  @Test
  void otherKindsKeepOnlyTheRawCode() {
    var r =
        CardPayments.transform(
            List.of(new CardPayments.Row(1, 1L, "2026-03-01T00:00:00", "2026-03-31T00:00:00")),
            List.of(account(1, AccountKind.BANK)),
            Map.of());
    assertEquals(new CardPayments.Card(null, null, null, 1L), r.cards().get(1L));
    assertEquals(Map.of(), r.byCode());
  }

  @Test
  void aStatementOfAWholeMonthClosesOnTheLastDay() {
    assertEquals(-1, day("2026-11-01T00:00:00", "2026-11-30T00:00:00"));
    assertEquals(-1, day("2026-02-01T00:00:00", "2026-02-28T00:00:00"));
    assertEquals(-1, day(NO_DATE, "2026-11-30T00:00:00"));
  }

  @Test
  void aMonthEndThatIsOnlyTheUsualDayKeepsItsNumber() {
    assertEquals(28, day("2026-01-29T00:00:00", "2026-02-28T00:00:00"));
    assertEquals(30, day("2026-03-31T00:00:00", "2026-04-30T00:00:00"));
    assertEquals(28, day("2028-01-29T00:00:00", "2028-02-28T00:00:00"));
  }

  @Test
  void aClosingDayFebruaryCutShortComesFromTheStatementBefore() {
    assertEquals(30, day("2026-01-31T00:00:00", "2026-02-28T00:00:00"));
    assertEquals(29, day("2026-01-30T00:00:00", "2026-02-28T00:00:00"));
    assertEquals(30, day("2028-01-31T00:00:00", "2028-02-29T00:00:00"));
    // The one after: 1 to 30 March, from a statement that closed on 28 February.
    assertEquals(30, day("2026-03-01T00:00:00", "2026-03-30T00:00:00"));
  }

  @Test
  void cardsAreCountedPerCode() {
    var r =
        cards(
            Map.of(1L, 50000L, 3L, 100L),
            new CardPayments.Row(1, 1L, "2026-02-16T00:00:00", "2026-03-15T00:00:00"),
            new CardPayments.Row(2, 1L, NO_DATE, NO_DATE),
            new CardPayments.Row(3, 0L, NO_DATE, NO_DATE),
            new CardPayments.Row(4, null, null, null));
    assertEquals(
        Map.of(
            1L, new CardPayments.CodeCount(2, 1, 1),
            0L, new CardPayments.CodeCount(1, 1, 0),
            -1L, new CardPayments.CodeCount(1, 0, 0)),
        r.byCode());
  }
}
