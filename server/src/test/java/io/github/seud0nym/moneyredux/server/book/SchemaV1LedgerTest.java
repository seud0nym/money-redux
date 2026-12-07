package io.github.seud0nym.moneyredux.server.book;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.sql.SQLException;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Flyway V1, part 2: transactions, splits, transfers, statements, the views, and the two round-trip
 * scenarios (a transfer pair, a split transaction).
 */
class SchemaV1LedgerTest extends SchemaV1Support {

  private long stmt(long acct, String on, String status) throws SQLException {
    return insert(
        "insert into statement(uid, account_id, statement_on, opening_balance_cents,"
            + " closing_balance_cents, status) values (?, ?, ?, 0, 0, ?)",
        uid(),
        acct,
        on,
        status);
  }

  private long deletedRows(String table) throws SQLException {
    return count("select count(*) from deleted_row where table_name = ?", table);
  }

  // ---- txn ----

  @Test
  void txnEnumsFlagsAndDatesAreChecked() throws Exception {
    long acct = account("CANARY_ACCT_T1", "bank");
    for (String k : List.of("standard", "opening", "valuation", "investment")) {
      long a = account("CANARY_ACCT_T1_" + k, "bank");
      txn(a, "2024-01-01", k, 0, "uncleared");
    }
    for (String c : List.of("uncleared", "cleared", "reconciled")) {
      txn(acct, "2024-01-02", "standard", 0, c);
    }
    assertRejected(
        "insert into txn(uid, account_id, posted_on, kind, amount_cents, cleared_state, is_void)"
            + " values (?, ?, '2024-01-01', 'transfer', 0, 'uncleared', 0)",
        uid(),
        acct);
    assertRejected(
        "insert into txn(uid, account_id, posted_on, kind, amount_cents, cleared_state, is_void)"
            + " values (?, ?, '2024-01-01', 'standard', 0, 'pending', 0)",
        uid(),
        acct);
    assertRejected(
        "insert into txn(uid, account_id, posted_on, kind, amount_cents, cleared_state, is_void)"
            + " values (?, ?, '2024-01-01', 'standard', 0, 'uncleared', 2)",
        uid(),
        acct);
    long t = standardTxn(acct, "2024-12-31", 0);
    for (String bad : List.of("2024-02-30", "2024-2-3", "2024/01/01", "2023-02-29", "")) {
      assertRejected("update txn set posted_on = ? where id = ?", bad, t);
    }
    exec("update txn set posted_on = '2024-02-29' where id = ?", t);
    exec("update txn set posted_on = '2025-01-01' where id = ?", t);
  }

  @Test
  void txnAmountsAreIntegerCentsIncludingZeroAndNegative() throws Exception {
    long acct = account("CANARY_ACCT_T2", "bank");
    long t = standardTxn(acct, "2024-01-01", -123456789012L);
    exec("update txn set amount_cents = 0 where id = ?", t);
    exec("update txn set amount_cents = -1 where id = ?", t);
    assertRejected("update txn set amount_cents = 'abc' where id = ?", t);
    assertRejected("update txn set amount_cents = 1.5 where id = ?", t);
    assertRejected("update txn set amount_cents = null where id = ?", t);
  }

  @Test
  void aStatementOnATxnRequiresItToBeClearedOrReconciled() throws Exception {
    long acct = account("CANARY_ACCT_T3", "bank");
    long s = stmt(acct, "2024-01-31", "open");
    long t = standardTxn(acct, "2024-01-15", -100);
    assertRejected("update txn set statement_id = ? where id = ?", s, t);
    exec("update txn set cleared_state = 'cleared', statement_id = ? where id = ?", s, t);
    assertRejected("update txn set cleared_state = 'uncleared' where id = ?", t);
  }

  @Test
  void deletingAStatementClearsTxnLinksButKeepsClearedState() throws Exception {
    long acct = account("CANARY_ACCT_T4", "bank");
    long s = stmt(acct, "2024-01-31", "done");
    long t = txn(acct, "2024-01-15", "standard", -100, "reconciled");
    exec("update txn set statement_id = ? where id = ?", s, t);
    exec("delete from statement where id = ?", s);
    assertNull(scalar("select statement_id from txn where id = ?", t));
    assertEquals("reconciled", scalarText("select cleared_state from txn where id = ?", t));
  }

