package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.TxnStore.put;
import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT;
import static io.github.seud0nym.moneyredux.server.db.Tables.CURRENCY;
import static io.github.seud0nym.moneyredux.server.db.Tables.DELETED_ROW;
import static io.github.seud0nym.moneyredux.server.db.Tables.INVESTMENT_TXN;
import static io.github.seud0nym.moneyredux.server.db.Tables.SECURITY;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN_SPLIT;

import io.github.seud0nym.moneyredux.server.InvestmentValues.Key;
import io.github.seud0nym.moneyredux.server.book.Uid;
import io.github.seud0nym.moneyredux.server.db.tables.records.InvestmentTxnRecord;
import io.github.seud0nym.moneyredux.server.db.tables.records.TxnRecord;
import io.github.seud0nym.moneyredux.server.db.tables.records.TxnSplitRecord;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.TableField;
import org.jooq.impl.DSL;

/**
 * Reads and writes one investment transaction with its cash and its tax lots, inside the caller's
 * database transaction, as {@link TxnStore} does an ordinary one: a refused request writes nothing,
 * and versions, a retried create and reconciled transactions work in the same way. The rules are
 * decision D24 in docs/schema-design.md.
 *
 * <p>The activity is a transaction of the investment account. Its cash is a transaction of its own
 * in another account, with a single line that points at the activity, or a line of the activity
 * itself when it stays in the investment account (D3). The cash cannot be edited by itself, so it
 * follows the activity: its amount and void flag always, its date and memo while they are the
 * activity's. Its cleared state is its own.
 *
 * <p>Short sales and transfers of shares can be read here but not written ({@link
 * InvestmentActivity}).
 */
final class InvestmentTxnStore {

  private static final int PRICE_SCALE = 18;

  private final DSLContext dsl;
  private final TxnStore txns;
  private final LotStore lots;

  private boolean wroteNothing;

  InvestmentTxnStore(DSLContext dsl) {
    this.dsl = dsl;
    this.txns = new TxnStore(dsl);
    this.lots = new LotStore(dsl);
  }

  private record Acct(long id, String currency, int minorUnits, Long relatedId) {}

  private record Sec(long id, String currency) {}

  /**
   * A request checked against the book.
   *
   * @param quantityE8 null, as the other figures are, where the activity has none
   */
  private record Checked(
      InvestmentActivity activity,
      Long securityId,
      Long quantityE8,
      Long priceE10,
      Long commissionCents,
      Long accruedInterestCents,
      long totalCents) {}

  /** The line that holds an activity's cash, and its transaction: the activity's own or another. */
  private record Cash(TxnSplitRecord line, TxnRecord txn) {}

  // ---- reads -----------------------------------------------------------------------------------

  InvestmentTxnDetail get(String uid) {
    return detail(investment(uid).getId());
  }

  private InvestmentTxnDetail detail(long id) {
    Record r =
        dsl.select(
                TXN.UID,
                ACCOUNT.UID,
                TXN.POSTED_ON,
                INVESTMENT_TXN.ACTIVITY,
                SECURITY.UID,
                SECURITY.NAME,
                SECURITY.SYMBOL,
                INVESTMENT_TXN.QUANTITY_E8,
                INVESTMENT_TXN.PRICE_E10,
                SECURITY.CURRENCY_CODE,
                INVESTMENT_TXN.COMMISSION_CENTS,
                INVESTMENT_TXN.ACCRUED_INTEREST_CENTS,
                INVESTMENT_TXN.TOTAL_CENTS,
                ACCOUNT.CURRENCY_CODE,
                TXN.MEMO,
                TXN.CLEARED_STATE,
                TXN.IS_VOID,
                TXN.MNY_ID,
                TXN.REVISION)
            .from(TXN)
            .join(INVESTMENT_TXN)
            .on(INVESTMENT_TXN.TXN_ID.eq(TXN.ID))
            .join(ACCOUNT)
            .on(ACCOUNT.ID.eq(TXN.ACCOUNT_ID))
            .leftJoin(SECURITY)
            .on(SECURITY.ID.eq(INVESTMENT_TXN.SECURITY_ID))
            .where(TXN.ID.eq(id))
            .fetchSingle();
    String activity = r.get(INVESTMENT_TXN.ACTIVITY);
    return new InvestmentTxnDetail(
        r.get(TXN.UID),
        r.get(ACCOUNT.UID),
        r.get(TXN.POSTED_ON),
        activity,
        r.get(SECURITY.UID),
        r.get(SECURITY.NAME),
        r.get(SECURITY.SYMBOL),
        r.get(INVESTMENT_TXN.QUANTITY_E8),
        InvestmentTxnsHandler.amount(activity, r.get(INVESTMENT_TXN.PRICE_E10)),
        r.get(SECURITY.CURRENCY_CODE),
        r.get(INVESTMENT_TXN.COMMISSION_CENTS),
        r.get(INVESTMENT_TXN.ACCRUED_INTEREST_CENTS),
        InvestmentTxnsHandler.amount(activity, r.get(INVESTMENT_TXN.TOTAL_CENTS)),
        r.get(ACCOUNT.CURRENCY_CODE),
        RegisterHandler.cashLegsOf(dsl, List.of(id)).get(id),
        r.get(TXN.MEMO),
        r.get(TXN.CLEARED_STATE),
        r.get(TXN.IS_VOID) == 1,
        r.get(TXN.MNY_ID) != null,
        r.get(TXN.REVISION));
  }

