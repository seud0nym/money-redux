package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT;
import static io.github.seud0nym.moneyredux.server.db.Tables.CATEGORY;
import static io.github.seud0nym.moneyredux.server.db.Tables.DELETED_ROW;
import static io.github.seud0nym.moneyredux.server.db.Tables.PAYEE;
import static io.github.seud0nym.moneyredux.server.db.Tables.STATEMENT;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN_SPLIT;

import io.github.seud0nym.moneyredux.server.book.Uid;
import io.github.seud0nym.moneyredux.server.db.tables.Account;
import io.github.seud0nym.moneyredux.server.db.tables.Category;
import io.github.seud0nym.moneyredux.server.db.tables.Txn;
import io.github.seud0nym.moneyredux.server.db.tables.TxnSplit;
import io.github.seud0nym.moneyredux.server.db.tables.records.TxnRecord;
import io.github.seud0nym.moneyredux.server.db.tables.records.TxnSplitRecord;
import java.math.BigInteger;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.Record;
import org.jooq.Record1;
import org.jooq.Record2;
import org.jooq.Record4;
import org.jooq.Select;
import org.jooq.UpdatableRecord;
import org.jooq.impl.DSL;

/**
 * Reads and writes one transaction with its lines, inside the caller's database transaction: every
 * method either completes or throws, and the caller rolls back on a throw, so a failed request
 * writes nothing.
 *
 * <p>Transfers follow schema design D1: each side is a transaction in its own account, and the two
 * linking lines point at each other through {@code txn_split.transfer_split_id}. A transfer line
 * made here gets its other side made here: a one-line transaction in the other account. After that,
 * the other side's line follows this line's amount, and its transaction's amount stays the sum of
 * its lines. A one-line other side also follows this side's void flag, and its date while the two
 * dates are the same; it keeps its own cleared state, payee and memo. Removing a transfer removes
 * its one-line other side. An other side that is one line of a split transaction is never removed,
 * voided or unpaired from here: that is refused ({@link ErrorCode#TRANSFER_IN_SPLIT}), and the user
 * edits the split transaction instead. Nor may the one-line side of such a transfer become a split
 * transaction: with both sides split, neither could be removed from either side.
 *
 * <p>The transaction and each line have classification values of their own ({@link
 * ClassificationStore}). A request that does not give them keeps the ones there are. They are not
 * copied to a transfer's other side.
 *
 * <p>Investment activities and their cash legs are refused ({@link ErrorCode#INVESTMENT_TXN}): both
 * are written together, by {@link InvestmentTxnStore}.
 *
 * <p>A {@code reconciled} transaction is what a statement or Money said (D22). A write that would
 * change its amount or whether it is void, delete it, move it to another account or take it out of
 * that state is refused ({@link ErrorCode#TXN_RECONCILED}) until the request confirms it, whether
 * it is the transaction named or the other side of one of its transfers. Then the finished
 * statements those transactions are on become unfinished in the same write ({@link
 * StatementStore#makeUnfinished}). Every other field changes freely. Only finishing a statement
 * makes a transaction {@code reconciled}.
 *
 * <p>Concurrency is optimistic. A transaction's version is its {@code revision}, which the {@code
 * txn_updated} trigger moves on every update of the row's data. An update or delete names the
 * version its editor read, and a different one is refused ({@link ErrorCode#STALE}) before anything
 * is written. An update that changes the transaction in any way, its lines included, moves on the
 * version of the transaction and of the other side of each of its transfers, so an editor of either
 * side holding the old version is refused. Moving the version alone leaves {@code updated_at_ms} as
 * it was: that says only that the row's own data changed, which a re-import reads as an edit made
 * in the app. An update that changes nothing moves nothing.
 */
public final class TxnStore {

  static final String STANDARD = "standard";
  static final String INVESTMENT = "investment";

  static final String UNCLEARED = "uncleared";
  static final String CLEARED = "cleared";
  static final String RECONCILED = "reconciled";

  private final DSLContext dsl;
  private final ClassificationStore classifications;
  private final Map<String, Acct> accountsByUid = new HashMap<>();
  private final Set<String> madeUnfinished = new LinkedHashSet<>();
  private boolean wroteNothing;

  TxnStore(DSLContext dsl) {
    this.dsl = dsl;
    this.classifications = new ClassificationStore(dsl);
  }

  /** An account as a move needs it. */
  private record MoveAcct(long id, String currency, boolean closed, boolean takesMoves) {}

  /** An account as a transfer needs it. */
  private record Acct(long id, String currency) {}

  /**
   * A request line checked against the book.
   *
   * @param kept the existing line it keeps, or null for a new line
   * @param transferTo the other side's account, or null when the line is not a transfer
   * @param transferAmount the other side's amount, when it is
   * @param classified the value it gives each classification, or null when it does not say
   */
  private record Line(
      int index,
      TxnSplitRecord kept,
      long amount,
      Long categoryId,
      String memo,
      Acct transferTo,
      long transferAmount,
      Map<Long, Long> classified) {

    boolean isTransfer() {
      return transferTo != null;
    }
  }

  /** The other side of an existing transfer line that stays paired with it. */
  private record OtherSide(TxnSplitRecord split, TxnRecord txn, boolean oneLine) {}

  // ---- reads -----------------------------------------------------------------------------------

  TxnDetail get(String uid) {
    return detail(txn(uid).getId());
  }

