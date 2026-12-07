package io.github.seud0nym.moneyredux.server.book;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/**
 * Shared plumbing for the V2 schema tests (investments and loans): insert helpers on top of the V1
 * ones. Synthetic data only: every name is an obvious canary.
 */
abstract class SchemaV2Support extends SchemaV1Support {

  long security(String name) throws SQLException {
    currency("AUD");
    return insert(
        "insert into security(uid, name, kind, currency_code, is_hidden, is_closed, is_tax_exempt)"
            + " values (?, ?, 'share', 'AUD', 0, 0, 0)",
        uid(),
        name);
  }

  long loanAccount(String name) throws SQLException {
    return account(name, "loan");
  }

  /** A loan row for a loan-kind account (interest rule 'manual'); returns the account id. */
  long loan(long accountId) throws SQLException {
    exec("insert into loan(account_id, interest_rule) values (?, 'manual')", accountId);
    return accountId;
  }

  /** A bare txn of kind 'investment' (amount 0) with no investment_txn row. */
  long investmentHeader(long accountId) throws SQLException {
    return txn(accountId, "2024-03-10", "investment", 0, "uncleared");
  }

  /** A txn of kind 'investment' (amount 0) plus its investment_txn row; returns the txn id. */
  long investmentTxn(
      long accountId,
      Long securityId,
      String activity,
      Long quantityE8,
      Long priceE10,
      long totalCents)
      throws SQLException {
    long t = investmentHeader(accountId);
    exec(
        "insert into investment_txn(txn_id, security_id, activity, quantity_e8, price_e10,"
            + " total_cents) values (?, ?, ?, ?, ?, ?)",
        t,
        securityId,
        activity,
        quantityE8,
        priceE10,
        totalCents);
    return t;
  }

  /** A split with investment_txn_id set (the cash leg of an investment txn). */
  long cashLeg(long cashTxnId, int lineNo, long amountCents, long investmentTxnId)
      throws SQLException {
    return insert(
        "insert into txn_split(uid, txn_id, line_no, amount_cents, investment_txn_id)"
            + " values (?, ?, ?, ?, ?)",
        uid(),
        cashTxnId,
        lineNo,
        amountCents,
        investmentTxnId);
  }

  long lot(
      long accountId,
      long securityId,
      Long openTxnId,
      String openedOn,
      long quantityE8,
      Long costCents)
      throws SQLException {
    return insert(
        "insert into investment_lot(uid, account_id, security_id, open_txn_id, opened_on,"
            + " quantity_e8, cost_cents) values (?, ?, ?, ?, ?, ?, ?)",
        uid(),
        accountId,
        securityId,
        openTxnId,
        openedOn,
        quantityE8,
        costCents);
  }

  long disposal(long lotId, Long closeTxnId, String closedOn, long quantityE8) throws SQLException {
    return insert(
        "insert into lot_disposal(uid, lot_id, close_txn_id, closed_on, quantity_e8)"
            + " values (?, ?, ?, ?, ?)",
        uid(),
        lotId,
        closeTxnId,
        closedOn,
        quantityE8);
  }

  /**
   * Both sides of a share transfer, committed together: {txnA, txnB}. Side A is in accountA with
   * activityA, side B in accountB with activityB; each side links to the other.
   */
  long[] shareTransfer(
      long accountA,
      long accountB,
      Long securityA,
      Long securityB,
      String activityA,
      String activityB,
      Long quantityA,
      Long quantityB)
      throws SQLException {
    conn.setAutoCommit(false);
    try {
      long a = investmentTxn(accountA, securityA, activityA, quantityA, null, 0);
      long b = investmentTxn(accountB, securityB, activityB, quantityB, null, 0);
      exec("update investment_txn set transfer_txn_id = ? where txn_id = ?", b, a);
      exec("update investment_txn set transfer_txn_id = ? where txn_id = ?", a, b);
      conn.commit();
      return new long[] {a, b};
    } catch (SQLException | RuntimeException e) {
      conn.rollback();
      throw e;
    } finally {
      conn.setAutoCommit(true);
    }
  }

  /** The row_key of every tombstone for a table, in key order (deleted_row has no rowid). */
  List<String> tombstones(String table) throws SQLException {
    List<String> keys = new ArrayList<>();
    for (List<Object> r :
        rows("select row_key from deleted_row where table_name = ? order by row_key", table)) {
      keys.add((String) r.get(0));
    }
    return keys;
  }

  /**
   * Rows as {@link #rows}, with every integer as a Long (the driver returns small ones as Integer).
   */
  List<List<Object>> rowsLong(String sql, Object... params) throws SQLException {
    List<List<Object>> out = new ArrayList<>();
    for (List<Object> r : rows(sql, params)) {
      List<Object> row = new ArrayList<>();
      for (Object o : r) {
        row.add(o instanceof Integer i ? Long.valueOf(i) : o);
      }
      out.add(row);
    }
    return out;
  }
}
