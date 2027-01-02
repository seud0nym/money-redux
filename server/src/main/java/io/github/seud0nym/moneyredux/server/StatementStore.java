package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.TxnStore.CLEARED;
import static io.github.seud0nym.moneyredux.server.TxnStore.RECONCILED;
import static io.github.seud0nym.moneyredux.server.TxnStore.UNCLEARED;
import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT;
import static io.github.seud0nym.moneyredux.server.db.Tables.CATEGORY;
import static io.github.seud0nym.moneyredux.server.db.Tables.STATEMENT;
import static io.github.seud0nym.moneyredux.server.db.Tables.STATEMENT_CLEARED_BEFORE;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN;
import static io.github.seud0nym.moneyredux.server.db.Tables.V_ACCOUNT_BALANCE;

import io.github.seud0nym.moneyredux.server.book.Uid;
import io.github.seud0nym.moneyredux.server.db.tables.records.StatementRecord;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.Record1;
import org.jooq.Select;
import org.jooq.TableField;
import org.jooq.impl.DSL;

/**
 * Reconciles an account against a statement (docs/schema-design.md, D22), inside the caller's
 * database transaction: every method either completes or throws, and the caller rolls back on a
 * throw, so a refused request writes nothing.
 *
 * <p>A tick makes a transaction {@code cleared} and links it to the statement ({@code
 * txn.statement_id}); an untick makes it {@code uncleared} and on no statement; finishing makes the
 * ticked ones {@code reconciled}. {@code statement_cleared_before} notes those that were {@code
 * cleared} before the statement ticked them, so that removing it puts back exactly what it changed.
 * Void transactions are not listed and count nowhere. Only the transaction itself changes: the
 * other side of a transfer keeps its own state, in its own account.
 *
 * <p>The statement's fees, interest and adjustment are ordinary transactions, written with {@link
 * TxnStore}. The statement keeps a link to each, so each is entered once and changed after that.
 * One that was split or made a transfer in the register, or that another statement has ticked by
 * now, is neither changed nor deleted by a change to the details or a new adjustment ({@link
 * ErrorCode#STATEMENT_ENTRY_LOCKED}).
 *
 * <p>Concurrency is optimistic, as for schedules ({@link ScheduleWriter}). A statement's version is
 * a digest of its row and of the versions of the transactions ticked for it and of those it
 * entered, so it moves whenever one of them changes, whoever changes it, the register included. A
 * write names the version its editor read, and a different one is refused ({@link ErrorCode#STALE})
 * before anything is written.
 */
public final class StatementStore {

  static final String OPEN = "open";
  static final String DONE = "done";

  /** The outcomes of {@link #autoBalance}. */
  static final String TICKED = "ticked";

  static final String CHOOSE = "choose";
  static final String NONE = "none";

  /** The most uids looked up in one query. */
  private static final int CHUNK = 500;

  private final DSLContext dsl;
  private final TxnStore txns;

  StatementStore(DSLContext dsl) {
    this.dsl = dsl;
    this.txns = new TxnStore(dsl);
  }

  /** The transactions a statement enters itself, each with the column that links it. */
  private enum Entered {
    FEE("fee", STATEMENT.FEE_TXN_ID),
    INTEREST("interest", STATEMENT.INTEREST_TXN_ID),
    ADJUSTMENT("adjustment", STATEMENT.ADJUSTMENT_TXN_ID);

    /** The request and response field. */
    final String field;

    final TableField<StatementRecord, Long> link;

    Entered(String field, TableField<StatementRecord, Long> link) {
      this.field = field;
      this.link = link;
    }
  }

  /** The account as reconciling needs it. */
  private record Acct(long id, String uid, String kind, String currency, boolean valueOnly) {}

  /** A transaction ticked for a statement, as its figures and version need it. */
  private record Ticked(long id, long amountCents, boolean voided, long revision) {}

  /** What a transaction the statement entered is now. */
  private record Entry(TxnDetail txn, Long statementId) {

    /** Whether it is still one line with a category or none, as it was entered. */
    boolean plain() {
      return txn.splits().size() == 1
          && txn.splits().get(0).transferAccountUid() == null
          && !txn.splits().get(0).investmentCash();
    }

    String categoryUid() {
      return plain() ? txn.splits().get(0).categoryUid() : null;
    }

    List<String> categoryPath() {
      return categoryUid() == null ? null : txn.splits().get(0).categoryPath();
    }

    boolean on(StatementRecord s) {
      return s.getId().equals(statementId);
    }

    boolean onAnother(StatementRecord s) {
      return statementId != null && !on(s);
    }

    boolean is(StatementEntryInput in) {
      return txn.amountCents() == in.amountCents()
          && txn.postedOn().equals(in.postedOn())
          && Objects.equals(categoryUid(), in.categoryUid());
    }
  }

