package io.github.seud0nym.moneyredux.importer.mny.stage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Transaction numbers from Money's stored form. The forms are those of the synthetic sample. */
class TxnNumbersTest {

  private final Tally tally = new Tally();

  private void assertUnknown(int count) {
    assertEquals(count, tally.get(Adjustment.TXN_NUMBER_FORM_UNKNOWN));
  }

  @ParameterizedTest
  @CsvSource(
      ignoreLeadingAndTrailingWhitespace = false,
      value = {
        "0           1,1",
        "0          12,12",
        "0      123456,123456",
        "0      000123,000123",
        "0123456789012,123456789012"
      })
  void aNumberOfDigitsLosesItsMarkerAndPadding(String stored, String shown) {
    assertEquals(shown, TxnNumbers.shown(stored, tally));
    assertUnknown(0);
  }

  @ParameterizedTest
  @CsvSource({"1VOID,VOID", "12A6,2A6", "1X523417,X523417", "11-2,1-2", "1A B,A B", "112 34,12 34"})
  void aNumberThatIsNotAllDigitsLosesItsMarker(String stored, String shown) {
    assertEquals(shown, TxnNumbers.shown(stored, tally));
    assertUnknown(0);
  }

  @Test
  void noNumberIsNone() {
    assertNull(TxnNumbers.shown(null, tally));
    assertNull(TxnNumbers.shown("", tally));
    assertNull(TxnNumbers.shown("   ", tally));
    assertUnknown(0);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "0",
        "1",
        "012",
        "0 12",
        "0          1 2",
        "0         2A6",
        "0            ",
        "1000123",
        "1          12",
        "9          12",
        "CANARY_REF"
      })
  void aFormNotUnderstoodIsKeptAndCounted(String stored) {
    assertEquals(stored.strip(), TxnNumbers.shown(stored, tally));
    assertUnknown(1);
  }
}