  // ---- writes ----------------------------------------------------------------------------------

  /** Creates an investment transaction in the account, with its cash and lots. */
  InvestmentTxnDetail create(String accountUid, InvestmentTxnInput in) {
    // As TxnStore.create: the second of two copies of a request waits here, then finds the first's.
    txns.lockForWrite();
    Acct account = account(ACCOUNT.UID, accountUid);
    if (account == null) {
      throw TxnStore.notFound();
    }
    if (!dsl.fetchExists(
        ACCOUNT,
        ACCOUNT
            .ID
            .eq(account.id())
            .and(ACCOUNT.KIND.eq(TxnStore.INVESTMENT))
            .and(ACCOUNT.IS_VALUE_ONLY.eq(0L)))) {
      throw TxnStore.conflict(ErrorCode.NOT_INVESTMENT_ACCOUNT);
    }
    Checked c = check(in, account, null);
    Long cashAccount = cashAccount(in, c.activity(), account);
    if (c.activity().movesCash() && cashAccount == null) {
      cashAccount = defaultCashAccount(account);
    }
    String state = in.clearedState() == null ? TxnStore.UNCLEARED : in.clearedState();
    if (in.uid() != null) {
      TxnRecord existing = dsl.fetchOne(TXN, TXN.UID.eq(in.uid()));
      if (existing != null) {
        if (!same(existing, account, in, c, cashAccount, state)) {
          throw TxnStore.conflict(ErrorCode.UID_IN_USE);
        }
        wroteNothing = true;
        return detail(existing.getId());
      }
      if (dsl.fetchExists(
          DELETED_ROW,
          DELETED_ROW.TABLE_NAME.eq(TXN.getName()).and(DELETED_ROW.ROW_KEY.eq(in.uid())))) {
        throw TxnStore.conflict(ErrorCode.UID_IN_USE);
      }
    }
    LotStore.Move move = move(0, false, in, c);
    LotStore.Holding holding =
        move == null ? null : lots.read(new Key(account.id(), c.securityId()));
    if (holding != null) {
      LotStore.requireEnough(holding, null, move);
    }

    TxnRecord t = dsl.newRecord(TXN);
    t.setUid(in.uid() != null ? in.uid() : Uid.next());
    t.setAccountId(account.id());
    t.setKind(TxnStore.INVESTMENT);
    header(t, in, state, ownAmount(c, account, cashAccount));
    t.insert();
    InvestmentTxnRecord d = dsl.newRecord(INVESTMENT_TXN);
    d.setTxnId(t.getId());
    figures(d, c);
    d.insert();
    if (cashAccount != null) {
      addCash(t, c, cashAccount);
    }
    if (holding != null) {
      lots.rebuild(holding, Set.of(), false);
    }
    return detail(t.getId());
  }

