package io.github.seud0nym.moneyredux.server.imports;

import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT;
import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT_KIND_DEFAULT;
import static io.github.seud0nym.moneyredux.server.db.Tables.BOOK;
import static io.github.seud0nym.moneyredux.server.db.Tables.BUDGET_LINE;
import static io.github.seud0nym.moneyredux.server.db.Tables.CATEGORY;
import static io.github.seud0nym.moneyredux.server.db.Tables.CLASSIFICATION;
import static io.github.seud0nym.moneyredux.server.db.Tables.CLASSIFICATION_VALUE;
import static io.github.seud0nym.moneyredux.server.db.Tables.CURRENCY;
import static io.github.seud0nym.moneyredux.server.db.Tables.IMPORT_RUN;
import static io.github.seud0nym.moneyredux.server.db.Tables.INSTITUTION;
import static io.github.seud0nym.moneyredux.server.db.Tables.PAYEE;
import static io.github.seud0nym.moneyredux.server.db.Tables.PAYEE_ALIAS;
import static io.github.seud0nym.moneyredux.server.db.Tables.SAVINGS_GOAL;
import static io.github.seud0nym.moneyredux.server.db.Tables.SCHEDULE;
import static io.github.seud0nym.moneyredux.server.db.Tables.SECURITY;
import static io.github.seud0nym.moneyredux.server.db.Tables.SPLIT_CLASSIFICATION;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN_CLASSIFICATION;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN_SPLIT;
import static io.github.seud0nym.moneyredux.server.db.Tables.V_ACCOUNT_BALANCE;

import io.github.seud0nym.moneyredux.common.log.Ident;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.Holdings;
import io.github.seud0nym.moneyredux.server.ScheduleStore;
import io.github.seud0nym.moneyredux.server.book.AccountNumberEnvelope;
import io.github.seud0nym.moneyredux.server.book.Uid;
import io.github.seud0nym.moneyredux.server.imports.ImportException.Reason;
import io.github.seud0nym.moneyredux.server.log.Code;
import io.github.seud0nym.moneyredux.server.log.Field;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.ToIntFunction;
import java.util.function.ToLongFunction;
import org.jooq.DSLContext;
import org.jooq.Table;
import org.jooq.impl.DSL;

/**
 * One import, inside the book's transaction: the core ledger, then investments ({@link
 * InvestmentWriter}), loans and schedules ({@link PlanWriter}) and the budget ({@link
 * BudgetWriter}); then every check.
 */
final class Writer {

  private static final Set<String> FORECAST_KINDS = Set.of("bank", "cash", "credit_card");

  /** A staged split line: its transaction and line number. */
  record SplitKey(long txnId, long splitNo) {}

  private final DSLContext db;
  private final Staged s;

  /** Account kind to its default {@code account_group.id}, read from the book being written. */
  private final Map<String, Long> accountGroups;

  private final Log log;
  private final EnumMap<ImportCount, Long> counts = new EnumMap<>(ImportCount.class);

  // Staging id to app id.
  private final Map<Long, Long> institutions = new HashMap<>();
  private final Map<Long, Long> accounts = new HashMap<>();
  private final Map<Long, Long> payees = new HashMap<>();
  private final Map<Long, Long> categories = new HashMap<>();
  private final Map<Long, String> categoryKinds = new HashMap<>();
  private final Map<Long, Long> classifications = new HashMap<>();
  private final Map<Long, Long> classificationBySlot = new HashMap<>();
  private final Map<Long, Long> values = new HashMap<>();
  private final Map<Long, Long> valueClassification = new HashMap<>();
  private final Map<Long, Long> txns = new HashMap<>();
  private final Map<SplitKey, Long> splits = new HashMap<>();

  private long runId;
  private long openingSplits;

  Writer(DSLContext db, Staged staged, Log log) {
    this.db = db;
    this.s = staged;
    this.accountGroups =
        db.select(ACCOUNT_KIND_DEFAULT.KIND, ACCOUNT_KIND_DEFAULT.ACCOUNT_GROUP_ID)
            .from(ACCOUNT_KIND_DEFAULT)
            .fetchMap(ACCOUNT_KIND_DEFAULT.KIND, ACCOUNT_KIND_DEFAULT.ACCOUNT_GROUP_ID);
    this.log = log;
    for (ImportCount c : ImportCount.values()) {
      counts.put(c, 0L);
    }
    counts.put(ImportCount.CATEGORY_GROUPING, (long) s.groupings().ids().size());
    counts.putAll(s.groupings().uses());
  }

