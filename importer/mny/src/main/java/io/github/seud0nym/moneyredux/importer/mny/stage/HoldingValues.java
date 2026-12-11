package io.github.seud0nym.moneyredux.importer.mny.stage;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.TreeMap;

/**
 * Each account's holdings at the latest price, worked out exactly in Java. The staging view {@code
 * v_holding_value} multiplies the scaled quantity and price in floating point, which can be a cent
 * out (and SQLite turns an overflowing integer product into a float), so the checks do not use it.
 */
final class HoldingValues {

  /** Holdings value in cents (priced holdings only) and the number of holdings with no price. */
  record Account(long cents, int unpriced) {}

  private HoldingValues() {}

  /** Per account id, from the staged {@code holding} and latest {@code security_price} rows. */
  static Map<Long, Account> read(Connection conn) throws SQLException {
    Map<Long, Account> out = new TreeMap<>();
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
        Account prev = out.getOrDefault(account, new Account(0, 0));
        out.put(
            account,
            priced
                ? new Account(
                    Math.addExact(prev.cents(), cents(quantityE6, priceMicros)), prev.unpriced())
                : new Account(prev.cents(), prev.unpriced() + 1));
      }
    }
    return out;
  }

  /** quantity (x1e6) times price (x1e6), in cents, rounded half away from zero. */
  static long cents(long quantityE6, long priceMicros) {
    return BigDecimal.valueOf(quantityE6)
        .multiply(BigDecimal.valueOf(priceMicros))
        .movePointLeft(10)
        .setScale(0, RoundingMode.HALF_UP)
        .longValueExact();
  }
}
