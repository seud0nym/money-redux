package io.github.seud0nym.moneyredux.server.book;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.sql.SQLException;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Flyway V2, part 2: investment transactions, lots, disposals, the split link to an investment
 * transaction's cash leg, and the investment check views.
 */
class SchemaV2InvestmentTest extends SchemaV2Support {

  private static final List<String> ACTIVITIES =
      List.of(
          "buy",
          "sell",
          "dividend",
          "interest",
          "other_income",
          "other_expense",
          "return_of_capital",
          "reinvest_dividend",
          "reinvest_interest",
          "add_shares",
          "remove_shares",
          "short_sell",
          "cover_short",
          "cap_gain_untaxed",
          "cap_gain_tapered",
          "cap_gain_taxed",
          "reinvest_cap_gain_untaxed",
          "reinvest_cap_gain_tapered",
          "reinvest_cap_gain_taxed",
          "transfer_in",
          "transfer_out",
          "transfer_in_short",
          "transfer_out_short");

  private static final List<String> NO_CASH_LEG =
      List.of(
          "reinvest_dividend",
          "reinvest_interest",
          "reinvest_cap_gain_untaxed",
          "reinvest_cap_gain_tapered",
          "reinvest_cap_gain_taxed",
          "add_shares",
          "remove_shares",
          "transfer_in",
          "transfer_out",
          "transfer_in_short",
          "transfer_out_short");

  private static final List<String> CASH_IN =
      List.of(
          "sell",
          "dividend",
          "interest",
          "other_income",
          "return_of_capital",
          "short_sell",
          "cap_gain_untaxed",
          "cap_gain_tapered",
          "cap_gain_taxed");

  private static final List<String> CASH_OUT = List.of("buy", "other_expense", "cover_short");

  long invAcct;
  long bank;
  long sec;

  @BeforeEach
  void setUpAccounts() throws Exception {
    invAcct = account("CANARY_ACCT_INV", "investment");
    bank = account("CANARY_ACCT_CASH", "bank");
    sec = security("CANARY_SEC_MAIN");
  }

  private long buy() throws SQLException {
    return investmentTxn(invAcct, sec, "buy", 100_00000000L, 12_5000000000L, 125000);
  }

  // ---- investment_txn columns ----

  @Test
  void activityMustBeOneOfTheTwentyThreeKnownValues() throws Exception {
    assertEquals(23, ACTIVITIES.size());
    long t = investmentHeader(invAcct);
    assertRejected(
        "insert into investment_txn(txn_id, activity, total_cents) values (?, 'CANARY_ACT', 0)", t);
    assertRejected(
        "insert into investment_txn(txn_id, activity, total_cents) values (?, null, 0)", t);
    for (String a : ACTIVITIES) {
      investmentTxn(invAcct, sec, a, 1L, 1L, 0);
    }
    assertEquals(23, count("select count(*) from investment_txn"));
  }

  @Test
  void investmentTxnNumbersAreNullOrNonNegativeExceptAccruedInterest() throws Exception {
    long t = buy();
    for (String col : List.of("quantity_e8", "price_e10", "commission_cents")) {
      assertRejected("update investment_txn set " + col + " = -1 where txn_id = ?", t);
      exec("update investment_txn set " + col + " = 0 where txn_id = ?", t);
      exec("update investment_txn set " + col + " = null where txn_id = ?", t);
    }
    assertRejected("update investment_txn set total_cents = -1 where txn_id = ?", t);
    exec("update investment_txn set total_cents = 0 where txn_id = ?", t);
    exec("update investment_txn set accrued_interest_cents = -250 where txn_id = ?", t);
    exec("update investment_txn set accrued_interest_cents = 250 where txn_id = ?", t);
  }

  @Test
  void lotMethodIsNullOrKnown() throws Exception {
    long t = buy();
    assertRejected("update investment_txn set lot_method = 'CANARY_METHOD' where txn_id = ?", t);
    for (String m : List.of("fifo", "lifo", "specific", "average")) {
      exec("update investment_txn set lot_method = ? where txn_id = ?", m, t);
    }
    exec("update investment_txn set lot_method = null where txn_id = ?", t);
  }