  ImportResult run() {
    String base = db.select(BOOK.BASE_CURRENCY_CODE).from(BOOK).fetchOne(BOOK.BASE_CURRENCY_CODE);
    if (base == null) {
      throw new ImportException(Reason.NO_BOOK);
    }
    if (db.fetchExists(IMPORT_RUN, IMPORT_RUN.SOURCE.eq("mny"))) {
      throw new ImportException(Reason.ALREADY_IMPORTED);
    }
    // A Money import makes the whole ledger, so the book must have none yet (no starter
    // categories either: design section 7). Merging into an existing ledger is not supported.
    // Budget groups are not looked at: a new book may be seeded with them (design section 7).
    if (db.fetchExists(ACCOUNT)
        || db.fetchExists(CATEGORY)
        || db.fetchExists(PAYEE)
        || db.fetchExists(INSTITUTION)
        || db.fetchExists(CLASSIFICATION)
        || db.fetchExists(TXN)
        || db.fetchExists(SECURITY)
        || db.fetchExists(SCHEDULE)
        || db.fetchExists(BUDGET_LINE)
        || db.fetchExists(SAVINGS_GOAL)) {
      throw new ImportException(Reason.BOOK_NOT_EMPTY);
    }
    if (s.sourceIdentity() == null) {
      throw new ImportException(Reason.SOURCE_IDENTITY_MISSING);
    }
    s.checkSourceTimes();
    // Staging holds every amount in hundredths; the app stores the base currency's minor units.
    if (db.select(CURRENCY.MINOR_UNITS)
                .from(CURRENCY)
                .where(CURRENCY.CODE.eq(base))
                .fetchOne(CURRENCY.MINOR_UNITS)
            instanceof Long units
        && units != MnyImport.BASE_MINOR_UNITS) {
      throw new ImportException(Reason.BASE_CURRENCY_NOT_CENTS);
    }
    long startedAt = System.currentTimeMillis();
    runId =
        db.insertInto(IMPORT_RUN)
            .set(IMPORT_RUN.UID, Uid.next())
            .set(IMPORT_RUN.SOURCE, "mny")
            .set(IMPORT_RUN.SOURCE_VERSION, sourceVersion())
            .set(IMPORT_RUN.SOURCE_SAVED_AT_MS, s.sourceSavedAtMs())
            .set(IMPORT_RUN.SOURCE_EXTRACTED_AT_MS, s.extractedAtMs())
            .set(IMPORT_RUN.STARTED_AT_MS, startedAt)
            .set(IMPORT_RUN.STATUS, "running")
            .returning(IMPORT_RUN.ID)
            .fetchOne(IMPORT_RUN.ID);

    // D15: a later re-import must come from the same Money file.
    db.update(BOOK)
        .set(BOOK.MNY_IDENTITY, s.sourceIdentity())
        .set(BOOK.MNY_FILE_IDENTITY, s.sourceFileId())
        .execute();

    institutions();
    accounts(base);
    payees();
    categories();
    classifications();
    openingTxns();
    txns();
    transfers();
    splitTransfers();
    txnClassifications();
    Ctx ctx = new Ctx(db, log, runId, base, counts);
    InvestmentWriter investments = new InvestmentWriter(ctx, s, accounts, payees, splits);
    investments.write();
    PlanWriter plans = new PlanWriter(ctx, s, accounts, payees, categories, txns);
    plans.write();
    BudgetWriter budgets = new BudgetWriter(ctx, s, categories);
    budgets.write();

    checkBalances();
    if (!(checkCounts() & investments.counts() & plans.counts() & budgets.counts())) {
      throw new ImportException(Reason.COUNT_MISMATCH);
    }
    investments.checkHoldings();
    investments.checkAccountValues();
    plans.checkNextBills();
    cardPayments();
    checkViews();

    db.update(IMPORT_RUN)
        .set(IMPORT_RUN.STATUS, "done")
        .set(IMPORT_RUN.FINISHED_AT_MS, Math.max(startedAt, System.currentTimeMillis()))
        .set(IMPORT_RUN.COUNTS_JSON, countsJson())
        .where(IMPORT_RUN.ID.eq(runId))
        .execute();
    return new ImportResult(runId, counts);
  }

  private String sourceVersion() {
    String extractor = s.extractorVersion() == null ? "unknown" : s.extractorVersion();
    return "staging " + MnyImport.STAGING_VERSION + "; extractor " + extractor;
  }

  private void add(ImportCount c) {
    counts.merge(c, 1L, Long::sum);
  }

  private String countsJson() {
    StringBuilder b = new StringBuilder("{");
    for (Map.Entry<ImportCount, Long> e : counts.entrySet()) {
      if (b.length() > 1) {
        b.append(',');
      }
      b.append('"').append(e.getKey().key()).append("\":").append(e.getValue());
    }
    return b.append('}').toString();
  }

  // Institutions and accounts --------------------------------------------------------------------

  private void institutions() {
    for (Staged.Institution i : s.institutions()) {
      long id =
          db.insertInto(INSTITUTION)
              .set(INSTITUTION.UID, Uid.next())
              .set(INSTITUTION.NAME, i.name())
              .set(INSTITUTION.NOTES, i.notes())
              .set(INSTITUTION.MNY_ID, i.id())
              .returning(INSTITUTION.ID)
              .fetchOne(INSTITUTION.ID);
      institutions.put(i.id(), id);
      add(ImportCount.INSTITUTION);
      if (i.hidden()) {
        add(ImportCount.INSTITUTION_HIDDEN_NOT_STORED);
      }
    }
  }