  @Test
  void onlyOneOpeningTxnPerAccount() throws Exception {
    long a = account("CANARY_ACCT_T5A", "bank");
    long b = account("CANARY_ACCT_T5B", "bank");
    txn(a, "2020-01-01", "opening", 0, "reconciled");
    assertThrows(SQLException.class, () -> txn(a, "2020-01-02", "opening", 0, "uncleared"));
    txn(b, "2020-01-01", "opening", 0, "reconciled");
    txn(a, "2020-01-02", "standard", 0, "uncleared");
  }

  @Test
  void externalIdIsUniquePerAccountWhenSetAndMnyIdIsUnique() throws Exception {
    long a = account("CANARY_ACCT_T6A", "bank");
    long b = account("CANARY_ACCT_T6B", "bank");
    long t1 = standardTxn(a, "2024-01-01", 0);
    long t2 = standardTxn(a, "2024-01-02", 0);
    long t3 = standardTxn(b, "2024-01-03", 0);
    exec("update txn set external_id = 'CANARY_FITID_1' where id = ?", t1);
    assertRejected("update txn set external_id = 'CANARY_FITID_1' where id = ?", t2);
    exec("update txn set external_id = 'CANARY_FITID_1' where id = ?", t3); // other account
    // many txns without an external id are fine (t2 still null)
    exec("update txn set mny_id = 424242 where id = ?", t1);
    assertRejected("update txn set mny_id = 424242 where id = ?", t2);
  }

  @Test
  void deletingATxnCascadesSplitsAndClassificationsAndAccountDeleteIsRestricted() throws Exception {
    long acct = account("CANARY_ACCT_T7", "bank");
    long[] a = oneLineTxn(acct, "2024-05-03", 500);
    long cls = classification("CANARY_CLASS_T7");
    long val = classificationValue(cls, null, "CANARY_VAL_T7");
    exec(
        "insert into txn_classification(txn_id, classification_id, value_id) values (?, ?, ?)",
        a[0],
        cls,
        val);
    exec(
        "insert into split_classification(split_id, classification_id, value_id) values (?, ?, ?)",
        a[1],
        cls,
        val);
    assertRejected("delete from account where id = ?", acct);
    long tcBefore = deletedRows("txn_classification");
    exec("delete from txn where id = ?", a[0]);
    assertEquals(0, count("select count(*) from txn_split where txn_id = ?", a[0]));
    assertEquals(0, count("select count(*) from txn_classification where txn_id = ?", a[0]));
    assertEquals(0, count("select count(*) from split_classification where split_id = ?", a[1]));
    // parents are tombstoned, cascaded link rows are covered by their parent's tombstone
    assertEquals(1, deletedRows("txn_split"));
    assertEquals(tcBefore, deletedRows("txn_classification"));
    assertEquals(0, deletedRows("split_classification"));
  }

  // ---- txn_split ----

  @Test
  void splitLineNumbersAreUniquePerTxn() throws Exception {
    long acct = account("CANARY_ACCT_S1", "bank");
    long t1 = standardTxn(acct, "2024-01-01", -300);
    long t2 = standardTxn(acct, "2024-01-01", -300);
    split(t1, 0, -100, null);
    split(t1, 1, -200, null);
    assertThrows(SQLException.class, () -> split(t1, 1, -50, null));
    split(t2, 1, -300, null);
  }