  @Test
  void securityIsOptionalOnlyForIncomeAndExpenseActivitiesAndMustExist() throws Exception {
    for (String a :
        List.of(
            "dividend",
            "interest",
            "other_income",
            "other_expense",
            "cap_gain_untaxed",
            "cap_gain_tapered",
            "cap_gain_taxed")) {
      investmentTxn(invAcct, null, a, null, null, 500);
    }
    for (String a :
        List.of(
            "buy",
            "sell",
            "return_of_capital",
            "reinvest_dividend",
            "reinvest_interest",
            "add_shares",
            "remove_shares",
            "short_sell",
            "cover_short",
            "reinvest_cap_gain_untaxed",
            "reinvest_cap_gain_tapered",
            "reinvest_cap_gain_taxed",
            "transfer_in",
            "transfer_out",
            "transfer_in_short",
            "transfer_out_short")) {
      long h = investmentHeader(invAcct);
      assertRejected(
          "insert into investment_txn(txn_id, security_id, activity, total_cents) values (?, null, ?, 0)",
          h,
          a);
    }
    long t = investmentHeader(invAcct);
    assertRejected(
        "insert into investment_txn(txn_id, security_id, activity, total_cents)"
            + " values (?, 999999, 'buy', 0)",
        t);
  }

  @Test
  void categoryMustExistAndCannotBeDeletedWhileUsed() throws Exception {
    long t = buy();
    long cat = category(null, 0, "income", "CANARY_CAT_DIVS");
    assertRejected("update investment_txn set category_id = 999999 where txn_id = ?", t);
    exec("update investment_txn set category_id = ? where txn_id = ?", cat, t);
    assertRejected("delete from category where id = ?", cat);
    exec("update investment_txn set category_id = null where txn_id = ?", t);
    exec("delete from category where id = ?", cat);
  }

  @Test
  void investmentTxnIsRemovedWithItsTxnAndLeavesNoInvestmentTombstone() throws Exception {
    long t = buy();
    exec("delete from txn where id = ?", t);
    assertEquals(0, count("select count(*) from investment_txn"));
    assertEquals(List.of(), tombstones("investment_txn"));
  }

  @Test
  void deletingAnInvestmentTxnOnItsOwnRecordsAJsonArrayOfTheTxnUid() throws Exception {
    long t = buy();
    String key = uidOf("txn", t);
    exec("delete from investment_txn where txn_id = ?", t);
    assertEquals(List.of("[\"" + key + "\"]"), tombstones("investment_txn"));
  }

  // ---- share transfers ----

  @Test
  void aTransferCannotPointAtItself() throws Exception {
    long t = buy();
    assertRejected("update investment_txn set transfer_txn_id = ? where txn_id = ?", t, t);
  }

  @Test
  void aTransferTargetCanBeLinkedFromOnlyOneRow() throws Exception {
    long other = investmentAccount2();
    long[] p = shareTransfer(invAcct, other, sec, sec, "transfer_out", "transfer_in", 5L, 5L);
    long third = investmentTxn(invAcct, sec, "transfer_out", 5L, null, 0);
    assertRejected("update investment_txn set transfer_txn_id = ? where txn_id = ?", p[1], third);
  }

  @Test
  void deletingBothSidesOfAShareTransferInOneTransactionSucceeds() throws Exception {
    long[] p =
        shareTransfer(
            invAcct, investmentAccount2(), sec, sec, "transfer_out", "transfer_in", 5L, 5L);
    conn.setAutoCommit(false);
    exec("delete from txn where id in (?, ?)", p[0], p[1]);
    conn.commit();
    conn.setAutoCommit(true);
    assertEquals(0, count("select count(*) from investment_txn"));
  }

  @Test
  void deletingOneSideOfAShareTransferAloneFailsAtCommit() throws Exception {
    long[] p =
        shareTransfer(
            invAcct, investmentAccount2(), sec, sec, "transfer_out", "transfer_in", 5L, 5L);
    conn.setAutoCommit(false);
    exec("delete from txn where id = ?", p[0]);
    assertThrows(SQLException.class, () -> conn.commit());
    conn.rollback();
    conn.setAutoCommit(true);
    assertEquals(2, count("select count(*) from investment_txn"));
  }