  private TxnDetail detail(long id) {
    Record t =
        dsl.select(
                TXN.UID,
                ACCOUNT.UID,
                TXN.POSTED_ON,
                TXN.KIND,
                TXN.NUMBER,
                PAYEE.UID,
                PAYEE.NAME,
                TXN.MEMO,
                TXN.AMOUNT_CENTS,
                TXN.CLEARED_STATE,
                TXN.IS_VOID,
                TXN.MNY_ID,
                TXN.REVISION)
            .from(TXN)
            .join(ACCOUNT)
            .on(ACCOUNT.ID.eq(TXN.ACCOUNT_ID))
            .leftJoin(PAYEE)
            .on(PAYEE.ID.eq(TXN.PAYEE_ID))
            .where(TXN.ID.eq(id))
            .fetchSingle();
    TxnSplit s = TXN_SPLIT.as("s");
    Category c0 = CATEGORY.as("c0");
    Category c1 = CATEGORY.as("c1");
    Category c2 = CATEGORY.as("c2");
    TxnSplit other = TXN_SPLIT.as("other");
    Txn otherTxn = TXN.as("other_txn");
    Account otherAccount = ACCOUNT.as("other_account");
    Map<Long, List<AssignedClassification>> ofLines = classifications.ofLines(id);
    List<TxnSplitDetail> splits =
        dsl.select(
                s.ID,
                s.UID,
                s.AMOUNT_CENTS,
                c0.UID,
                c0.NAME,
                c1.NAME,
                c2.NAME,
                s.MEMO,
                otherAccount.UID,
                otherTxn.UID,
                other.AMOUNT_CENTS,
                s.INVESTMENT_TXN_ID)
            .from(s)
            .leftJoin(c0)
            .on(c0.ID.eq(s.CATEGORY_ID))
            .leftJoin(c1)
            .on(c1.ID.eq(c0.PARENT_ID))
            .leftJoin(c2)
            .on(c2.ID.eq(c1.PARENT_ID))
            .leftJoin(other)
            .on(other.ID.eq(s.TRANSFER_SPLIT_ID))
            .leftJoin(otherTxn)
            .on(otherTxn.ID.eq(other.TXN_ID))
            .leftJoin(otherAccount)
            .on(otherAccount.ID.eq(otherTxn.ACCOUNT_ID))
            .where(s.TXN_ID.eq(id))
            .orderBy(s.LINE_NO)
            .fetch(
                r ->
                    new TxnSplitDetail(
                        r.get(s.UID),
                        r.get(s.AMOUNT_CENTS),
                        r.get(c0.UID),
                        r.get(c0.UID) == null
                            ? List.of()
                            : path(r.get(c2.NAME), r.get(c1.NAME), r.get(c0.NAME)),
                        r.get(s.MEMO),
                        r.get(otherAccount.UID),
                        r.get(otherTxn.UID),
                        r.get(other.AMOUNT_CENTS),
                        r.get(s.INVESTMENT_TXN_ID) != null,
                        ofLines.getOrDefault(r.get(s.ID), List.of())));
    return new TxnDetail(
        t.get(TXN.UID),
        t.get(ACCOUNT.UID),
        t.get(TXN.POSTED_ON),
        t.get(TXN.KIND),
        t.get(TXN.NUMBER),
        t.get(PAYEE.UID),
        t.get(PAYEE.NAME),
        t.get(TXN.MEMO),
        t.get(TXN.AMOUNT_CENTS),
        t.get(TXN.CLEARED_STATE),
        t.get(TXN.IS_VOID) == 1,
        t.get(TXN.MNY_ID) != null,
        t.get(TXN.REVISION),
        classifications.ofTxn(id),
        splits);
  }

  /**
   * What entry fills in for a payee picked in the account: the payee's latest transaction there,
   * else its latest usable one in another account, else its default category. The latest is the one
   * with the latest date, then the one entered last; only standard transactions that are not void
   * and hold no investment cash count.
   *
   * <p>From another account, a transaction with a transfer is not usable: the accounts it moved
   * money between say nothing about this one, and either side may be the latest. Amounts are copied
   * only from an account in this account's currency. From one in another currency only the category
   * is, so a transaction there is usable only if it has a single line, with a category.
   */
  PayeeLast lastForPayee(String payeeUid, String accountUid) {
    Acct account = account(accountUid);
    Record2<Long, Long> payee =
        dsl.select(PAYEE.ID, PAYEE.DEFAULT_CATEGORY_ID)
            .from(PAYEE)
            .where(PAYEE.UID.eq(payeeUid))
            .fetchOne();
    if (account == null || payee == null) {
      throw notFound();
    }
    long payeeId = payee.get(PAYEE.ID);
    Long here = latest(payeeId, TXN.ACCOUNT_ID.eq(account.id()));
    if (here != null) {
      return new PayeeLast(PayeeLast.THIS_ACCOUNT, detail(here), null);
    }
    Condition sameCurrency = ACCOUNT.CURRENCY_CODE.eq(account.currency());
    Long elsewhere =
        latest(
            payeeId,
            TXN.ACCOUNT_ID
                .ne(account.id())
                .andNotExists(lineWith(TXN_SPLIT.TRANSFER_SPLIT_ID.isNotNull()))
                .and(
                    sameCurrency.or(
                        DSL.exists(lineWith(TXN_SPLIT.CATEGORY_ID.isNotNull()))
                            .and(
                                DSL.field(
                                        DSL.selectCount()
                                            .from(TXN_SPLIT)
                                            .where(TXN_SPLIT.TXN_ID.eq(TXN.ID)))
                                    .eq(1)))));
    if (elsewhere != null) {
      TxnDetail last = detail(elsewhere);
      if (account.currency().equals(account(last.accountUid()).currency())) {
        return new PayeeLast(PayeeLast.OTHER_ACCOUNT, last, null);
      }
      TxnSplitDetail line = last.splits().getFirst();
      return new PayeeLast(
          PayeeLast.OTHER_ACCOUNT,
          null,
          new PayeeCategory(line.categoryUid(), line.categoryPath()));
    }
    Long categoryId = payee.get(PAYEE.DEFAULT_CATEGORY_ID);
    return categoryId == null
        ? new PayeeLast(PayeeLast.NONE, null, null)
        : new PayeeLast(PayeeLast.DEFAULT_CATEGORY, null, category(categoryId));
  }

  /** The id of the payee's latest transaction that entry may copy, or null when there is none. */
  private Long latest(long payeeId, Condition where) {
    return dsl.select(TXN.ID)
        .from(TXN)
        .join(ACCOUNT)
        .on(ACCOUNT.ID.eq(TXN.ACCOUNT_ID))
        .where(TXN.PAYEE_ID.eq(payeeId))
        .and(TXN.KIND.eq(STANDARD))
        .and(TXN.IS_VOID.eq(0L))
        .andNotExists(lineWith(TXN_SPLIT.INVESTMENT_TXN_ID.isNotNull()))
        .and(where)
        .orderBy(TXN.POSTED_ON.desc(), TXN.ID.desc())
        .limit(1)
        .fetchOne(TXN.ID);
  }