  @Test
  void aSplitHasAtMostOneOfCategoryAndTransfer() throws Exception {
    long a = account("CANARY_ACCT_S2A", "bank");
    long b = account("CANARY_ACCT_S2B", "bank");
    long cat = category(null, 0, "expense", "CANARY_CAT_S2");
    long[] other = oneLineTxn(b, "2024-01-01", 100);
    long t = standardTxn(a, "2024-01-01", -100);
    assertRejected(
        "insert into txn_split(uid, txn_id, line_no, amount_cents, category_id, transfer_split_id)"
            + " values (?, ?, 0, -100, ?, ?)",
        uid(),
        t,
        cat,
        other[1]);
    long s = split(t, 0, -100, cat);
    assertRejected("update txn_split set transfer_split_id = ? where id = ?", other[1], s);
    exec(
        "update txn_split set category_id = null, transfer_split_id = ? where id = ?", other[1], s);
  }

  @Test
  void aSplitCannotTransferToItselfAndATransferTargetIsUnique() throws Exception {
    long a = account("CANARY_ACCT_S3A", "bank");
    long b = account("CANARY_ACCT_S3B", "bank");
    long[] x = oneLineTxn(a, "2024-01-01", -100);
    long[] y = oneLineTxn(b, "2024-01-01", 100);
    long[] z = oneLineTxn(b, "2024-01-02", 100);
    assertRejected("update txn_split set transfer_split_id = id where id = ?", x[1]);
    exec("update txn_split set transfer_split_id = ? where id = ?", y[1], x[1]);
    assertRejected("update txn_split set transfer_split_id = ? where id = ?", y[1], z[1]);
    assertRejected("update txn_split set transfer_split_id = 999999 where id = ?", z[1]);
  }

  @Test
  void splitTaxAndExpenseTypeOverridesAreChecked() throws Exception {
    long a = account("CANARY_ACCT_S4", "bank");
    long s = oneLineTxn(a, "2024-01-01", 100)[1];
    exec("update txn_split set is_tax_related = 1, expense_type = 'necessary' where id = ?", s);
    assertRejected("update txn_split set is_tax_related = 2 where id = ?", s);
    assertRejected("update txn_split set expense_type = 'maybe' where id = ?", s);
    exec("update txn_split set is_tax_related = null, expense_type = null where id = ?", s);
  }

  @Test
  void aCategoryOnASplitCannotBeDeleted() throws Exception {
    long a = account("CANARY_ACCT_S5", "bank");
    long cat = category(null, 0, "income", "CANARY_CAT_S5");
    long t = standardTxn(a, "2024-01-01", 10);
    split(t, 0, 10, cat);
    assertRejected("delete from category where id = ?", cat);
  }

  // ---- statement ----

  @Test
  void statementRules() throws Exception {
    long a = account("CANARY_ACCT_ST1", "bank");
    long b = account("CANARY_ACCT_ST2", "bank");
    stmt(a, "2024-01-31", "done");
    assertThrows(SQLException.class, () -> stmt(a, "2024-01-31", "done")); // same date
    stmt(b, "2024-01-31", "done"); // other account
    stmt(a, "2024-02-29", "open");
    assertThrows(SQLException.class, () -> stmt(a, "2024-03-31", "open")); // second open
    stmt(a, "2024-03-31", "done");
    assertThrows(SQLException.class, () -> stmt(b, "2024-02-30", "done"));
    assertThrows(SQLException.class, () -> stmt(b, "2024-03-31", "closed"));
    stmt(b, "2024-03-31", "open");
    // a statement can be deleted
    exec("delete from statement where account_id = ?", b);
  }

  // ---- views: balances and register ----

  @Test
  void accountBalanceCountsOnlyNonVoidAndSplitsClearedAndReconciled() throws Exception {
    long a = account("CANARY_ACCT_B1", "bank");
    long empty = account("CANARY_ACCT_B2", "bank");
    txn(a, "2024-01-01", "standard", 10000, "uncleared");
    txn(a, "2024-01-02", "standard", 5000, "cleared");
    txn(a, "2024-01-03", "standard", 2500, "reconciled");
    long v = txn(a, "2024-01-04", "standard", -999, "reconciled");
    exec("update txn set is_void = 1 where id = ?", v);
    List<Object> row =
        rows(
                "select balance_cents, cleared_balance_cents, reconciled_balance_cents"
                    + " from v_account_balance where account_id = ?",
                a)
            .get(0);
    assertEquals(17500L, ((Number) row.get(0)).longValue());
    assertEquals(7500L, ((Number) row.get(1)).longValue());
    assertEquals(2500L, ((Number) row.get(2)).longValue());
    List<Object> zero =
        rows(
                "select balance_cents, cleared_balance_cents, reconciled_balance_cents"
                    + " from v_account_balance where account_id = ?",
                empty)
            .get(0);
    for (Object o : zero) {
      assertEquals(0L, ((Number) o).longValue());
    }
  }