  // ---- reads -----------------------------------------------------------------------------------

  StatementList list(String accountUid) {
    Acct a = account(ACCOUNT.UID.eq(accountUid));
    List<StatementSummary> statements =
        summaries(
            a,
            dsl.selectFrom(STATEMENT)
                .where(STATEMENT.ACCOUNT_ID.eq(a.id()))
                .orderBy(STATEMENT.STATEMENT_ON.desc())
                .fetch());
    return new StatementList(
        a.uid(),
        a.currency(),
        reconciledBalance(a.id()),
        statements.reversed().stream()
            .filter(s -> OPEN.equals(s.status()))
            .map(StatementSummary::uid)
            .findFirst()
            .orElse(null),
        statements);
  }

  StatementDetail get(String uid) {
    return detail(statement(uid).getId());
  }

  private StatementDetail detail(long id) {
    // Read again: a trigger may have stamped the row since the caller read or wrote it.
    StatementRecord s = dsl.fetchSingle(STATEMENT, STATEMENT.ID.eq(id));
    Acct a = account(ACCOUNT.ID.eq(s.getAccountId()));
    boolean open = OPEN.equals(s.getStatus());
    return new StatementDetail(
        summary(a, s),
        a.currency(),
        open ? openingDifference(s) : null,
        entryOf(s, Entered.FEE),
        entryOf(s, Entered.INTEREST),
        entryOf(s, Entered.ADJUSTMENT),
        rows(s, LoanPayments.LOAN.equals(a.kind())));
  }

  /**
   * The opening balance less what is reconciled before the statement. A later statement can be
   * finished while this one is unfinished again, so what it reconciled is left out.
   */
  private long openingDifference(StatementRecord s) {
    Condition later =
        STATEMENT
            .ACCOUNT_ID
            .eq(s.getAccountId())
            .and(STATEMENT.STATUS.eq(DONE))
            .and(STATEMENT.STATEMENT_ON.gt(s.getStatementOn()));
    long after = 0;
    for (List<Ticked> t :
        ticked(TXN.STATEMENT_ID.in(DSL.select(STATEMENT.ID).from(STATEMENT).where(later)))
            .values()) {
      after = Math.addExact(after, sum(t));
    }
    return Math.subtractExact(
        s.getOpeningBalanceCents(), Math.subtractExact(reconciledBalance(s.getAccountId()), after));
  }

  /** The transactions in the statement's list. */
  private static Condition listed(StatementRecord s) {
    Condition listed = TXN.STATEMENT_ID.eq(s.getId());
    if (OPEN.equals(s.getStatus())) {
      listed = listed.or(TXN.STATEMENT_ID.isNull().and(TXN.CLEARED_STATE.ne(RECONCILED)));
    }
    return TXN.ACCOUNT_ID.eq(s.getAccountId()).and(TXN.IS_VOID.eq(0L)).and(listed);
  }

  private List<StatementRow> rows(StatementRecord s, boolean loan) {
    List<? extends Record> found =
        RegisterHandler.rowsQuery(dsl, listed(s), Integer.MAX_VALUE, false).fetch();
    Set<Long> ticked = new HashSet<>();
    ticked(TXN.STATEMENT_ID.eq(s.getId())).values().forEach(l -> l.forEach(t -> ticked.add(t.id)));
    List<StatementRow> out = new ArrayList<>(found.size());
    long balance = s.getOpeningBalanceCents();
    for (int from = 0; from < found.size(); from += RegisterHandler.MAX_LIMIT) {
      List<? extends Record> part =
          found.subList(from, Math.min(from + RegisterHandler.MAX_LIMIT, found.size()));
      List<RegisterRow> shown = RegisterHandler.rowsOf(dsl, part, loan, balance);
      for (int i = 0; i < shown.size(); i++) {
        out.add(new StatementRow(ticked.contains(part.get(i).get(TXN.ID)), shown.get(i)));
      }
      balance = shown.get(shown.size() - 1).runningBalanceCents();
    }
    return out;
  }

  private StatementEntry entryOf(StatementRecord s, Entered which) {
    Entry e = entry(s, which);
    return e == null
        ? null
        : new StatementEntry(
            e.txn().uid(),
            e.txn().amountCents(),
            e.txn().postedOn(),
            e.categoryUid(),
            e.categoryPath(),
            e.on(s) && !e.txn().voided());
  }

  private StatementSummary summary(Acct a, StatementRecord s) {
    return summaries(a, List.of(s)).get(0);
  }

