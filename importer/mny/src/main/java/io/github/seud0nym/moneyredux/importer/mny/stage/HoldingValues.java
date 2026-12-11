package io.github.seud0nym.moneyredux.importer.mny.stage;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Each holding's value at the latest price, worked out exactly in Java and stored in staging's
 * {@code holding.value_cents} (schema 0010), so that no staging view multiplies two scaled values
 * (issue 237). The extractor's checks and staging's {@code v_account_value} both read the stored
 * figure.
 *
 * <p>A value too large for 64-bit cents is not an error here: like a holding with no price, it
 * leaves the account without a usable value, so the checks leave that account out and fail, and
 * staging still completes.
 */
public final class HoldingValues {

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

  /**
   * Values every staged holding at its security's latest price: sets {@code holding.price_as_of} to
   * that price's date and {@code holding.value_cents} to {@link #cents}, both null when the
   * security has no price, and the value null when it does not fit in 64-bit cents. Run after the
   * holdings and every price are staged.
   */
  public static void store(Connection conn) throws SQLException {
    // Read every holding first, then update: no write to holding while a cursor on it is open.
    record Valued(long account, long security, String asOf, Long cents) {}
    List<Valued> valued = new ArrayList<>();
    try (Statement st = conn.createStatement();
        ResultSet rs =
            st.executeQuery(
                "SELECT h.account_id, h.security_id, h.quantity_e6, p.as_of, p.price_micros"
                    + " FROM holding h"
                    + " LEFT JOIN security_price p ON p.security_id = h.security_id"
                    + " AND p.as_of = (SELECT MAX(as_of) FROM security_price"
                    + " WHERE security_id = h.security_id)"
                    + " ORDER BY h.account_id, h.security_id")) {
      while (rs.next()) {
        long quantityE6 = rs.getLong(3);
        String asOf = rs.getString(4);
        long priceMicros = rs.getLong(5);
        Long value = rs.wasNull() ? null : cents(quantityE6, priceMicros);
        valued.add(new Valued(rs.getLong(1), rs.getLong(2), asOf, value));
      }
    }
    try (PreparedStatement ps =
        conn.prepareStatement(
            "UPDATE holding SET price_as_of = ?, value_cents = ?"
                + " WHERE account_id = ? AND security_id = ?")) {
      for (Valued v : valued) {
        ps.setString(1, v.asOf());
        if (v.cents() == null) {
          ps.setNull(2, Types.INTEGER);
        } else {
          ps.setLong(2, v.cents());
        }
        ps.setLong(3, v.account());
        ps.setLong(4, v.security());
        ps.addBatch();
      }
      ps.executeBatch();
    }
  }

  /** Per account id, from the values {@link #store} put on the staged {@code holding} rows. */
  static Map<Long, Account> read(Connection conn) throws SQLException {
    Map<Long, BigInteger> totals = new TreeMap<>();
    Map<Long, Integer> unpriced = new HashMap<>();
    try (Statement st = conn.createStatement();
        ResultSet rs =
            st.executeQuery(
                "SELECT account_id, value_cents FROM holding ORDER BY account_id, security_id")) {
      while (rs.next()) {
        long account = rs.getLong(1);
        long value = rs.getLong(2);
        boolean valued = !rs.wasNull();
        totals.putIfAbsent(account, BigInteger.ZERO);
        if (valued) {
          totals.merge(account, BigInteger.valueOf(value), BigInteger::add);
        } else {
          unpriced.merge(account, 1, Integer::sum);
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
   * Per account id, the cash that Money's value for the account includes: its own balance plus, for
   * an investment account, the balance of every non-investment account linked to it in either
   * direction. This is {@code v_account_value}'s cash part, read without that view so that its
   * holdings aggregate (a SQL sum that can overflow) is never evaluated. Null when the sum does not
   * fit in 64-bit cents.
   */
  static Map<Long, Long> cash(Connection conn) throws SQLException {
    Map<Long, Long> balance = new TreeMap<>();
    Map<Long, String> kind = new HashMap<>();
    Map<Long, Long> related = new HashMap<>();
    try (Statement st = conn.createStatement();
        ResultSet rs =
            st.executeQuery(
                "SELECT b.account_id, b.balance_cents, a.kind, a.related_account_id"
                    + " FROM v_account_balance b JOIN account a ON a.id = b.account_id")) {
      while (rs.next()) {
        long id = rs.getLong(1);
        balance.put(id, rs.getLong(2));
        kind.put(id, rs.getString(3));
        long r = rs.getLong(4);
        if (!rs.wasNull()) {
          related.put(id, r);
        }
      }
    }
    Map<Long, Long> out = new TreeMap<>();
    balance.forEach(
        (id, own) -> {
          BigInteger total = BigInteger.valueOf(own);
          if ("investment".equals(kind.get(id))) {
            for (Map.Entry<Long, Long> other : balance.entrySet()) {
              long o = other.getKey();
              boolean linked =
                  Long.valueOf(o).equals(related.get(id))
                      || Long.valueOf(id).equals(related.get(o));
              if (linked && !"investment".equals(kind.get(o))) {
                total = total.add(BigInteger.valueOf(other.getValue()));
              }
            }
          }
          out.put(id, fitting(total));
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
