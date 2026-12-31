package io.github.seud0nym.moneyredux.importer.mny;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.importer.mny.fixtures.SyntheticMoney;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Step 3: transactions, splits, transfers and the balance check, end to end on the synthetic file.
 */
class TransactionStageTest {

  /**
   * Adds a split transaction (parent -30.00) whose children are -30.00 and a voided -20.00, to a
   * raw copy.
   */
  static final String[] SPLIT_MISMATCH_SQL = {
    "INSERT INTO TRN (htrn, hacct, amt, dt, grftt, cs, hcat, lHpay, lHcls1, lHcls2, mMemo) VALUES"
        + " (4001, 1, '-30.0000', '1987-09-13T00:00:00', 0, 1, -1, -1, -1, -1, 'CANARY_MEMO_91bc_x'),"
        + " (4002, 1, '-30.0000', '1987-09-13T00:00:00', 64, 1, 3, -1, -1, -1, NULL),"
        + " (4003, 1, '-20.0000', '1987-09-13T00:00:00', 320, 1, 3, -1, -1, -1, NULL)",
    "INSERT INTO TRN_SPLIT (htrn, htrnParent, iSplit) VALUES (4002, 4001, 0), (4003, 4001, 1)",
  };

  @TempDir static Path tmp;
  static Path money;
  static Path out;
  static TestRun.Result run;

  @BeforeAll
  static void extract() throws Exception {
    Log.silenceLibraryLogging();
    money = SyntheticMoney.create(tmp);
    out = Files.createDirectories(tmp.resolve("out"));
    run = extract(out, out.resolve("private"));
  }

  static TestRun.Result extract(Path outDir, Path privateDir) throws Exception {
    Path logs = outDir.resolve("logs-" + System.nanoTime());
    return TestRun.run(
        Map.of(),
        Faults.NONE,
        logs,
        "extract",
        "--money",
        money.toString(),
        "--out",
        outDir.toString(),
        "--logs",
        logs.toString(),
        "--private",
        privateDir.toString());
  }

  static List<List<Object>> rows(String sql) throws Exception {
    List<List<Object>> res = new ArrayList<>();
    try (Connection c =
            DriverManager.getConnection("jdbc:sqlite:" + out.resolve("staging.sqlite"));
        Statement st = c.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      int n = rs.getMetaData().getColumnCount();
      while (rs.next()) {
        List<Object> r = new ArrayList<>();
        for (int i = 1; i <= n; i++) {
          Object o = rs.getObject(i);
          r.add(o instanceof Integer x ? Long.valueOf(x) : o);
        }
        res.add(r);
      }
    }
    return res;
  }

  static long one(String sql) throws Exception {
    return ((Number) rows(sql).get(0).get(0)).longValue();
  }

  static long cents(BigDecimal d) {
    return d.movePointRight(2).longValueExact();
  }

  /** Expected balances, computed from the fixture's rules independently of the transform. */
  static Map<Long, Long> expectedBalances() {
    long amount = cents(SyntheticMoney.AMOUNT);
    Map<Long, Long> b =
        new HashMap<>(
            Map.of(1L, amount, 2L, -amount, 3L, 0L, 4L, amount, 6L, 0L, 7L, amount, 8L, amount));
    for (int i = 2; i <= SyntheticMoney.BULK_TRN_ROWS; i++) {
      Integer acct = SyntheticMoney.trnAccount(i);
      boolean isVoid = (SyntheticMoney.trnFlags(i) & 0x100) != 0;
      if (acct != null && !isVoid) {
        b.merge((long) acct, cents(SyntheticMoney.trnAmount(i)), Long::sum);
      }
    }
    b.merge(1L, -10000L - 25000L + 500L + 100L - 50000L, Long::sum);
    b.merge(2L, -3000L + 25000L + 100L + 100L, Long::sum);
    b.merge(4L, 6000L, Long::sum);
    return b;
  }

  @Test
  void transactionCountsReconcile() {
    String c = run.console();
    assertEquals(Main.EXIT_PASS, run.exit(), c);
    for (String expected :
        List.of(
            "event=stage.entity entity=TXN rows_source="
                + SyntheticMoney.TRN_ROWS
                + " rows_staged=2120 rows_skipped=250 match=true",
            "event=stage.entity entity=TXN_SPLIT rows_source=2120 rows_staged=2120 rows_skipped=0 match=true",
            "event=stage.entity entity=INVESTMENT_TXN rows_source=5 rows_staged=5 rows_skipped=0 match=true",
            "entity=TXN adjustment=MOVED_TO_INVESTMENT count=5",
            "entity=TXN adjustment=TRANSFER_TO_INVESTMENT_LINKED count=1",
            "entity=TXN adjustment=TRANSFER_BETWEEN_INVESTMENTS count=2",
            "entity=TXN adjustment=CLASSIFICATION_ON_INVESTMENT count=1",
            "entity=TXN adjustment=SKIPPED_EXCLUDED count=2",
            "entity=TXN adjustment=SKIPPED_NO_ACCOUNT count=235",
            "entity=TXN adjustment=SKIPPED_ACCOUNT_NOT_STAGED count=2",
            "entity=TXN adjustment=SKIPPED_DATE_UNUSABLE count=1",
            "entity=TXN adjustment=SKIPPED_SPLIT_ORPHAN count=1",
            "entity=TXN adjustment=TXN_MOVED_TO_SPLIT count=4",
            "entity=TXN adjustment=SPLIT_LINK_DANGLING count=1",
            "entity=TXN adjustment=SPLIT_RENUMBERED count=1",
            "entity=TXN adjustment=IMPLICIT_SPLIT count=2116",
            "entity=TXN adjustment=VOID_KEPT count=47",
            "entity=TXN adjustment=PAYEE_DANGLING count=235",
            "entity=TXN adjustment=CATEGORY_DANGLING count=1",
            "entity=TXN adjustment=TXN_NUMBER_FORM_UNKNOWN count=2110",
            "entity=TXN adjustment=CLEARED_STATE_UNKNOWN count=1",
            "entity=TXN adjustment=TRANSFER_CONFLICT count=3",
            "entity=TXN adjustment=TRANSFER_TO_SPLIT_LINKED count=1",
            "entity=TXN adjustment=TRANSFER_SIDE_NOT_STAGED count=1",
            "event=stage.flag_bit bit=8 count=48",
            "event=stage.flag_bit bit=14 count=1",
            "event=stage.cleared_code src_type=7 count=1",
            "event=stage.check check=v_chk_transfers rows=0",
            "event=stage.check check=v_chk_split_totals rows=0",
            "event=stage.balance_no_input count=7",
            "event=stage.verified mismatches=0 checks_failed=0 result=PASS")) {
      assertTrue(c.contains(expected), "missing: " + expected + "\n" + c);
    }
  }