  @Test
  void registerRunningBalanceFollowsDateThenIdPerAccountAndIgnoresVoids() throws Exception {
    long a = account("CANARY_ACCT_R1", "bank");
    long b = account("CANARY_ACCT_R2", "bank");
    long t2 = standardTxn(a, "2024-01-31", 200); // inserted first, same day as t3
    long t3 = standardTxn(a, "2024-01-31", -50);
    long t1 = standardTxn(a, "2023-12-31", 1000); // earlier date, inserted later
    long tv = standardTxn(a, "2024-02-01", 77777);
    exec("update txn set is_void = 1 where id = ?", tv);
    long t4 = standardTxn(a, "2024-02-02", 5);
    long tb = standardTxn(b, "2024-01-01", 1);
    List<List<Object>> r =
        rows(
            "select txn_id, running_balance_cents, is_void from v_register where account_id = ?"
                + " order by posted_on, txn_id",
            a);
    long[] ids = {t1, t2, t3, tv, t4};
    long[] running = {1000, 1200, 1150, 1150, 1155};
    assertEquals(ids.length, r.size());
    for (int i = 0; i < ids.length; i++) {
      assertEquals(ids[i], ((Number) r.get(i).get(0)).longValue(), "row " + i);
      assertEquals(running[i], ((Number) r.get(i).get(1)).longValue(), "running " + i);
    }
    assertEquals(
        1L, scalarLong("select running_balance_cents from v_register where txn_id = ?", tb));
  }

  // ---- views: split effective and classifications ----

  @Test
  void splitEffectiveUsesTheSplitValueThenTheCategoryThenZero() throws Exception {
    long a = account("CANARY_ACCT_E1", "bank");
    long cat = category(null, 0, "expense", "CANARY_CAT_E1");
    exec("update category set is_tax_related = 1, expense_type = 'necessary' where id = ?", cat);
    long plainCat = category(null, 0, "expense", "CANARY_CAT_E2");
    long t = standardTxn(a, "2024-01-01", -400);
    long uncategorised = split(t, 0, -100, null);
    long inherits = split(t, 1, -100, cat);
    long overrides = split(t, 2, -100, cat);
    exec(
        "update txn_split set is_tax_related = 0, expense_type = 'discretionary' where id = ?",
        overrides);
    long taxOnPlain = split(t, 3, -100, plainCat);
    exec("update txn_split set is_tax_related = 1 where id = ?", taxOnPlain);

    String q =
        "select category_id, is_transfer, is_tax_related, expense_type, txn_id, account_id"
            + " from v_split_effective where split_id = ?";
    List<Object> u = rows(q, uncategorised).get(0);
    assertNull(u.get(0));
    assertEquals(0L, ((Number) u.get(1)).longValue());
    assertEquals(0L, ((Number) u.get(2)).longValue());
    assertNull(u.get(3));
    assertEquals(t, ((Number) u.get(4)).longValue());
    assertEquals(a, ((Number) u.get(5)).longValue());

    List<Object> i = rows(q, inherits).get(0);
    assertEquals(cat, ((Number) i.get(0)).longValue());
    assertEquals(1L, ((Number) i.get(2)).longValue());
    assertEquals("necessary", i.get(3));

    List<Object> o = rows(q, overrides).get(0);
    assertEquals(0L, ((Number) o.get(2)).longValue());
    assertEquals("discretionary", o.get(3));

    assertEquals(1L, ((Number) rows(q, taxOnPlain).get(0).get(2)).longValue());
  }