  /** The figures and versions of statements of one account, in the order given. */
  private List<StatementSummary> summaries(Acct a, List<StatementRecord> statements) {
    if (statements.isEmpty()) {
      return List.of();
    }
    Condition which =
        statements.size() == 1
            ? TXN.STATEMENT_ID.eq(statements.get(0).getId())
            : TXN.STATEMENT_ID.in(
                DSL.select(STATEMENT.ID).from(STATEMENT).where(STATEMENT.ACCOUNT_ID.eq(a.id())));
    Map<Long, List<Ticked>> ticked = ticked(which);
    Map<Long, Long> revisions = enteredRevisions(statements);
    return statements.stream()
        .map(
            s -> {
              List<Ticked> mine = ticked.getOrDefault(s.getId(), List.of());
              long sum = sum(mine);
              return new StatementSummary(
                  s.getUid(),
                  a.uid(),
                  s.getStatementOn(),
                  s.getOpeningBalanceCents(),
                  s.getClosingBalanceCents(),
                  s.getMinimumPaymentCents(),
                  s.getPaymentDueOn(),
                  s.getStatus(),
                  s.getFinishedAtMs(),
                  mine.stream().filter(t -> !t.voided()).count(),
                  sum,
                  difference(s, sum),
                  version(s, mine, revisions));
            })
        .toList();
  }

  /** Transactions ticked for a statement, void ones included, by statement, in id order. */
  private Map<Long, List<Ticked>> ticked(Condition which) {
    return dsl.select(TXN.STATEMENT_ID, TXN.ID, TXN.AMOUNT_CENTS, TXN.IS_VOID, TXN.REVISION)
        .from(TXN)
        .where(which)
        .orderBy(TXN.ID)
        .fetchGroups(
            TXN.STATEMENT_ID,
            r ->
                new Ticked(
                    r.get(TXN.ID),
                    r.get(TXN.AMOUNT_CENTS),
                    r.get(TXN.IS_VOID) == 1,
                    r.get(TXN.REVISION)));
  }

  private List<Ticked> ticked(StatementRecord s) {
    return ticked(TXN.STATEMENT_ID.eq(s.getId())).getOrDefault(s.getId(), List.of());
  }

  /** The version of each transaction the statements entered, by its id. */
  private Map<Long, Long> enteredRevisions(List<StatementRecord> statements) {
    List<Long> ids = new ArrayList<>();
    for (StatementRecord s : statements) {
      for (Entered e : Entered.values()) {
        if (s.get(e.link) != null) {
          ids.add(s.get(e.link));
        }
      }
    }
    Map<Long, Long> out = new HashMap<>();
    for (int from = 0; from < ids.size(); from += CHUNK) {
      out.putAll(
          dsl.select(TXN.ID, TXN.REVISION)
              .from(TXN)
              .where(TXN.ID.in(ids.subList(from, Math.min(from + CHUNK, ids.size()))))
              .fetchMap(TXN.ID, TXN.REVISION));
    }
    return out;
  }

  private static long sum(List<Ticked> ticked) {
    long sum = 0;
    for (Ticked t : ticked) {
      if (!t.voided()) {
        sum = Math.addExact(sum, t.amountCents());
      }
    }
    return sum;
  }

  private static long difference(StatementRecord s, long tickedCents) {
    return Math.subtractExact(
        s.getClosingBalanceCents(), Math.addExact(s.getOpeningBalanceCents(), tickedCents));
  }

  /**
   * See the class comment. Like a schedule's version it is a digest of data values, so it is never
   * logged (docs/privacy-and-logging.md).
   */
  private static long version(StatementRecord s, List<Ticked> ticked, Map<Long, Long> revisions) {
    MessageDigest md = ScheduleWriter.sha256();
    ScheduleWriter.digest(md, 's', s);
    for (Ticked t : ticked) {
      ScheduleWriter.digestValues(md, 't', t.id(), t.revision());
    }
    for (Entered e : Entered.values()) {
      Long id = s.get(e.link);
      ScheduleWriter.digestValues(md, 'e', id, id == null ? null : revisions.get(id));
    }
    return ScheduleWriter.version(md);
  }

  // ---- writes ----------------------------------------------------------------------------------

  /**
   * Starts a statement: enters its fees and interest, and ticks what is already {@code cleared},
   * dated on or before the statement and on no statement.
   */
  StatementDetail start(String accountUid, StatementInput in) {
    lockForWrite();
    Acct a = account(ACCOUNT.UID.eq(accountUid));
    if (TxnStore.INVESTMENT.equals(a.kind()) || a.valueOnly()) {
      throw conflict(ErrorCode.ACCOUNT_NOT_RECONCILABLE);
    }
    if (dsl.fetchExists(
        STATEMENT, STATEMENT.ACCOUNT_ID.eq(a.id()).and(STATEMENT.STATUS.eq(OPEN)))) {
      throw conflict(ErrorCode.STATEMENT_UNFINISHED);
    }
    check(in, a, null);
    StatementRecord s = dsl.newRecord(STATEMENT);
    s.setUid(Uid.next());
    s.setAccountId(a.id());
    s.setStatus(OPEN);
    details(s, in);
    s.insert();
    tick(
        s,
        TXN.ACCOUNT_ID
            .eq(a.id())
            .and(TXN.CLEARED_STATE.eq(CLEARED))
            .and(TXN.STATEMENT_ID.isNull())
            .and(TXN.IS_VOID.eq(0L))
            .and(TXN.POSTED_ON.le(in.statementOn())));
    put(s, a, Entered.FEE, in.fee());
    put(s, a, Entered.INTEREST, in.interest());
    return detail(s.getId());
  }