  /**
   * The bank and cash accounts that hold an investment account's cash, by Money id. Money stores
   * them as ordinary accounts; they start out of the forecast.
   */
  private Set<Long> investmentCash() {
    Map<Long, String> kinds = new HashMap<>();
    Map<Long, Long> related = new HashMap<>();
    for (Staged.Account a : s.accounts()) {
      kinds.put(a.id(), a.kind());
      if (a.relatedId() != null) {
        related.put(a.id(), a.relatedId());
      }
    }
    Set<Long> out = new HashSet<>();
    Holdings.linkedCash(kinds, related).values().forEach(out::addAll);
    out.removeIf(id -> !Holdings.CASH_KINDS.contains(kinds.get(id)));
    return out;
  }

  private void accounts(String base) {
    // Asked of the book again: the user may have turned it off since the file was read.
    boolean keepFull = MnyImport.keepsFullAccountNumbers(db);
    Set<Long> investmentCash = investmentCash();
    for (Staged.Account a : s.accounts()) {
      Long group = accountGroups.get(a.kind());
      if (group == null) {
        add(ImportCount.ACCOUNT_WITHOUT_GROUP);
      }
      if (a.creditLimitCents() == null && a.srcLimitCents() != null && a.srcLimitCents() != 0) {
        add(ImportCount.ACCOUNT_LIMIT_DROPPED);
      }
      long id =
          db.insertInto(ACCOUNT)
              .set(ACCOUNT.UID, Uid.next())
              .set(ACCOUNT.NAME, a.name())
              .set(ACCOUNT.KIND, a.kind())
              .set(ACCOUNT.ACCOUNT_GROUP_ID, group)
              .set(
                  ACCOUNT.INSTITUTION_ID,
                  a.institutionId() == null ? null : institutions.get(a.institutionId()))
              .set(ACCOUNT.CURRENCY_CODE, base)
              .set(ACCOUNT.OPENED_ON, a.openedOn())
              .set(ACCOUNT.CLOSED_ON, a.closedOn())
              .set(ACCOUNT.IS_FAVOURITE, a.favourite() ? 1L : 0L)
              .set(
                  ACCOUNT.INCLUDE_IN_FORECAST,
                  FORECAST_KINDS.contains(a.kind()) && !investmentCash.contains(a.id()) ? 1L : 0L)
              .set(ACCOUNT.CREDIT_LIMIT_CENTS, a.creditLimitCents())
              .set(ACCOUNT.NOTES, a.notes())
              .set(ACCOUNT.ACCOUNT_NUMBER_LAST4, a.accountNumberLast4())
              .set(
                  ACCOUNT.ACCOUNT_NUMBER_SECRET,
                  keepFull && a.accountNumberFull() != null
                      ? AccountNumberEnvelope.seal(a.accountNumberFull())
                      : null)
              .set(ACCOUNT.MNY_ID, a.id())
              .returning(ACCOUNT.ID)
              .fetchOne(ACCOUNT.ID);
      accounts.put(a.id(), id);
      add(ImportCount.ACCOUNT);
      if (a.accountNumberLast4() != null) {
        add(ImportCount.ACCOUNT_NUMBER);
      } else if (a.accountNumberLocked()) {
        add(ImportCount.ACCOUNT_NUMBER_NOT_READ);
      }
    }
    // Second pass: a related account can come later in id order.
    for (Staged.Account a : s.accounts()) {
      if (a.relatedId() != null) {
        db.update(ACCOUNT)
            .set(ACCOUNT.RELATED_ACCOUNT_ID, accounts.get(a.relatedId()))
            .where(ACCOUNT.ID.eq(accounts.get(a.id())))
            .execute();
      }
    }
  }

  /**
   * The cards Money pays in full pay their statement balance (D20). Written after the next bills
   * are checked: the check compares them with Money's amounts, which the rule replaces. The rule
   * needs the day the statement closes, so without one the amount on the bill stands.
   */
  private void cardPayments() {
    for (Staged.Account a : s.accounts()) {
      if (a.paidInFull() && a.statementDay() != null) {
        db.update(ACCOUNT)
            .set(ACCOUNT.STATEMENT_DAY, a.statementDay())
            .set(ACCOUNT.PAYMENT_RULE, ScheduleStore.STATEMENT_BALANCE)
            .where(ACCOUNT.ID.eq(accounts.get(a.id())))
            .execute();
        add(ImportCount.CARD_PAID_IN_FULL);
      } else if (a.paidInFullWithNoDay()) {
        add(ImportCount.CARD_PAID_IN_FULL_NO_STATEMENT_DAY);
      }
    }
  }

