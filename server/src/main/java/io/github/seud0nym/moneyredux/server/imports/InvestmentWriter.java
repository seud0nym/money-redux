package io.github.seud0nym.moneyredux.server.imports;

import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT;
import static io.github.seud0nym.moneyredux.server.db.Tables.CURRENCY;
import static io.github.seud0nym.moneyredux.server.db.Tables.INVESTMENT_LOT;
import static io.github.seud0nym.moneyredux.server.db.Tables.INVESTMENT_TXN;
import static io.github.seud0nym.moneyredux.server.db.Tables.LOT_DISPOSAL;
import static io.github.seud0nym.moneyredux.server.db.Tables.SECURITY;
import static io.github.seud0nym.moneyredux.server.db.Tables.SECURITY_PRICE;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN_SPLIT;
import static io.github.seud0nym.moneyredux.server.db.Tables.V_ACCOUNT_BALANCE;

import io.github.seud0nym.moneyredux.server.Holdings;
import io.github.seud0nym.moneyredux.server.book.Uid;
import io.github.seud0nym.moneyredux.server.imports.ImportException.Reason;
import io.github.seud0nym.moneyredux.server.imports.StagedInvestments.InvTxn;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.jooq.Record;

/**
 * Securities, prices, investment activities, their cash legs and transfers, and lots
 * (docs/schema-design.md, 3.5 and 6.1), then the investment checks of 6.2: every holding and every
 * investment account's value equal staging's.
 */
final class InvestmentWriter {

  /** Money's activity codes ({@code TRN.act}, importer/mny/docs/money-notes.md) to activities. */
  static final Map<Long, String> ACTIVITIES =
      Map.ofEntries(
          Map.entry(1L, "buy"),
          Map.entry(2L, "sell"),
          Map.entry(3L, "dividend"),
          Map.entry(4L, "interest"),
          Map.entry(6L, "other_income"),
          Map.entry(7L, "other_expense"),
          Map.entry(8L, "return_of_capital"),
          Map.entry(9L, "reinvest_dividend"),
          Map.entry(10L, "reinvest_interest"),
          Map.entry(12L, "add_shares"),
          Map.entry(13L, "remove_shares"),
          Map.entry(21L, "short_sell"),
          Map.entry(22L, "cover_short"),
          Map.entry(24L, "cap_gain_untaxed"),
          Map.entry(25L, "cap_gain_tapered"),
          Map.entry(26L, "cap_gain_taxed"),
          Map.entry(27L, "reinvest_cap_gain_untaxed"),
          Map.entry(28L, "reinvest_cap_gain_tapered"),
          Map.entry(29L, "reinvest_cap_gain_taxed"),
          Map.entry(32L, "transfer_in"),
          Map.entry(33L, "transfer_out"),
          Map.entry(34L, "transfer_in_short"),
          Map.entry(35L, "transfer_out_short"));

  /** Activities that may have no security (the {@code investment_txn} CHECK). */
  private static final Set<String> NO_SECURITY_NEEDED =
      Set.of(
          "dividend",
          "interest",
          "other_income",
          "other_expense",
          "cap_gain_untaxed",
          "cap_gain_tapered",
          "cap_gain_taxed");

  /**
   * Money stores an activity's amount from the holding's side: an activity that brings cash in (or
   * reinvests income) has an amount of 0 or less, one that pays cash out (or adds shares at a cost)
   * 0 or more. Seen on every activity of the synthetic sample; an amount of the other sign stops
   * the import. Activities in neither set had only zero amounts there and are taken by size.
   */
  private static final Set<String> AMOUNT_NOT_POSITIVE =
      Set.of(
          "sell",
          "dividend",
          "interest",
          "other_income",
          "return_of_capital",
          "reinvest_dividend",
          "reinvest_interest",
          "short_sell",
          "cap_gain_untaxed",
          "cap_gain_tapered",
          "cap_gain_taxed",
          "reinvest_cap_gain_untaxed",
          "reinvest_cap_gain_tapered",
          "reinvest_cap_gain_taxed");

  private static final Set<String> AMOUNT_NOT_NEGATIVE =
      Set.of("buy", "other_expense", "cover_short", "add_shares");

  /** Staging quantities are x 10^6 and the app's x 10^8; prices x 10^6 and x 10^10 (D14). */
  private static final long QUANTITY_FACTOR = 100;

  private static final long PRICE_FACTOR = 10_000;