  /** The lines, of the transaction a query is at, that the condition holds for. */
  private static Select<Record1<Integer>> lineWith(Condition condition) {
    return DSL.selectOne().from(TXN_SPLIT).where(TXN_SPLIT.TXN_ID.eq(TXN.ID)).and(condition);
  }

  private PayeeCategory category(long id) {
    Category c0 = CATEGORY.as("c0");
    Category c1 = CATEGORY.as("c1");
    Category c2 = CATEGORY.as("c2");
    return dsl.select(c0.UID, c0.NAME, c1.NAME, c2.NAME)
        .from(c0)
        .leftJoin(c1)
        .on(c1.ID.eq(c0.PARENT_ID))
        .leftJoin(c2)
        .on(c2.ID.eq(c1.PARENT_ID))
        .where(c0.ID.eq(id))
        .fetchSingle(
            r ->
                new PayeeCategory(
                    r.get(c0.UID), path(r.get(c2.NAME), r.get(c1.NAME), r.get(c0.NAME))));
  }

  /** A category's names from the top level down, without the levels it does not have. */
  private static List<String> path(String... names) {
    return Stream.of(names).filter(Objects::nonNull).toList();
  }

  // ---- writes ----------------------------------------------------------------------------------

  /**
   * Creates a standard transaction in the account, with its lines and transfers' other sides.
   *
   * <p>A request that names the new transaction's uid can be retried safely, as when its answer was
   * lost. If a transaction already has that uid and this request would write the same transaction
   * (same account, header and lines, the payee it would create having the name the existing payee
   * has), nothing is written and that transaction is returned: the same answer the first request
   * got, as long as nothing has changed it since. Any other request is refused, once checked as any
   * create is, with {@link ErrorCode#UID_IN_USE}, as is a uid whose transaction was deleted ({@code
   * deleted_row} keeps it), so a deleted entry is not made again. The transaction row is the record
   * of the key, so the key lasts as long as the transaction and its tombstone do, across restarts.
   */
  TxnDetail create(String accountUid, TxnInput in) {
    return create(accountUid, in, false);
  }

  /**
   * As {@link #create(String, TxnInput)}. A {@code copy} of a transaction goes only where a move
   * could: not to a closed account, an investment account or one kept by valuation. A retry of one
   * made already is answered all the same.
   */
  TxnDetail create(String accountUid, TxnInput in, boolean copy) {
    // Two copies of one request in flight: the second waits here and then finds the first's. The
    // lock also keeps the account's currency from changing between its check and the insert.
    lockForWrite();
    Acct account = account(accountUid);
    if (account == null) {
      throw notFound();
    }
    AccountStore.requireEntryCurrency(in.currencyCode(), account.currency(), "currencyCode");
    if (in.uid() != null) {
      TxnRecord existing = dsl.fetchOne(TXN, TXN.UID.eq(in.uid()));
      if (existing != null) {
        TxnDetail made = replay(existing, account, in);
        wroteNothing = true;
        return made;
      }
    }
    if (copy) {
      requireTakesCopy(account);
    }
    Long payeeId = payeeId(in);
    Map<Long, Long> classified = classifications.resolve(in.classifications(), "");
    List<Line> lines = resolve(in, account, STANDARD, Map.of());
    // After the checks, so an invalid request is refused as any create is; the caller's rollback
    // removes a payee made above.
    if (in.uid() != null
        && dsl.fetchExists(
            DELETED_ROW,
            DELETED_ROW.TABLE_NAME.eq(TXN.getName()).and(DELETED_ROW.ROW_KEY.eq(in.uid())))) {
      throw conflict(ErrorCode.UID_IN_USE);
    }

    TxnRecord t = dsl.newRecord(TXN);
    t.setUid(in.uid() != null ? in.uid() : Uid.next());
    t.setAccountId(account.id());
    t.setKind(STANDARD);
    header(t, in, payeeId, stateOf(in));
    t.insert();
    classifications.putOnTxn(t.getId(), classified);
    for (Line line : lines) {
      TxnSplitRecord s = insertLine(t.getId(), line);
      if (line.isTransfer()) {
        makeOtherSide(t, s, line);
      }
    }
    return detail(t.getId());
  }

  /**
   * The answer to a create whose uid the transaction {@code t} already has: {@code t} itself when
   * nothing has changed it since it was created (its version is still the 0 a create gives) and the
   * request would write it as it is, else {@link ErrorCode#UID_IN_USE}. So a replay returns exactly
   * the first answer, and an edit, even one that restores the original values with new lines or a
   * new transfer side, ends replay. The request is checked against the book as a create would be
   * first, so an invalid one is refused the same way. Writes nothing.
   */
  private TxnDetail replay(TxnRecord t, Acct account, TxnInput in) {
    // In the order a create checks: the payee, the classifications, then the lines.
    boolean same = samePayee(in, t.getPayeeId());
    Map<Long, Long> classified = classifications.resolve(in.classifications(), "");
    List<Line> lines = resolve(in, account, STANDARD, Map.of());
    List<TxnSplitRecord> old = linesOf(t);
    same =
        same
            && t.getRevision() == 0
            && t.getAccountId() == account.id()
            && STANDARD.equals(t.getKind())
            && Objects.equals(t.getPostedOn(), in.postedOn())
            && Objects.equals(t.getNumber(), in.number())
            && Objects.equals(t.getMemo(), in.memo())
            && t.getAmountCents() == in.amountCents()
            && t.getClearedState().equals(stateOf(in))
            && t.getIsVoid() == flag(in.voided())
            && classifications.idsOnTxn(t.getId()).equals(orNone(classified))
            && old.size() == lines.size();
    for (int i = 0; same && i < lines.size(); i++) {
      same = sameLine(old.get(i), lines.get(i));
    }
    if (!same) {
      throw conflict(ErrorCode.UID_IN_USE);
    }
    return detail(t.getId());
  }