  /**
   * Whether the transaction is what this create would write and nothing has changed it since, so
   * that the request is a retry (see {@link TxnStore#create}).
   */
  private boolean same(
      TxnRecord t, Acct account, InvestmentTxnInput in, Checked c, Long cashAccount, String state) {
    if (t.getRevision() != 0
        || t.getAccountId() != account.id()
        || !TxnStore.INVESTMENT.equals(t.getKind())
        || !t.getPostedOn().equals(in.postedOn())
        || !Objects.equals(t.getMemo(), in.memo())
        || !t.getClearedState().equals(state)
        || t.getIsVoid() != TxnStore.flag(in.voided())) {
      return false;
    }
    InvestmentTxnRecord d = detailRow(t);
    Cash cash = cashOf(t);
    return c.activity().code().equals(d.getActivity())
        && Objects.equals(c.securityId(), d.getSecurityId())
        && Objects.equals(c.quantityE8(), d.getQuantityE8())
        && Objects.equals(c.priceE10(), d.getPriceE10())
        && Objects.equals(c.commissionCents(), d.getCommissionCents())
        && c.totalCents() == d.getTotalCents()
        && Objects.equals(cashAccount, cash == null ? null : cash.txn().getAccountId());
  }

  /**
   * Replaces the transaction's fields, if it is still at the version given, and brings its cash and
   * lots in step.
   *
   * @param confirmed as for {@link TxnStore#update}
   */
  InvestmentTxnDetail update(String uid, long version, InvestmentTxnInput in, Long confirmed) {
    txns.lockForWrite();
    TxnRecord t = investment(uid);
    TxnStore.requireVersion(t, version);
    InvestmentTxnRecord d = detailRow(t);
    InvestmentActivity was = requireEntered(d);
    boolean reconciled = TxnStore.isReconciled(t);
    if (TxnStore.RECONCILED.equals(in.clearedState()) && !reconciled) {
      throw RequestBody.badRequest("clearedState");
    }
    boolean keepsState =
        reconciled && (in.clearedState() == null || TxnStore.RECONCILED.equals(in.clearedState()));
    InvestmentTxnDetail before = detail(t.getId());
    Acct account = account(ACCOUNT.ID, t.getAccountId());
    Checked c = check(in, account, d);
    Cash cash = cashOf(t);
    Long cashAccount = cashAccount(in, c.activity(), account);
    if (c.activity().movesCash() && cashAccount == null) {
      if (cash != null) {
        cashAccount = cash.txn().getAccountId();
      } else if (!was.movesCash()) {
        cashAccount = defaultCashAccount(account);
      }
      // Else its cash is not in the book (one from Money, or whose cash a re-import took), and
      // stays so until the request names an account.
    }

    // What moves units, and in which holding, before and after.
    boolean fromMoney = t.getMnyId() != null;
    LotStore.Move moved = move(t, d);
    LotStore.Move moves = move(t.getId(), fromMoney, in, c);
    boolean sameHolding = Objects.equals(d.getSecurityId(), c.securityId());
    LotStore.Holding from = null;
    LotStore.Holding to = null;
    if (!sameHolding || !Objects.equals(moved, moves)) {
      // One that is void moves nothing, but a lot from Money can still name it.
      from =
          moved == null && !lots.names(t.getId())
              ? null
              : lots.read(new Key(account.id(), d.getSecurityId()));
      to =
          moves == null
              ? null
              : from != null && sameHolding
                  ? from
                  : lots.read(new Key(account.id(), c.securityId()));
      if (from != null && from != to) {
        LotStore.requireEnough(from, t.getId(), null);
      }
      if (to != null) {
        LotStore.requireEnough(to, t.getId(), moves);
      }
    }

    long amount = ownAmount(c, account, cashAccount);
    boolean voidChanged = t.getIsVoid() != TxnStore.flag(in.voided());
    boolean cashApart = cash != null && !cash.txn().getId().equals(t.getId());
    boolean cashStays =
        cash != null && cashAccount != null && cash.txn().getAccountId().equals(cashAccount);
    List<TxnRecord> changed = new ArrayList<>();
    if (reconciled && (!keepsState || voidChanged || t.getAmountCents() != amount)) {
      changed.add(t);
    }
    if (cashApart
        && TxnStore.isReconciled(cash.txn())
        && (!cashStays
            || voidChanged
            || cash.txn().getAmountCents() != c.activity().signed(c.totalCents()))) {
      changed.add(cash.txn());
    }
    txns.changeReconciled(changed, confirmed);
    if (!changed.isEmpty()) {
      // Their statements have just changed their state.
      t.refresh();
      if (cashApart) {
        cash.txn().refresh();
      }
    }

    String oldDate = t.getPostedOn();
    String oldMemo = t.getMemo();
    String state =
        keepsState
            ? t.getClearedState()
            : in.clearedState() == null ? TxnStore.UNCLEARED : in.clearedState();
    header(t, in, state, amount);
    boolean headerChanged = t.touched();
    if (headerChanged) {
      t.update();
    }
    boolean newTotal = d.getTotalCents() != c.totalCents();
    figures(d, c);
    if (d.touched()) {
      d.update();
    }
    if (cashStays) {
      follow(t, c, cash, cashApart, oldDate, oldMemo);
    } else {
      if (cash != null) {
        if (cashApart) {
          cash.txn().delete();
        } else {
          cash.line().delete();
        }
        if (!headerChanged) {
          // What went leaves no row to carry the edit, so the header does (as in TxnStore.update).
          dsl.update(TXN).set(TXN.ACCOUNT_ID, TXN.ACCOUNT_ID).where(TXN.ID.eq(t.getId())).execute();
        }
      }
      if (cashAccount != null) {
        addCash(t, c, cashAccount);
      }
    }
    if (from != null) {
      lots.rebuild(from, Set.of(), fromMoney);
    }
    if (to != null && to != from) {
      lots.rebuild(to, Set.of(), fromMoney);
    }
    if (newTotal && moves != null && moves.adds()) {
      lots.shareCost(t.getId(), c.totalCents(), c.quantityE8());
    }
    InvestmentTxnDetail after = detail(t.getId());
    if (after.equals(before)) {
      wroteNothing = true;
      return after;
    }
    Cash now = cashOf(t);
    dsl.update(TXN)
        .set(TXN.REVISION, TXN.REVISION.plus(1L))
        .where(TXN.ID.in(t.getId(), now == null ? t.getId() : now.txn().getId()))
        .execute();
    return detail(t.getId());
  }