  private record Key(long accountId, long securityId) {}

  private final Ctx c;
  private final Staged s;
  private final StagedInvestments inv;
  private final Map<Long, Long> accounts;
  private final Map<Long, Long> payees;
  private final Map<Writer.SplitKey, Long> splits;

  // Staging id to app id.
  private final Map<Long, Long> securities = new HashMap<>();
  private final Map<Long, Long> invTxns = new HashMap<>();
  private long disposals;

  InvestmentWriter(
      Ctx c,
      Staged s,
      Map<Long, Long> accounts,
      Map<Long, Long> payees,
      Map<Writer.SplitKey, Long> splits) {
    this.c = c;
    this.s = s;
    this.inv = s.investments();
    this.accounts = accounts;
    this.payees = payees;
    this.splits = splits;
  }

  void write() {
    securities();
    prices();
    activities();
    cashLegs();
    transfers();
    lots();
  }

  // Securities and prices ----------------------------------------------------------------------

  private void securities() {
    for (StagedInvestments.Security sec : inv.securities()) {
      long id =
          c.db
              .insertInto(SECURITY)
              .set(SECURITY.UID, Uid.next())
              .set(SECURITY.NAME, sec.name())
              .set(SECURITY.SYMBOL, sec.symbol())
              .set(SECURITY.KIND, sec.kind())
              .set(SECURITY.CURRENCY_CODE, c.baseCurrency)
              .set(SECURITY.IS_HIDDEN, sec.hidden() ? 1L : 0L)
              .set(SECURITY.IS_CLOSED, sec.closed() ? 1L : 0L)
              .set(SECURITY.MNY_ID, sec.id())
              .returning(SECURITY.ID)
              .fetchOne(SECURITY.ID);
      securities.put(sec.id(), id);
      c.add(ImportCount.SECURITY);
    }
  }

  private void prices() {
    for (StagedInvestments.Price p : inv.prices()) {
      c.db
          .insertInto(SECURITY_PRICE)
          .set(SECURITY_PRICE.SECURITY_ID, securities.get(p.securityId()))
          .set(SECURITY_PRICE.AS_OF, p.asOf())
          .set(SECURITY_PRICE.PRICE_E10, Math.multiplyExact(p.priceMicros(), PRICE_FACTOR))
          .set(SECURITY_PRICE.SOURCE, "transaction".equals(p.source()) ? "transaction" : "import")
          .execute();
      c.add(ImportCount.SECURITY_PRICE);
    }
  }

  // Activities -----------------------------------------------------------------------------------

  /** D3: a {@code txn} of kind investment, amount 0 and no splits, with its detail row. */
  private void activities() {
    for (InvTxn t : inv.txns()) {
      String activity = t.act() == null ? null : ACTIVITIES.get(t.act());
      if (activity == null) {
        throw Ctx.stop(Reason.INVESTMENT_ACTIVITY_UNKNOWN, t.id());
      }
      Long security = t.securityId() == null ? null : securities.get(t.securityId());
      if (security == null && (t.securityId() != null || !NO_SECURITY_NEEDED.contains(activity))) {
        throw Ctx.stop(Reason.SECURITY_MISSING, t.id());
      }
      if (negative(t.quantityE6()) || negative(t.priceMicros()) || negative(t.commissionCents())) {
        throw Ctx.stop(Reason.INVESTMENT_NEGATIVE, t.id());
      }
      if ((t.amountCents() > 0 && AMOUNT_NOT_POSITIVE.contains(activity))
          || (t.amountCents() < 0 && AMOUNT_NOT_NEGATIVE.contains(activity))) {
        throw Ctx.stop(Reason.INVESTMENT_AMOUNT_SIGN, t.id());
      }
      long txnId =
          c.db
              .insertInto(TXN)
              .set(TXN.UID, Uid.next())
              .set(TXN.ACCOUNT_ID, accounts.get(t.accountId()))
              .set(TXN.POSTED_ON, t.postedOn())
              .set(TXN.KIND, "investment")
              .set(TXN.PAYEE_ID, t.payeeId() == null ? null : payee(t))
              .set(TXN.MEMO, t.memo())
              .set(TXN.AMOUNT_CENTS, 0L)
              .set(TXN.CLEARED_STATE, "uncleared")
              .set(TXN.IS_VOID, t.isVoid() ? 1L : 0L)
              .set(TXN.IMPORT_RUN_ID, c.runId)
              .set(TXN.MNY_ID, t.id())
              .returning(TXN.ID)
              .fetchOne(TXN.ID);
      if (t.lotType() != null) {
        c.add(ImportCount.INVESTMENT_LOT_TYPE_DROPPED);
      }
      c.db
          .insertInto(INVESTMENT_TXN)
          .set(INVESTMENT_TXN.TXN_ID, txnId)
          .set(INVESTMENT_TXN.SECURITY_ID, security)
          .set(INVESTMENT_TXN.ACTIVITY, activity)
          .set(INVESTMENT_TXN.QUANTITY_E8, scale(t.quantityE6(), QUANTITY_FACTOR))
          .set(INVESTMENT_TXN.PRICE_E10, scale(t.priceMicros(), PRICE_FACTOR))
          .set(INVESTMENT_TXN.TOTAL_CENTS, Math.absExact(t.amountCents()))
          .set(INVESTMENT_TXN.COMMISSION_CENTS, t.commissionCents())
          .set(INVESTMENT_TXN.ACCRUED_INTEREST_CENTS, t.interestCents())
          .execute();
      invTxns.put(t.id(), txnId);
      c.add(ImportCount.INVESTMENT_TXN);
    }
  }