  /**
   * Whether the request names the payee the existing transaction has, without creating one: a new
   * payee's name matches the transaction's payee when that has the name (the first request made
   * it). A payee uid is checked as a create checks it.
   */
  private boolean samePayee(TxnInput in, Long existing) {
    if (in.newPayeeName() == null) {
      return Objects.equals(existing, payeeId(in));
    }
    return existing != null
        && in.newPayeeName()
            .equals(
                dsl.select(PAYEE.NAME)
                    .from(PAYEE)
                    .where(PAYEE.ID.eq(existing))
                    .fetchSingle(PAYEE.NAME));
  }

  /** Whether an existing line is what a create would write for the request line. */
  private boolean sameLine(TxnSplitRecord s, Line line) {
    if (s.getAmountCents() != line.amount()
        || !Objects.equals(s.getCategoryId(), line.categoryId())
        || !Objects.equals(s.getMemo(), line.memo())
        || !classifications.idsOnLine(s.getId()).equals(orNone(line.classified()))
        || s.getInvestmentTxnId() != null
        || (s.getTransferSplitId() != null) != line.isTransfer()) {
      return false;
    }
    if (!line.isTransfer()) {
      return true;
    }
    OtherSide o = otherSide(s);
    return o.split().getAmountCents() == line.transferAmount()
        && o.txn().getAccountId() == line.transferTo().id();
  }

  /**
   * Replaces the transaction's editable fields and lines, if it is still at the version given; see
   * the class comment for transfers, versions and reconciled transactions.
   *
   * @param confirmed the question the user answered yes to ({@code confirm} of {@link
   *     ErrorCode#TXN_RECONCILED}), or null
   */
  TxnDetail update(String uid, long version, TxnInput in, Long confirmed) {
    lockForWrite();
    TxnRecord t = txn(uid);
    requireVersion(t, version);
    boolean reconciled = isReconciled(t);
    if (RECONCILED.equals(in.clearedState()) && !reconciled) {
      throw TxnInputParser.badRequest("clearedState");
    }
    boolean keepsState =
        reconciled && (in.clearedState() == null || RECONCILED.equals(in.clearedState()));
    TxnDetail before = detail(t.getId());
    List<TxnSplitRecord> old = linesOf(t);
    refuseInvestment(t, old);
    Acct account =
        dsl.select(ACCOUNT.ID, ACCOUNT.CURRENCY_CODE)
            .from(ACCOUNT)
            .where(ACCOUNT.ID.eq(t.getAccountId()))
            .fetchSingle(r -> new Acct(r.value1(), r.value2()));
    AccountStore.requireEntryCurrency(in.currencyCode(), account.currency(), "currencyCode");
    Long payeeId = payeeId(in);
    Map<Long, Long> classified = classifications.resolve(in.classifications(), "");
    Map<String, TxnSplitRecord> oldByUid = new HashMap<>();
    old.forEach(s -> oldByUid.put(s.getUid(), s));
    List<Line> lines = resolve(in, account, t.getKind(), oldByUid);

    Map<Long, Line> keptById = new HashMap<>();
    for (Line line : lines) {
      if (line.kept() != null) {
        keptById.put(line.kept().getId(), line);
      }
    }
    String oldDate = t.getPostedOn();
    boolean voidChanged = t.getIsVoid() != flag(in.voided());

    // Every check comes before the first write.
    Map<Long, OtherSide> staying = new HashMap<>();
    Set<Long> otherTxnsToDelete = new LinkedHashSet<>();
    // The other sides that are reconciled, and by how much each one's amount changes.
    Map<Long, TxnRecord> reconciledOthers = new LinkedHashMap<>();
    // Wider than a long: two amounts that each fit one can differ by more.
    Map<Long, BigInteger> otherChanges = new HashMap<>();
    for (TxnSplitRecord s : old) {
      if (s.getTransferSplitId() == null) {
        continue;
      }
      OtherSide o = otherSide(s);
      refuseInvestment(o.txn(), linesOf(o.txn()));
      Line line = keptById.get(s.getId());
      boolean stays =
          line != null
              && line.isTransfer()
              && line.transferTo().id() == o.txn().getAccountId().longValue();
      if ((!stays || voidChanged) && !o.oneLine()) {
        throw conflict(ErrorCode.TRANSFER_IN_SPLIT);
      }
      if (!o.oneLine() && old.size() == 1 && lines.size() > 1) {
        // Splitting the one-line side of a transfer into a split transaction would leave both
        // sides split, and then neither could be deleted, voided or unpaired from either side.
        throw conflict(ErrorCode.TRANSFER_IN_SPLIT);
      }
      long otherId = o.txn().getId();
      if (isReconciled(o.txn())) {
        reconciledOthers.putIfAbsent(otherId, o.txn());
      }
      if (stays) {
        staying.put(s.getId(), o);
        otherChanges.merge(
            otherId,
            BigInteger.valueOf(line.transferAmount())
                .subtract(BigInteger.valueOf(o.split().getAmountCents())),
            BigInteger::add);
      } else {
        otherTxnsToDelete.add(otherId);
      }
    }
    List<TxnRecord> changed = new ArrayList<>();
    if (reconciled && (!keepsState || voidChanged || t.getAmountCents() != in.amountCents())) {
      changed.add(t);
    }
    reconciledOthers.forEach(
        (id, o) -> {
          if (voidChanged || otherTxnsToDelete.contains(id) || otherChanges.get(id).signum() != 0) {
            changed.add(o);
          }
        });
    changeReconciled(changed, confirmed);
    if (!changed.isEmpty()) {
      // Their statements have just changed their state.
      t.refresh();
      staying.values().forEach(o -> o.txn().refresh());
    }

    header(t, in, payeeId, keepsState ? t.getClearedState() : stateOf(in));
    boolean headerChanged = t.touched();
    if (headerChanged) {
      t.update();
    }
    List<Long> removed = new ArrayList<>();
    for (TxnSplitRecord s : old) {
      if (!keptById.containsKey(s.getId())) {
        removed.add(s.getId());
      }
    }
    if (!removed.isEmpty()) {
      dsl.deleteFrom(TXN_SPLIT).where(TXN_SPLIT.ID.in(removed)).execute();
    }
    boolean rowRemoved = !removed.isEmpty();
    rowRemoved |= classifications.putOnTxn(t.getId(), classified);
    if (!otherTxnsToDelete.isEmpty()) {
      // The pointers from kept lines are cleared below; the key is checked at commit.
      dsl.deleteFrom(TXN).where(TXN.ID.in(otherTxnsToDelete)).execute();
    }

    // (txn_id, line_no) is unique, so a kept line that moves first steps past every final number.
    long spare = lines.size();
    for (TxnSplitRecord s : old) {
      spare = Math.max(spare, s.getLineNo() + 1);
    }
    for (Line line : lines) {
      if (line.kept() != null && line.kept().getLineNo() != line.index()) {
        line.kept().setLineNo(spare + line.index());
        line.kept().update();
      }
    }
    for (Line line : lines) {
      TxnSplitRecord s;
      OtherSide o = null;
      if (line.kept() == null) {
        s = insertLine(t.getId(), line);
      } else {
        s = line.kept();
        o = staying.get(s.getId());
        put(s, TXN_SPLIT.LINE_NO, (long) line.index());
        put(s, TXN_SPLIT.AMOUNT_CENTS, line.amount());
        put(s, TXN_SPLIT.CATEGORY_ID, line.categoryId());
        put(s, TXN_SPLIT.MEMO, line.memo());
        if (o == null) {
          put(s, TXN_SPLIT.TRANSFER_SPLIT_ID, null);
        }
        if (s.touched()) {
          s.update();
        }
        rowRemoved |= classifications.putOnLine(s.getId(), line.classified());
      }
      if (line.isTransfer()) {
        if (o == null) {
          makeOtherSide(t, s, line);
        } else {
          follow(t, o, line, oldDate);
        }
      }
    }
    if (rowRemoved && !headerChanged) {
      // A removed line or classification value leaves no row to carry the edit, so the header
      // carries it: a re-import that drops this transaction then counts the edit as replaced (issue
      // #147). Setting a column to its own value stamps the row and moves its version
      // (txn_updated).
      dsl.update(TXN).set(TXN.ACCOUNT_ID, TXN.ACCOUNT_ID).where(TXN.ID.eq(t.getId())).execute();
    }
    TxnDetail after = detail(t.getId());
    if (after.equals(before)) {
      wroteNothing = true;
      return after;
    }
    // The detail shows each transfer's other side, and any change to the other side shows here
    // too, so comparing this side's detail finds every change.
    touch(t.getId());
    return detail(t.getId());
  }