  @Test
  void splitEffectiveFlagsTransferLines() throws Exception {
    long a = account("CANARY_ACCT_E2A", "bank");
    long b = account("CANARY_ACCT_E2B", "bank");
    long[] t = transfer(a, b, -100, 100);
    assertEquals(
        1L, scalarLong("select is_transfer from v_split_effective where split_id = ?", t[1]));
    assertEquals(
        1L, scalarLong("select is_transfer from v_split_effective where split_id = ?", t[3]));
  }

  // ---- views: checks ----

  @Test
  void splitTotalsCheckFlagsMissingAndMisSummedSplitsOnly() throws Exception {
    long a = account("CANARY_ACCT_C1", "bank");
    long good = standardTxn(a, "2024-01-01", -300);
    split(good, 0, -100, null);
    split(good, 1, -200, null);
    long none = standardTxn(a, "2024-01-02", -300);
    long wrong = standardTxn(a, "2024-01-03", -500);
    split(wrong, 0, -400, null);
    long voidNoSplits = standardTxn(a, "2024-01-04", -1);
    exec("update txn set is_void = 1 where id = ?", voidNoSplits);
    long investment = txn(a, "2024-01-05", "investment", 0, "uncleared");
    long zero = standardTxn(a, "2024-01-06", 0);
    split(zero, 0, 0, null);

    List<List<Object>> r = rows("select txn_id from v_chk_split_totals");
    assertEquals(2, r.size());
    List<Long> flagged = r.stream().map(x -> ((Number) x.get(0)).longValue()).toList();
    assertEquals(true, flagged.contains(none));
    assertEquals(true, flagged.contains(wrong));
    assertEquals(false, flagged.contains(good));
    assertEquals(false, flagged.contains(voidNoSplits));
    assertEquals(false, flagged.contains(investment));
    assertEquals(false, flagged.contains(zero));
  }

  @Test
  void transferCheckFlagsEachKindOfBadPair() throws Exception {
    long a = account("CANARY_ACCT_X1", "bank");
    long b = account("CANARY_ACCT_X2", "bank");
    long fx = accountIn("CANARY_ACCT_X3", "bank", "XTL");

    long[] good = transfer(a, b, -1000, 1000);
    assertEquals(
        0,
        count("select count(*) from v_chk_transfers where split_id in (?, ?)", good[1], good[3]));

    long[] unequal = transfer(a, b, -1000, 900);
    assertEquals(1, count("select count(*) from v_chk_transfers where split_id = ?", unequal[1]));

    long[] crossCurrency = transfer(a, fx, -1000, 900);
    assertEquals(
        0,
        count(
            "select count(*) from v_chk_transfers where split_id in (?, ?)",
            crossCurrency[1],
            crossCurrency[3]));

    long[] sameSign = transfer(a, b, -1000, -1000);
    assertEquals(1, count("select count(*) from v_chk_transfers where split_id = ?", sameSign[1]));

    // A zero transfer (Money keeps them) is a valid pair; zero against a non-zero side is not.
    long[] zero = transfer(a, b, 0, 0);
    assertEquals(0, count("select count(*) from v_chk_transfers where split_id = ?", zero[1]));
    long[] halfZero = transfer(a, b, 0, 1000);
    assertEquals(1, count("select count(*) from v_chk_transfers where split_id = ?", halfZero[1]));

    long[] sameAccount = transfer(a, a, -1000, 1000);
    assertEquals(
        1, count("select count(*) from v_chk_transfers where split_id = ?", sameAccount[1]));

    // partner does not point back
    long[] x = oneLineTxn(a, "2024-04-01", -10);
    long[] y = oneLineTxn(b, "2024-04-01", 10);
    exec("update txn_split set transfer_split_id = ? where id = ?", y[1], x[1]);
    assertEquals(1, count("select count(*) from v_chk_transfers where split_id = ?", x[1]));
  }

