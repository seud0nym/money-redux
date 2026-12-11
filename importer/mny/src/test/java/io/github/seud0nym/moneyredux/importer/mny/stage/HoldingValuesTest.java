package io.github.seud0nym.moneyredux.importer.mny.stage;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class HoldingValuesTest {

  /**
   * PR 236 review: the exact product is 1724765.4999999999 cents, which rounds down. The staging
   * view's floating-point product is 1724765.5 and rounds up a cent.
   */
  @Test
  void productJustBelowAHalfRoundsDown() {
    assertEquals(1724765L, HoldingValues.cents(179_811_243L, 95_920_893L));
  }

  @Test
  void halvesRoundAwayFromZero() {
    assertEquals(1L, HoldingValues.cents(1L, 5_000_000_000L));
    assertEquals(-1L, HoldingValues.cents(-1L, 5_000_000_000L));
  }

  @Test
  void wholeUnitsAtAWholePrice() {
    // 12.5 units at 3.20 each is 40.00.
    assertEquals(4000L, HoldingValues.cents(12_500_000L, 3_200_000L));
  }

  @Test
  void aProductBeyondALongIsStillExact() {
    // 9e9 units at 9.000001 each: the scaled product (about 8.1e22) does not fit in a long.
    assertEquals(8_100_000_900_000L, HoldingValues.cents(9_000_000_000_000_000L, 9_000_001L));
  }
}