  // Payees ---------------------------------------------------------------------------------------

  private void payees() {
    Map<Long, Staged.Payee> byId = new HashMap<>();
    for (Staged.Payee p : s.payees()) {
      byId.put(p.id(), p);
    }
    for (Staged.Payee p : s.payees()) {
      if (p.parentId() == null) {
        continue;
      }
      if (!p.hidden()) {
        throw stop(Reason.PAYEE_ALIAS_NOT_HIDDEN, p.id());
      }
      if (byId.get(p.parentId()).parentId() != null) {
        throw stop(Reason.PAYEE_ALIAS_NESTED, p.id());
      }
    }
    for (Staged.Txn t : s.txns()) {
      if (t.payeeId() != null && byId.get(t.payeeId()).parentId() != null) {
        throw stop(Reason.PAYEE_ALIAS_IN_USE, t.id());
      }
    }
    for (Staged.Payee p : s.payees()) {
      if (p.parentId() != null) {
        continue;
      }
      long id =
          db.insertInto(PAYEE)
              .set(PAYEE.UID, Uid.next())
              .set(PAYEE.NAME, p.name())
              .set(PAYEE.IS_HIDDEN, p.hidden() ? 1L : 0L)
              .set(PAYEE.MNY_ID, p.id())
              .returning(PAYEE.ID)
              .fetchOne(PAYEE.ID);
      payees.put(p.id(), id);
      add(ImportCount.PAYEE);
    }
    // Pattern, folded as the column's NOCASE folds it (ASCII letters only), to the staged payee it
    // is an alias of.
    Map<String, Long> owner = new HashMap<>();
    for (Staged.Payee p : s.payees()) {
      if (p.parentId() == null) {
        continue;
      }
      // Ownership first, so a variation under two payees stops the import even where one of
      // them adds nothing (it is that payee's own name).
      Long prior = owner.putIfAbsent(nocase(p.name()), p.parentId());
      if (prior != null && !prior.equals(p.parentId())) {
        throw stop(Reason.PAYEE_ALIAS_DUPLICATE, p.id());
      }
      if (nocase(p.name()).equals(nocase(byId.get(p.parentId()).name()))) {
        add(ImportCount.PAYEE_ALIAS_SAME_AS_NAME);
        continue;
      }
      if (prior != null) {
        add(ImportCount.PAYEE_ALIAS_REPEATED);
        continue;
      }
      db.insertInto(PAYEE_ALIAS)
          .set(PAYEE_ALIAS.UID, Uid.next())
          .set(PAYEE_ALIAS.PAYEE_ID, payees.get(p.parentId()))
          .set(PAYEE_ALIAS.MATCH_TYPE, "exact")
          .set(PAYEE_ALIAS.PATTERN, p.name())
          .set(PAYEE_ALIAS.PRIORITY, 0L)
          .execute();
      add(ImportCount.PAYEE_ALIAS);
    }
  }

  // Categories and classifications ---------------------------------------------------------------

  private void categories() {
    Map<Long, Staged.Category> byId = new HashMap<>();
    for (Staged.Category c : s.categories()) {
      byId.put(c.id(), c);
    }
    Map<Long, Integer> depth = new HashMap<>();
    for (Staged.Category c : s.categories()) {
      int d = 0;
      for (Long p = c.parentId(); p != null; p = byId.get(p).parentId()) {
        if (++d > 2) {
          throw stop(Reason.CATEGORY_TOO_DEEP, c.id());
        }
      }
      depth.put(c.id(), d);
    }
    Set<Long> valueIds = new HashSet<>();
    for (Staged.Value v : s.values()) {
      valueIds.add(v.id());
    }
    for (Staged.Category c : byDepth(s.categories(), Staged.Category::id, depth::get)) {
      if (valueIds.contains(c.id())) {
        add(ImportCount.CATEGORY_SKIPPED_CLASSIFICATION);
        continue;
      }
      Long parent = null;
      String kind = c.kind();
      if (c.parentId() != null) {
        parent = categories.get(c.parentId());
        if (parent == null) {
          throw stop(Reason.CATEGORY_SKIPPED_IN_USE, c.id());
        }
        kind = categoryKinds.get(c.parentId());
        if (!kind.equals(c.kind())) {
          add(ImportCount.CATEGORY_KIND_FROM_PARENT);
        }
      }
      long id =
          db.insertInto(CATEGORY)
              .set(CATEGORY.UID, Uid.next())
              .set(CATEGORY.PARENT_ID, parent)
              .set(CATEGORY.DEPTH, (long) depth.get(c.id()))
              .set(CATEGORY.KIND, kind)
              .set(CATEGORY.NAME, c.name())
              .set(CATEGORY.MNY_ID, c.id())
              .returning(CATEGORY.ID)
              .fetchOne(CATEGORY.ID);
      categories.put(c.id(), id);
      categoryKinds.put(c.id(), kind);
      add(ImportCount.CATEGORY);
    }
  }