  @Test
  void statementLinkCheckFlagsATxnWhoseStatementBelongsToAnotherAccount() throws Exception {
    long a = account("CANARY_ACCT_L1", "bank");
    long b = account("CANARY_ACCT_L2", "bank");
    long s = stmt(b, "2024-01-31", "open");
    long ok = txn(b, "2024-01-10", "standard", 0, "cleared");
    exec("update txn set statement_id = ? where id = ?", s, ok);
    assertEquals(0, count("select count(*) from v_chk_statement_links"));
    long bad = txn(a, "2024-01-10", "standard", 0, "cleared");
    exec("update txn set statement_id = ? where id = ?", s, bad);
    assertEquals(1, count("select count(*) from v_chk_statement_links"));
    assertEquals(bad, scalarLong("select txn_id from v_chk_statement_links"));
  }

  @Test
  void allCheckViewsAreEmptyOnAnEmptyBook() throws Exception {
    assertEquals(0, count("select count(*) from v_chk_split_totals"));
    assertEquals(0, count("select count(*) from v_chk_transfers"));
    assertEquals(0, count("select count(*) from v_chk_statement_links"));
    assertEquals(0, count("select count(*) from v_chk_categories"));
  }

  // ---- round trips ----

  @Test
  void transferPairRoundTrip() throws Exception {
    long a = account("CANARY_ACCT_RT_A", "bank");
    long b = account("CANARY_ACCT_RT_B", "bank");
    long[] t = transfer(a, b, -12345, 12345);

    assertEquals(t[3], scalarLong("select transfer_split_id from txn_split where id = ?", t[1]));
    assertEquals(t[1], scalarLong("select transfer_split_id from txn_split where id = ?", t[3]));
    assertEquals(-12345L, scalarLong("select amount_cents from txn where id = ?", t[0]));
    assertEquals(12345L, scalarLong("select amount_cents from txn where id = ?", t[2]));
    assertEquals(0, count("select count(*) from v_chk_transfers"));
    assertEquals(0, count("select count(*) from v_chk_split_totals"));
    assertEquals(
        -12345L, scalarLong("select balance_cents from v_account_balance where account_id = ?", a));
    assertEquals(
        12345L, scalarLong("select balance_cents from v_account_balance where account_id = ?", b));

    // Deleting one side alone fails at commit; the book is unchanged after the rollback.
    conn.setAutoCommit(false);
    exec("delete from txn where id = ?", t[0]);
    assertThrows(SQLException.class, () -> conn.commit());
    conn.rollback();
    conn.setAutoCommit(true);
    assertEquals(2, count("select count(*) from txn where id in (?, ?)", t[0], t[2]));
    assertEquals(2, count("select count(*) from txn_split where id in (?, ?)", t[1], t[3]));

    // Deleting both in one transaction commits and leaves tombstones.
    String ta = uidOf("txn", t[0]);
    String tb = uidOf("txn", t[2]);
    String sa = uidOf("txn_split", t[1]);
    String sb = uidOf("txn_split", t[3]);
    conn.setAutoCommit(false);
    exec("delete from txn where id in (?, ?)", t[0], t[2]);
    conn.commit();
    conn.setAutoCommit(true);
    assertEquals(0, count("select count(*) from txn where id in (?, ?)", t[0], t[2]));
    assertEquals(0, count("select count(*) from txn_split where id in (?, ?)", t[1], t[3]));
    for (String[] k :
        new String[][] {{"txn", ta}, {"txn", tb}, {"txn_split", sa}, {"txn_split", sb}}) {
      assertEquals(
          1,
          count(
              "select count(*) from deleted_row where table_name = ? and row_key = ?", k[0], k[1]));
    }
  }