  private int extraAccounts;

  /** Another investment account; a new one on each call. */
  private long investmentAccount2() throws SQLException {
    return account("CANARY_ACCT_INV_X" + (++extraAccounts), "investment");
  }

  // ---- security restrictions ----

  @Test
  void aSecurityWithAnInvestmentTxnCannotBeDeleted() throws Exception {
    long t = buy();
    assertRejected("delete from security where id = ?", sec);
    exec("delete from txn where id = ?", t);
    exec("delete from security where id = ?", sec);
  }

  @Test
  void aSecurityWithALotCannotBeDeleted() throws Exception {
    long l = lot(invAcct, sec, null, "2024-01-01", 100, 5000L);
    assertRejected("delete from security where id = ?", sec);
    exec("delete from investment_lot where id = ?", l);
    exec("delete from security where id = ?", sec);
  }

  // ---- lots and disposals ----

  @Test
  void lotRulesOnQuantityCostDateAndReferences() throws Exception {
    assertRejected(
        "insert into investment_lot(uid, account_id, security_id, opened_on, quantity_e8) values (?, ?, ?, '2024-01-01', 0)",
        uid(),
        invAcct,
        sec);
    assertRejected(
        "insert into investment_lot(uid, account_id, security_id, opened_on, quantity_e8) values (?, ?, ?, '2024-01-01', -5)",
        uid(),
        invAcct,
        sec);
    assertRejected(
        "insert into investment_lot(uid, account_id, security_id, opened_on, quantity_e8, cost_cents) values (?, ?, ?, '2024-01-01', 5, -1)",
        uid(),
        invAcct,
        sec);
    assertRejected(
        "insert into investment_lot(uid, account_id, security_id, opened_on, quantity_e8) values (?, ?, ?, '2024-02-30', 5)",
        uid(),
        invAcct,
        sec);
    assertRejected(
        "insert into investment_lot(uid, account_id, security_id, opened_on, quantity_e8) values (?, 999999, ?, '2024-01-01', 5)",
        uid(),
        sec);
    long l = lot(invAcct, sec, null, "2024-02-29", 1, 0L);
    exec("update investment_lot set mny_id = 77 where id = ?", l);
    long m = lot(invAcct, sec, null, "2024-02-29", 1, null);
    assertRejected("update investment_lot set mny_id = 77 where id = ?", m);
  }

  @Test
  void anAccountWithALotCannotBeDeleted() throws Exception {
    long l = lot(invAcct, sec, null, "2024-01-01", 100, null);
    assertRejected("delete from account where id = ?", invAcct);
    exec("delete from investment_lot where id = ?", l);
    exec("delete from account where id = ?", invAcct);
  }

  @Test
  void aTxnThatOpensALotCannotBeDeleted() throws Exception {
    long t = buy();
    long l = lot(invAcct, sec, t, "2024-03-10", 100, 125000L);
    assertRejected("delete from txn where id = ?", t);
    exec("delete from investment_lot where id = ?", l);
    exec("delete from txn where id = ?", t);
  }

  @Test
  void aTxnThatClosesALotCannotBeDeleted() throws Exception {
    long l = lot(invAcct, sec, null, "2024-01-01", 100, 1000L);
    long sell = investmentTxn(invAcct, sec, "sell", 40L, 1L, 400);
    long d = disposal(l, sell, "2024-03-10", 40);
    assertRejected("delete from txn where id = ?", sell);
    exec("delete from lot_disposal where id = ?", d);
    exec("delete from txn where id = ?", sell);
  }