  /** Deletes the transaction and its cash, if it is still at the version given. */
  void delete(String uid, long version, Long confirmed) {
    txns.lockForWrite();
    TxnRecord t = investment(uid);
    TxnStore.requireVersion(t, version);
    InvestmentTxnRecord d = detailRow(t);
    requireEntered(d);
    Cash cash = cashOf(t);
    LotStore.Move moved = move(t, d);
    // One that is void moves nothing, but a lot from Money can still name it.
    LotStore.Holding holding =
        moved != null || lots.names(t.getId())
            ? lots.read(new Key(t.getAccountId(), d.getSecurityId()))
            : null;
    if (holding != null) {
      LotStore.requireEnough(holding, t.getId(), null);
    }
    List<TxnRecord> all = new ArrayList<>(List.of(t));
    if (cash != null && !cash.txn().getId().equals(t.getId())) {
      all.add(cash.txn());
    }
    txns.changeReconciled(all.stream().filter(TxnStore::isReconciled).toList(), confirmed);
    if (holding != null) {
      lots.rebuild(holding, Set.of(t.getId()), t.getMnyId() != null);
    }
    // One statement: the key from the cash to the activity is checked at its end.
    dsl.deleteFrom(TXN).where(TXN.ID.in(all.stream().map(TxnRecord::getId).toList())).execute();
  }

  /** As {@link TxnStore#wroteNothing}. */
  boolean wroteNothing() {
    return wroteNothing;
  }

  /** As {@link TxnStore#madeUnfinished}. */
  Set<String> madeUnfinished() {
    return txns.madeUnfinished();
  }

  // ---- checks ----------------------------------------------------------------------------------