  /**
   * Deletes the transaction and the other side of each of its transfers, if it is still at the
   * version given.
   *
   * @param confirmed as for {@link #update}
   */
  void delete(String uid, long version, Long confirmed) {
    lockForWrite();
    TxnRecord t = txn(uid);
    requireVersion(t, version);
    delete(List.of(t), confirmed);
  }

  /**
   * Deletes the transactions, and the other side of each of their transfers, as one change: what is
   * confirmed counts them all. For a caller that holds the write lock and has checked its own
   * version.
   */
  void deleteAll(List<String> uids, Long confirmed) {
    delete(uids.stream().map(this::txn).toList(), confirmed);
  }

  private void delete(List<TxnRecord> txns, Long confirmed) {
    Map<Long, TxnRecord> all = new LinkedHashMap<>();
    for (TxnRecord t : txns) {
      List<TxnSplitRecord> lines = linesOf(t);
      refuseInvestment(t, lines);
      all.put(t.getId(), t);
      for (TxnSplitRecord s : lines) {
        if (s.getTransferSplitId() != null) {
          OtherSide o = otherSide(s);
          refuseInvestment(o.txn(), linesOf(o.txn()));
          if (!o.oneLine()) {
            throw conflict(ErrorCode.TRANSFER_IN_SPLIT);
          }
          all.put(o.txn().getId(), o.txn());
        }
      }
    }
    changeReconciled(all.values().stream().filter(TxnStore::isReconciled).toList(), confirmed);
    // One statement: the splits go by cascade, and the deferred transfer key holds at commit.
    dsl.deleteFrom(TXN).where(TXN.ID.in(all.keySet())).execute();
  }

  /**
   * Moves the transaction to another open account, if it is still at the version given. Everything
   * else about it stays, its uid, lines and classifications included, and so does the pair of each
   * of its transfers: the other side is not changed, though its version moves on, as it shows this
   * side's account. The transaction leaves every statement of the account it was in (D22), so one
   * that a statement made reconciled is {@code cleared} after the move.
   *
   * <p>A transaction that is in the account already is returned as it is, whatever the version, so
   * a retry after a lost answer is safe.
   *
   * @param confirmed as for {@link #update}
   */
  TxnDetail move(String uid, long version, String accountUid, Long confirmed) {
    lockForWrite();
    TxnRecord t = txn(uid);
    MoveAcct to = moveAccount(ACCOUNT.UID.eq(accountUid));
    if (to != null && to.id() == t.getAccountId()) {
      wroteNothing = true;
      return detail(t.getId());
    }
    requireVersion(t, version);
    if (to == null) {
      throw unknown("accountUid");
    }
    List<TxnSplitRecord> lines = linesOf(t);
    refuseInvestment(t, lines);
    if (!STANDARD.equals(t.getKind())) {
      throw conflict(ErrorCode.TXN_MOVE_KIND);
    }
    MoveAcct from = moveAccount(ACCOUNT.ID.eq(t.getAccountId()));
    if (!from.takesMoves() || !to.takesMoves()) {
      throw conflict(ErrorCode.TXN_MOVE_ACCOUNT);
    }
    if (to.closed()) {
      throw conflict(ErrorCode.TXN_MOVE_CLOSED);
    }
    if (!to.currency().equals(from.currency())) {
      throw conflict(ErrorCode.TXN_MOVE_CURRENCY);
    }
    for (TxnSplitRecord s : lines) {
      if (s.getTransferSplitId() == null) {
        continue;
      }
      TxnRecord other = otherSide(s).txn();
      refuseInvestment(other, linesOf(other));
      if (other.getAccountId() == to.id()) {
        throw new ApiException(400, ErrorCode.TRANSFER_SAME_ACCOUNT, Map.of("field", "accountUid"));
      }
    }
    changeReconciled(isReconciled(t) ? List.of(t) : List.of(), confirmed);

    StatementStore.leaveStatements(dsl, TXN.ID.eq(t.getId()));
    t.refresh();
    t.setAccountId(to.id());
    // The id its old account's institution gave it means nothing in another account, and could be
    // the id of another transaction there.
    put(t, TXN.EXTERNAL_ID, null);
    t.update();
    touch(t.getId());
    return detail(t.getId());
  }