  private long payee(InvTxn t) {
    Long id = payees.get(t.payeeId());
    if (id == null) {
      // Only a name variation is not a payee of its own.
      throw Ctx.stop(Reason.PAYEE_ALIAS_IN_USE, t.id());
    }
    return id;
  }

  /**
   * The cash transaction's one line becomes the activity's cash leg ({@code
   * txn_split.investment_txn_id}).
   */
  private void cashLegs() {
    Map<Long, Staged.Txn> txnById = new HashMap<>();
    for (Staged.Txn t : s.txns()) {
      txnById.put(t.id(), t);
    }
    Map<Long, List<Staged.Split>> lines = new HashMap<>();
    for (Staged.Split line : s.splits()) {
      lines.computeIfAbsent(line.txnId(), k -> new ArrayList<>()).add(line);
    }
    Set<Long> splitTransfer = new HashSet<>();
    for (Staged.SplitTransfer st : s.splitTransfers()) {
      splitTransfer.add(st.txnId());
      splitTransfer.add(st.transferTxnId());
    }
    Set<Long> used = new HashSet<>();
    for (InvTxn t : inv.txns()) {
      if (t.transferTxnId() == null) {
        continue;
      }
      Staged.Txn cash = txnById.get(t.transferTxnId());
      List<Staged.Split> own = cash == null ? List.of() : lines.getOrDefault(cash.id(), List.of());
      if (cash == null
          || cash.transferTxnId() != null
          || splitTransfer.contains(cash.id())
          || own.size() != 1
          || own.get(0).categoryId() != null
          || !used.add(cash.id())) {
        throw Ctx.stop(Reason.INVESTMENT_CASH_LEG, t.id());
      }
      c.db
          .update(TXN_SPLIT)
          .set(TXN_SPLIT.INVESTMENT_TXN_ID, invTxns.get(t.id()))
          .where(TXN_SPLIT.ID.eq(splits.get(new Writer.SplitKey(cash.id(), own.get(0).splitNo()))))
          .execute();
      c.add(ImportCount.INVESTMENT_CASH_LEG);
    }
  }

  private void transfers() {
    Map<Long, InvTxn> byId = new HashMap<>();
    for (InvTxn t : inv.txns()) {
      byId.put(t.id(), t);
    }
    for (InvTxn t : inv.txns()) {
      Long other = t.transferInvestmentId();
      if (other == null) {
        continue;
      }
      InvTxn o = byId.get(other);
      if (o == null || !Objects.equals(o.transferInvestmentId(), t.id())) {
        throw Ctx.stop(Reason.INVESTMENT_TRANSFER_UNPAIRED, t.id());
      }
      if (t.id() < other) {
        long a = invTxns.get(t.id());
        long b = invTxns.get(other);
        c.db
            .update(INVESTMENT_TXN)
            .set(INVESTMENT_TXN.TRANSFER_TXN_ID, b)
            .where(INVESTMENT_TXN.TXN_ID.eq(a))
            .execute();
        c.db
            .update(INVESTMENT_TXN)
            .set(INVESTMENT_TXN.TRANSFER_TXN_ID, a)
            .where(INVESTMENT_TXN.TXN_ID.eq(b))
            .execute();
        c.add(ImportCount.INVESTMENT_TRANSFER_PAIR);
      }
    }
  }