  /** Replaces the details of an unfinished statement. */
  StatementDetail update(String uid, long version, StatementInput in) {
    lockForWrite();
    StatementRecord s = unfinished(uid, version);
    Acct a = account(ACCOUNT.ID.eq(s.getAccountId()));
    check(in, a, s.getId());
    String oldDate = s.getStatementOn();
    details(s, in);
    if (s.touched()) {
      s.update();
    }
    put(s, a, Entered.FEE, in.fee());
    put(s, a, Entered.INTEREST, in.interest());
    Entry adjustment = entry(s, Entered.ADJUSTMENT);
    if (adjustment != null
        && !oldDate.equals(in.statementOn())
        && adjustment.txn().postedOn().equals(oldDate)
        && adjustment.plain()
        && !adjustment.onAnother(s)) {
      // The adjustment is dated on the statement date.
      rewrite(
          a,
          adjustment.txn(),
          new StatementEntryInput(
              adjustment.txn().amountCents(), in.statementOn(), adjustment.categoryUid()));
    }
    return detail(s.getId());
  }

  /** Ticks and unticks transactions of the statement's account; all of them, or none. */
  StatementTicks tick(String uid, long version, List<String> tick, List<String> untick) {
    lockForWrite();
    StatementRecord s = unfinished(uid, version);
    Map<String, Record> found = byUid(s, tick, untick);
    List<Long> toTick = new ArrayList<>();
    for (int i = 0; i < tick.size(); i++) {
      Record t = named(found, tick.get(i), "tick", i);
      boolean mine = s.getId().equals(t.get(TXN.STATEMENT_ID));
      if (t.get(TXN.IS_VOID) == 1
          || (!mine
              && (t.get(TXN.STATEMENT_ID) != null
                  || RECONCILED.equals(t.get(TXN.CLEARED_STATE))))) {
        throw new ApiException(
            409, ErrorCode.STATEMENT_TXN_NOT_LISTED, Map.of("field", "tick[" + i + "]"));
      }
      if (!mine) {
        toTick.add(t.get(TXN.ID));
      }
    }
    List<Long> toUntick = new ArrayList<>();
    for (int i = 0; i < untick.size(); i++) {
      Record t = named(found, untick.get(i), "untick", i);
      if (s.getId().equals(t.get(TXN.STATEMENT_ID))) {
        toUntick.add(t.get(TXN.ID));
      }
    }
    for (List<Long> ids : chunks(toTick)) {
      tick(s, TXN.ID.in(ids));
    }
    for (List<Long> ids : chunks(toUntick)) {
      setState(TXN.ID.in(ids), UNCLEARED, null);
    }

    Map<String, Record> now = byUid(s, tick, untick);
    List<StatementTick> changed = new ArrayList<>(tick.size() + untick.size());
    for (List<String> uids : List.of(tick, untick)) {
      for (String u : uids) {
        Record t = now.get(u);
        changed.add(
            new StatementTick(
                u,
                s.getId().equals(t.get(TXN.STATEMENT_ID)),
                t.get(TXN.CLEARED_STATE),
                t.get(TXN.REVISION)));
      }
    }
    return new StatementTicks(summary(account(ACCOUNT.ID.eq(s.getAccountId())), s), changed);
  }