  /** Whether the book already had what the write asked for, so that nothing was written. */
  boolean wroteNothing() {
    return wroteNothing;
  }

  /** The uids of the finished statements that this store's writes made unfinished. */
  Set<String> madeUnfinished() {
    return madeUnfinished;
  }

  // ---- helpers ---------------------------------------------------------------------------------

  /**
   * Lets a write change reconciled transactions, or refuses it until the request confirms it. What
   * it confirms is these transactions on these statements: if one was reconciled since the user was
   * asked, or is now on another statement, the user is asked again. Call it after every other check
   * and before the first write; the statements the transactions are on become unfinished here, so
   * their rows have changed when it returns.
   */
  void changeReconciled(List<TxnRecord> changed, Long confirmed) {
    if (changed.isEmpty()) {
      return;
    }
    Set<Long> ids = new LinkedHashSet<>();
    changed.stream().map(TxnRecord::getStatementId).filter(Objects::nonNull).forEach(ids::add);
    Map<Long, Record4<Long, String, String, String>> found =
        dsl.select(STATEMENT.ID, STATEMENT.UID, STATEMENT.STATEMENT_ON, ACCOUNT.UID)
            .from(STATEMENT)
            .join(ACCOUNT)
            .on(ACCOUNT.ID.eq(STATEMENT.ACCOUNT_ID))
            .where(STATEMENT.ID.in(ids))
            .fetchMap(STATEMENT.ID);
    long question = questionOf(changed);
    if (confirmed == null || confirmed != question) {
      Map<String, String> params = new HashMap<>();
      params.put("confirm", String.valueOf(question));
      params.put("count", String.valueOf(changed.size()));
      params.put(
          "withoutStatement",
          String.valueOf(changed.stream().filter(t -> t.getStatementId() == null).count()));
      if (!ids.isEmpty()) {
        params.put("statementOn", joined(ids, found, STATEMENT.STATEMENT_ON));
        params.put("accountUid", joined(ids, found, ACCOUNT.UID));
      }
      throw new ApiException(409, ErrorCode.TXN_RECONCILED, params);
    }
    for (Long id : ids) {
      StatementStore.makeUnfinished(dsl, id);
      madeUnfinished.add(found.get(id).get(STATEMENT.UID));
    }
  }

  /** Tells one question from another: a digest of the transactions and the statement of each. */
  private static long questionOf(List<TxnRecord> changed) {
    MessageDigest md = ScheduleWriter.sha256();
    for (TxnRecord t : changed) {
      ScheduleWriter.digestValues(md, 'q', t.getId(), t.getStatementId());
    }
    return ScheduleWriter.version(md);
  }

  private static String joined(
      Set<Long> ids, Map<Long, ? extends Record> found, Field<String> field) {
    return ids.stream().map(id -> found.get(id).get(field)).collect(Collectors.joining(","));
  }

  static boolean isReconciled(TxnRecord t) {
    return RECONCILED.equals(t.getClearedState());
  }

  /** The cleared state a request gives a transaction that is not reconciled. */
  private static String stateOf(TxnInput in) {
    return in.clearedState() == null ? UNCLEARED : in.clearedState();
  }

  /** Checks every line against the book, in request order, before anything is written. */
  private List<Line> resolve(
      TxnInput in, Acct account, String kind, Map<String, TxnSplitRecord> oldByUid) {
    List<TxnSplitInput> splits = in.splits();
    Set<String> seen = new HashSet<>();
    long sum = 0;
    for (int i = 0; i < splits.size(); i++) {
      TxnSplitInput s = splits.get(i);
      String at = at(i);
      if (s.uid() != null && (!oldByUid.containsKey(s.uid()) || !seen.add(s.uid()))) {
        throw TxnInputParser.badRequest(at + ".uid");
      }
      if (s.categoryUid() != null && s.transferAccountUid() != null) {
        throw TxnInputParser.badRequest(at);
      }
      if (s.transferAmountCents() != null && s.transferAccountUid() == null) {
        throw TxnInputParser.badRequest(at + ".transferAmountCents");
      }
      if ((s.transferCurrencyCode() != null) != (s.transferAmountCents() != null)) {
        throw TxnInputParser.badRequest(at + ".transferCurrencyCode");
      }
      try {
        sum = Math.addExact(sum, s.amountCents());
      } catch (ArithmeticException e) {
        throw TxnInputParser.badRequest("amountCents");
      }
    }
    if (sum != in.amountCents()) {
      throw new ApiException(400, ErrorCode.SPLITS_DO_NOT_SUM, Map.of());
    }

    List<Line> lines = new ArrayList<>(splits.size());
    for (int i = 0; i < splits.size(); i++) {
      TxnSplitInput s = splits.get(i);
      String at = at(i);
      Long categoryId = null;
      if (s.categoryUid() != null) {
        categoryId =
            dsl.select(CATEGORY.ID)
                .from(CATEGORY)
                .where(CATEGORY.UID.eq(s.categoryUid()))
                .fetchOne(CATEGORY.ID);
        if (categoryId == null) {
          throw unknown(at + ".categoryUid");
        }
      }
      Acct to = null;
      long otherAmount = 0;
      if (s.transferAccountUid() != null) {
        String field = at + ".transferAccountUid";
        if (!STANDARD.equals(kind)) {
          throw new ApiException(400, ErrorCode.TRANSFER_NOT_ALLOWED, Map.of("field", field));
        }
        to = account(s.transferAccountUid());
        if (to == null) {
          throw unknown(field);
        }
        if (to.id() == account.id()) {
          throw new ApiException(400, ErrorCode.TRANSFER_SAME_ACCOUNT, Map.of("field", field));
        }
        if (s.transferCurrencyCode() != null) {
          AccountStore.requireEntryCurrency(
              s.transferCurrencyCode(), to.currency(), at + ".transferCurrencyCode");
        }
        otherAmount = otherAmount(s, account, to, at);
      }
      lines.add(
          new Line(
              i,
              s.uid() == null ? null : oldByUid.get(s.uid()),
              s.amountCents(),
              categoryId,
              s.memo(),
              to,
              otherAmount,
              classifications.resolve(s.classifications(), at + ".")));
    }
    return lines;
  }