  private void classifications() {
    Set<Long> slotless = new HashSet<>();
    for (Staged.Classification c : s.classifications()) {
      if (c.slot() == null) {
        slotless.add(c.id());
        add(ImportCount.CLASSIFICATION_WITHOUT_SLOT);
        continue;
      }
      long id =
          db.insertInto(CLASSIFICATION)
              .set(CLASSIFICATION.UID, Uid.next())
              .set(CLASSIFICATION.NAME, c.name())
              .set(CLASSIFICATION.SORT_ORDER, c.slot())
              .set(CLASSIFICATION.MNY_SLOT, c.slot())
              .set(CLASSIFICATION.MNY_ID, c.id())
              .returning(CLASSIFICATION.ID)
              .fetchOne(CLASSIFICATION.ID);
      classifications.put(c.id(), id);
      classificationBySlot.put(c.slot(), id);
      add(ImportCount.CLASSIFICATION);
    }

    // The slots each value is used in, on transactions and on split lines.
    Map<Long, Set<Long>> slotsUsed = new HashMap<>();
    for (Staged.TxnClass tc : s.txnClasses()) {
      slotsUsed.computeIfAbsent(tc.valueId(), k -> new TreeSet<>()).add(tc.slot());
    }
    for (Staged.SplitClass sc : s.splitClasses()) {
      slotsUsed.computeIfAbsent(sc.valueId(), k -> new TreeSet<>()).add(sc.slot());
    }
    Map<Long, Staged.Value> byId = new HashMap<>();
    Map<Long, Long> resolved = new HashMap<>();
    for (Staged.Value v : s.values()) {
      byId.put(v.id(), v);
      Long cls;
      if (v.classificationId() != null) {
        if (slotless.contains(v.classificationId())) {
          throw stop(Reason.CLASSIFICATION_NO_SLOT, v.id());
        }
        cls = classifications.get(v.classificationId());
      } else {
        Set<Long> used = slotsUsed.getOrDefault(v.id(), Set.of());
        cls = used.size() == 1 ? classificationBySlot.get(used.iterator().next()) : null;
        if (cls != null) {
          add(ImportCount.CLASSIFICATION_VALUE_FROM_SLOT);
        }
      }
      if (cls == null) {
        throw stop(Reason.CLASSIFICATION_VALUE_UNRESOLVED, v.id());
      }
      resolved.put(v.id(), cls);
    }
    Map<Long, Integer> depth = new HashMap<>();
    for (Staged.Value v : s.values()) {
      int d = 0;
      for (Long p = v.parentId(); p != null; p = byId.get(p).parentId()) {
        if (++d > s.values().size()) {
          throw stop(Reason.CLASSIFICATION_VALUE_UNRESOLVED, v.id());
        }
      }
      depth.put(v.id(), d);
    }
    for (Staged.Value v : byDepth(s.values(), Staged.Value::id, depth::get)) {
      long cls = resolved.get(v.id());
      Long parent = null;
      if (v.parentId() != null) {
        if (resolved.get(v.parentId()) != cls) {
          throw stop(Reason.CLASSIFICATION_VALUE_UNRESOLVED, v.id());
        }
        parent = values.get(v.parentId());
      }
      long id =
          db.insertInto(CLASSIFICATION_VALUE)
              .set(CLASSIFICATION_VALUE.UID, Uid.next())
              .set(CLASSIFICATION_VALUE.CLASSIFICATION_ID, cls)
              .set(CLASSIFICATION_VALUE.PARENT_ID, parent)
              .set(CLASSIFICATION_VALUE.NAME, v.name())
              .set(CLASSIFICATION_VALUE.MNY_ID, v.id())
              .returning(CLASSIFICATION_VALUE.ID)
              .fetchOne(CLASSIFICATION_VALUE.ID);
      values.put(v.id(), id);
      valueClassification.put(v.id(), cls);
      add(ImportCount.CLASSIFICATION_VALUE);
    }
  }

  /** Parents before children: by depth, then by Money id. */
  private static <T> List<T> byDepth(
      List<T> rows, ToLongFunction<T> id, ToIntFunction<Long> depth) {
    List<T> out = new ArrayList<>(rows);
    out.sort(
        Comparator.<T>comparingInt(r -> depth.applyAsInt(id.applyAsLong(r))).thenComparingLong(id));
    return out;
  }

  // Transactions ---------------------------------------------------------------------------------