  // Lots -----------------------------------------------------------------------------------------

  /**
   * Each staged lot becomes a lot; a closed one also gets one disposal of its whole quantity. A lot
   * smaller than its opening activity (Money splits a lot when part of it is sold) carries its
   * share of the activity's total as its cost, so lots opened by one activity do not count its cost
   * twice.
   */
  private void lots() {
    Map<Long, InvTxn> byId = new HashMap<>();
    for (InvTxn t : inv.txns()) {
      byId.put(t.id(), t);
    }
    for (StagedInvestments.Lot lot : inv.lots()) {
      if (lot.quantityE6() == 0) {
        // Money keeps an empty open lot for a short sale; it holds nothing.
        c.add(ImportCount.INVESTMENT_LOT_EMPTY);
        continue;
      }
      if (lot.quantityE6() < 0) {
        throw Ctx.stop(Reason.LOT_UNUSABLE, lot.id());
      }
      InvTxn open = lot.openHtrn() == null ? null : byId.get(lot.openHtrn());
      InvTxn close = lot.closeHtrn() == null ? null : byId.get(lot.closeHtrn());
      String openedOn =
          lot.openedOn() != null ? lot.openedOn() : open == null ? null : open.postedOn();
      if (openedOn == null) {
        throw Ctx.stop(Reason.LOT_UNUSABLE, lot.id());
      }
      long quantity = Math.multiplyExact(lot.quantityE6(), QUANTITY_FACTOR);
      Long cost = null;
      if (open == null) {
        c.add(ImportCount.INVESTMENT_LOT_WITHOUT_OPEN_TXN);
      } else if (open.quantityE6() != null
          && open.quantityE6() > 0
          && open.quantityE6() != lot.quantityE6()) {
        cost = share(Math.absExact(open.amountCents()), lot.quantityE6(), open.quantityE6());
        c.add(ImportCount.INVESTMENT_LOT_COST_SHARED);
      }
      if (lot.openLotId() != null) {
        c.add(ImportCount.INVESTMENT_LOT_CHAIN_DROPPED);
      }
      long id =
          c.db
              .insertInto(INVESTMENT_LOT)
              .set(INVESTMENT_LOT.UID, Uid.next())
              .set(INVESTMENT_LOT.ACCOUNT_ID, accounts.get(lot.accountId()))
              .set(INVESTMENT_LOT.SECURITY_ID, securities.get(lot.securityId()))
              .set(INVESTMENT_LOT.OPEN_TXN_ID, open == null ? null : invTxns.get(open.id()))
              .set(INVESTMENT_LOT.OPENED_ON, openedOn)
              .set(INVESTMENT_LOT.QUANTITY_E8, quantity)
              .set(INVESTMENT_LOT.COST_CENTS, cost)
              .set(INVESTMENT_LOT.MNY_ID, lot.id())
              .returning(INVESTMENT_LOT.ID)
              .fetchOne(INVESTMENT_LOT.ID);
      c.add(ImportCount.INVESTMENT_LOT);
      if (lot.closeHtrn() == null && lot.closedOn() == null) {
        continue;
      }
      String closedOn =
          lot.closedOn() != null ? lot.closedOn() : close == null ? null : close.postedOn();
      if (closedOn == null) {
        throw Ctx.stop(Reason.LOT_UNUSABLE, lot.id());
      }
      if (close == null) {
        c.add(ImportCount.LOT_DISPOSAL_WITHOUT_CLOSE_TXN);
      }
      c.db
          .insertInto(LOT_DISPOSAL)
          .set(LOT_DISPOSAL.UID, Uid.next())
          .set(LOT_DISPOSAL.LOT_ID, id)
          .set(LOT_DISPOSAL.CLOSE_TXN_ID, close == null ? null : invTxns.get(close.id()))
          .set(LOT_DISPOSAL.CLOSED_ON, closedOn)
          .set(LOT_DISPOSAL.QUANTITY_E8, quantity)
          .execute();
      disposals++;
      c.add(ImportCount.LOT_DISPOSAL);
    }
  }

  /** {@code total x part / whole}, rounded half-up. */
  private static long share(long total, long part, long whole) {
    return new BigDecimal(BigInteger.valueOf(total).multiply(BigInteger.valueOf(part)))
        .divide(BigDecimal.valueOf(whole), 0, RoundingMode.HALF_UP)
        .longValueExact();
  }