  @Test
  void splitsAndTransfers() throws Exception {
    assertEquals(
        List.of(
            List.of(3001L, 0L, 3L, -6000L, SyntheticMoney.MEMO + "_S3002"),
            List.of(3001L, 1L, 5L, -4000L, SyntheticMoney.MEMO + "_S3003"),
            List.of(3004L, 0L, 3L, -1000L, SyntheticMoney.MEMO + "_S3005"),
            List.of(3004L, 1L, 3L, -2000L, SyntheticMoney.MEMO + "_S3006")),
        rows(
            "SELECT txn_id, split_no, category_id, amount_cents, memo FROM txn_split"
                + " WHERE txn_id IN (3001, 3004) ORDER BY 1, 2"));
    assertEquals(
        0, one("SELECT COUNT(*) FROM txn WHERE id IN (3002, 3003, 3005, 3006, 3007, 3008)"));
    assertEquals(
        List.of(List.of(3010L, 3011L), List.of(3011L, 3010L)),
        rows("SELECT id, transfer_txn_id FROM txn WHERE transfer_txn_id IS NOT NULL ORDER BY id"));
    assertEquals(
        0,
        one("SELECT COUNT(*) FROM txn_split WHERE txn_id IN (3010, 3011)"),
        "transfers have no category split");
    assertEquals(
        List.of(List.of(3013L, -1L)),
        rows("SELECT id, COALESCE(transfer_txn_id, -1) FROM txn" + " WHERE id = 3013"),
        "transfer to a split child stays unlinked");
  }

  @Test
  void classificationsAreStagedInTheirOwnTables() throws Exception {
    assertEquals(
        List.of(
            List.of(1L, SyntheticMoney.CLASS_ONE, 46L, 1L, 1L),
            List.of(2L, SyntheticMoney.CLASS_ONE + "_TWO", -1L, 2L, 2L)),
        rows("SELECT id, name, src_fld, slot, src_ctid FROM classification ORDER BY id"),
        "the slot is CT.ctid");
    assertEquals(
        List.of(
            List.of(12L, 1L, SyntheticMoney.CLASS_VALUE_A),
            List.of(13L, 1L, SyntheticMoney.CLASS_VALUE_B),
            java.util.Arrays.asList(14L, null, SyntheticMoney.CLASS_VALUE_A + "_NOCT")),
        rows("SELECT id, classification_id, name FROM classification_value ORDER BY id"));
    assertEquals(
        0,
        one("SELECT COUNT(*) FROM category WHERE id IN (12, 13, 14)"),
        "values are not categories");
    long expected = 0;
    for (int i = 2; i <= SyntheticMoney.BULK_TRN_ROWS; i++) {
      int c = SyntheticMoney.trnClass1(i);
      if (SyntheticMoney.trnAccount(i) != null && (c == 12 || c == 13)) {
        expected++;
      }
    }
    assertEquals(expected, one("SELECT COUNT(*) FROM txn_classification WHERE slot = 1"));
    assertEquals(
        List.of(List.of(13L, 2L, 14L)),
        rows("SELECT txn_id, slot, value_id FROM txn_classification WHERE slot = 2"));
    assertEquals(
        List.of(List.of(3001L, 1L, 1L, 12L)),
        rows("SELECT txn_id, split_no, slot, value_id FROM txn_split_classification"),
        "split line 3003 carries a classification");
    String c = run.console();
    for (String e :
        List.of(
            "entity=TXN adjustment=CLASSIFICATION_DANGLING count=1",
            "event=stage.entity entity=TXN_SPLIT_CLASSIFICATION rows_source=1 rows_staged=1",
            "entity=CATEGORY adjustment=MOVED_TO_CLASSIFICATION_VALUE count=3",
            "entity=CLASSIFICATION adjustment=CLASSIFICATION_UNKNOWN count=1",
            "event=stage.entity entity=CLASSIFICATION rows_source=2 rows_staged=2 rows_skipped=0 match=true",
            "event=stage.entity entity=CLASSIFICATION_VALUE rows_source=3 rows_staged=3 rows_skipped=0 match=true",
            "event=stage.entity entity=TXN_CLASSIFICATION rows_source=" + (expected + 1))) {
      assertTrue(c.contains(e), "missing: " + e + "\n" + c);
    }
    String report = Files.readString(out.resolve("private").resolve("report.txt"));
    assertTrue(report.contains("CLASSIFICATIONS (2)"));
    assertTrue(report.contains(SyntheticMoney.CLASS_VALUE_A + "   used by "));
  }

  @Test
  void transferToASplitLineIsLinked() throws Exception {
    assertEquals(
        List.of(List.of(3001L, 0L, 3013L)),
        rows("SELECT txn_id, split_no, transfer_txn_id FROM split_transfer"));
    assertTrue(run.console().contains("event=stage.check check=v_chk_split_transfers rows=0"));
    assertTrue(
        run.console().contains("event=stage.orphan_parent adjustment=SKIPPED_NO_ACCOUNT count=1"),
        run.console());
  }