  /** D8: one reconciled opening transaction per account with a non-zero opening balance. */
  private void openingTxns() {
    for (Staged.Account a : s.accounts()) {
      if (a.openingCents() == 0) {
        continue;
      }
      long id =
          db.insertInto(TXN)
              .set(TXN.UID, Uid.next())
              .set(TXN.ACCOUNT_ID, accounts.get(a.id()))
              .set(TXN.POSTED_ON, a.openedOn())
              .set(TXN.KIND, "opening")
              .set(TXN.AMOUNT_CENTS, a.openingCents())
              .set(TXN.CLEARED_STATE, "reconciled")
              .set(TXN.IMPORT_RUN_ID, runId)
              .returning(TXN.ID)
              .fetchOne(TXN.ID);
      insertSplit(id, 0, null, a.openingCents(), null);
      openingSplits++;
      add(ImportCount.OPENING_TXN);
    }
  }

  private void txns() {
    Map<Long, List<Staged.Split>> byTxn = splitsByTxn();
    for (Staged.Txn t : s.txns()) {
      long id =
          db.insertInto(TXN)
              .set(TXN.UID, Uid.next())
              .set(TXN.ACCOUNT_ID, accounts.get(t.accountId()))
              .set(TXN.POSTED_ON, t.postedOn())
              .set(TXN.KIND, "standard")
              .set(TXN.NUMBER, t.number())
              .set(TXN.PAYEE_ID, t.payeeId() == null ? null : payees.get(t.payeeId()))
              .set(TXN.MEMO, t.memo())
              .set(TXN.AMOUNT_CENTS, t.amountCents())
              .set(TXN.CLEARED_STATE, t.clearedState())
              .set(TXN.IS_VOID, t.isVoid() ? 1L : 0L)
              .set(TXN.IMPORT_RUN_ID, runId)
              .set(TXN.MNY_ID, t.id())
              .returning(TXN.ID)
              .fetchOne(TXN.ID);
      txns.put(t.id(), id);
      add(ImportCount.TXN);
      List<Staged.Split> lines = byTxn.getOrDefault(t.id(), List.of());
      if (t.transferTxnId() != null) {
        if (!lines.isEmpty()) {
          throw stop(Reason.TRANSFER_HAS_SPLITS, t.id());
        }
        // Staging keeps a transfer as two transaction rows; the app links one line on each side.
        splits.put(new SplitKey(t.id(), 0), insertSplit(id, 0, null, t.amountCents(), null));
        add(ImportCount.TRANSFER_SPLIT_SYNTHESISED);
        add(ImportCount.TXN_SPLIT);
        continue;
      }
      for (Staged.Split line : lines) {
        Long category = null;
        if (line.categoryId() != null) {
          category = categories.get(line.categoryId());
          if (category == null) {
            throw stop(Reason.CATEGORY_SKIPPED_IN_USE, t.id());
          }
        }
        splits.put(
            new SplitKey(t.id(), line.splitNo()),
            insertSplit(id, line.splitNo(), category, line.amountCents(), line.memo()));
        add(ImportCount.TXN_SPLIT);
      }
    }
  }

  private Map<Long, List<Staged.Split>> splitsByTxn() {
    Map<Long, List<Staged.Split>> byTxn = new TreeMap<>();
    for (Staged.Split line : s.splits()) {
      byTxn.computeIfAbsent(line.txnId(), k -> new ArrayList<>()).add(line);
    }
    return byTxn;
  }

  private long insertSplit(long txnId, long lineNo, Long categoryId, long amount, String memo) {
    return db.insertInto(TXN_SPLIT)
        .set(TXN_SPLIT.UID, Uid.next())
        .set(TXN_SPLIT.TXN_ID, txnId)
        .set(TXN_SPLIT.LINE_NO, lineNo)
        .set(TXN_SPLIT.AMOUNT_CENTS, amount)
        .set(TXN_SPLIT.CATEGORY_ID, categoryId)
        .set(TXN_SPLIT.MEMO, memo)
        .returning(TXN_SPLIT.ID)
        .fetchOne(TXN_SPLIT.ID);
  }

  private void transfers() {
    Map<Long, Staged.Txn> byId = new HashMap<>();
    for (Staged.Txn t : s.txns()) {
      byId.put(t.id(), t);
    }
    for (Staged.Txn t : s.txns()) {
      Long other = t.transferTxnId();
      if (other == null) {
        continue;
      }
      if (!Long.valueOf(t.id()).equals(byId.get(other).transferTxnId())) {
        throw stop(Reason.TRANSFER_UNPAIRED, t.id());
      }
      if (t.id() < other) {
        link(splits.get(new SplitKey(t.id(), 0)), splits.get(new SplitKey(other, 0)));
        add(ImportCount.TRANSFER_PAIR);
      }
    }
  }

