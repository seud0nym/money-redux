package io.github.seud0nym.moneyredux.server.imports;

import static io.github.seud0nym.moneyredux.server.imports.Staged.rows;

import java.util.List;
import org.jooq.DSLContext;
import org.jooq.Record;

/**
 * The investment rows of a staging file (importer/mny/docs/staging-schema.md, Investments), in
 * Money id order, with staging's holdings and account values for the checks. Fixed plain-SQL
 * queries without parameters, as in {@link Staged}.
 */
record StagedInvestments(
    List<Security> securities,
    List<Price> prices,
    List<Holding> holdings,
    List<InvTxn> txns,
    List<Lot> lots,
    List<AccountValue> values) {

  record Security(
      long id, String name, String symbol, String kind, boolean closed, boolean hidden) {}

  record Price(long securityId, String asOf, long priceMicros, String source) {}

  record Holding(long accountId, long securityId, long quantityE6) {}

  record InvTxn(
      long id,
      long accountId,
      String postedOn,
      Long securityId,
      Long act,
      long amountCents,
      Long payeeId,
      String memo,
      Long transferTxnId,
      Long transferInvestmentId,
      boolean isVoid,
      Long quantityE6,
      Long priceMicros,
      Long commissionCents,
      Long interestCents,
      Long lotType) {}

  record Lot(
      long id,
      long accountId,
      long securityId,
      long quantityE6,
      String openedOn,
      String closedOn,
      Long openHtrn,
      Long closeHtrn,
      Long openLotId) {}

  /**
   * @param valueCents staging's {@code v_account_value}: null when a holding has no price
   */
  record AccountValue(long accountId, Long valueCents) {}

  static StagedInvestments read(DSLContext db) {
    return new StagedInvestments(
        rows(
                db,
                "LSSSLL",
                "select id, name, symbol, kind, is_closed, is_hidden from security order by id")
            .map(
                r ->
                    new Security(
                        lng(r, 0), str(r, 1), str(r, 2), str(r, 3), bool(r, 4), bool(r, 5))),
        rows(
                db,
                "LSLS",
                "select security_id, as_of, price_micros, source from security_price"
                    + " order by security_id, as_of")
            .map(r -> new Price(lng(r, 0), str(r, 1), lng(r, 2), str(r, 3))),
        rows(
                db,
                "LLL",
                "select account_id, security_id, quantity_e6 from holding"
                    + " order by account_id, security_id")
            .map(r -> new Holding(lng(r, 0), lng(r, 1), lng(r, 2))),
        rows(
                db,
                "LLSLLLLSLLLLLLLL",
                "select id, account_id, posted_on, src_security_id, src_act, amount_cents,"
                    + " payee_id, memo, transfer_txn_id, transfer_investment_id, is_void,"
                    + " quantity_e6, price_micros, commission_cents, interest_cents, src_lot_type"
                    + " from investment_txn order by id")
            .map(
                r ->
                    new InvTxn(
                        lng(r, 0),
                        lng(r, 1),
                        str(r, 2),
                        opt(r, 3),
                        opt(r, 4),
                        lng(r, 5),
                        opt(r, 6),
                        str(r, 7),
                        opt(r, 8),
                        opt(r, 9),
                        bool(r, 10),
                        opt(r, 11),
                        opt(r, 12),
                        opt(r, 13),
                        opt(r, 14),
                        opt(r, 15))),
        rows(
                db,
                "LLLLSSLLL",
                "select id, account_id, security_id, quantity_e6, opened_on, closed_on,"
                    + " src_open_htrn, src_close_htrn, src_open_lot_id from investment_lot"
                    + " order by id")
            .map(
                r ->
                    new Lot(
                        lng(r, 0), lng(r, 1), lng(r, 2), lng(r, 3), str(r, 4), str(r, 5), opt(r, 6),
                        opt(r, 7), opt(r, 8))),
        rows(
                db,
                "LL",
                "select v.account_id, v.value_cents from v_account_value v"
                    + " join account a on a.id = v.account_id"
                    + " where a.kind = 'investment' order by v.account_id")
            .map(r -> new AccountValue(lng(r, 0), opt(r, 1))));
  }

  static long lng(Record r, int i) {
    return r.get(i, Long.class);
  }

  static Long opt(Record r, int i) {
    return r.get(i, Long.class);
  }

  static String str(Record r, int i) {
    return r.get(i, String.class);
  }

  static boolean bool(Record r, int i) {
    Long v = r.get(i, Long.class);
    return v != null && v != 0;
  }
}