  private static boolean negative(Long v) {
    return v != null && v < 0;
  }

  private static Long scale(Long v, long factor) {
    return v == null ? null : Math.multiplyExact(v, factor);
  }

  // Checks (design 6.2) --------------------------------------------------------------------------

  /** Row counts, then holdings, then investment account values. */
  boolean counts() {
    return c.same(
            SECURITY,
            inv.securities().size(),
            c.db.fetchCount(SECURITY, SECURITY.MNY_ID.isNotNull()))
        & c.same(
            SECURITY_PRICE,
            inv.prices().size(),
            c.db.fetchCount(
                SECURITY_PRICE.join(SECURITY).on(SECURITY.ID.eq(SECURITY_PRICE.SECURITY_ID)),
                SECURITY.MNY_ID.isNotNull()))
        & c.same(
            INVESTMENT_TXN,
            inv.txns().size(),
            c.db.fetchCount(
                INVESTMENT_TXN.join(TXN).on(TXN.ID.eq(INVESTMENT_TXN.TXN_ID)),
                TXN.IMPORT_RUN_ID.eq(c.runId)))
        & c.same(
            INVESTMENT_LOT,
            inv.lots().size() - c.count(ImportCount.INVESTMENT_LOT_EMPTY),
            c.db.fetchCount(INVESTMENT_LOT, INVESTMENT_LOT.MNY_ID.isNotNull()))
        & c.same(
            LOT_DISPOSAL,
            disposals,
            c.db.fetchCount(
                LOT_DISPOSAL.join(INVESTMENT_LOT).on(INVESTMENT_LOT.ID.eq(LOT_DISPOSAL.LOT_ID)),
                INVESTMENT_LOT.MNY_ID.isNotNull()));
  }

  /**
   * Each holding, worked out from the imported activities as the investments page does ({@link
   * Holdings}), equals staging's {@code holding}. Staging keeps positive positions only, so a
   * position the app finds zero or negative must be absent there.
   */
  void checkHoldings() {
    Map<Key, Long> app = appHoldings();
    Map<Key, Long> staged = new HashMap<>();
    for (StagedInvestments.Holding h : inv.holdings()) {
      staged.put(
          new Key(accounts.get(h.accountId()), securities.get(h.securityId())),
          Math.multiplyExact(h.quantityE6(), QUANTITY_FACTOR));
    }
    Set<Key> keys = new HashSet<>(app.keySet());
    keys.addAll(staged.keySet());
    long wrong = 0;
    for (Key k : keys) {
      long a = app.getOrDefault(k, 0L);
      Long st = staged.get(k);
      if (st == null ? a > 0 : st != a) {
        wrong++;
      }
    }
    if (wrong > 0) {
      throw c.checkFailed("holding", wrong, null, Reason.HOLDING_MISMATCH);
    }
  }

  /** Net quantity (units x 10^8) per account and security, from non-void imported activities. */
  private Map<Key, Long> appHoldings() {
    Map<Key, BigInteger> net = new HashMap<>();
    for (Record r :
        c.db
            .select(
                TXN.ACCOUNT_ID,
                INVESTMENT_TXN.SECURITY_ID,
                INVESTMENT_TXN.ACTIVITY,
                INVESTMENT_TXN.QUANTITY_E8)
            .from(INVESTMENT_TXN)
            .join(TXN)
            .on(TXN.ID.eq(INVESTMENT_TXN.TXN_ID))
            .where(TXN.IS_VOID.eq(0L))
            .and(TXN.IMPORT_RUN_ID.eq(c.runId))
            .and(INVESTMENT_TXN.SECURITY_ID.isNotNull())
            .and(INVESTMENT_TXN.QUANTITY_E8.isNotNull())
            .fetch()) {
      String activity = r.get(INVESTMENT_TXN.ACTIVITY);
      BigInteger q = BigInteger.valueOf(r.get(INVESTMENT_TXN.QUANTITY_E8));
      int sign =
          Holdings.ADDS.contains(activity) ? 1 : Holdings.REMOVES.contains(activity) ? -1 : 0;
      if (sign == 0) {
        continue;
      }
      net.merge(
          new Key(r.get(TXN.ACCOUNT_ID), r.get(INVESTMENT_TXN.SECURITY_ID)),
          sign > 0 ? q : q.negate(),
          BigInteger::add);
    }
    Map<Key, Long> out = new HashMap<>();
    net.forEach((k, v) -> out.put(k, v.longValueExact()));
    return out;
  }