  private void splitTransfers() {
    Map<Long, Staged.Txn> txnById = new HashMap<>();
    for (Staged.Txn t : s.txns()) {
      txnById.put(t.id(), t);
    }
    Map<SplitKey, Staged.Split> lineByKey = new HashMap<>();
    for (Staged.Split line : s.splits()) {
      lineByKey.put(new SplitKey(line.txnId(), line.splitNo()), line);
    }
    Map<Long, List<Staged.Split>> byTxn = splitsByTxn();
    Set<String> linked = new HashSet<>();
    for (Staged.SplitTransfer st : s.splitTransfers()) {
      SplitKey key = new SplitKey(st.txnId(), st.splitNo());
      if (lineByKey.get(key).categoryId() != null) {
        throw stop(Reason.SPLIT_TRANSFER_CATEGORISED, st.txnId());
      }
      Staged.Txn target = txnById.get(st.transferTxnId());
      List<Staged.Split> targetLines = byTxn.getOrDefault(target.id(), List.of());
      if (target.transferTxnId() != null
          || targetLines.size() != 1
          || targetLines.get(0).categoryId() != null
          || targetLines.get(0).amountCents() != target.amountCents()) {
        throw stop(Reason.SPLIT_TRANSFER_TARGET, target.id());
      }
      long a = splits.get(key);
      long b = splits.get(new SplitKey(target.id(), targetLines.get(0).splitNo()));
      // Two staged links can name the same pair (each side's line pointing at the other).
      if (linked.add(Math.min(a, b) + ":" + Math.max(a, b))) {
        link(a, b);
        add(ImportCount.SPLIT_TRANSFER_PAIR);
      }
    }
  }

  /** Points two split lines at each other (the key is deferred to commit). */
  private void link(long a, long b) {
    db.update(TXN_SPLIT).set(TXN_SPLIT.TRANSFER_SPLIT_ID, b).where(TXN_SPLIT.ID.eq(a)).execute();
    db.update(TXN_SPLIT).set(TXN_SPLIT.TRANSFER_SPLIT_ID, a).where(TXN_SPLIT.ID.eq(b)).execute();
  }

  private void txnClassifications() {
    for (Staged.TxnClass tc : s.txnClasses()) {
      long cls = slotClassification(tc.slot(), tc.valueId());
      db.insertInto(TXN_CLASSIFICATION)
          .set(TXN_CLASSIFICATION.TXN_ID, txns.get(tc.txnId()))
          .set(TXN_CLASSIFICATION.CLASSIFICATION_ID, cls)
          .set(TXN_CLASSIFICATION.VALUE_ID, values.get(tc.valueId()))
          .execute();
      add(ImportCount.TXN_CLASSIFICATION);
    }
    for (Staged.SplitClass sc : s.splitClasses()) {
      long cls = slotClassification(sc.slot(), sc.valueId());
      db.insertInto(SPLIT_CLASSIFICATION)
          .set(SPLIT_CLASSIFICATION.SPLIT_ID, splits.get(new SplitKey(sc.txnId(), sc.splitNo())))
          .set(SPLIT_CLASSIFICATION.CLASSIFICATION_ID, cls)
          .set(SPLIT_CLASSIFICATION.VALUE_ID, values.get(sc.valueId()))
          .execute();
      add(ImportCount.SPLIT_CLASSIFICATION);
    }
  }

  /** The classification of a slot, which must be the value's own. */
  private long slotClassification(long slot, long valueId) {
    Long cls = classificationBySlot.get(slot);
    if (cls == null || !cls.equals(valueClassification.get(valueId))) {
      throw stop(Reason.CLASSIFICATION_VALUE_UNRESOLVED, valueId);
    }
    return cls;
  }

  // Checks (design 6.2) --------------------------------------------------------------------------

  private void checkBalances() {
    Map<Long, Long> app =
        db.select(V_ACCOUNT_BALANCE.ACCOUNT_ID, V_ACCOUNT_BALANCE.BALANCE_CENTS)
            .from(V_ACCOUNT_BALANCE)
            .fetchMap(V_ACCOUNT_BALANCE.ACCOUNT_ID, V_ACCOUNT_BALANCE.BALANCE_CENTS);
    long wrong = 0;
    Long first = null;
    for (Staged.Account a : s.accounts()) {
      if (!s.balances().get(a.id()).equals(app.get(accounts.get(a.id())))) {
        wrong++;
        first = first == null ? a.id() : first;
      }
    }
    if (wrong > 0) {
      log.event(Code.IMPORT_CHECK_FAILED)
          .with(Field.CHECK, Ident.of("v_account_balance", 1))
          .with(Field.COUNT, wrong)
          .with(Field.MNY_ID, first)
          .emit();
      throw new ImportException(Reason.BALANCE_MISMATCH);
    }
  }