  /**
   * The other side's amount: the negated amount when the currencies match (a given amount must be
   * that), else the given amount, which must have the opposite sign (or both be zero, as Money
   * keeps zero transfers).
   */
  private static long otherAmount(TxnSplitInput s, Acct from, Acct to, String at) {
    String field = at + ".transferAmountCents";
    long amount = s.amountCents();
    Long given = s.transferAmountCents();
    if (from.currency().equals(to.currency())) {
      long negated;
      try {
        negated = Math.negateExact(amount);
      } catch (ArithmeticException e) {
        throw TxnInputParser.badRequest(at + ".amountCents");
      }
      if (given != null && given != negated) {
        throw transferAmount(field);
      }
      return negated;
    }
    if (given == null
        || !((amount < 0 && given > 0)
            || (amount > 0 && given < 0)
            || (amount == 0 && given == 0))) {
      throw transferAmount(field);
    }
    return given;
  }

  /** Sets the header fields a request carries. */
  private static void header(TxnRecord t, TxnInput in, Long payeeId, String clearedState) {
    put(t, TXN.POSTED_ON, in.postedOn());
    put(t, TXN.NUMBER, in.number());
    put(t, TXN.PAYEE_ID, payeeId);
    put(t, TXN.MEMO, in.memo());
    put(t, TXN.AMOUNT_CENTS, in.amountCents());
    put(t, TXN.CLEARED_STATE, clearedState);
    put(t, TXN.IS_VOID, flag(in.voided()));
    if (UNCLEARED.equals(clearedState)) {
      // Uncleared means off any statement (the table's CHECK requires it).
      put(t, TXN.STATEMENT_ID, null);
    }
  }

  private TxnSplitRecord insertLine(long txnId, Line line) {
    TxnSplitRecord s = dsl.newRecord(TXN_SPLIT);
    s.setUid(Uid.next());
    s.setTxnId(txnId);
    s.setLineNo((long) line.index());
    s.setAmountCents(line.amount());
    s.setCategoryId(line.categoryId());
    s.setMemo(line.memo());
    s.insert();
    classifications.putOnLine(s.getId(), line.classified());
    return s;
  }

  /** Makes a transfer line's other side: a one-line transaction in the other account. */
  private void makeOtherSide(TxnRecord t, TxnSplitRecord s, Line line) {
    TxnRecord o = dsl.newRecord(TXN);
    o.setUid(Uid.next());
    o.setAccountId(line.transferTo().id());
    o.setPostedOn(t.getPostedOn());
    o.setKind(STANDARD);
    o.setPayeeId(t.getPayeeId());
    o.setMemo(t.getMemo());
    o.setAmountCents(line.transferAmount());
    o.setClearedState(UNCLEARED);
    o.setIsVoid(t.getIsVoid());
    o.insert();
    TxnSplitRecord os = dsl.newRecord(TXN_SPLIT);
    os.setUid(Uid.next());
    os.setTxnId(o.getId());
    os.setLineNo(0L);
    os.setAmountCents(line.transferAmount());
    os.setMemo(line.memo());
    os.setTransferSplitId(s.getId());
    os.insert();
    s.setTransferSplitId(os.getId());
    s.update();
  }

  /** Brings a staying other side in line with this side. */
  private void follow(TxnRecord t, OtherSide o, Line line, String oldDate) {
    put(o.split(), TXN_SPLIT.AMOUNT_CENTS, line.transferAmount());
    if (o.split().touched()) {
      o.split().update();
    }
    long total = 0;
    for (Long cents :
        dsl.select(TXN_SPLIT.AMOUNT_CENTS)
            .from(TXN_SPLIT)
            .where(TXN_SPLIT.TXN_ID.eq(o.txn().getId()))
            .fetch(TXN_SPLIT.AMOUNT_CENTS)) {
      total = Math.addExact(total, cents);
    }
    TxnRecord ot = o.txn();
    put(ot, TXN.AMOUNT_CENTS, total);
    if (o.oneLine()) {
      put(ot, TXN.IS_VOID, t.getIsVoid());
      if (ot.getPostedOn().equals(oldDate)) {
        put(ot, TXN.POSTED_ON, t.getPostedOn());
      }
    }
    if (ot.touched()) {
      ot.update();
    }
  }

  private OtherSide otherSide(TxnSplitRecord s) {
    TxnSplitRecord split = dsl.fetchSingle(TXN_SPLIT, TXN_SPLIT.ID.eq(s.getTransferSplitId()));
    TxnRecord txn = dsl.fetchSingle(TXN, TXN.ID.eq(split.getTxnId()));
    return new OtherSide(
        split, txn, dsl.fetchCount(TXN_SPLIT, TXN_SPLIT.TXN_ID.eq(txn.getId())) == 1);
  }

  /**
   * Takes the database's write lock before the version is read, as {@code InvestmentsHandler} does:
   * of two writes that read the same version, the second then waits for the first and reads its
   * version, so it is refused as stale. Without the lock, its snapshot would go stale and its write
   * fail as an internal error. SQLite starts the write transaction with this statement, though it
   * changes no row.
   */
  void lockForWrite() {
    dsl.update(TXN).set(TXN.ACCOUNT_ID, TXN.ACCOUNT_ID).where(DSL.falseCondition()).execute();
  }