  @Test
  void disposalRulesOnQuantityAndDate() throws Exception {
    long l = lot(invAcct, sec, null, "2024-01-01", 100, null);
    String ins =
        "insert into lot_disposal(uid, lot_id, closed_on, quantity_e8) values (?, ?, ?, ?)";
    assertRejected(ins, uid(), l, "2024-03-10", 0);
    assertRejected(ins, uid(), l, "2024-03-10", -1);
    assertRejected(ins, uid(), l, "2024-03-32", 1);
    assertRejected(ins, uid(), 999999, "2024-03-10", 1);
    exec(ins, uid(), l, "2024-12-31", 1);
  }

  @Test
  void deletingALotCascadesItsDisposals() throws Exception {
    long l = lot(invAcct, sec, null, "2024-01-01", 100, null);
    disposal(l, null, "2024-03-10", 10);
    disposal(l, null, "2024-03-11", 10);
    exec("delete from investment_lot where id = ?", l);
    assertEquals(0, count("select count(*) from lot_disposal"));
  }

  @Test
  void lotAndDisposalDeletesRecordTheirUids() throws Exception {
    long l = lot(invAcct, sec, null, "2024-01-01", 100, null);
    long d = disposal(l, null, "2024-03-10", 10);
    String lotKey = uidOf("investment_lot", l);
    String disposalKey = uidOf("lot_disposal", d);
    exec("delete from lot_disposal where id = ?", d);
    assertEquals(List.of(disposalKey), tombstones("lot_disposal"));
    exec("delete from investment_lot where id = ?", l);
    assertEquals(List.of(lotKey), tombstones("investment_lot"));
  }

  @Test
  void rowTimesOnLotsAndInvestmentTxns() throws Exception {
    long l = lot(invAcct, sec, null, "2024-01-01", 100, null);
    long c = scalarLong("select created_at_ms from investment_lot where id = ?", l);
    long u = scalarLong("select updated_at_ms from investment_lot where id = ?", l);
    assertEquals(c, u);
    exec("update investment_lot set cost_cents = 1 where id = ?", l);
    assertEquals(true, scalarLong("select updated_at_ms from investment_lot where id = ?", l) > u);
    long t = buy();
    long iu = scalarLong("select updated_at_ms from investment_txn where txn_id = ?", t);
    assertEquals(true, iu > 0);
    exec("update investment_txn set total_cents = 1 where txn_id = ?", t);
    assertEquals(
        true, scalarLong("select updated_at_ms from investment_txn where txn_id = ?", t) > iu);
  }

  // ---- txn_split.investment_txn_id ----

  @Test
  void aSplitCanLinkToAnInvestmentTxnOnlyOnce() throws Exception {
    long inv = buy();
    long[] c = oneLineTxn(bank, "2024-03-10", -125000);
    long[] d = oneLineTxn(bank, "2024-03-10", -125000);
    assertRejected("update txn_split set investment_txn_id = 999999 where id = ?", c[1]);
    exec("update txn_split set investment_txn_id = ? where id = ?", inv, c[1]);
    assertRejected("update txn_split set investment_txn_id = ? where id = ?", inv, d[1]);
    // Unset links are not constrained by the partial unique index.
    assertEquals(
        0,
        count(
            "select count(*) from txn_split where id = ? and investment_txn_id is not null", d[1]));
    oneLineTxn(bank, "2024-03-11", -1);
  }

  @Test
  void aCashLegCannotAlsoHaveACategoryOrATransfer() throws Exception {
    long inv = buy();
    long cat = category(null, 0, "expense", "CANARY_CAT_LEG");
    long[] c = oneLineTxn(bank, "2024-03-10", -125000);
    assertRejected(
        "update txn_split set investment_txn_id = ?, category_id = ? where id = ?", inv, cat, c[1]);
    long[] other = oneLineTxn(bank, "2024-03-10", -1);
    assertRejected(
        "update txn_split set investment_txn_id = ?, transfer_split_id = ? where id = ?",
        inv,
        other[1],
        c[1]);
    exec("update txn_split set investment_txn_id = ? where id = ?", inv, c[1]);
  }

