package io.github.seud0nym.moneyredux.importer.mny.stage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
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

  @Test
  void aValueBeyondLongCentsHasNoValue() {
    // Long.MAX_VALUE x 1e-6 units at 10,000 each is exactly Long.MAX_VALUE cents.
    assertEquals(Long.MAX_VALUE, HoldingValues.cents(Long.MAX_VALUE, 10_000_000_000L));
    assertNull(HoldingValues.cents(Long.MAX_VALUE, 10_000_000_001L));
    assertNull(HoldingValues.cents(Long.MAX_VALUE, Long.MAX_VALUE));
  }

  @Test
  void cashIsAddedExactlyAndAnUnusableValueOrSumIsNull() {
    assertEquals(-2L, new HoldingValues.Account(5, 0).withCash(-7));
    assertNull(new HoldingValues.Account(5, 1).withCash(0), "a holding with no price");
    assertNull(new HoldingValues.Account(Long.MAX_VALUE, 0).withCash(1), "the sum is too large");
  }

  /**
   * PR 236 review: an investment account's cash includes its linked non-investment accounts in
   * either direction, read without the view's holdings sum; a sum too large for cents is null.
   */
  @Test
  void cashIncludesLinkedNonInvestmentAccountsAndATooLargeSumIsNull() throws SQLException {
    try (Connection c = DriverManager.getConnection("jdbc:sqlite::memory:");
        Statement st = c.createStatement()) {
      st.execute("CREATE TABLE account (id INTEGER, kind TEXT, related_account_id INTEGER)");
      st.execute("CREATE TABLE v_account_balance (account_id INTEGER, balance_cents INTEGER)");
      st.execute(
          "INSERT INTO account VALUES"
              // 1 links to its cash account 2; cash account 3 links back to 1.
              + " (1, 'investment', 2), (2, 'bank', NULL), (3, 'bank', 1),"
              // 4 links to another investment account 5, whose cash is not included.
              + " (4, 'investment', 5), (5, 'investment', NULL),"
              // 6 links to 7, and the sum is too large.
              + " (6, 'investment', 7), (7, 'bank', NULL)");
      st.execute(
          "INSERT INTO v_account_balance VALUES (1, 100), (2, 20), (3, 3), (4, 40), (5, 50),"
              + " (6, 9223372036854775807), (7, 1)");
      Map<Long, Long> cash = HoldingValues.cash(c);
      assertEquals(123L, cash.get(1L));
      assertEquals(20L, cash.get(2L), "a cash account keeps only its own balance");
      assertEquals(40L, cash.get(4L));
      assertTrue(cash.containsKey(6L));
      assertNull(cash.get(6L));
      assertEquals(1L, cash.get(7L));
    }
  }

  /**
   * PR 236 review: a value too large for 64-bit cents leaves the account without a usable value
   * (like a holding with no price) instead of stopping staging.
   */
  @Test
  void accountsWithAHoldingOrTotalTooLargeHaveNoUsableValue() throws SQLException {
    try (Connection c = DriverManager.getConnection("jdbc:sqlite::memory:");
        Statement st = c.createStatement()) {
      st.execute(
          "CREATE TABLE holding (account_id INTEGER, security_id INTEGER, quantity_e6 INTEGER)");
      st.execute(
          "CREATE TABLE security_price (security_id INTEGER, as_of TEXT, price_micros INTEGER)");
      // Security 1 at 10,000 (an old price of 1 is ignored); security 2 at 1; security 3 unpriced.
      st.execute(
          "INSERT INTO security_price VALUES (1, '2026-01-01', 1000000),"
              + " (1, '2026-06-01', 10000000000), (2, '2026-06-01', 1000000)");
      st.execute(
          "INSERT INTO holding VALUES"
              // Account 1: 1.5 units of security 2 and none unpriced.
              + " (1, 2, 1500000),"
              // Account 2: one holding of exactly Long.MAX_VALUE cents, and one of 1 cent more.
              + " (2, 1, 9223372036854775807), (2, 2, 10000),"
              // Account 3: one unpriced holding and one of 2.00.
              + " (3, 3, 5000000), (3, 2, 2000000)");
      Map<Long, HoldingValues.Account> v = HoldingValues.read(c);
      assertEquals(new HoldingValues.Account(150, 0), v.get(1L));
      assertEquals(new HoldingValues.Account(0, 1), v.get(2L), "the total is too large");
      assertEquals(new HoldingValues.Account(200, 1), v.get(3L));
    }
  }
}