  /** Refuses the request when the transaction is no longer at the version its editor read. */
  static void requireVersion(TxnRecord t, long version) {
    if (t.getRevision() != version) {
      throw conflict(ErrorCode.STALE);
    }
  }

  /**
   * Moves on the version of the transaction and of the other side of each of its transfers. An
   * update that sets only {@code revision} stamps nothing ({@code txn_updated}), so a row whose
   * data did not change keeps its {@code updated_at_ms}.
   */
  private void touch(long txnId) {
    TxnSplit other = TXN_SPLIT.as("other");
    Set<Long> ids = new LinkedHashSet<>();
    ids.add(txnId);
    ids.addAll(
        dsl.select(other.TXN_ID)
            .from(TXN_SPLIT)
            .join(other)
            .on(other.ID.eq(TXN_SPLIT.TRANSFER_SPLIT_ID))
            .where(TXN_SPLIT.TXN_ID.eq(txnId))
            .fetch(other.TXN_ID));
    dsl.update(TXN).set(TXN.REVISION, TXN.REVISION.plus(1L)).where(TXN.ID.in(ids)).execute();
  }

  /**
   * As {@link #touch}, for a change that reaches many transactions at once, such as a merge of
   * payees or categories. Call it before the change, while {@code txnIds} still selects them.
   */
  public static void touchAll(DSLContext dsl, Select<Record1<Long>> txnIds) {
    TxnSplit mine = TXN_SPLIT.as("mine");
    TxnSplit other = TXN_SPLIT.as("other");
    dsl.update(TXN)
        .set(TXN.REVISION, TXN.REVISION.plus(1L))
        .where(
            TXN.ID
                .in(txnIds)
                .or(
                    TXN.ID.in(
                        DSL.select(other.TXN_ID)
                            .from(mine)
                            .join(other)
                            .on(other.ID.eq(mine.TRANSFER_SPLIT_ID))
                            .where(mine.TXN_ID.in(txnIds)))))
        .execute();
  }

  private static void refuseInvestment(TxnRecord t, List<TxnSplitRecord> lines) {
    if (INVESTMENT.equals(t.getKind())
        || lines.stream().anyMatch(s -> s.getInvestmentTxnId() != null)) {
      throw conflict(ErrorCode.INVESTMENT_TXN);
    }
  }

  private TxnRecord txn(String uid) {
    TxnRecord t = dsl.fetchOne(TXN, TXN.UID.eq(uid));
    if (t == null) {
      throw notFound();
    }
    return t;
  }

  private List<TxnSplitRecord> linesOf(TxnRecord t) {
    return dsl.selectFrom(TXN_SPLIT)
        .where(TXN_SPLIT.TXN_ID.eq(t.getId()))
        .orderBy(TXN_SPLIT.LINE_NO)
        .fetch();
  }

  /** The account with this uid, or null. Only its id and currency are read. */
  private Acct account(String uid) {
    return accountsByUid.computeIfAbsent(
        uid,
        u ->
            dsl.select(ACCOUNT.ID, ACCOUNT.CURRENCY_CODE)
                .from(ACCOUNT)
                .where(ACCOUNT.UID.eq(u))
                .fetchOne(r -> new Acct(r.value1(), r.value2())));
  }

  private void requireTakesCopy(Acct account) {
    MoveAcct to = moveAccount(ACCOUNT.ID.eq(account.id()));
    if (!to.takesMoves()) {
      throw conflict(ErrorCode.TXN_COPY_ACCOUNT);
    }
    if (to.closed()) {
      throw conflict(ErrorCode.TXN_COPY_CLOSED);
    }
  }

  private MoveAcct moveAccount(Condition which) {
    return dsl.select(
            ACCOUNT.ID,
            ACCOUNT.CURRENCY_CODE,
            ACCOUNT.CLOSED_ON,
            ACCOUNT.KIND,
            ACCOUNT.IS_VALUE_ONLY)
        .from(ACCOUNT)
        .where(which)
        .fetchOne(
            r ->
                new MoveAcct(
                    r.value1(),
                    r.value2(),
                    r.value3() != null,
                    !INVESTMENT.equals(r.value4()) && r.value5() == 0));
  }

  /**
   * The payee the request names: found by uid, or created now from {@code newPayeeName}. Every
   * write runs in one database transaction, so a refusal after this leaves no payee behind.
   */
  private Long payeeId(TxnInput in) {
    if (in.newPayeeName() != null) {
      return dsl.insertInto(PAYEE)
          .set(PAYEE.UID, Uid.next())
          .set(PAYEE.NAME, in.newPayeeName())
          .set(PAYEE.IS_HIDDEN, 0L)
          .returning(PAYEE.ID)
          .fetchSingle()
          .getId();
    }
    String uid = in.payeeUid();
    if (uid == null) {
      return null;
    }
    Long id = dsl.select(PAYEE.ID).from(PAYEE).where(PAYEE.UID.eq(uid)).fetchOne(PAYEE.ID);
    if (id == null) {
      throw unknown("payeeUid");
    }
    return id;
  }

  /** Sets a field only when the value differs, so an unchanged row is not written or re-stamped. */
  static <T> void put(UpdatableRecord<?> r, Field<T> field, T value) {
    if (!Objects.equals(r.get(field), value)) {
      r.set(field, value);
    }
  }

  /** The values a create gives: none when the request does not say. */
  private static Map<Long, Long> orNone(Map<Long, Long> classified) {
    return classified == null ? Map.of() : classified;
  }

  static long flag(boolean b) {
    return b ? 1L : 0L;
  }

  private static String at(int i) {
    return "splits[" + i + "]";
  }

  static ApiException notFound() {
    return new ApiException(404, ErrorCode.NOT_FOUND, Map.of());
  }

  static ApiException conflict(ErrorCode code) {
    return new ApiException(409, code, Map.of());
  }

  static ApiException unknown(String field) {
    return new ApiException(400, ErrorCode.UNKNOWN_REFERENCE, Map.of("field", field));
  }

  private static ApiException transferAmount(String field) {
    return new ApiException(400, ErrorCode.TRANSFER_AMOUNT, Map.of("field", field));
  }
}