  /**
   * Checks the request's figures and security.
   *
   * @param stored the figures there are, or null for a new transaction. When the request leaves
   *     them as they are they are not checked: Money rounds its prices, and the memo of an imported
   *     transaction can change all the same
   */
  private Checked check(InvestmentTxnInput in, Acct account, InvestmentTxnRecord stored) {
    AccountStore.requireEntryCurrency(in.currencyCode(), account.currency(), "currencyCode");
    InvestmentActivity a = InvestmentActivity.of(in.activity());
    if (in.securityUid() == null && a.needsSecurity()) {
      throw RequestBody.badRequest("securityUid");
    }
    Sec security = null;
    if (in.securityUid() != null) {
      security =
          dsl.select(SECURITY.ID, SECURITY.CURRENCY_CODE)
              .from(SECURITY)
              .where(SECURITY.UID.eq(in.securityUid()))
              .fetchOne(r -> new Sec(r.value1(), r.value2()));
      if (security == null) {
        throw TxnStore.unknown("securityUid");
      }
    }
    boolean priced = in.priceE10() != null && (a.mayHavePrice() || in.priceE10() != 0);
    if (priced && in.priceCurrencyCode() == null
        || in.priceE10() == null && in.priceCurrencyCode() != null) {
      throw RequestBody.badRequest("priceCurrencyCode");
    }
    if (security != null
        && in.priceCurrencyCode() != null
        && !security.currency().equals(in.priceCurrencyCode())) {
      throw new ApiException(
          409,
          ErrorCode.SECURITY_CURRENCY_CHANGED,
          Map.of("field", "priceCurrencyCode", "currency", security.currency()));
    }
    // Kept whatever the activity becomes, as the request cannot give it.
    Long accrued = stored == null ? null : stored.getAccruedInterestCents();
    if (stored != null
        && a.code().equals(stored.getActivity())
        && alike(in.quantityE8(), stored.getQuantityE8())
        && alike(in.priceE10(), stored.getPriceE10())
        && alike(in.commissionCents(), stored.getCommissionCents())
        && alike(in.totalCents(), stored.getTotalCents())) {
      return new Checked(
          a,
          security == null ? null : security.id(),
          stored.getQuantityE8(),
          stored.getPriceE10(),
          stored.getCommissionCents(),
          accrued,
          stored.getTotalCents());
    }
    Long quantity = figure("quantityE8", in.quantityE8(), a.hasQuantity(), a.hasQuantity());
    if (quantity != null && quantity == 0) {
      throw RequestBody.badRequest("quantityE8");
    }
    Long price = figure("priceE10", in.priceE10(), a.mayHavePrice(), a.needsPrice());
    Long commission = figure("commissionCents", in.commissionCents(), a.mayHaveCommission(), false);
    Long total = figure("totalCents", in.totalCents(), a.hasTotal(), a.hasTotal());
    // A price in another currency than the total says nothing about it: no rate is recorded.
    if (price != null && security.currency().equals(account.currency())) {
      BigInteger extra = BigInteger.valueOf(commission == null ? 0 : commission);
      BigInteger gross = BigInteger.valueOf(total);
      gross = a == InvestmentActivity.SELL ? gross.add(extra) : gross.subtract(extra);
      if (accrued != null && (a == InvestmentActivity.BUY || a == InvestmentActivity.SELL)) {
        gross = gross.subtract(BigInteger.valueOf(accrued).abs());
      }
      if (!agree(quantity, price, gross, account.minorUnits())) {
        throw new ApiException(400, ErrorCode.INVESTMENT_TOTAL_MISMATCH, Map.of());
      }
    }
    return new Checked(
        a,
        security == null ? null : security.id(),
        quantity,
        price,
        commission,
        accrued,
        total == null ? 0 : total);
  }

  /** A figure as it is stored: null where the activity has none, for which 0 may be sent too. */
  private static Long figure(String field, Long given, boolean allowed, boolean needed) {
    if (needed && given == null || !allowed && given != null && given != 0) {
      throw RequestBody.badRequest(field);
    }
    return allowed ? given : null;
  }

  private static boolean alike(Long a, Long b) {
    return (a == null ? 0 : a) == (b == null ? 0 : b);
  }

  /**
   * Whether quantity x price is the gross amount: any one of the three is what the other two give,
   * rounded half-up to its own scale. So a price worked out from a quantity and an amount passes,
   * though the amount worked out from it again might not.
   *
   * @param minorUnits decimal places of the currency
   */
  static boolean agree(long quantityE8, long priceE10, BigInteger grossCents, int minorUnits) {
    if (grossCents.signum() < 0) {
      return false;
    }
    BigInteger quantity = BigInteger.valueOf(quantityE8);
    BigInteger price = BigInteger.valueOf(priceE10);
    BigInteger units = BigInteger.TEN.pow(minorUnits);
    BigInteger scaled = grossCents.multiply(BigInteger.TEN.pow(PRICE_SCALE));
    Long gross =
        Holdings.divideOrNull(
            quantity.multiply(price).multiply(units), BigInteger.TEN.pow(PRICE_SCALE));
    return gross != null && BigInteger.valueOf(gross).equals(grossCents)
        || Objects.equals(Holdings.divideOrNull(scaled, quantity.multiply(units)), priceE10)
        || priceE10 != 0
            && Objects.equals(Holdings.divideOrNull(scaled, price.multiply(units)), quantityE8);
  }