  /**
   * Works out which transactions are on the statement ({@link AutoBalance}) and, when there is one
   * answer, ticks those and no others. The fees and interest the statement entered are on it
   * whatever their date, as the user read them there, so they are never left out. The adjustment
   * can be: it stands for whatever did not match when it was entered.
   */
  StatementAutoBalance autoBalance(String uid, long version) {
    lockForWrite();
    StatementRecord s = unfinished(uid, version);
    Set<Long> onIt = new HashSet<>();
    Set<Long> ticked = new HashSet<>();
    List<AutoBalance.Item> items = new ArrayList<>();
    long needed = Math.subtractExact(s.getClosingBalanceCents(), s.getOpeningBalanceCents());
    for (Record t :
        dsl.select(TXN.ID, TXN.UID, TXN.POSTED_ON, TXN.AMOUNT_CENTS, TXN.STATEMENT_ID)
            .from(TXN)
            .where(listed(s))
            .orderBy(TXN.POSTED_ON, TXN.ID)
            .fetch()) {
      Long id = t.get(TXN.ID);
      if (t.get(TXN.STATEMENT_ID) != null) {
        ticked.add(id);
      }
      if (id.equals(s.getFeeTxnId()) || id.equals(s.getInterestTxnId())) {
        needed = Math.subtractExact(needed, t.get(TXN.AMOUNT_CENTS));
        onIt.add(id);
      } else if (t.get(TXN.POSTED_ON).compareTo(s.getStatementOn()) <= 0) {
        items.add(
            new AutoBalance.Item(
                id, t.get(TXN.UID), t.get(TXN.POSTED_ON), t.get(TXN.AMOUNT_CENTS)));
        onIt.add(id);
      }
    }
    AutoBalance.Result found = AutoBalance.find(items, LocalDate.parse(s.getStatementOn()), needed);

    String outcome = found.answers().isEmpty() ? NONE : CHOOSE;
    if (found.answers().size() == 1 && found.complete()) {
      outcome = TICKED;
      found.answers().get(0).forEach(i -> onIt.remove(i.id()));
      for (List<Long> ids : chunks(onIt.stream().filter(id -> !ticked.contains(id)).toList())) {
        tick(s, TXN.ID.in(ids));
      }
      for (List<Long> ids : chunks(ticked.stream().filter(id -> !onIt.contains(id)).toList())) {
        setState(TXN.ID.in(ids), UNCLEARED, null);
      }
    }
    return new StatementAutoBalance(
        outcome,
        found.complete(),
        found.answers().stream()
            .map(a -> new StatementAnswer(a.stream().map(AutoBalance.Item::uid).toList()))
            .toList(),
        detail(s.getId()));
  }

  /**
   * Makes the statement's one adjustment the whole difference there is without it, dated on the
   * statement date and ticked: enters it, changes it, or deletes it when none is needed.
   */
  StatementDetail adjust(String uid, long version, String categoryUid) {
    lockForWrite();
    StatementRecord s = unfinished(uid, version);
    requireCategory(categoryUid, "categoryUid");
    Acct a = account(ACCOUNT.ID.eq(s.getAccountId()));
    Long id = s.getAdjustmentTxnId();
    long needed =
        difference(s, sum(ticked(s).stream().filter(t -> !Objects.equals(t.id(), id)).toList()));
    // The adjustment is an amount like any other, which the API takes only up to a limit.
    if (!RequestBody.withinLimit(needed)) {
      throw RequestBody.badRequest("amountCents");
    }
    put(
        s,
        a,
        Entered.ADJUSTMENT,
        needed == 0 ? null : new StatementEntryInput(needed, s.getStatementOn(), categoryUid));
    Long now = s.getAdjustmentTxnId();
    if (now != null) {
      Entry e = entry(s, Entered.ADJUSTMENT);
      if (e.onAnother(s)) {
        throw locked(Entered.ADJUSTMENT);
      }
      if (e.txn().voided()) {
        dsl.update(TXN).set(TXN.IS_VOID, 0L).where(TXN.ID.eq(now)).execute();
      }
      if (!e.on(s)) {
        tick(s, TXN.ID.eq(now));
      }
    }
    return detail(s.getId());
  }

  /**
   * Finishes the statement: its ticked transactions become {@code reconciled}. Refused unless its
   * difference is zero, worked out here under the write lock.
   */
  StatementDetail finish(String uid, long version, long nowMs) {
    lockForWrite();
    StatementRecord s = unfinished(uid, version);
    if (difference(s, sum(ticked(s))) != 0) {
      throw conflict(ErrorCode.STATEMENT_NOT_BALANCED);
    }
    // One voided since it was ticked counts nowhere, so it is not on the statement; were it left
    // there, bringing it back would unbalance a finished statement.
    release(s, TXN.STATEMENT_ID.eq(s.getId()).and(TXN.IS_VOID.eq(1L)));
    setState(TXN.STATEMENT_ID.eq(s.getId()), RECONCILED, s.getId());
    s.setStatus(DONE);
    s.setFinishedAtMs(nowMs);
    s.update();
    return detail(s.getId());
  }