  /** The core ledger's row counts against staging's; logs each table that differs. */
  private boolean checkCounts() {
    long stagedTopPayees = s.payees().stream().filter(p -> p.parentId() == null).count();
    long stagedVariations = s.payees().size() - stagedTopPayees;
    long stagedSlotted = s.classifications().stream().filter(c -> c.slot() != null).count();
    long synthesised = counts.get(ImportCount.TRANSFER_SPLIT_SYNTHESISED);
    var runTxns = TXN.IMPORT_RUN_ID.eq(runId);
    boolean ok =
        same(
                INSTITUTION,
                s.institutions().size(),
                db.fetchCount(INSTITUTION, INSTITUTION.MNY_ID.isNotNull()))
            & same(ACCOUNT, s.accounts().size(), db.fetchCount(ACCOUNT, ACCOUNT.MNY_ID.isNotNull()))
            & same(PAYEE, stagedTopPayees, db.fetchCount(PAYEE, PAYEE.MNY_ID.isNotNull()))
            & same(
                PAYEE_ALIAS,
                stagedVariations
                    - counts.get(ImportCount.PAYEE_ALIAS_SAME_AS_NAME)
                    - counts.get(ImportCount.PAYEE_ALIAS_REPEATED),
                db.fetchCount(
                    PAYEE_ALIAS.join(PAYEE).on(PAYEE.ID.eq(PAYEE_ALIAS.PAYEE_ID)),
                    PAYEE.MNY_ID.isNotNull()))
            & same(
                CATEGORY,
                s.categories().size() - counts.get(ImportCount.CATEGORY_SKIPPED_CLASSIFICATION),
                db.fetchCount(CATEGORY, CATEGORY.MNY_ID.isNotNull()))
            & same(
                CLASSIFICATION,
                stagedSlotted,
                db.fetchCount(CLASSIFICATION, CLASSIFICATION.MNY_ID.isNotNull()))
            & same(
                CLASSIFICATION_VALUE,
                s.values().size(),
                db.fetchCount(CLASSIFICATION_VALUE, CLASSIFICATION_VALUE.MNY_ID.isNotNull()))
            & same(
                TXN,
                s.txns().size()
                    + counts.get(ImportCount.OPENING_TXN)
                    + s.investments().txns().size(),
                db.fetchCount(TXN, runTxns))
            & same(
                TXN_SPLIT,
                s.splits().size() + synthesised + openingSplits,
                db.fetchCount(TXN_SPLIT.join(TXN).on(TXN.ID.eq(TXN_SPLIT.TXN_ID)), runTxns))
            & same(
                TXN_CLASSIFICATION,
                s.txnClasses().size(),
                db.fetchCount(
                    TXN_CLASSIFICATION.join(TXN).on(TXN.ID.eq(TXN_CLASSIFICATION.TXN_ID)), runTxns))
            & same(
                SPLIT_CLASSIFICATION,
                s.splitClasses().size(),
                db.fetchCount(
                    SPLIT_CLASSIFICATION
                        .join(TXN_SPLIT)
                        .on(TXN_SPLIT.ID.eq(SPLIT_CLASSIFICATION.SPLIT_ID))
                        .join(TXN)
                        .on(TXN.ID.eq(TXN_SPLIT.TXN_ID)),
                    runTxns));
    return ok;
  }

  private boolean same(Table<?> table, long staged, long app) {
    if (staged == app) {
      return true;
    }
    log.event(Code.IMPORT_CHECK_FAILED)
        .with(Field.CHECK, Ident.of(table.getName(), 1))
        .with(Field.COUNT, Math.abs(staged - app))
        .emit();
    return false;
  }

  /**
   * Every check view of the app schema ({@code v_chk_*}) must return no rows. The views are found
   * by name in {@code sqlite_master} rather than listed from the generated classes, deliberately: a
   * check view added by a later migration is then checked without a change here.
   */
  private void checkViews() {
    checkViews(db, log);
  }

  /**
   * Every check view of the app schema ({@code v_chk_*}) must return no rows; logs each that does.
   *
   * @throws ImportException {@code CHECK_FAILED}
   */
  static void checkViews(DSLContext db, Log log) {
    List<String> views =
        db.select(DSL.field(DSL.name("name"), String.class))
            .from(DSL.table(DSL.name("sqlite_master")))
            .where(DSL.field(DSL.name("type"), String.class).eq("view"))
            .orderBy(DSL.field(DSL.name("name")))
            .fetch(0, String.class);
    boolean ok = true;
    int n = 0;
    for (String view : views) {
      n++;
      if (!view.startsWith("v_chk_")) {
        continue;
      }
      int rows = db.fetchCount(DSL.table(DSL.name(view)));
      if (rows > 0) {
        ok = false;
        log.event(Code.IMPORT_CHECK_FAILED)
            .with(Field.CHECK, Ident.of(view, n))
            .with(Field.COUNT, rows)
            .emit();
      }
    }
    if (!ok) {
      throw new ImportException(Reason.CHECK_FAILED);
    }
  }

  /** SQLite's NOCASE: ASCII letters folded, everything else as is. */
  private static String nocase(String text) {
    StringBuilder b = new StringBuilder(text.length());
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      b.append(c >= 'A' && c <= 'Z' ? (char) (c + ('a' - 'A')) : c);
    }
    return b.toString();
  }

  private ImportException stop(Reason reason, long mnyId) {
    return new ImportException(reason, null, mnyId);
  }
}