  /** The id of the account the request names for the cash, or null when it names none. */
  private Long cashAccount(InvestmentTxnInput in, InvestmentActivity activity, Acct account) {
    if (in.cashAccountUid() == null) {
      return null;
    }
    if (!activity.movesCash()) {
      throw RequestBody.badRequest("cashAccountUid");
    }
    Acct named = account(ACCOUNT.UID, in.cashAccountUid());
    if (named == null) {
      throw TxnStore.unknown("cashAccountUid");
    }
    return inCurrencyOf(account, named);
  }

  /**
   * The open account linked to the investment account for its cash, whichever of the two names the
   * other ({@link Holdings#linkedCash}), else the investment account itself. Of several, the one
   * the investment account names, else the first in list order.
   */
  private Long defaultCashAccount(Acct account) {
    Long linked =
        dsl.select(ACCOUNT.ID)
            .from(ACCOUNT)
            .where(ACCOUNT.KIND.ne(TxnStore.INVESTMENT))
            .and(ACCOUNT.CLOSED_ON.isNull())
            .and(ACCOUNT.IS_VALUE_ONLY.eq(0L))
            .and(ACCOUNT.ID.eq(account.relatedId()).or(ACCOUNT.RELATED_ACCOUNT_ID.eq(account.id())))
            .orderBy(
                DSL.when(ACCOUNT.ID.eq(account.relatedId()), 0).otherwise(1),
                ACCOUNT.SORT_ORDER,
                ACCOUNT.NAME,
                ACCOUNT.ID)
            .limit(1)
            .fetchOne(ACCOUNT.ID);
    return linked == null ? account.id() : inCurrencyOf(account, account(ACCOUNT.ID, linked));
  }

  private static long inCurrencyOf(Acct account, Acct cash) {
    if (!cash.currency().equals(account.currency())) {
      throw new ApiException(
          400, ErrorCode.INVESTMENT_CASH_CURRENCY, Map.of("field", "cashAccountUid"));
    }
    return cash.id();
  }

  private static InvestmentActivity requireEntered(InvestmentTxnRecord d) {
    InvestmentActivity a = InvestmentActivity.of(d.getActivity());
    if (a == null) {
      throw TxnStore.conflict(ErrorCode.INVESTMENT_TXN);
    }
    return a;
  }

  // ---- rows ------------------------------------------------------------------------------------

  private static LotStore.Move move(
      long txnId, boolean fromMoney, InvestmentTxnInput in, Checked c) {
    return LotStore.Move.of(
        txnId, fromMoney, in.postedOn(), in.voided(), c.activity().code(), c.quantityE8());
  }

  private static LotStore.Move move(TxnRecord t, InvestmentTxnRecord d) {
    return LotStore.Move.of(
        t.getId(),
        t.getMnyId() != null,
        t.getPostedOn(),
        t.getIsVoid() == 1,
        d.getActivity(),
        d.getQuantityE8());
  }

  /** What the activity's own row moves in its account: its cash, when that stays there. */
  private static long ownAmount(Checked c, Acct account, Long cashAccount) {
    return cashAccount != null && cashAccount == account.id()
        ? c.activity().signed(c.totalCents())
        : 0;
  }

  private static void header(TxnRecord t, InvestmentTxnInput in, String state, long amount) {
    put(t, TXN.POSTED_ON, in.postedOn());
    put(t, TXN.MEMO, in.memo());
    put(t, TXN.AMOUNT_CENTS, amount);
    put(t, TXN.CLEARED_STATE, state);
    put(t, TXN.IS_VOID, TxnStore.flag(in.voided()));
    if (TxnStore.UNCLEARED.equals(state)) {
      // Uncleared means off any statement (the table's CHECK requires it).
      put(t, TXN.STATEMENT_ID, null);
    }
  }