  /**
   * Removes the statement and undoes what it did: discards an unfinished one, or undoes the
   * account's latest finished one.
   *
   * @param confirmed as for {@link TxnStore#update}: what the statement entered may be a transfer
   *     by now, whose other side is deleted with it and can be reconciled in its own account
   * @return the uids of the other accounts' statements that this made unfinished
   */
  Set<String> delete(String uid, long version, Long confirmed) {
    lockForWrite();
    StatementRecord s = current(uid, version);
    if (DONE.equals(s.getStatus())
        && dsl.fetchExists(
            STATEMENT,
            STATEMENT
                .ACCOUNT_ID
                .eq(s.getAccountId())
                .and(STATEMENT.STATUS.eq(DONE))
                .and(STATEMENT.STATEMENT_ON.gt(s.getStatementOn())))) {
      throw conflict(ErrorCode.STATEMENT_NOT_LATEST);
    }
    // Undoing changes the statement's own transactions, which needs no more confirming.
    setState(TXN.STATEMENT_ID.eq(s.getId()), CLEARED, s.getId());
    List<String> entered = new ArrayList<>();
    for (Entered which : Entered.values()) {
      Entry e = entry(s, which);
      // One that another statement has ticked by now is that statement's.
      if (e != null && !e.onAnother(s)) {
        s.set(which.link, null);
        entered.add(e.txn().uid());
      }
    }
    if (!entered.isEmpty()) {
      s.update();
      txns.deleteAll(entered, confirmed);
    }
    release(s, TXN.STATEMENT_ID.eq(s.getId()));
    // Those it had unticked again: also cleared before it, and now on no statement.
    setState(
        TXN.ID
            .in(clearedBefore(s))
            .and(TXN.STATEMENT_ID.isNull())
            .and(TXN.CLEARED_STATE.eq(UNCLEARED)),
        CLEARED,
        null);
    dsl.deleteFrom(STATEMENT).where(STATEMENT.ID.eq(s.getId())).execute();
    return txns.madeUnfinished();
  }

  // ---- transactions changed elsewhere ----------------------------------------------------------

  /** The difference of each finished statement of the accounts given, by the statement's id. */
  public static Map<Long, Long> finishedDifferences(DSLContext dsl, Condition accounts) {
    Condition which =
        STATEMENT
            .STATUS
            .eq(DONE)
            .and(STATEMENT.ACCOUNT_ID.in(DSL.select(ACCOUNT.ID).from(ACCOUNT).where(accounts)));
    Map<Long, List<Ticked>> ticked =
        new StatementStore(dsl)
            .ticked(TXN.STATEMENT_ID.in(DSL.select(STATEMENT.ID).from(STATEMENT).where(which)));
    Map<Long, Long> out = new HashMap<>();
    for (StatementRecord s : dsl.selectFrom(STATEMENT).where(which).fetch()) {
      out.put(s.getId(), difference(s, sum(ticked.getOrDefault(s.getId(), List.of()))));
    }
    return out;
  }

  /**
   * Makes a finished statement unfinished again, as if postponed, because one of its transactions
   * has changed: the others are {@code cleared} and still ticked for it.
   */
  public static void makeUnfinished(DSLContext dsl, long id) {
    dsl.update(STATEMENT)
        .set(STATEMENT.STATUS, OPEN)
        .setNull(STATEMENT.FINISHED_AT_MS)
        .where(STATEMENT.ID.eq(id))
        .execute();
    new StatementStore(dsl).setState(TXN.STATEMENT_ID.eq(id), CLEARED, id);
  }

  /**
   * Takes transactions that are leaving their account off its statements altogether (D22): what
   * ticks them, the notes that they were cleared before, and the links to those a statement entered
   * itself. Their cleared state stays, and no statement is made unfinished here.
   */
  public static void leaveStatements(DSLContext dsl, Condition txns) {
    Select<Record1<Long>> ids = DSL.select(TXN.ID).from(TXN).where(txns);
    dsl.deleteFrom(STATEMENT_CLEARED_BEFORE)
        .where(STATEMENT_CLEARED_BEFORE.TXN_ID.in(ids))
        .execute();
    for (Entered e : Entered.values()) {
      dsl.update(STATEMENT).setNull(e.link).where(e.link.in(ids)).execute();
    }
    dsl.update(TXN)
        .setNull(TXN.STATEMENT_ID)
        .where(txns)
        .and(TXN.STATEMENT_ID.isNotNull())
        .execute();
  }

  // ---- the statement's own transactions --------------------------------------------------------

  /** Brings a transaction the statement enters in line with the details: null for none. */
  private void put(StatementRecord s, Acct a, Entered which, StatementEntryInput in) {
    Entry e = entry(s, which);
    if (e == null) {
      if (in != null) {
        TxnDetail made = txns.create(a.uid(), input(a, null, in));
        long id = dsl.select(TXN.ID).from(TXN).where(TXN.UID.eq(made.uid())).fetchSingle(TXN.ID);
        setState(TXN.ID.eq(id), CLEARED, s.getId());
        s.set(which.link, id);
        s.update();
      }
      return;
    }
    if (in != null && e.is(in)) {
      return;
    }
    if (e.onAnother(s) || !e.plain()) {
      throw locked(which);
    }
    if (in == null) {
      remove(s, which, e);
    } else {
      rewrite(a, e.txn(), in);
    }
  }

