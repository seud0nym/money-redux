package io.github.seud0nym.moneyredux.importer.mny.stage;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;

/**
 * Each account's holdings at the latest price, worked out exactly in Java. The staging view {@code
 * v_holding_value} multiplies the scaled quantity and price in floating point, which can be a cent
 * out (and SQLite turns an overflowing integer product into a float), so the checks do not use it.
 *
 * <p>A value too large for 64-bit cents is not an error here: like a holding with no price, it
 * leaves the account without a usable value, so the checks leave that account out and fail, and
 * staging still completes.
 */
final class HoldingValues {

  /**
   * Holdings value in cents (holdings with a usable value only) and the number of holdings with no
   * usable value: no price, or a value too large for 64-bit cents. When the usable holdings add up
   * to more than 64-bit cents, the count is at least one.
   */
  record Account(long cents, int unpriced) {

    /**
     * Cash plus these holdings, or null when a holding has no usable value or the sum is too large.
     */
    Long withCash(long cashCents) {
      if (unpriced > 0) {
        return null;
      }
      return fitting(BigInteger.valueOf(cashCents).add(BigInteger.valueOf(cents)));
    }
  }

  private HoldingValues() {}

  /** Per account id, from the staged {@code holding} and latest {@code security_price} rows. */
  static Map<Long, Account> read(Connection conn) throws SQLException {
    Map<Long, BigInteger> totals = new TreeMap<>();
    Map<Long, Integer> unpriced = new HashMap<>();
    try (Statement st = conn.createStatement();
        ResultSet rs =
            st.executeQuery(
                "SELECT h.account_id, h.quantity_e6, p.price_micros FROM holding h"
                    + " LEFT JOIN security_price p ON p.security_id = h.security_id"
                    + " AND p.as_of = (SELECT MAX(as_of) FROM security_price"
                    + " WHERE security_id = h.security_id)"
                    + " ORDER BY h.account_id, h.security_id")) {
      while (rs.next()) {
        long account = rs.getLong(1);
        long quantityE6 = rs.getLong(2);
        long priceMicros = rs.getLong(3);
        boolean priced = !rs.wasNull();
        totals.putIfAbsent(account, BigInteger.ZERO);
        Long value = priced ? cents(quantityE6, priceMicros) : null;
        if (value == null) {
          unpriced.merge(account, 1, Integer::sum);
        } else {
          totals.merge(account, BigInteger.valueOf(value), BigInteger::add);
        }
      }
    }
    Map<Long, Account> out = new TreeMap<>();
    totals.forEach(
        (account, total) -> {
          int n = unpriced.getOrDefault(account, 0);
          Long cents = fitting(total);
          out.put(account, cents == null ? new Account(0, n + 1) : new Account(cents, n));
        });
    return out;
  }

  /**
   * quantity (x1e6) times price (x1e6), in cents, rounded half away from zero; null when the value
   * does not fit in 64-bit cents.
   */
  static Long cents(long quantityE6, long priceMicros) {
    return fitting(
        BigDecimal.valueOf(quantityE6)
            .multiply(BigDecimal.valueOf(priceMicros))
            .movePointLeft(10)
            .setScale(0, RoundingMode.HALF_UP)
            .toBigIntegerExact());
  }

  private static Long fitting(BigInteger v) {
    return v.bitLength() < Long.SIZE ? v.longValue() : null;
  }
}