  @Test
  void deletingAnInvestmentTxnWhoseCashLegIsInAnotherTxnFailsWhileTheLegExists() throws Exception {
    long inv = buy();
    long[] c = oneLineTxn(bank, "2024-03-10", -125000);
    exec("update txn_split set investment_txn_id = ? where id = ?", inv, c[1]);
    assertRejected("delete from txn where id = ?", inv);
    assertRejected("delete from investment_txn where txn_id = ?", inv);
    assertEquals(1, count("select count(*) from investment_txn where txn_id = ?", inv));
    exec("delete from txn where id = ?", c[0]);
    exec("delete from txn where id = ?", inv);
    assertEquals(0, count("select count(*) from investment_txn"));
  }

  @Test
  void deletingAnInvestmentTxnWhoseCashLegIsItsOwnSplitSucceedsInOneDelete() throws Exception {
    long inv = buy();
    cashLeg(inv, 0, -125000, inv);
    assertEquals(1, exec("delete from txn where id = ?", inv));
    assertEquals(0, count("select count(*) from txn_split"));
    assertEquals(0, count("select count(*) from investment_txn"));
  }

  @Test
  void deletingTheCashTxnAndTheInvestmentTxnInOneStatementSucceeds() throws Exception {
    long inv = buy();
    long[] c = oneLineTxn(bank, "2024-03-10", -125000);
    exec("update txn_split set investment_txn_id = ? where id = ?", inv, c[1]);
    assertEquals(2, exec("delete from txn where id in (?, ?)", inv, c[0]));
    assertEquals(0, count("select count(*) from investment_txn"));
    assertEquals(0, count("select count(*) from txn_split"));
  }

  // ---- v_split_effective ----

  @Test
  void splitEffectiveFlagsInvestmentCashLegsAndNotOrdinarySplits() throws Exception {
    long inv = buy();
    long[] leg = oneLineTxn(bank, "2024-03-10", -125000);
    exec("update txn_split set investment_txn_id = ? where id = ?", inv, leg[1]);
    long[] plain = oneLineTxn(bank, "2024-03-10", -5);
    List<Object> l =
        rows(
                "select is_investment_cash, investment_txn_id from v_split_effective where split_id = ?",
                leg[1])
            .get(0);
    assertEquals(1, ((Number) l.get(0)).intValue());
    assertEquals(inv, ((Number) l.get(1)).longValue());
    List<Object> p =
        rows(
                "select is_investment_cash, investment_txn_id from v_split_effective where split_id = ?",
                plain[1])
            .get(0);
    assertEquals(0, ((Number) p.get(0)).intValue());
    assertNull(p.get(1));
  }

  // ---- v_chk_investment_txns ----

  @Test
  void checkInvestmentTxnsFlagsMissingDetailAndNonInvestmentKind() throws Exception {
    long good = buy();
    long bare = investmentHeader(invAcct);
    long standard = standardTxn(bank, "2024-03-10", -1);
    exec(
        "insert into investment_txn(txn_id, activity, total_cents) values (?, 'interest', 0)",
        standard);
    assertEquals(
        List.of(List.of((Object) bare, "missing_detail")),
        rowsLong(
            "select txn_id, problem from v_chk_investment_txns where problem = 'missing_detail'"));
    assertEquals(
        List.of(List.of((Object) standard, "not_investment")),
        rowsLong(
            "select txn_id, problem from v_chk_investment_txns where problem = 'not_investment'"));
    assertEquals(0, count("select count(*) from v_chk_investment_txns where txn_id = ?", good));
  }

  // ---- v_chk_investment_cash ----

  private List<List<Object>> cashProblems(String activity, long amount) throws SQLException {
    long inv = investmentTxn(invAcct, sec, activity, 1L, 1L, 0);
    long[] c = oneLineTxn(bank, "2024-03-10", amount);
    exec("update txn_split set investment_txn_id = ? where id = ?", inv, c[1]);
    return rows(
        "select problem, investment_txn_id from v_chk_investment_cash where split_id = ?", c[1]);
  }

  @Test
  void checkInvestmentCashFlagsALegOnAnActivityWithNoCashLeg() throws Exception {
    for (String a : NO_CASH_LEG) {
      List<List<Object>> r = cashProblems(a, 100);
      assertEquals(1, r.size(), a);
      assertEquals("unexpected", r.get(0).get(0), a);
    }
  }