  private static void figures(InvestmentTxnRecord d, Checked c) {
    if (!c.activity().code().equals(d.getActivity())) {
      put(d, INVESTMENT_TXN.ACTIVITY, c.activity().code());
      // It was the category of another kind of income.
      put(d, INVESTMENT_TXN.CATEGORY_ID, null);
    }
    put(d, INVESTMENT_TXN.SECURITY_ID, c.securityId());
    put(d, INVESTMENT_TXN.QUANTITY_E8, c.quantityE8());
    put(d, INVESTMENT_TXN.PRICE_E10, c.priceE10());
    put(d, INVESTMENT_TXN.COMMISSION_CENTS, c.commissionCents());
    put(d, INVESTMENT_TXN.ACCRUED_INTEREST_CENTS, c.accruedInterestCents());
    put(d, INVESTMENT_TXN.TOTAL_CENTS, c.totalCents());
  }

  /** Writes the cash of an activity that has none: its own line, or a transaction elsewhere. */
  private void addCash(TxnRecord t, Checked c, long accountId) {
    long amount = c.activity().signed(c.totalCents());
    long holder = t.getId();
    if (accountId != t.getAccountId()) {
      TxnRecord cash = dsl.newRecord(TXN);
      cash.setUid(Uid.next());
      cash.setAccountId(accountId);
      cash.setPostedOn(t.getPostedOn());
      cash.setKind(TxnStore.STANDARD);
      cash.setMemo(t.getMemo());
      cash.setAmountCents(amount);
      cash.setClearedState(TxnStore.UNCLEARED);
      cash.setIsVoid(t.getIsVoid());
      cash.insert();
      holder = cash.getId();
    }
    TxnSplitRecord line = dsl.newRecord(TXN_SPLIT);
    line.setUid(Uid.next());
    line.setTxnId(holder);
    line.setLineNo(0L);
    line.setAmountCents(amount);
    line.setInvestmentTxnId(t.getId());
    line.insert();
  }

  /** Brings the cash in step with the activity, in the account it is in. */
  private static void follow(
      TxnRecord t, Checked c, Cash cash, boolean apart, String oldDate, String oldMemo) {
    long amount = c.activity().signed(c.totalCents());
    put(cash.line(), TXN_SPLIT.AMOUNT_CENTS, amount);
    if (cash.line().touched()) {
      cash.line().update();
    }
    if (!apart) {
      return;
    }
    TxnRecord ct = cash.txn();
    put(ct, TXN.AMOUNT_CENTS, amount);
    put(ct, TXN.IS_VOID, t.getIsVoid());
    if (ct.getPostedOn().equals(oldDate)) {
      put(ct, TXN.POSTED_ON, t.getPostedOn());
    }
    if (Objects.equals(ct.getMemo(), oldMemo)) {
      put(ct, TXN.MEMO, t.getMemo());
    }
    if (ct.touched()) {
      ct.update();
    }
  }

  private Cash cashOf(TxnRecord t) {
    TxnSplitRecord line = dsl.fetchOne(TXN_SPLIT, TXN_SPLIT.INVESTMENT_TXN_ID.eq(t.getId()));
    return line == null ? null : new Cash(line, dsl.fetchSingle(TXN, TXN.ID.eq(line.getTxnId())));
  }

  private TxnRecord investment(String uid) {
    TxnRecord t = dsl.fetchOne(TXN, TXN.UID.eq(uid).and(TXN.KIND.eq(TxnStore.INVESTMENT)));
    if (t == null) {
      throw TxnStore.notFound();
    }
    return t;
  }

  private InvestmentTxnRecord detailRow(TxnRecord t) {
    return dsl.fetchSingle(INVESTMENT_TXN, INVESTMENT_TXN.TXN_ID.eq(t.getId()));
  }

  private <T> Acct account(TableField<?, T> field, T value) {
    return dsl.select(
            ACCOUNT.ID, ACCOUNT.CURRENCY_CODE, CURRENCY.MINOR_UNITS, ACCOUNT.RELATED_ACCOUNT_ID)
        .from(ACCOUNT)
        .join(CURRENCY)
        .on(CURRENCY.CODE.eq(ACCOUNT.CURRENCY_CODE))
        .where(field.eq(value))
        .fetchOne(r -> new Acct(r.value1(), r.value2(), Math.toIntExact(r.value3()), r.value4()));
  }
}