  /**
   * Each investment account's value, as staging's {@code v_account_value} defines it (verified
   * against Money): its own cash, plus its positive holdings at each security's latest price, plus
   * the cash of every non-investment account linked to it in either direction. Unknown (null) when
   * a holding has no price. Quantity times price is exact, rounded half-up once per holding.
   */
  void checkAccountValues() {
    Map<Long, Long> balances =
        c.db
            .select(V_ACCOUNT_BALANCE.ACCOUNT_ID, V_ACCOUNT_BALANCE.BALANCE_CENTS)
            .from(V_ACCOUNT_BALANCE)
            .fetchMap(V_ACCOUNT_BALANCE.ACCOUNT_ID, V_ACCOUNT_BALANCE.BALANCE_CENTS);
    int minorUnits =
        Math.toIntExact(
            c.db
                .select(CURRENCY.MINOR_UNITS)
                .from(CURRENCY)
                .where(CURRENCY.CODE.eq(c.baseCurrency))
                .fetchSingle()
                .value1());
    // The latest price of each security, whatever its date, as staging takes it.
    Map<Long, Long> latest = new HashMap<>();
    Map<Long, String> latestOn = new HashMap<>();
    for (Record r :
        c.db
            .select(SECURITY_PRICE.SECURITY_ID, SECURITY_PRICE.AS_OF, SECURITY_PRICE.PRICE_E10)
            .from(SECURITY_PRICE)
            .fetch()) {
      long sec = r.get(SECURITY_PRICE.SECURITY_ID);
      String on = r.get(SECURITY_PRICE.AS_OF);
      if (!latestOn.containsKey(sec) || on.compareTo(latestOn.get(sec)) > 0) {
        latestOn.put(sec, on);
        latest.put(sec, r.get(SECURITY_PRICE.PRICE_E10));
      }
    }
    Map<Long, List<Long>> holdingValues = new HashMap<>();
    appHoldings()
        .forEach(
            (k, q) -> {
              if (q <= 0) {
                return;
              }
              Long price = latest.get(k.securityId());
              Long value =
                  price == null
                      ? null
                      : Holdings.marketValue(
                          BigInteger.valueOf(q),
                          BigInteger.ONE,
                          new BigInteger[] {BigInteger.valueOf(price), BigInteger.ONE},
                          minorUnits);
              holdingValues.computeIfAbsent(k.accountId(), x -> new ArrayList<>()).add(value);
            });
    Map<Long, Long> related = new HashMap<>();
    Map<Long, String> kinds = new HashMap<>();
    for (Record r :
        c.db.select(ACCOUNT.ID, ACCOUNT.KIND, ACCOUNT.RELATED_ACCOUNT_ID).from(ACCOUNT).fetch()) {
      kinds.put(r.get(ACCOUNT.ID), r.get(ACCOUNT.KIND));
      if (r.get(ACCOUNT.RELATED_ACCOUNT_ID) != null) {
        related.put(r.get(ACCOUNT.ID), r.get(ACCOUNT.RELATED_ACCOUNT_ID));
      }
    }
    long wrong = 0;
    Long first = null;
    for (StagedInvestments.AccountValue v : inv.values()) {
      long account = accounts.get(v.accountId());
      BigInteger total = BigInteger.valueOf(balances.getOrDefault(account, 0L));
      boolean unpriced = false;
      for (Long hv : holdingValues.getOrDefault(account, List.of())) {
        if (hv == null) {
          unpriced = true;
        } else {
          total = total.add(BigInteger.valueOf(hv));
        }
      }
      for (Map.Entry<Long, String> e : kinds.entrySet()) {
        long other = e.getKey();
        boolean linked =
            Objects.equals(related.get(account), other)
                || Objects.equals(related.get(other), account);
        if (linked && !"investment".equals(e.getValue())) {
          total = total.add(BigInteger.valueOf(balances.getOrDefault(other, 0L)));
        }
      }
      Long app = unpriced ? null : total.longValueExact();
      if (!Objects.equals(app, v.valueCents())) {
        wrong++;
        first = first == null ? v.accountId() : first;
      }
    }
    if (wrong > 0) {
      throw c.checkFailed("v_account_value", wrong, first, Reason.ACCOUNT_VALUE_MISMATCH);
    }
  }
}