  @Test
  void loyaltyProgramsAndAwards() throws Exception {
    assertEquals(
        List.of(
            java.util.Arrays.asList(
                1L,
                SyntheticMoney.PROGRAM,
                0L,
                SyntheticMoney.MEMO + "_PGM",
                "https://canary.invalid/9a9a",
                2L,
                1L,
                12.0)),
        rows(
            "SELECT id, name, is_closed, memo, url, src_type, src_unit, src_period_expire FROM loyalty_program"));
    String d0 = SyntheticMoney.DATE.toLocalDate().toString();
    assertEquals(
        List.of(
            java.util.Arrays.asList(1L, 1L, 1L, d0, 98765500000L, null, 0L, 0L),
            java.util.Arrays.asList(
                2L,
                1L,
                null,
                SyntheticMoney.DATE.toLocalDate().plusDays(1).toString(),
                -200000000L,
                SyntheticMoney.DATE.toLocalDate().plusDays(365).toString(),
                1L,
                1L),
            java.util.Arrays.asList(4L, 1L, null, d0, 123457L, null, 0L, 2L)),
        rows(
            "SELECT id, program_id, account_id, awarded_on, units_e6, expires_on, expire_entered, src_type"
                + " FROM loyalty_award ORDER BY id"));
    assertEquals(
        0,
        one(
            "SELECT COUNT(*) FROM loyalty_program WHERE memo LIKE '%MEMBERNO%' OR url LIKE '%MEMBERNO%'"),
        "membership numbers are not staged");
    String c = run.console();
    for (String e :
        List.of(
            "event=stage.entity entity=LOYALTY_AWARD rows_source=5 rows_staged=3 rows_skipped=2",
            "entity=LOYALTY_AWARD adjustment=SKIPPED_PROGRAM_MISSING count=1",
            "entity=LOYALTY_AWARD adjustment=SKIPPED_DATE_UNUSABLE count=1",
            "entity=LOYALTY_AWARD adjustment=ACCOUNT_DANGLING count=1",
            "entity=LOYALTY_AWARD adjustment=UNITS_ROUNDED count=1",
            "event=stage.code_count entity=LOYALTY_AWARD column=awdt src_type=2 count=2")) {
      assertTrue(c.contains(e), "missing: " + e + "\n" + c);
    }
  }