  private void remove(StatementRecord s, Entered which, Entry e) {
    s.set(which.link, null);
    s.update();
    txns.delete(e.txn().uid(), e.txn().version(), null);
  }

  private void rewrite(Acct a, TxnDetail t, StatementEntryInput in) {
    txns.update(t.uid(), t.version(), input(a, t, in), null);
  }

  /** A one-line transaction as entered, keeping what the user has since added to {@code t}. */
  private static TxnInput input(Acct a, TxnDetail t, StatementEntryInput in) {
    TxnSplitDetail line = t == null ? null : t.splits().get(0);
    return new TxnInput(
        null,
        in.postedOn(),
        t == null ? null : t.number(),
        t == null ? null : t.payeeUid(),
        null,
        t == null ? null : t.memo(),
        in.amountCents(),
        a.currency(),
        t == null ? CLEARED : t.clearedState(),
        t != null && t.voided(),
        null,
        List.of(
            new TxnSplitInput(
                line == null ? null : line.uid(),
                in.amountCents(),
                in.categoryUid(),
                line == null ? null : line.memo(),
                null,
                null,
                null,
                null)));
  }

  /** What the statement entered, or null when it entered none or it has been deleted since. */
  private Entry entry(StatementRecord s, Entered which) {
    Long id = s.get(which.link);
    if (id == null) {
      return null;
    }
    Record t = dsl.select(TXN.UID, TXN.STATEMENT_ID).from(TXN).where(TXN.ID.eq(id)).fetchSingle();
    return new Entry(txns.get(t.get(TXN.UID)), t.get(TXN.STATEMENT_ID));
  }

  // ---- helpers ---------------------------------------------------------------------------------

  /** Ticks the transactions, noting those that are {@code cleared} already, on no statement. */
  private void tick(StatementRecord s, Condition which) {
    dsl.insertInto(
            STATEMENT_CLEARED_BEFORE,
            STATEMENT_CLEARED_BEFORE.STATEMENT_ID,
            STATEMENT_CLEARED_BEFORE.TXN_ID)
        .select(
            DSL.select(DSL.val(s.getId()), TXN.ID)
                .from(TXN)
                .where(which)
                .and(TXN.CLEARED_STATE.eq(CLEARED))
                .and(TXN.STATEMENT_ID.isNull()))
        .onConflictDoNothing()
        .execute();
    setState(which, CLEARED, s.getId());
  }

  /** Takes the transactions off the statement, back to what they were before it. */
  private void release(StatementRecord s, Condition which) {
    setState(which.and(TXN.ID.in(clearedBefore(s))), CLEARED, null);
    setState(which, UNCLEARED, null);
  }

  private static Select<Record1<Long>> clearedBefore(StatementRecord s) {
    return DSL.select(STATEMENT_CLEARED_BEFORE.TXN_ID)
        .from(STATEMENT_CLEARED_BEFORE)
        .where(STATEMENT_CLEARED_BEFORE.STATEMENT_ID.eq(s.getId()));
  }

  private void setState(Condition which, String state, Long statementId) {
    dsl.update(TXN)
        .set(TXN.CLEARED_STATE, state)
        .set(TXN.STATEMENT_ID, statementId)
        .where(which)
        .execute();
  }

  /** The book's rules for a statement's details; {@code id} is null for a new one. */
  private void check(StatementInput in, Acct a, Long id) {
    AccountStore.requireEntryCurrency(in.currencyCode(), a.currency(), "currencyCode");
    if (!AccountStore.CREDIT_CARD.equals(a.kind())) {
      if (in.minimumPaymentCents() != null) {
        throw cardOnly("minimumPaymentCents", a);
      }
      if (in.paymentDueOn() != null) {
        throw cardOnly("paymentDueOn", a);
      }
    }
    Condition sameDate =
        STATEMENT.ACCOUNT_ID.eq(a.id()).and(STATEMENT.STATEMENT_ON.eq(in.statementOn()));
    if (id != null) {
      sameDate = sameDate.and(STATEMENT.ID.ne(id));
    }
    if (dsl.fetchExists(STATEMENT, sameDate)) {
      throw new ApiException(409, ErrorCode.CONFLICT, Map.of("field", "statementOn"));
    }
    if (in.fee() != null && in.fee().categoryUid() != null) {
      requireCategory(in.fee().categoryUid(), "fee.categoryUid");
    }
    if (in.interest() != null && in.interest().categoryUid() != null) {
      requireCategory(in.interest().categoryUid(), "interest.categoryUid");
    }
  }

