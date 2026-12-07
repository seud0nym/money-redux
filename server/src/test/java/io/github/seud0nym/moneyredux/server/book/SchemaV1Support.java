package io.github.seud0nym.moneyredux.server.book;

import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.seud0nym.moneyredux.common.log.Log;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;

/**
 * Shared plumbing for the V1 schema tests: a fresh book per test, plain SQL over JDBC, and small
 * insert helpers. Synthetic data only: every name is an obvious canary.
 */
abstract class SchemaV1Support {

  @TempDir Path tmp;

  Book book;
  Connection conn;

  private final AtomicLong counter = new AtomicLong(1);
  private final Random rnd = new Random(20261205);

  @BeforeEach
  void openBook() throws Exception {
    Log log =
        Log.consoleOnly(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
    book = Book.create(tmp.resolve("x.db"), log);
    conn = book.connection();
  }

  @AfterEach
  void closeBook() throws Exception {
    if (conn != null && !conn.isClosed()) {
      conn.close();
    }
    if (book != null) {
      book.close();
    }
  }

  // ---- plumbing ----

  /** A lowercase UUIDv7-shaped string: version nibble 7, variant 8, 9, a or b. */
  String uid() {
    long n = counter.getAndIncrement();
    return String.format(
        Locale.ROOT,
        "%08x-%04x-7%03x-%x%03x-%012x",
        0x019a0000L + n,
        rnd.nextInt(0x10000),
        rnd.nextInt(0x1000),
        8 + rnd.nextInt(4),
        rnd.nextInt(0x1000),
        rnd.nextLong() & 0xFFFFFFFFFFFFL);
  }

  private static void bind(PreparedStatement ps, Object[] params) throws SQLException {
    for (int i = 0; i < params.length; i++) {
      ps.setObject(i + 1, params[i]);
    }
  }

  int exec(String sql, Object... params) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      bind(ps, params);
      return ps.executeUpdate();
    }
  }

  long insert(String sql, Object... params) throws SQLException {
    exec(sql, params);
    return scalarLong("select last_insert_rowid()");
  }

  List<List<Object>> rows(String sql, Object... params) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      bind(ps, params);
      try (ResultSet rs = ps.executeQuery()) {
        int n = rs.getMetaData().getColumnCount();
        List<List<Object>> out = new ArrayList<>();
        while (rs.next()) {
          List<Object> row = new ArrayList<>();
          for (int i = 1; i <= n; i++) {
            row.add(rs.getObject(i));
          }
          out.add(row);
        }
        return out;
      }
    }
  }

  /** First column of the first row, or null when there is no row or the value is NULL. */
  Object scalar(String sql, Object... params) throws SQLException {
    List<List<Object>> r = rows(sql, params);
    return r.isEmpty() ? null : r.get(0).get(0);
  }

  long scalarLong(String sql, Object... params) throws SQLException {
    return ((Number) scalar(sql, params)).longValue();
  }

  String scalarText(String sql, Object... params) throws SQLException {
    Object o = scalar(sql, params);
    return o == null ? null : o.toString();
  }

  long count(String sql, Object... params) throws SQLException {
    return scalarLong(sql, params);
  }

  void assertRejected(String sql, Object... params) {
    assertThrows(SQLException.class, () -> exec(sql, params));
  }

  String uidOf(String table, long id) throws SQLException {
    return scalarText("select uid from " + table + " where id = ?", id);
  }

  // ---- row helpers (all flags and not-null columns supplied) ----

  void currency(String code) throws SQLException {
    exec(
        "insert or ignore into currency(code, minor_units, is_historic, is_enabled)"
            + " values (?, 2, 0, 1)",
        code);
  }

  long group(String name) throws SQLException {
    return insert("insert into account_group(uid, name, sort_order) values (?, ?, 0)", uid(), name);
  }

  long institution(String name) throws SQLException {
    return insert("insert into institution(uid, name) values (?, ?)", uid(), name);
  }

  long account(String name, String kind) throws SQLException {
    return accountIn(name, kind, "AUD");
  }

  long accountIn(String name, String kind, String currencyCode) throws SQLException {
    currency(currencyCode);
    return insert(
        "insert into account(uid, name, kind, currency_code, opened_on, is_value_only,"
            + " is_favourite, include_in_forecast, sort_order)"
            + " values (?, ?, ?, ?, '2020-01-01', 0, 0, 1, 0)",
        uid(),
        name,
        kind,
        currencyCode);
  }

  long payee(String name) throws SQLException {
    return insert("insert into payee(uid, name, is_hidden) values (?, ?, 0)", uid(), name);
  }

  long category(Long parentId, int depth, String kind, String name) throws SQLException {
    return insert(
        "insert into category(uid, parent_id, depth, kind, name, is_tax_related, is_hidden)"
            + " values (?, ?, ?, ?, ?, 0, 0)",
        uid(),
        parentId,
        depth,
        kind,
        name);
  }

  long classification(String name) throws SQLException {
    return insert(
        "insert into classification(uid, name, sort_order) values (?, ?, 0)", uid(), name);
  }

  long classificationValue(long classificationId, Long parentId, String name) throws SQLException {
    return insert(
        "insert into classification_value(uid, classification_id, parent_id, name, is_hidden)"
            + " values (?, ?, ?, ?, 0)",
        uid(),
        classificationId,
        parentId,
        name);
  }

  long txn(long accountId, String postedOn, String kind, long amountCents, String clearedState)
      throws SQLException {
    return insert(
        "insert into txn(uid, account_id, posted_on, kind, amount_cents, cleared_state, is_void)"
            + " values (?, ?, ?, ?, ?, ?, 0)",
        uid(),
        accountId,
        postedOn,
        kind,
        amountCents,
        clearedState);
  }

  long standardTxn(long accountId, String postedOn, long amountCents) throws SQLException {
    return txn(accountId, postedOn, "standard", amountCents, "uncleared");
  }

  long split(long txnId, int lineNo, long amountCents, Long categoryId) throws SQLException {
    return insert(
        "insert into txn_split(uid, txn_id, line_no, amount_cents, category_id)"
            + " values (?, ?, ?, ?, ?)",
        uid(),
        txnId,
        lineNo,
        amountCents,
        categoryId);
  }

  /** A one-line txn with one split (the whole amount, uncategorised): {txn id, split id}. */
  long[] oneLineTxn(long accountId, String postedOn, long amountCents) throws SQLException {
    long t = standardTxn(accountId, postedOn, amountCents);
    long s = split(t, 0, amountCents, null);
    return new long[] {t, s};
  }

  /**
   * Both sides of a transfer in one transaction: {txnA, splitA, txnB, splitB}. Side A is in
   * accountA with amountA, side B in accountB with amountB.
   */
  long[] transfer(long accountA, long accountB, long amountA, long amountB) throws SQLException {
    conn.setAutoCommit(false);
    try {
      long[] a = oneLineTxn(accountA, "2024-03-10", amountA);
      long[] b = oneLineTxn(accountB, "2024-03-10", amountB);
      exec("update txn_split set transfer_split_id = ? where id = ?", b[1], a[1]);
      exec("update txn_split set transfer_split_id = ? where id = ?", a[1], b[1]);
      conn.commit();
      return new long[] {a[0], a[1], b[0], b[1]};
    } catch (SQLException | RuntimeException e) {
      conn.rollback();
      throw e;
    } finally {
      conn.setAutoCommit(true);
    }
  }
}