  @Test
  void checkInvestmentCashFlagsACashInActivityWithANegativeLeg() throws Exception {
    for (String a : CASH_IN) {
      assertEquals("sign", cashProblems(a, -100).get(0).get(0), a);
      assertEquals(0, cashProblems(a, 100).size(), a);
      assertEquals(0, cashProblems(a, 0).size(), a);
    }
  }

  @Test
  void checkInvestmentCashFlagsACashOutActivityWithAPositiveLeg() throws Exception {
    for (String a : CASH_OUT) {
      assertEquals("sign", cashProblems(a, 100).get(0).get(0), a);
      assertEquals(0, cashProblems(a, -100).size(), a);
      assertEquals(0, cashProblems(a, 0).size(), a);
    }
  }

  @Test
  void checkInvestmentCashIgnoresSplitsWithNoInvestmentLink() throws Exception {
    oneLineTxn(bank, "2024-03-10", 100);
    assertEquals(0, count("select count(*) from v_chk_investment_cash"));
  }

  // ---- v_chk_investment_transfers ----

  private List<String> transferProblems(long txnId) throws SQLException {
    return rows("select problem from v_chk_investment_transfers where txn_id = ?", txnId).stream()
        .map(r -> (String) r.get(0))
        .toList();
  }

  @Test
  void checkInvestmentTransfersAcceptsAGoodPairIncludingNullQuantity() throws Exception {
    long other = investmentAccount2();
    long[] p = shareTransfer(invAcct, other, sec, sec, "transfer_out", "transfer_in", 5L, 5L);
    long[] s =
        shareTransfer(invAcct, other, sec, sec, "transfer_out_short", "transfer_in_short", 5L, 5L);
    long[] n = shareTransfer(invAcct, other, sec, sec, "transfer_out", "transfer_in", null, null);
    for (long t : new long[] {p[0], p[1], s[0], s[1], n[0], n[1]}) {
      assertEquals(List.of(), transferProblems(t));
    }
  }

  @Test
  void checkInvestmentTransfersFlagsARowWhoseOtherSideDoesNotPointBack() throws Exception {
    long other = investmentAccount2();
    long a = investmentTxn(invAcct, sec, "transfer_out", 5L, null, 0);
    long b = investmentTxn(other, sec, "transfer_in", 5L, null, 0);
    exec("update investment_txn set transfer_txn_id = ? where txn_id = ?", b, a);
    assertEquals(List.of("not_paired"), transferProblems(a));
    assertEquals(List.of(), transferProblems(b));
  }

  @Test
  void checkInvestmentTransfersFlagsBothSidesInTheSameAccount() throws Exception {
    long[] p = shareTransfer(invAcct, invAcct, sec, sec, "transfer_out", "transfer_in", 5L, 5L);
    assertEquals(List.of("same_account"), transferProblems(p[0]));
    assertEquals(List.of("same_account"), transferProblems(p[1]));
  }

  @Test
  void checkInvestmentTransfersFlagsMismatchedActivities() throws Exception {
    long other = investmentAccount2();
    long[] in2in = shareTransfer(invAcct, other, sec, sec, "transfer_in", "transfer_in", 5L, 5L);
    long[] mixed =
        shareTransfer(invAcct, other, sec, sec, "transfer_out", "transfer_in_short", 5L, 5L);
    long[] buys = shareTransfer(invAcct, other, sec, sec, "buy", "sell", 5L, 5L);
    for (long[] p : List.of(in2in, mixed, buys)) {
      assertEquals(List.of("activity"), transferProblems(p[0]));
      assertEquals(List.of("activity"), transferProblems(p[1]));
    }
  }

  @Test
  void checkInvestmentTransfersFlagsDifferingSecurity() throws Exception {
    long other = investmentAccount2();
    long sec2 = security("CANARY_SEC_OTHER");
    long[] p = shareTransfer(invAcct, other, sec, sec2, "transfer_out", "transfer_in", 5L, 5L);
    assertEquals(List.of("security"), transferProblems(p[0]));
    assertEquals(List.of("security"), transferProblems(p[1]));
  }