  private static void details(StatementRecord s, StatementInput in) {
    TxnStore.put(s, STATEMENT.STATEMENT_ON, in.statementOn());
    TxnStore.put(s, STATEMENT.OPENING_BALANCE_CENTS, in.openingBalanceCents());
    TxnStore.put(s, STATEMENT.CLOSING_BALANCE_CENTS, in.closingBalanceCents());
    TxnStore.put(s, STATEMENT.MINIMUM_PAYMENT_CENTS, in.minimumPaymentCents());
    TxnStore.put(s, STATEMENT.PAYMENT_DUE_ON, in.paymentDueOn());
  }

  /** The statement, still at the version its editor read. */
  private StatementRecord current(String uid, long version) {
    StatementRecord s = statement(uid);
    if (version(s, ticked(s), enteredRevisions(List.of(s))) != version) {
      throw conflict(ErrorCode.STALE);
    }
    return s;
  }

  private StatementRecord unfinished(String uid, long version) {
    StatementRecord s = current(uid, version);
    if (!OPEN.equals(s.getStatus())) {
      throw conflict(ErrorCode.STATEMENT_FINISHED);
    }
    return s;
  }

  private StatementRecord statement(String uid) {
    StatementRecord s = dsl.fetchOne(STATEMENT, STATEMENT.UID.eq(uid));
    if (s == null) {
      throw notFound();
    }
    return s;
  }

  private Acct account(Condition which) {
    Acct a =
        dsl.select(
                ACCOUNT.ID, ACCOUNT.UID, ACCOUNT.KIND, ACCOUNT.CURRENCY_CODE, ACCOUNT.IS_VALUE_ONLY)
            .from(ACCOUNT)
            .where(which)
            .fetchOne(
                r -> new Acct(r.value1(), r.value2(), r.value3(), r.value4(), r.value5() == 1));
    if (a == null) {
      throw notFound();
    }
    return a;
  }

  private long reconciledBalance(long accountId) {
    return dsl.select(V_ACCOUNT_BALANCE.RECONCILED_BALANCE_CENTS)
        .from(V_ACCOUNT_BALANCE)
        .where(V_ACCOUNT_BALANCE.ACCOUNT_ID.eq(accountId))
        .fetchSingle(V_ACCOUNT_BALANCE.RECONCILED_BALANCE_CENTS);
  }

  /** The named transactions of the statement's account, by uid. */
  private Map<String, Record> byUid(StatementRecord s, List<String> tick, List<String> untick) {
    List<String> uids = new ArrayList<>(tick);
    uids.addAll(untick);
    Map<String, Record> out = new HashMap<>();
    for (List<String> part : chunks(uids)) {
      out.putAll(
          dsl.select(
                  TXN.ID, TXN.UID, TXN.STATEMENT_ID, TXN.CLEARED_STATE, TXN.IS_VOID, TXN.REVISION)
              .from(TXN)
              .where(TXN.UID.in(part))
              .and(TXN.ACCOUNT_ID.eq(s.getAccountId()))
              .fetchMap(TXN.UID));
    }
    return out;
  }

  private static Record named(Map<String, Record> found, String uid, String field, int i) {
    Record t = found.get(uid);
    if (t == null) {
      throw unknown(field + "[" + i + "]");
    }
    return t;
  }

  private void requireCategory(String uid, String field) {
    if (!dsl.fetchExists(CATEGORY, CATEGORY.UID.eq(uid))) {
      throw unknown(field);
    }
  }

  /** Takes the write lock before the version is read, as {@link TxnStore} does. */
  private void lockForWrite() {
    dsl.update(STATEMENT)
        .set(STATEMENT.STATUS, STATEMENT.STATUS)
        .where(DSL.falseCondition())
        .execute();
  }

  private static <T> List<List<T>> chunks(List<T> all) {
    List<List<T>> out = new ArrayList<>();
    for (int from = 0; from < all.size(); from += CHUNK) {
      out.add(all.subList(from, Math.min(from + CHUNK, all.size())));
    }
    return out;
  }

  private static ApiException notFound() {
    return new ApiException(404, ErrorCode.NOT_FOUND, Map.of());
  }

  private static ApiException conflict(ErrorCode code) {
    return new ApiException(409, code, Map.of());
  }

  private static ApiException unknown(String field) {
    return new ApiException(400, ErrorCode.UNKNOWN_REFERENCE, Map.of("field", field));
  }

  private static ApiException locked(Entered which) {
    return new ApiException(409, ErrorCode.STATEMENT_ENTRY_LOCKED, Map.of("field", which.field));
  }

  private static ApiException cardOnly(String field, Acct a) {
    return new ApiException(
        400, ErrorCode.ACCOUNT_FIELD_NOT_ALLOWED, Map.of("field", field, "kind", a.kind()));
  }
}