  /** Extracts into {@code o}, alters a copy of the raw archive with {@code sql} and stages it. */
  static TestRun.Result stageAltered(Path o, String[] sql) throws Exception {
    assertEquals(Main.EXIT_PASS, extract(o, o.resolve("private")).exit());
    Path raw = o.resolve("raw-altered.sqlite");
    Files.copy(o.resolve("raw.sqlite"), raw);
    try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + raw);
        Statement st = c.createStatement()) {
      for (String q : sql) {
        st.execute(q);
      }
    }
    Path logs = o.resolve("logs-altered");
    return TestRun.run(
        Map.of(),
        Faults.NONE,
        logs,
        "stage",
        "--raw",
        raw.toString(),
        "--out",
        o.toString(),
        "--logs",
        logs.toString(),
        "--private",
        o.resolve("private").toString());
  }

  static List<List<Object>> splitsOf(Path o, long txnId) throws Exception {
    try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + o.resolve("staging.sqlite"));
        Statement st = c.createStatement();
        ResultSet rs =
            st.executeQuery(
                "SELECT split_no, category_id, amount_cents FROM txn_split WHERE txn_id = "
                    + txnId
                    + " ORDER BY split_no")) {
      List<List<Object>> got = new ArrayList<>();
      while (rs.next()) {
        got.add(java.util.Arrays.asList(rs.getLong(1), rs.getObject(2), rs.getLong(3)));
      }
      return got;
    }
  }

  @Test
  void splitMismatchGetsARemainderLineAndIsDiagnosed() throws Exception {
    Path o = Files.createDirectories(tmp.resolve("mismatch"));
    TestRun.Result r = stageAltered(o, SPLIT_MISMATCH_SQL);
    assertEquals(Main.EXIT_PASS, r.exit(), r.console());
    assertTrue(
        r.console()
            .contains(
                "event=stage.split_mismatch id=4001 count=2 void_count=1 diff_sign=NEGATIVE"
                    + " diff_digits=4 match_without_void=true"),
        r.console());
    assertTrue(
        r.console().contains("entity=TXN adjustment=SPLIT_REMAINDER_ADDED count=1"), r.console());
    assertTrue(
        r.console().contains("event=stage.check check=v_chk_split_totals rows=0"), r.console());
    assertEquals(
        List.of(
            java.util.Arrays.asList(0L, 3, -3000L),
            java.util.Arrays.asList(1L, 3, -2000L),
            java.util.Arrays.asList(2L, null, 2000L)),
        splitsOf(o, 4001));
    String report = Files.readString(o.resolve("private").resolve("report.txt"));
    assertTrue(report.contains("SPLIT TRANSACTIONS WHOSE LINES DID NOT ADD UP (1"), report);
    assertTrue(report.contains("remainder          20.00"), report);
  }

  /**
   * Two loan payments whose split lines Money itself shows not adding up to the transaction, as
   * found on a real file (issue 228). 4101: a payment in the loan account whose total is the
   * principal repaid and whose lines are the payment less interest less two taxes, 0.47 more than
   * the total. 4111: a final payment (regular payment, interest, final payment) whose lines are
   * 3.12 more than the total. No line is void, a transfer or excluded.
   */
  static final String[] LOAN_PAYMENT_MISMATCH_SQL = {
    "INSERT INTO TRN (htrn, hacct, amt, dt, grftt, cs, hcat, lHpay, lHcls1, lHcls2, mMemo) VALUES"
        + " (4101, 6, '100.0000', '1987-09-13T00:00:00', 0, 1, -1, -1, -1, -1, NULL),"
        + " (4102, 6, '150.0000', '1987-09-13T00:00:00', 64, 1, 3, -1, -1, -1, NULL),"
        + " (4103, 6, '-40.0000', '1987-09-13T00:00:00', 64, 1, 6, -1, -1, -1, NULL),"
        + " (4104, 6, '-5.0000', '1987-09-13T00:00:00', 64, 1, 6, -1, -1, -1, NULL),"
        + " (4105, 6, '-4.5300', '1987-09-13T00:00:00', 64, 1, 6, -1, -1, -1, NULL),"
        + " (4111, 1, '-500.0000', '1987-09-14T00:00:00', 0, 1, -1, -1, -1, -1, NULL),"
        + " (4112, 1, '-300.0000', '1987-09-14T00:00:00', 64, 1, 3, -1, -1, -1, NULL),"
        + " (4113, 1, '-20.0000', '1987-09-14T00:00:00', 64, 1, 6, -1, -1, -1, NULL),"
        + " (4114, 1, '-183.1200', '1987-09-14T00:00:00', 64, 1, 3, -1, -1, -1, NULL)",
    "INSERT INTO TRN_SPLIT (htrn, htrnParent, iSplit) VALUES (4102, 4101, 0), (4103, 4101, 1),"
        + " (4104, 4101, 2), (4105, 4101, 3), (4112, 4111, 0), (4113, 4111, 1), (4114, 4111, 2)",
  };

  @Test
  void loanPaymentWhoseLinesMoneyShowsNotAddingUpKeepsItsTotal() throws Exception {
    Path o = Files.createDirectories(tmp.resolve("loan-mismatch"));
    TestRun.Result r = stageAltered(o, LOAN_PAYMENT_MISMATCH_SQL);
    assertEquals(Main.EXIT_PASS, r.exit(), r.console());
    for (String e :
        List.of(
            "event=stage.split_mismatch id=4101 count=4 void_count=0 diff_sign=POSITIVE"
                + " diff_digits=2 match_without_void=false",
            "event=stage.split_mismatch id=4111 count=3 void_count=0 diff_sign=NEGATIVE"
                + " diff_digits=3 match_without_void=false",
            "entity=TXN adjustment=SPLIT_REMAINDER_ADDED count=2",
            "event=stage.check check=v_chk_split_totals rows=0")) {
      assertTrue(r.console().contains(e), "missing: " + e + "\n" + r.console());
    }
    // The total (and so the balance) stays Money's; the gap is one uncategorised line.
    assertEquals(
        List.of(
            java.util.Arrays.asList(0L, 3, 15000L),
            java.util.Arrays.asList(1L, 6, -4000L),
            java.util.Arrays.asList(2L, 6, -500L),
            java.util.Arrays.asList(3L, 6, -453L),
            java.util.Arrays.asList(4L, null, -47L)),
        splitsOf(o, 4101));
    assertEquals(
        List.of(
            java.util.Arrays.asList(0L, 3, -30000L),
            java.util.Arrays.asList(1L, 6, -2000L),
            java.util.Arrays.asList(2L, 3, -18312L),
            java.util.Arrays.asList(3L, null, 312L)),
        splitsOf(o, 4111));
    try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + o.resolve("staging.sqlite"));
        Statement st = c.createStatement();
        ResultSet rs =
            st.executeQuery(
                "SELECT id, amount_cents FROM txn WHERE id IN (4101, 4111) ORDER BY id")) {
      assertTrue(rs.next());
      assertEquals(10000L, rs.getLong(2));
      assertTrue(rs.next());
      assertEquals(-50000L, rs.getLong(2));
    }
    String report = Files.readString(o.resolve("private").resolve("report.txt"));
    assertTrue(report.contains("SPLIT TRANSACTIONS WHOSE LINES DID NOT ADD UP (2"), report);
  }

  @Test
  void investmentRowsAreStagedOutsideCash() throws Exception {
    assertEquals(
        List.of(
            java.util.Arrays.asList(3030L, 6L, 7L, 1L, -50000L, 3031L, null, 0L),
            java.util.Arrays.asList(3032L, 6L, 7L, 3L, 1200L, null, null, 0L),
            java.util.Arrays.asList(3033L, 6L, 7L, 1L, 100L, null, null, 1L),
            java.util.Arrays.asList(3035L, 6L, 7L, 13L, -700L, null, 3036L, 0L),
            java.util.Arrays.asList(3036L, 6L, 7L, 9L, 700L, null, 3035L, 0L)),
        rows(
            "SELECT id, account_id, src_security_id, src_act, amount_cents, transfer_txn_id,"
                + " transfer_investment_id, is_void FROM investment_txn ORDER BY id"));
    assertEquals(0, one("SELECT COUNT(*) FROM txn WHERE id IN (3030, 3032, 3033, 3035, 3036)"));
    assertEquals(
        List.of(java.util.Arrays.asList(3031L, null)),
        rows("SELECT id, transfer_txn_id FROM txn WHERE id = 3031"),
        "cash side stays an ordinary txn");
    assertEquals(
        0L,
        one("SELECT balance_cents FROM v_account_balance WHERE account_id = 6"),
        "investment rows are not cash in their own account");
    assertEquals(
        List.of(java.util.Arrays.asList(10000000L, 2000000L, 995L)),
        rows(
            "SELECT quantity_e6, price_micros, commission_cents FROM investment_txn WHERE id = 3030"));
  }

  @Test
  void securitiesPricesHoldingsAndLots() throws Exception {
    assertEquals(
        List.of(
            java.util.Arrays.asList(7L, SyntheticMoney.SECURITY, "CNRY", "share", 1L, 0L),
            java.util.Arrays.asList(
                8L, SyntheticMoney.SECURITY + "_EIGHT", null, "managed_fund", 2L, 1L),
            java.util.Arrays.asList(9L, SyntheticMoney.SECURITY + "_NINE", null, "share", 1L, 0L)),
        rows("SELECT id, name, symbol, kind, src_type, is_hidden FROM security ORDER BY id"));
    String d50 = SyntheticMoney.DATE.toLocalDate().plusDays(50).toString();
    String d200 = SyntheticMoney.DATE.toLocalDate().plusDays(200).toString();
    assertEquals(
        List.of(List.of(7L, d50, 2500000L), List.of(7L, d200, 3500000L)),
        rows("SELECT security_id, as_of, price_micros FROM security_price ORDER BY 1, 2"));
    // Buy 10, voided buy ignored, remove 3, add 1: 8 units.
    assertEquals(
        List.of(List.of(6L, 7L, 8000000L)),
        rows("SELECT account_id, security_id, quantity_e6 FROM holding"));
    assertEquals(
        List.of(java.util.Arrays.asList(6L, 0L, 2800L, 2800L)),
        rows(
            "SELECT account_id, cash_cents, holdings_cents, value_cents FROM v_account_value WHERE account_id = 6"));
    assertEquals(
        List.of(
            java.util.Arrays.asList(1L, 8000000L, null),
            java.util.Arrays.asList(2L, 2000000L, 3035L)),
        rows("SELECT id, quantity_e6, src_close_htrn FROM investment_lot ORDER BY id"));
    String c = run.console();
    for (String e :
        List.of(
            "event=stage.entity entity=SECURITY rows_source=3 rows_staged=3 rows_skipped=0 match=true",
            "event=stage.entity entity=SECURITY_PRICE rows_source=5 rows_staged=2 rows_skipped=3 match=true",
            "event=stage.entity entity=INVESTMENT_DETAIL rows_source=5 rows_staged=4 rows_skipped=1 match=true",
            "event=stage.entity entity=HOLDING rows_source=1 rows_staged=1 rows_skipped=0 match=true",
            "event=stage.entity entity=INVESTMENT_LOT rows_source=3 rows_staged=2 rows_skipped=1 match=true",
            "entity=HOLDING adjustment=PRICE_SAME_DAY_DUPLICATE count=1",
            "entity=HOLDING adjustment=PRICE_SECURITY_MISSING count=1",
            "entity=HOLDING adjustment=PRICE_UNUSABLE count=1",
            "entity=HOLDING adjustment=DETAIL_WITHOUT_INVESTMENT_TXN count=1",
            "entity=HOLDING adjustment=LOT_UNUSABLE count=1",
            "event=stage.lot_check id=6 security_id=7 match=true",
            "event=stage.code_count entity=SECURITY column=sct src_type=1 count=2",
            "event=stage.code_count entity=SECURITY column=sct src_type=2 count=1",
            "event=stage.value_no_input")) {
      assertTrue(c.contains(e), "missing: " + e + "\n" + c);
    }
    assertFalse(c.contains("SECURITY_TYPE_UNKNOWN"), "every type code in the file is mapped");
    assertTrue(
        Files.readString(out.resolve("private").resolve("report.txt")).contains("HOLDINGS (1"));
  }

  @Test
  void accountValuesAreComparedAndTheDefaultQuantityRuleIsChecked() throws Exception {
    Path o = Files.createDirectories(tmp.resolve("values"));
    Path priv = CanaryTest.ownerOnlyDir(o.resolve("private"));
    long cash4 = expectedBalances().get(4L);
    Files.writeString(
        priv.resolve("money-values.csv"),
        "6,28.00\n"
            + SyntheticMoney.ACCOUNT
            + ",1.00\n"
            + "3,"
            + BigDecimal.valueOf(cash4, 2)
            + "\n"); // investment account 3 shown with its cash account 4
    TestRun.Result r = extract(o, priv);
    String c = r.console();
    assertEquals(Main.EXIT_PASS, r.exit(), c);
    assertTrue(
        c.contains("event=stage.value id=6 kind=LOAN match=true diff_sign=ZERO diff_digits=0"), c);
    assertTrue(c.contains("event=stage.value id=1 kind=BANK match=false"), c);
    assertTrue(c.contains("event=stage.value id=3 kind=INVESTMENT match=true"), c);
    assertTrue(c.contains("event=stage.value_summary compared=3 mismatches=1"), c);
    assertTrue(
        c.contains(
            "event=stage.qty_rule rank=0 price_source=PRICE_LIST is_default=true compared=3 explained=2"),
        c);
    assertTrue(c.contains("event=stage.qty_rule_code rank=0 src_type=13 effect=REMOVE"), c);
    assertTrue(c.contains("event=stage.qty_rule_account id=6 rank=0"), c);
    String untimed = CanaryTest.withoutTimings(c);
    assertFalse(untimed.contains("28.00") || untimed.contains("2800"), "no amounts in the log");
    assertTrue(Files.readString(priv.resolve("report.txt")).contains("ACCOUNT VALUES"));
  }

  /**
   * Issue 234 review: an investment account's balance is cash plus holdings, so with an unpriced
   * holding it is unknown. The account is left out by id and the balance check fails, rather than
   * comparing the priced part as if it were the whole.
   */
  @Test
  void investmentAccountWithAnUnpricedHoldingIsNotComparedAndFailsTheCheck() throws Exception {
    Path o = Files.createDirectories(tmp.resolve("unpriced"));
    Path priv = CanaryTest.ownerOnlyDir(o.resolve("private"));
    Map<Long, Long> e = expectedBalances();
    Files.writeString(
        priv.resolve("money-balances.csv"),
        "1," + BigDecimal.valueOf(e.get(1L), 2) + "\n6,98765.43\n");
    // Account 6 holds security 7: make it an investment account and take away every price.
    TestRun.Result r =
        stageAltered(
            o,
            new String[] {
              "UPDATE ACCT SET at = 5 WHERE hacct = 6",
              "DELETE FROM SP",
              "UPDATE TRN_INV SET dPrice = 0"
            });
    String c = r.console();
    assertTrue(c.contains("event=stage.balance_unpriced id=6 count=1"), c);
    assertFalse(c.contains("event=stage.balance id=6 "), c);
    assertTrue(c.contains("event=stage.balance id=1 kind=BANK match=true"), c);
    assertTrue(c.contains("event=stage.balance_summary compared=1 mismatches=0"), c);
    assertTrue(c.contains("input_unmatched=0 result=FAIL"), c);
    // PR 236 review: the private report keeps the account, marked as not compared.
    String report = Files.readString(priv.resolve("report.txt"));
    assertTrue(
        report
            .lines()
            .anyMatch(
                l ->
                    l.contains("unknown")
                        && l.contains("<-- not compared: 1 holding(s) with no usable value")),
        report);
  }

  /**
   * PR 236 review: without a balances file the account with no usable value is still logged, and
   * still listed in the private report.
   */
  @Test
  void investmentAccountWithAnUnpricedHoldingIsLoggedWithoutBalanceInput() throws Exception {
    Path o = Files.createDirectories(tmp.resolve("unpriced-no-input"));
    TestRun.Result r =
        stageAltered(
            o,
            new String[] {
              "UPDATE ACCT SET at = 5 WHERE hacct = 6",
              "DELETE FROM SP",
              "UPDATE TRN_INV SET dPrice = 0"
            });
    String c = r.console();
    assertTrue(c.contains("event=stage.balance_unpriced id=6 count=1"), c);
    assertTrue(c.contains("event=stage.balance_no_input"), c);
    String report = Files.readString(o.resolve("private").resolve("report.txt"));
    assertTrue(report.contains("<-- not compared: 1 holding(s) with no usable value"), report);
  }

  /**
   * PR 236 review: an input line naming an account whose value is unknown (an unpriced holding) was
   * dropped and the value check could still pass. It is unchecked, so the check fails.
   */
  @Test
  void valuesLineNamingAnAccountWithAnUnpricedHoldingFailsTheCheck() throws Exception {
    Path o = Files.createDirectories(tmp.resolve("values-unpriced"));
    Path priv = CanaryTest.ownerOnlyDir(o.resolve("private"));
    Files.writeString(
        priv.resolve("money-values.csv"),
        "1," + BigDecimal.valueOf(expectedBalances().get(1L), 2) + "\n6,98765.43\n");
    // Account 6 holds security 7: take away every price.
    TestRun.Result r =
        stageAltered(o, new String[] {"DELETE FROM SP", "UPDATE TRN_INV SET dPrice = 0"});
    String c = r.console();
    assertTrue(c.contains("event=stage.value_unpriced id=6 count=1"), c);
    assertFalse(c.contains("event=stage.value id=6 "), c);
    assertTrue(c.contains("event=stage.value id=1 kind=BANK match=true"), c);
    String summary =
        c.lines().filter(l -> l.contains("event=stage.value_summary")).findFirst().orElseThrow();
    assertTrue(summary.contains("compared=1 mismatches=0"), summary);
    assertTrue(summary.contains("input_unmatched=0 result=FAIL"), summary);
    String report = Files.readString(priv.resolve("report.txt"));
    assertTrue(report.contains("not compared: 1 holding(s) with no usable value"), report);
  }

  /**
   * PR 236 review: an account with no usable value fails the value check even when no input line
   * names it, as it does the balance check.
   */
  @Test
  void accountWithAnUnpricedHoldingFailsTheValueCheckWhenTheInputLeavesItOut() throws Exception {
    Path o = Files.createDirectories(tmp.resolve("values-unpriced-unnamed"));
    Path priv = CanaryTest.ownerOnlyDir(o.resolve("private"));
    Files.writeString(
        priv.resolve("money-values.csv"),
        "1," + BigDecimal.valueOf(expectedBalances().get(1L), 2) + "\n");
    TestRun.Result r =
        stageAltered(o, new String[] {"DELETE FROM SP", "UPDATE TRN_INV SET dPrice = 0"});
    String c = r.console();
    assertTrue(c.contains("event=stage.value_unpriced id=6 count=1"), c);
    String summary =
        c.lines().filter(l -> l.contains("event=stage.value_summary")).findFirst().orElseThrow();
    assertTrue(summary.contains("compared=1 mismatches=0"), summary);
    assertTrue(summary.contains("input_unmatched=0 result=FAIL"), summary);
  }

  /** Issue 234: a Portfolio Value export without per-account totals compares nothing: a failure. */
  @Test
  void valuesExportWithoutAccountTotalsFails() throws Exception {
    Path o = Files.createDirectories(tmp.resolve("values-no-totals"));
    Path priv = CanaryTest.ownerOnlyDir(o.resolve("private"));
    Files.writeString(
        priv.resolve("money-values.csv"),
        "Portfolio Value by Investment Account\r\n\r\n"
            + ",,,,Avg Cost,Unrealised,\r\n"
            + "Investment,Quantity,Latest Price,Cost Basis,Per Share,Gain / Loss,Value\r\n\r\n"
            + "CANARY_SECURITY,1.000,AU$1.000,1.0000,1.000,0.0000,1.0000\r\n\r\n"
            + "Grand Total,,,1.0000,,0.0000,1.0000\r\n");
    TestRun.Result r = extract(o, priv);
    String c = r.console();
    assertTrue(c.contains("event=stage.value_summary compared=0 mismatches=0 not_in_input="), c);
    assertTrue(c.contains("input_unmatched=0 result=FAIL"), c);
  }

  @Test
  void schedulesFromBillHeadsAndTemplates() throws Exception {
    java.time.LocalDate start1 = SyntheticMoney.DATE.toLocalDate().plusDays(400);
    assertEquals(
        List.of(
            java.util.Arrays.asList(
                1L,
                1L,
                null,
                "monthly",
                1L,
                start1.toString(),
                start1.plusDays(30).plusMonths(1).toString(),
                -10000L,
                0L),
            // latest row (hbill 2, occurrence 1, dated start + 30 days) carries the current
            // template, 3001,
            // and is the segment for the next unpaid occurrence (2)
            java.util.Arrays.asList(
                4L, 2L, null, "yearly", 1L, "2099-01-15", "2099-01-15", 100L, 1L),
            java.util.Arrays.asList(
                5L, 1L, 2L, "monthly", 1L, "2099-02-28", "2099-02-28", -25000L, 1L),
            java.util.Arrays.asList(
                6L, 1L, null, "yearly", 1L, "2099-03-10", "2100-03-10", -10000L, 1L),
            java.util.Arrays.asList(
                7L, 2L, null, "monthly", 1L, "2099-01-15", "2099-03-15", 100L, 0L)),
        rows(
            "SELECT id, account_id, transfer_account_id, frequency, interval_count, start_on, next_due_on,"
                + " amount_cents, is_active FROM schedule ORDER BY id"));
    assertEquals(
        List.of(java.util.Arrays.asList(-1L, 0L, 1L)),
        rows(
            "SELECT month_day, max_occurrences IS NOT NULL, auto_enter FROM schedule WHERE id = 5"));
    // Days before the due date, from each bill's latest row (-1: not automatic).
    assertEquals(
        List.of(
            List.of(1L, 1L, 3L),
            List.of(4L, 0L, 0L),
            List.of(5L, 1L, 0L),
            List.of(6L, 0L, 0L),
            List.of(7L, 0L, 0L)),
        rows("SELECT id, auto_enter, auto_enter_days FROM schedule ORDER BY id"));
    assertEquals(
        List.of(List.of(6L, 0L, 3L, -6000L), List.of(6L, 1L, 5L, -4000L)),
        rows(
            "SELECT schedule_id, split_no, category_id, amount_cents FROM schedule_split WHERE schedule_id = 6"
                + " ORDER BY split_no"));
    assertEquals(
        0,
        one("SELECT COUNT(*) FROM schedule_split WHERE schedule_id = 5"),
        "transfers have no split");
    String c = run.console();
    for (String e :
        List.of(
            "event=stage.entity entity=SCHEDULE rows_source=6 rows_staged=5 rows_skipped=1 match=true",
            "entity=SCHEDULE adjustment=SCHEDULE_TEMPLATE_MISSING count=1",
            "entity=SCHEDULE adjustment=SCHEDULE_TRANSFER count=1",
            "event=stage.code_count entity=SCHEDULE column=active.yearlyx1 src_type=1 count=2",
            "event=stage.code_count entity=SCHEDULE column=active.monthlyx1 src_type=1 count=1",
            "event=stage.check check=v_chk_schedule_totals rows=0")) {
      assertTrue(c.contains(e), "missing: " + e + "\n" + c);
    }
    String report = Files.readString(out.resolve("private").resolve("report.txt"));
    assertTrue(report.contains("ACTIVE SCHEDULES (3 of 5"), report);
  }

  @Test
  void transactionFieldsAreMapped() throws Exception {
    List<List<Object>> r =
        rows(
            "SELECT id, account_id, posted_on, number, payee_id, amount_cents,"
                + " cleared_state, is_void, src_flags FROM txn WHERE id IN (2, 4, 5, 25) ORDER BY id");
    long amt = cents(SyntheticMoney.AMOUNT);
    String d0 = SyntheticMoney.DATE.toLocalDate().toString();
    assertEquals(
        List.of(
            2L,
            1L,
            SyntheticMoney.DATE.toLocalDate().plusDays(2).toString(),
            SyntheticMoney.REF + 2,
            1L,
            amt,
            "reconciled",
            0L,
            0L),
        r.get(0));
    assertEquals("uncleared", r.get(1).get(6), "unknown cs 7");
    assertEquals(null, r.get(2).get(4), "dangling payee 999 dropped");
    assertEquals(List.of(1L, 0x100L), List.of(r.get(3).get(7), r.get(3).get(8)), "void kept");
    assertFalse(d0.isEmpty());
    assertEquals(
        List.of(java.util.Collections.singletonList(null)),
        rows("SELECT category_id FROM txn_split WHERE txn_id = 8"),
        "dangling category 999");
  }

  @Test
  void balancesMatchTheFixtureArithmetic() throws Exception {
    Map<Long, Long> expected = expectedBalances();
    for (List<Object> r : rows("SELECT account_id, balance_cents FROM v_account_balance")) {
      assertEquals(expected.get((Long) r.get(0)), r.get(1), "account " + r.get(0));
    }
    String report = Files.readString(out.resolve("private").resolve("report.txt"));
    assertTrue(report.contains("BALANCES"));
    assertTrue(report.contains("No money-balances.csv"));
  }

  @Test
  void balanceInputIsComparedAndOnlyDigitsAreLogged() throws Exception {
    Path o = Files.createDirectories(tmp.resolve("bal"));
    Path priv = CanaryTest.ownerOnlyDir(o.resolve("private"));
    Map<Long, Long> e = expectedBalances();
    String acct4 = SyntheticMoney.ACCOUNT + "_CASH";
    Files.writeString(
        priv.resolve("money-balances.csv"),
        String.join(
            "\n",
            "# id or name, balance",
            "1," + BigDecimal.valueOf(e.get(1L), 2),
            "2," + BigDecimal.valueOf(e.get(2L) + 12345, 2), // differs by 123.45
            acct4 + ",$" + BigDecimal.valueOf(e.get(4L), 2), // by name
            "\""
                + SyntheticMoney.ACCOUNT
                + "_ASSET\""
                + ",\""
                + String.format("%,.2f", BigDecimal.valueOf(e.get(7L), 2))
                + "\"", // quoted
            "7," + SyntheticMoney.PAYEE, // bad amount
            "no such account,1.00",
            ""));
    TestRun.Result r = extract(o, priv);
    String c = r.console();
    assertEquals(Main.EXIT_PASS, r.exit(), c);
    assertTrue(
        c.contains("event=stage.balance id=1 kind=BANK match=true diff_sign=ZERO diff_digits=0"),
        c);
    assertTrue(
        c.contains(
            "event=stage.balance id=2 kind=CREDIT_CARD match=false diff_sign=NEGATIVE"
                + " diff_digits=5"),
        c);
    assertTrue(c.contains("event=stage.balance id=4 kind=CASH match=true"), c);
    assertTrue(c.contains("event=stage.balance id=7 kind=ASSET match=true"), c);
    assertTrue(c.contains("event=stage.balance_input_bad line=6"), c);
    assertTrue(
        c.contains(
            "event=stage.balance_summary compared=4 mismatches=1 not_in_input=3"
                + " input_unmatched=1 result=FAIL"),
        c);
    assertTrue(
        c.contains("event=stage.balance_component id=2 component=VOID count=40 explains=NO"), c);
    assertFalse(
        c.contains("event=stage.balance_component id=1 "), "matching accounts are not broken down");
    assertFalse(c.contains("123.45"));
    assertFalse(CanaryTest.withoutTimings(c).contains("12345"));
    String report = Files.readString(priv.resolve("report.txt"));
    assertTrue(report.contains("-123.45   <-- differs"), report);
    assertTrue(report.contains("WHY BALANCES DIFFER"), report);
    assertTrue(report.contains("matched no account [7]"), report);
  }

  /**
   * Issue 233: Money's reports were read after the file had been copied, and opening it in Money
   * entered a bill due the day before. The copy lacks that payment; staging names the due schedule
   * whose one occurrence explains each differing account (here a transfer: both sides).
   */
  @Test
  void dueScheduleEnteredByMoneyAfterTheCopyIsNamedAsTheCause() throws Exception {
    Path o = Files.createDirectories(tmp.resolve("due"));
    Path priv = CanaryTest.ownerOnlyDir(o.resolve("private"));
    Map<Long, Long> e = expectedBalances();
    // Schedule 5: monthly transfer of -250.00 from account 1 to account 2. Money entered it.
    Files.writeString(
        priv.resolve("money-balances.csv"),
        String.join(
            "\n",
            "1," + BigDecimal.valueOf(e.get(1L) - 25000, 2),
            "2," + BigDecimal.valueOf(e.get(2L) + 25000, 2),
            "4," + BigDecimal.valueOf(e.get(4L), 2),
            ""));
    String yesterday = java.time.LocalDate.now().minusDays(1) + "T00:00:00";
    TestRun.Result r =
        stageAltered(o, new String[] {"UPDATE BILL SET dt = '" + yesterday + "' WHERE hbill = 5"});
    String c = r.console();
    assertEquals(Main.EXIT_PASS, r.exit(), c);
    for (String x :
        List.of(
            "event=stage.schedules_due count=1",
            "event=stage.schedule_due id=5",
            "event=stage.balance id=1 kind=BANK match=false diff_sign=POSITIVE diff_digits=5",
            "event=stage.balance id=4 kind=CASH match=true",
            "event=stage.schedule_candidate id=1 schedule_id=5",
            "event=stage.schedule_candidate id=2 schedule_id=5")) {
      assertTrue(c.contains(x), "missing: " + x + "\n" + c);
    }
    assertFalse(c.contains("event=stage.schedule_candidate id=4 "), c);
    assertFalse(CanaryTest.withoutTimings(c).contains("25000"), c);
    String report = Files.readString(priv.resolve("report.txt"));
    assertTrue(report.contains("DUE SCHEDULED BILLS THAT WOULD EXPLAIN A DIFFERENCE"), report);
    assertTrue(report.contains("schedule 5 "), report);
  }

  @Test
  void columnsCommandListsStructureOnly() throws Exception {
    Path logs = tmp.resolve("logs-columns");
    TestRun.Result r =
        TestRun.run(
            Map.of(),
            Faults.NONE,
            logs,
            "columns",
            "--raw",
            out.resolve("raw.sqlite").toString(),
            "--tables",
            "TRN_XFER, PAY",
            "--logs",
            logs.toString());
    assertEquals(Main.EXIT_PASS, r.exit(), r.console());
    assertTrue(
        r.console()
            .contains(
                "event=columns.column table=TRN_XFER table_no="
                    + SyntheticMoney.XFER_TABLE_NO
                    + " column=htrnFrom column_no=1"
                    + " access_type=LONG rows=7 nulls=0 distinct=6 minus_one=0"),
        r.console());
    assertTrue(
        r.console()
            .contains(
                "event=columns.column table=PAY table_no="
                    + SyntheticMoney.PAY_TABLE_NO
                    + " column=szFull column_no=2"
                    + " access_type=TEXT rows=6 nulls=1 distinct=4"),
        r.console());
    assertFalse(r.console().contains("CANARY"));
  }

  @Test
  void columnsCommandRefusesUnknownTableWithoutEchoingIt() throws Exception {
    Path logs = tmp.resolve("logs-columns-bad");
    TestRun.Result r =
        TestRun.run(
            Map.of(),
            Faults.NONE,
            logs,
            "columns",
            "--raw",
            out.resolve("raw.sqlite").toString(),
            "--tables",
            "PAY," + SyntheticMoney.PAYEE,
            "--logs",
            logs.toString());
    assertEquals(Main.EXIT_FAILURE, r.exit());
    assertTrue(r.console().contains("reason=UNKNOWN_TABLE"));
    assertFalse(r.console().contains("CANARY"));
  }

  @Test
  void failedCheckStillWritesTheReportButPublishesNothing() throws Exception {
    Path o = Files.createDirectories(tmp.resolve("failcheck"));
    assertEquals(Main.EXIT_PASS, extract(o, o.resolve("private")).exit());
    // Break a transfer pair's amounts in a copy of the raw archive, then stage it.
    Path raw = o.resolve("raw-broken.sqlite");
    Files.copy(o.resolve("raw.sqlite"), raw);
    try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + raw);
        Statement st = c.createStatement()) {
      st.execute("UPDATE TRN SET amt = '249.0000' WHERE htrn = 3011");
    }
    byte[] before = Files.readAllBytes(o.resolve("staging.sqlite"));
    Path logs = o.resolve("logs-broken");
    TestRun.Result r =
        TestRun.run(
            Map.of(),
            Faults.NONE,
            logs,
            "stage",
            "--raw",
            raw.toString(),
            "--out",
            o.toString(),
            "--logs",
            logs.toString(),
            "--private",
            o.resolve("private").toString());
    assertEquals(Main.EXIT_VERIFY_FAILED, r.exit(), r.console());
    assertTrue(r.console().contains("event=stage.check check=v_chk_transfers rows=2"), r.console());
    assertTrue(r.console().contains("event=stage.check_row check=v_chk_transfers id=3010"));
    assertTrue(r.console().contains("event=report.written rows="));
    assertTrue(r.console().contains("published=false"));
    assertTrue(java.util.Arrays.equals(before, Files.readAllBytes(o.resolve("staging.sqlite"))));
    assertTrue(
        Files.readString(o.resolve("private").resolve("report.txt")).contains("NOT published"));
  }
}
