package io.github.seud0nym.moneyredux.importer.mny.stage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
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
   * (like a holding with no price) instead of stopping staging. Issue 237: {@code read} sums the
   * values stored on the holdings, and a NULL value counts as unpriced.
   */
  @Test
  void accountsWithAHoldingOrTotalTooLargeHaveNoUsableValue() throws SQLException {
    try (Connection c = DriverManager.getConnection("jdbc:sqlite::memory:");
        Statement st = c.createStatement()) {
      st.execute(
          "CREATE TABLE holding (account_id INTEGER, security_id INTEGER, value_cents INTEGER)");
      st.execute(
          "INSERT INTO holding VALUES"
              // Account 1: 1.50 and nothing unpriced.
              + " (1, 2, 150),"
              // Account 2: two values whose sum is one more than Long.MAX_VALUE.
              + " (2, 1, 9223372036854775807), (2, 2, 1),"
              // Account 3: one NULL (unpriced or too large) value and one of 2.00.
              + " (3, 3, NULL), (3, 2, 200)");
      Map<Long, HoldingValues.Account> v = HoldingValues.read(c);
      assertEquals(new HoldingValues.Account(150, 0), v.get(1L));
      assertEquals(new HoldingValues.Account(0, 1), v.get(2L), "the total is too large");
      assertEquals(new HoldingValues.Account(200, 1), v.get(3L));
    }
  }

  @Test
  void readDoesNotRecomputeFromPrices() throws SQLException {
    try (Connection c = staging();
        Statement st = c.createStatement()) {
      st.execute(
          "INSERT INTO security_price (security_id, as_of, price_micros) VALUES (1, '2026-06-01', 10000000000)");
      st.execute(
          "INSERT INTO holding (account_id, security_id, quantity_e6, price_as_of, value_cents)"
              + " VALUES (1, 1, 1000000, '2026-06-01', 7)");
      assertEquals(new HoldingValues.Account(7, 0), HoldingValues.read(c).get(1L));
    }
  }

  // ---- store (issue 237) ----

  /** An in-memory staging database built from the real schema files, with canary rows. */
  private static Connection staging() throws SQLException {
    Connection c = DriverManager.getConnection("jdbc:sqlite::memory:");
    try (Statement st = c.createStatement()) {
      for (String script : Stager.schemas()) {
        for (String sql : script.replaceAll("--[^\\n]*", "").split(";")) {
          if (!sql.isBlank()) {
            st.execute(sql);
          }
        }
      }
      st.execute(
          "INSERT INTO account (id, name, kind, opened_on)"
              + " VALUES (1, 'CANARY_INVEST', 'investment', '2026-01-01')");
      st.execute(
          "INSERT INTO security (id, name) VALUES (1, 'CANARY_SEC_ONE'), (2, 'CANARY_SEC_TWO'),"
              + " (3, 'CANARY_SEC_THREE')");
    } catch (java.io.IOException e) {
      throw new IllegalStateException("schema resources could not be read", e);
    }
    return c;
  }

  private static List<List<Object>> holdings(Connection c) throws SQLException {
    List<List<Object>> out = new ArrayList<>();
    try (Statement st = c.createStatement();
        ResultSet rs =
            st.executeQuery(
                "SELECT security_id, price_as_of, value_cents FROM holding ORDER BY security_id")) {
      while (rs.next()) {
        long value = rs.getLong(3);
        Long cents = rs.wasNull() ? null : value;
        out.add(Arrays.<Object>asList(rs.getLong(1), rs.getString(2), cents));
      }
    }
    return out;
  }

  @Test
  void storeUsesTheLatestPriceDate() throws SQLException {
    try (Connection c = staging();
        Statement st = c.createStatement()) {
      st.execute(
          "INSERT INTO security_price (security_id, as_of, price_micros) VALUES (1, '2025-12-31', 1000000),"
              + " (1, '2026-01-01', 2000000), (1, '2026-03-31', 3000000)");
      st.execute(
          "INSERT INTO holding (account_id, security_id, quantity_e6) VALUES (1, 1, 10000000)");
      HoldingValues.store(c);
      // 10 units at 3.00 (the 2026-03-31 price) is 30.00.
      assertEquals(List.of(Arrays.<Object>asList(1L, "2026-03-31", 3000L)), holdings(c));
    }
  }

  @Test
  void storeKeepsTheRoundingEdgeBelowAHalfCent() throws SQLException {
    try (Connection c = staging();
        Statement st = c.createStatement()) {
      st.execute(
          "INSERT INTO security_price (security_id, as_of, price_micros) VALUES (1, '2026-03-01', 95920893)");
      st.execute(
          "INSERT INTO holding (account_id, security_id, quantity_e6) VALUES (1, 1, 179811243)");
      HoldingValues.store(c);
      assertEquals(List.of(Arrays.<Object>asList(1L, "2026-03-01", 1724765L)), holdings(c));
      assertEquals(new HoldingValues.Account(1724765, 0), HoldingValues.read(c).get(1L));
    }
  }

  @Test
  void storeLeavesAnUnpricedHoldingWithNoDateAndNoValue() throws SQLException {
    try (Connection c = staging();
        Statement st = c.createStatement()) {
      st.execute(
          "INSERT INTO holding (account_id, security_id, quantity_e6) VALUES (1, 3, 5000000)");
      HoldingValues.store(c);
      assertEquals(List.of(Arrays.<Object>asList(3L, null, null)), holdings(c));
      assertEquals(new HoldingValues.Account(0, 1), HoldingValues.read(c).get(1L));
    }
  }

  @Test
  void storeKeepsThePriceDateButNoValueWhenTheValueIsTooLarge() throws SQLException {
    try (Connection c = staging();
        Statement st = c.createStatement()) {
      st.execute(
          "INSERT INTO security_price (security_id, as_of, price_micros) VALUES (1, '2026-06-30', 10000000001)");
      st.execute(
          "INSERT INTO holding (account_id, security_id, quantity_e6)"
              + " VALUES (1, 1, 9223372036854775807)");
      HoldingValues.store(c);
      assertEquals(List.of(Arrays.<Object>asList(1L, "2026-06-30", null)), holdings(c));
    }
  }

  @Test
  void storeHandlesNoHoldingsThenPricedAndUnpricedTogether() throws SQLException {
    try (Connection c = staging();
        Statement st = c.createStatement()) {
      HoldingValues.store(c);
      assertEquals(List.of(), holdings(c), "no holdings, nothing to store");
      st.execute(
          "INSERT INTO security_price (security_id, as_of, price_micros) VALUES (1, '2026-02-28', 5000000)");
      st.execute(
          "INSERT INTO holding (account_id, security_id, quantity_e6)"
              + " VALUES (1, 1, 10000000), (1, 2, 1000000)");
      HoldingValues.store(c);
      assertEquals(
          List.of(
              Arrays.<Object>asList(1L, "2026-02-28", 5000L),
              Arrays.<Object>asList(2L, null, null)),
          holdings(c));
    }
  }

  @Test
  void storedValuesAgreeWithTheViewsAndTheCheckViewIsEmpty() throws SQLException {
    try (Connection c = staging();
        Statement st = c.createStatement()) {
      st.execute(
          "INSERT INTO security_price (security_id, as_of, price_micros) VALUES (1, '2026-03-01', 95920893)");
      st.execute(
          "INSERT INTO holding (account_id, security_id, quantity_e6) VALUES (1, 1, 179811243)");
      HoldingValues.store(c);
      try (ResultSet rs = st.executeQuery("SELECT value_cents FROM v_holding_value")) {
        assertTrue(rs.next());
        assertEquals(1724765L, rs.getLong(1));
      }
      try (ResultSet rs = st.executeQuery("SELECT 1 FROM v_chk_holding_value")) {
        assertFalse(rs.next(), "price dates are in step");
      }
    }
  }
}