  @Test
  void checkInvestmentTransfersAllowsATransferWithNoPartner() throws Exception {
    investmentTxn(invAcct, sec, "transfer_in", 5L, null, 0);
    assertEquals(0, count("select count(*) from v_chk_investment_transfers"));
  }

  @Test
  void investmentTxnKeyCannotChange() throws Exception {
    long t = buy();
    long h = investmentHeader(invAcct);
    assertRejected("update investment_txn set txn_id = ? where txn_id = ?", h, t);
    // txn_id is the rowid: the same move through rowid is refused too.
    assertRejected("update investment_txn set rowid = ? where txn_id = ?", h, t);
    exec("update investment_txn set total_cents = 7 where txn_id = ?", t);
  }

  @Test
  void checkInvestmentTransfersFlagsDifferingQuantityNullSafely() throws Exception {
    long other = investmentAccount2();
    long[] differ = shareTransfer(invAcct, other, sec, sec, "transfer_out", "transfer_in", 5L, 6L);
    long[] oneNull =
        shareTransfer(invAcct, other, sec, sec, "transfer_out", "transfer_in", 5L, null);
    for (long[] p : List.of(differ, oneNull)) {
      assertEquals(List.of("quantity"), transferProblems(p[0]));
      assertEquals(List.of("quantity"), transferProblems(p[1]));
    }
  }

  @Test
  void checkInvestmentTransfersReportsTheFirstMatchingProblemOnly() throws Exception {
    long sec2 = security("CANARY_SEC_OTHER_2");
    // Same account, wrong activity, different security and quantity: same_account wins.
    long[] p = shareTransfer(invAcct, invAcct, sec, sec2, "buy", "buy", 5L, 6L);
    assertEquals(List.of("same_account"), transferProblems(p[0]));
    // Different accounts, wrong activity, different security and quantity: activity wins.
    long[] q = shareTransfer(invAcct, investmentAccount2(), sec, sec2, "buy", "buy", 5L, 6L);
    assertEquals(List.of("activity"), transferProblems(q[0]));
    // Different security and quantity: security wins.
    long[] r =
        shareTransfer(
            invAcct, investmentAccount2(), sec, sec2, "transfer_out", "transfer_in", 5L, 6L);
    assertEquals(List.of("security"), transferProblems(r[0]));
  }

  // ---- v_chk_lots ----

  @Test
  void checkLotsFlagsALotDisposedOfBeyondItsQuantityButNotExactlyEqual() throws Exception {
    long l = lot(invAcct, sec, null, "2024-01-01", 1000, null);
    disposal(l, null, "2024-02-01", 600);
    assertEquals(0, count("select count(*) from v_chk_lots"));
    disposal(l, null, "2024-02-02", 400);
    assertEquals(0, count("select count(*) from v_chk_lots"));
    disposal(l, null, "2024-02-03", 1);
    assertEquals(
        List.of(List.of((Object) l, "over_disposed")),
        rowsLong("select lot_id, problem from v_chk_lots"));
  }

  // ---- empty book ----

  @Test
  void everyCheckViewIsEmptyOnAnEmptyBook() throws Exception {
    // Fresh book: undo this class's setup rows by using a view of the schema, not the data.
    exec("delete from investment_lot");
    exec("delete from txn");
    List<List<Object>> views =
        rows(
            "select name from sqlite_schema where type = 'view' and name like 'v\\_chk\\_%' escape '\\'");
    assertEquals(true, views.size() >= 8, "expected the V1 and V2 check views");
    for (List<Object> v : views) {
      assertEquals(0, count("select count(*) from " + v.get(0)), "not empty: " + v.get(0));
    }
    for (String v :
        List.of(
            "v_chk_investment_txns",
            "v_chk_investment_cash",
            "v_chk_investment_transfers",
            "v_chk_lots")) {
      assertEquals(true, views.stream().anyMatch(x -> x.get(0).equals(v)), "missing view " + v);
    }
  }
}