  @Test
  void splitTransactionRoundTrip() throws Exception {
    long a = account("CANARY_ACCT_SP_A", "bank");
    long b = account("CANARY_ACCT_SP_B", "bank");
    long groceries = category(null, 0, "expense", "CANARY_CAT_GROCERIES");
    long fuel = category(null, 0, "expense", "CANARY_CAT_FUEL");
    long cls = classification("CANARY_CLASS_PROJECT");
    long v1 = classificationValue(cls, null, "CANARY_VAL_P1");
    long v2 = classificationValue(cls, null, "CANARY_VAL_P2");
    long cls2 = classification("CANARY_CLASS_PERSON");
    long w1 = classificationValue(cls2, null, "CANARY_VAL_W1");

    conn.setAutoCommit(false);
    long t = standardTxn(a, "2024-06-30", -10000);
    long s0 = split(t, 0, -6000, groceries);
    long s1 = split(t, 1, -3000, fuel);
    long s2 = split(t, 2, -1000, null);
    long[] partner = oneLineTxn(b, "2024-06-30", 1000);
    exec("update txn_split set transfer_split_id = ? where id = ?", partner[1], s2);
    exec("update txn_split set transfer_split_id = ? where id = ?", s2, partner[1]);
    exec(
        "insert into txn_classification(txn_id, classification_id, value_id) values (?, ?, ?)",
        t,
        cls,
        v1);
    exec(
        "insert into txn_classification(txn_id, classification_id, value_id) values (?, ?, ?)",
        t,
        cls2,
        w1);
    exec(
        "insert into split_classification(split_id, classification_id, value_id)"
            + " values (?, ?, ?)",
        s1,
        cls,
        v2);
    conn.commit();
    conn.setAutoCommit(true);

    List<List<Object>> lines =
        rows(
            "select id, line_no, amount_cents, category_id, transfer_split_id from txn_split"
                + " where txn_id = ? order by line_no",
            t);
    assertEquals(3, lines.size());
    long[] expectedIds = {s0, s1, s2};
    long[] expectedAmounts = {-6000, -3000, -1000};
    long sum = 0;
    for (int i = 0; i < 3; i++) {
      assertEquals(expectedIds[i], ((Number) lines.get(i).get(0)).longValue());
      assertEquals(i, ((Number) lines.get(i).get(1)).intValue());
      assertEquals(expectedAmounts[i], ((Number) lines.get(i).get(2)).longValue());
      sum += expectedAmounts[i];
    }
    assertEquals(-10000L, sum);
    assertEquals(groceries, ((Number) lines.get(0).get(3)).longValue());
    assertEquals(fuel, ((Number) lines.get(1).get(3)).longValue());
    assertNull(lines.get(2).get(3));
    assertEquals(partner[1], ((Number) lines.get(2).get(4)).longValue());

    assertEquals(0, count("select count(*) from v_chk_split_totals"));
    assertEquals(0, count("select count(*) from v_chk_transfers"));

    // Split s1 overrides the txn's value for cls; the others inherit it. cls2 applies to all.
    assertEquals(
        v2,
        scalarLong(
            "select value_id from v_split_classification where split_id = ? and classification_id = ?",
            s1,
            cls));
    assertEquals(
        v1,
        scalarLong(
            "select value_id from v_split_classification where split_id = ? and classification_id = ?",
            s0,
            cls));
    assertEquals(
        v1,
        scalarLong(
            "select value_id from v_split_classification where split_id = ? and classification_id = ?",
            s2,
            cls));
    assertEquals(
        w1,
        scalarLong(
            "select value_id from v_split_classification where split_id = ? and classification_id = ?",
            s1,
            cls2));
    assertEquals(
        1,
        count(
            "select count(*) from v_split_classification where split_id = ? and classification_id = ?",
            s1,
            cls));
    assertEquals(2, count("select count(*) from v_split_classification where split_id = ?", s1));

    // Balances: A out 10000, B in 1000 (the partner's own amount).
    assertEquals(
        -10000L, scalarLong("select balance_cents from v_account_balance where account_id = ?", a));
    assertEquals(
        1000L, scalarLong("select balance_cents from v_account_balance where account_id = ?", b));

    // A mis-summed txn is reported.
    exec("update txn set amount_cents = -9999 where id = ?", t);
    assertEquals(1, count("select count(*) from v_chk_split_totals where txn_id = ?", t));
    exec("update txn set amount_cents = -10000 where id = ?", t);
    assertEquals(0, count("select count(*) from v_chk_split_totals"));
  }
}
