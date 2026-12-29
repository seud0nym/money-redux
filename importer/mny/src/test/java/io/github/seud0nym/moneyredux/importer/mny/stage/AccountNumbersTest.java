package io.github.seud0nym.moneyredux.importer.mny.stage;

import static io.github.seud0nym.moneyredux.importer.mny.fixtures.SyntheticMoney.scrambled;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.github.seud0nym.moneyredux.importer.mny.stage.AccountNumbers.Outcome;
import io.github.seud0nym.moneyredux.importer.mny.stage.AccountNumbers.Result;
import io.github.seud0nym.moneyredux.importer.mny.stage.AccountNumbers.State;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Synthetic numbers only. */
class AccountNumbersTest {

  private static final String MARKER = AccountNumbers.MARKER_NUMBER;

  /** Account 0 is named {@code marker}; the others are given in order, from 1 (null: none). */
  private static Result decode(String marker, String markerNumber, String... numbers) {
    List<Accounts.Row> rows = new ArrayList<>();
    Map<Long, String> scrambled = new HashMap<>();
    for (int i = numbers.length; i >= 0; i--) {
      String number = i == 0 ? markerNumber : numbers[i - 1];
      String name = i == 0 ? marker : "CANARY_" + i;
      rows.add(new Accounts.Row(i, name, 0L, null, "0", false, null, null, false, null, null));
      if (number != null) {
        scrambled.put((long) i, scrambled(number));
      }
    }
    return AccountNumbers.decode(rows, scrambled, MARKER);
  }

  private static void assertLocked(Outcome outcome, int locked, Result r) {
    assertEquals(outcome, r.outcome());
    assertEquals(locked, r.count(State.LOCKED));
    assertEquals(0, r.count(State.DECODED));
  }

  @Test
  void theLastFourLettersAndDigitsAreKept() {
    Result r =
        decode(
            "_MoneyRedux", MARKER, "1234-567-89", "123456 78901234", "12", null, "AB-12c", " - ");
    assertEquals(Outcome.UNLOCKED, r.outcome());
    assertEquals("6789", r.byAccount().get(1L).last4());
    assertEquals("1234", r.byAccount().get(2L).last4());
    assertEquals("12", r.byAccount().get(3L).last4());
    assertEquals(State.NONE, r.byAccount().get(4L).state());
    assertEquals("B12c", r.byAccount().get(5L).last4());
    assertEquals(State.NONE, r.byAccount().get(6L).state());
    assertNull(r.byAccount().get(0L), "the marker is not an account");
  }

  @Test
  void theWholeNumberIsAsMoneyShowsItAndNeverPrinted() {
    Result r = decode("_MoneyRedux", MARKER, " 1234-567 89\r\n", "12", " - ");
    assertEquals("1234-567 89", r.byAccount().get(1L).full());
    assertEquals("12", r.byAccount().get(2L).full());
    assertNull(r.byAccount().get(3L).full());
    assertEquals("Number[]", r.byAccount().get(1L).toString());
  }

  @Test
  void theMarkersNameIsFoundWhateverItsCaseAndSpaces() {
    assertEquals(Outcome.UNLOCKED, decode(" _moneyredux ", MARKER, "1234").outcome());
  }

  @Test
  void aMarkerNumberCutShortCoversNumbersUpToItsLength() {
    Result r = decode("_MoneyRedux", MARKER.substring(0, 6), "123456", "1234567");
    assertEquals(Outcome.UNLOCKED, r.outcome());
    assertEquals("3456", r.byAccount().get(1L).last4());
    assertEquals(State.LOCKED, r.byAccount().get(2L).state());
  }

  @Test
  void aWrongMarkerNumberKeepsNone() {
    assertLocked(
        Outcome.MARKER_NUMBER_WRONG,
        2,
        decode("_MoneyRedux", "1234567890123456789012345678901234567890", "5678", "9876-543-21"));
    assertLocked(
        Outcome.MARKER_NUMBER_WRONG, 1, decode("_MoneyRedux", MARKER + "0", "1234-567-89"));
  }

  @Test
  void anOddNumberOrTwoDoNotStopTheOthers() {
    Result r =
        decode("_MoneyRedux", MARKER, "1234", "No: 5678", "12\u4e2d4", "9876", "A@b, 4321\r\n");
    assertEquals(Outcome.UNLOCKED, r.outcome());
    assertEquals("1234", r.byAccount().get(1L).last4());
    assertEquals(State.LOCKED, r.byAccount().get(2L).state());
    assertEquals(State.LOCKED, r.byAccount().get(3L).state());
    assertEquals("9876", r.byAccount().get(4L).last4());
    assertEquals("4321", r.byAccount().get(5L).last4());
    assertEquals(new AccountNumbers.Unread(0, 1, 1), r.unread());
  }

  @Test
  void withoutAMarkerOrItsNumberNumbersStayLocked() {
    assertLocked(Outcome.NO_MARKER, 2, decode("CANARY_0", MARKER, "1234"));
    assertLocked(Outcome.MARKER_WITHOUT_NUMBER, 1, decode("_MoneyRedux", null, "1234"));
  }
}
