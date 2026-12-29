package io.github.seud0nym.moneyredux.server.imports;

import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT;
import static io.github.seud0nym.moneyredux.server.db.Tables.CATEGORY;
import static io.github.seud0nym.moneyredux.server.db.Tables.CLASSIFICATION_VALUE;
import static io.github.seud0nym.moneyredux.server.db.Tables.IMPORT_RUN;
import static io.github.seud0nym.moneyredux.server.db.Tables.PAYEE;
import static io.github.seud0nym.moneyredux.server.db.Tables.PAYEE_ALIAS;
import static io.github.seud0nym.moneyredux.server.db.Tables.SCHEDULE;
import static io.github.seud0nym.moneyredux.server.db.Tables.SCHEDULE_SPLIT;
import static io.github.seud0nym.moneyredux.server.db.Tables.SECURITY;
import static io.github.seud0nym.moneyredux.server.db.Tables.SECURITY_PRICE;
import static io.github.seud0nym.moneyredux.server.db.Tables.SPLIT_CLASSIFICATION;
import static io.github.seud0nym.moneyredux.server.db.Tables.STATEMENT;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN_CLASSIFICATION;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN_SPLIT;

import io.github.seud0nym.moneyredux.server.CategoryStore;
import io.github.seud0nym.moneyredux.server.LotStore;
import io.github.seud0nym.moneyredux.server.StatementStore;
import io.github.seud0nym.moneyredux.server.TxnStore;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiPredicate;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.Table;
import org.jooq.TableField;
import org.jooq.impl.DSL;

/**
 * What a re-import removes of what was made in the app (docs/schema-design.md, D15): re-importing
 * the Money file puts the accounts that come from it back to what it says, so an entry made in the
 * app in one of them goes. Kept, it would leave the account at another balance than Money's, and
 * the same entry made in both would be there twice. So does a price the app holds for a security
 * from Money, which would give an investment account another value than Money's, and a statement
 * reconciled in the app, as what is cleared and reconciled in Money's accounts is Money's (D22).
 *
 * <p>Each row removed is counted by table, for the user to confirm and for the re-import's counts.
 */
final class AppEntries {

  /** The sources of the prices a Money import writes; any other price is the app's. */
  static final Set<String> MONEYS_PRICES = Set.of("import", "transaction");

  /** Well under SQLite's limit on bound values. */
  private static final int BATCH = 500;

  private final DSLContext db;
  private final Map<Table<?>, Long> removed = new LinkedHashMap<>();
  private long unfinishedStatements;

  AppEntries(DSLContext db) {
    this.db = db;
  }

  /** How many rows were removed, by table. */
  Map<Table<?>, Long> removed() {
    return removed;
  }

  /** How many finished statements of accounts made in the app were made unfinished again. */
  long unfinishedStatements() {
    return unfinishedStatements;
  }

  AppRemoval removal(List<String> appAccounts) {
    Map<String, Long> rows = new LinkedHashMap<>();
    long total = 0;
    for (Map.Entry<Table<?>, Long> e : removed.entrySet()) {
      if (e.getValue() > 0) {
        rows.put(e.getKey().getName(), e.getValue());
        total += e.getValue();
      }
    }
    return new AppRemoval(total, rows, unfinishedStatements, appAccounts);
  }

  private void count(Table<?> t, long n) {
    removed.merge(t, n, Long::sum);
  }

  /**
   * Removes the statements of an account from Money, finished or not, and the transactions,
   * valuations and schedules made in the app in one, whatever its currency. A transfer goes with
   * both its sides: one between such an account and one made in the app takes its line out of the
   * transaction in the other account too, and so does one the app made from an imported line, which
   * Money's own line then replaces. An investment transaction and its cash go together too, and
   * what it did to the tax lots is undone (D24). A transaction from Money that was moved to an
   * account made in the app stays, for the re-import to move it back, but leaves that account's
   * statements. A finished statement of an account made in the app that no longer balances is
   * unfinished again.
   */
  void removeFromMoneysAccounts() {
    // What was ticked for one is on none from here (the schema's ON DELETE SET NULL). Money's
    // cleared state comes back with Money's other values.
    count(
        STATEMENT,
        db.deleteFrom(STATEMENT).where(STATEMENT.ACCOUNT_ID.in(moneysAccounts())).execute());
    Map<Long, Long> before = finishedDifferences();
    StatementStore.leaveStatements(
        db,
        TXN.MNY_ID
            .isNotNull()
            .and(
                TXN.ACCOUNT_ID.in(
                    DSL.select(ACCOUNT.ID).from(ACCOUNT).where(ACCOUNT.MNY_ID.isNull()))));
    Set<Long> doomed =
        new LinkedHashSet<>(db.select(TXN.ID).from(TXN).where(inMoney()).fetchSet(TXN.ID));
    withTheirCash(doomed);
    removeOtherSides(doomed);
    // They follow from the transactions, so they are not counted.
    LotStore.removeApps(db, moneysAccounts());
    deleteTxns(doomed);
    finishedDifferences()
        .forEach(
            (statement, difference) -> {
              // One that did not balance before either, and has lost nothing, is left alone.
              if (difference != 0 && !difference.equals(before.get(statement))) {
                StatementStore.makeUnfinished(db, statement);
                unfinishedStatements++;
              }
            });

    // A schedule is in every account it names (as for an account's currency, D21).
    Condition fromMoney =
        SCHEDULE
            .ACCOUNT_ID
            .in(moneysAccounts())
            .or(
                SCHEDULE.ID.in(
                    DSL.select(SCHEDULE_SPLIT.SCHEDULE_ID)
                        .from(SCHEDULE_SPLIT)
                        .where(SCHEDULE_SPLIT.TRANSFER_ACCOUNT_ID.in(moneysAccounts()))));
    count(
        SCHEDULE, db.deleteFrom(SCHEDULE).where(SCHEDULE.MNY_ID.isNull().and(fromMoney)).execute());
  }

  /**
   * Removes the prices typed in the app, or downloaded by it, for a security from Money, whatever
   * the security's currency (issues #341 and #403). One on a day Money also has a price is left for
   * Money's to replace, which counts it as a replaced edit: the day is still priced, so nothing is
   * lost that the user must confirm. Prices of securities made in the app stay.
   *
   * @param inMoney whether Money has a price for a security, by its Money id, on a day
   */
  void removePrices(BiPredicate<Long, String> inMoney) {
    for (Record r :
        db.select(SECURITY.MNY_ID, SECURITY_PRICE.SECURITY_ID, SECURITY_PRICE.AS_OF)
            .from(SECURITY_PRICE)
            .join(SECURITY)
            .on(SECURITY.ID.eq(SECURITY_PRICE.SECURITY_ID))
            .where(SECURITY.MNY_ID.isNotNull())
            .and(SECURITY_PRICE.SOURCE.notIn(MONEYS_PRICES))
            .fetch()) {
      if (!inMoney.test(r.get(SECURITY.MNY_ID), r.get(SECURITY_PRICE.AS_OF))) {
        count(
            SECURITY_PRICE,
            db.deleteFrom(SECURITY_PRICE)
                .where(SECURITY_PRICE.SECURITY_ID.eq(r.get(SECURITY_PRICE.SECURITY_ID)))
                .and(SECURITY_PRICE.AS_OF.eq(r.get(SECURITY_PRICE.AS_OF)))
                .execute());
      }
    }
  }

  private Map<Long, Long> finishedDifferences() {
    return StatementStore.finishedDifferences(db, ACCOUNT.MNY_ID.isNull());
  }

  private static org.jooq.Select<org.jooq.Record1<Long>> moneysAccounts() {
    return DSL.select(ACCOUNT.ID).from(ACCOUNT).where(ACCOUNT.MNY_ID.isNotNull());
  }

  /** Made in the app, in an account from Money. */
  private static Condition inMoney() {
    return madeInApp().and(TXN.ACCOUNT_ID.in(moneysAccounts()));
  }

  /** No Money id, and not an opening balance a Money import wrote (which has none either: D8). */
  private static Condition madeInApp() {
    return TXN.MNY_ID
        .isNull()
        .and(
            DSL.not(
                TXN.KIND
                    .eq("opening")
                    .and(TXN.IMPORT_RUN_ID.isNotNull())
                    .and(
                        TXN.IMPORT_RUN_ID.in(
                            DSL.select(IMPORT_RUN.ID)
                                .from(IMPORT_RUN)
                                .where(IMPORT_RUN.SOURCE.eq("mny"))))));
  }

  /**
   * Adds the cash that the app wrote for an investment transaction that is going, or for one from
   * Money, whose own cash the re-import puts back. One in an account made in the app whose cash is
   * going stays, without cash: its units are that account's own, and others may have been sold of
   * them.
   */
  private void withTheirCash(Set<Long> doomed) {
    var activity = TXN.as("activity");
    for (Record r :
        db.select(TXN.ID, activity.ID, activity.MNY_ID)
            .from(TXN_SPLIT)
            .join(TXN)
            .on(TXN.ID.eq(TXN_SPLIT.TXN_ID))
            .join(activity)
            .on(activity.ID.eq(TXN_SPLIT.INVESTMENT_TXN_ID))
            .where(TXN.MNY_ID.isNull())
            .and(TXN.ID.ne(activity.ID))
            .fetch()) {
      long cash = r.get(TXN.ID);
      long of = r.get(activity.ID);
      if (r.get(activity.MNY_ID) != null || doomed.contains(of)) {
        doomed.add(cash);
      }
      if (doomed.contains(cash) && !doomed.contains(of)) {
        // It stays, and its version covers its cash.
        db.update(TXN).set(TXN.REVISION, TXN.REVISION.plus(1L)).where(TXN.ID.eq(of)).execute();
      }
    }
  }

  /**
   * The app's lines in accounts made in the app whose other side is going or is an imported line. A
   * transaction left with no line goes too; one with other lines keeps them, for their total.
   */
  private void removeOtherSides(Set<Long> doomed) {
    var line = TXN_SPLIT.as("line");
    var other = TXN_SPLIT.as("other");
    var otherTxn = TXN.as("other_txn");
    List<Long> lines = new ArrayList<>();
    Map<Long, Long> takenFrom = new LinkedHashMap<>();
    Map<Long, Long> linesOf = new LinkedHashMap<>();
    for (Record r :
        db.select(line.ID, line.TXN_ID, line.AMOUNT_CENTS, other.TXN_ID, otherTxn.MNY_ID)
            .from(line)
            .join(TXN)
            .on(TXN.ID.eq(line.TXN_ID))
            .join(other)
            .on(other.ID.eq(line.TRANSFER_SPLIT_ID))
            .join(otherTxn)
            .on(otherTxn.ID.eq(other.TXN_ID))
            .where(madeInApp())
            .fetch()) {
      long txn = r.get(line.TXN_ID);
      if (!doomed.contains(txn)
          && (r.get(otherTxn.MNY_ID) != null || doomed.contains(r.get(other.TXN_ID)))) {
        lines.add(r.get(line.ID));
        takenFrom.merge(txn, r.get(line.AMOUNT_CENTS), Math::addExact);
        linesOf.merge(txn, 1L, Long::sum);
      }
    }
    // Imported lines the app made transfers of: the link goes, the rest is put right as an edit.
    // That can leave the line as Money has it, so nothing later sees a change: the revision an
    // editor holds is moved here.
    var app = TXN_SPLIT.as("app");
    Condition linkedToApp =
        TXN_SPLIT
            .TXN_ID
            .in(DSL.select(TXN.ID).from(TXN).where(TXN.MNY_ID.isNotNull()))
            .and(
                TXN_SPLIT.TRANSFER_SPLIT_ID.in(
                    DSL.select(app.ID)
                        .from(app)
                        .join(TXN)
                        .on(TXN.ID.eq(app.TXN_ID))
                        .where(madeInApp())));
    db.update(TXN)
        .set(TXN.REVISION, TXN.REVISION.plus(1L))
        .where(TXN.ID.in(DSL.select(TXN_SPLIT.TXN_ID).from(TXN_SPLIT).where(linkedToApp)))
        .execute();
    db.update(TXN_SPLIT).setNull(TXN_SPLIT.TRANSFER_SPLIT_ID).where(linkedToApp).execute();
    for (int i = 0; i < lines.size(); i += BATCH) {
      db.deleteFrom(TXN_SPLIT)
          .where(TXN_SPLIT.ID.in(lines.subList(i, Math.min(lines.size(), i + BATCH))))
          .execute();
    }
    for (Map.Entry<Long, Long> e : takenFrom.entrySet()) {
      long txn = e.getKey();
      if (!db.fetchExists(TXN_SPLIT, TXN_SPLIT.TXN_ID.eq(txn))) {
        doomed.add(txn);
        continue;
      }
      long amount =
          db.select(TXN.AMOUNT_CENTS).from(TXN).where(TXN.ID.eq(txn)).fetchSingle(TXN.AMOUNT_CENTS);
      // Setting the amount, even to its own value, moves the revision an editor holds.
      db.update(TXN)
          .set(TXN.AMOUNT_CENTS, Math.subtractExact(amount, e.getValue()))
          .where(TXN.ID.eq(txn))
          .execute();
      count(TXN_SPLIT, linesOf.get(txn));
    }
  }

  private void deleteTxns(Set<Long> doomed) {
    List<Long> ids = List.copyOf(doomed);
    // The key from an activity's cash to the activity holds at the end of each statement, and the
    // two can be in different ones.
    for (int i = 0; i < ids.size(); i += BATCH) {
      db.deleteFrom(TXN_SPLIT)
          .where(TXN_SPLIT.INVESTMENT_TXN_ID.in(ids.subList(i, Math.min(ids.size(), i + BATCH))))
          .execute();
    }
    for (int i = 0; i < ids.size(); i += BATCH) {
      // The lines go by cascade; the deferred key between a transfer's sides holds at commit.
      count(
          TXN,
          db.deleteFrom(TXN)
              .where(TXN.ID.in(ids.subList(i, Math.min(ids.size(), i + BATCH))))
              .execute());
    }
  }

  /**
   * Merges a category made in the app into Money's, which has just taken its name and place:
   * everything that used it, subcategories included, is on Money's from here. A subcategory with
   * the name of one of Money's is merged into that one in the same way.
   *
   * @return false, with the merge left unfinished, when both of a pair have a system role
   */
  boolean mergeCategory(long from, long into) {
    Record app = db.select().from(CATEGORY).where(CATEGORY.ID.eq(from)).fetchSingle();
    Record moneys = db.select().from(CATEGORY).where(CATEGORY.ID.eq(into)).fetchSingle();
    String role = app.get(CATEGORY.ROLE);
    if (role != null && moneys.get(CATEGORY.ROLE) != null) {
      return false;
    }
    CategoryStore.moveReferences(db, from, into);
    for (Record child : db.select().from(CATEGORY).where(CATEGORY.PARENT_ID.eq(from)).fetch()) {
      Long same =
          db.select(CATEGORY.ID)
              .from(CATEGORY)
              .where(CATEGORY.PARENT_ID.eq(into))
              .and(CATEGORY.NAME.eq(child.get(CATEGORY.NAME)))
              .fetchOne(CATEGORY.ID);
      if (same == null) {
        db.update(CATEGORY)
            .set(CATEGORY.PARENT_ID, into)
            .set(CATEGORY.DEPTH, moneys.get(CATEGORY.DEPTH) + 1)
            .where(CATEGORY.ID.eq(child.get(CATEGORY.ID)))
            .execute();
      } else if (!mergeCategory(child.get(CATEGORY.ID), same)) {
        return false;
      }
    }
    count(CATEGORY, db.deleteFrom(CATEGORY).where(CATEGORY.ID.eq(from)).execute());
    // After the delete: a role belongs to one category at a time.
    if (role != null) {
      db.update(CATEGORY).set(CATEGORY.ROLE, role).where(CATEGORY.ID.eq(into)).execute();
    }
    return true;
  }

  /** As {@link #mergeCategory}, for a classification value: both in the same classification. */
  void mergeValue(long from, long into) {
    // An editor holding an affected transaction is refused: it changed (txn.revision).
    TxnStore.touchAll(
        db,
        DSL.select(TXN_CLASSIFICATION.TXN_ID)
            .from(TXN_CLASSIFICATION)
            .where(TXN_CLASSIFICATION.VALUE_ID.eq(from))
            .union(
                DSL.select(TXN_SPLIT.TXN_ID)
                    .from(SPLIT_CLASSIFICATION)
                    .join(TXN_SPLIT)
                    .on(TXN_SPLIT.ID.eq(SPLIT_CLASSIFICATION.SPLIT_ID))
                    .where(SPLIT_CLASSIFICATION.VALUE_ID.eq(from))));
    db.update(TXN_CLASSIFICATION)
        .set(TXN_CLASSIFICATION.VALUE_ID, into)
        .where(TXN_CLASSIFICATION.VALUE_ID.eq(from))
        .execute();
    db.update(SPLIT_CLASSIFICATION)
        .set(SPLIT_CLASSIFICATION.VALUE_ID, into)
        .where(SPLIT_CLASSIFICATION.VALUE_ID.eq(from))
        .execute();
    for (Record child :
        db.select()
            .from(CLASSIFICATION_VALUE)
            .where(CLASSIFICATION_VALUE.PARENT_ID.eq(from))
            .fetch()) {
      Long same =
          db.select(CLASSIFICATION_VALUE.ID)
              .from(CLASSIFICATION_VALUE)
              .where(CLASSIFICATION_VALUE.PARENT_ID.eq(into))
              .and(CLASSIFICATION_VALUE.NAME.eq(child.get(CLASSIFICATION_VALUE.NAME)))
              .fetchOne(CLASSIFICATION_VALUE.ID);
      if (same == null) {
        db.update(CLASSIFICATION_VALUE)
            .set(CLASSIFICATION_VALUE.PARENT_ID, into)
            .where(CLASSIFICATION_VALUE.ID.eq(child.get(CLASSIFICATION_VALUE.ID)))
            .execute();
      } else {
        mergeValue(child.get(CLASSIFICATION_VALUE.ID), same);
      }
    }
    count(
        CLASSIFICATION_VALUE,
        db.deleteFrom(CLASSIFICATION_VALUE).where(CLASSIFICATION_VALUE.ID.eq(from)).execute());
  }

  /**
   * Removes the payees, categories and classification values made in the app that nothing uses, so
   * near-duplicates of Money's do not build up. Subcategories and sub-values go before their
   * parents.
   */
  void removeUnused() {
    // A payee's name variations are part of it.
    removeUnused(PAYEE, PAYEE.ID, PAYEE.MNY_ID.isNull(), Set.of(PAYEE_ALIAS));
    // One with a role is the app's own, found by the role and not by what uses it.
    removeUnused(
        CATEGORY, CATEGORY.ID, CATEGORY.MNY_ID.isNull().and(CATEGORY.ROLE.isNull()), Set.of());
    removeUnused(
        CLASSIFICATION_VALUE,
        CLASSIFICATION_VALUE.ID,
        CLASSIFICATION_VALUE.MNY_ID.isNull(),
        Set.of());
  }

  private void removeUnused(Table<?> t, TableField<?, Long> id, Condition made, Set<Table<?>> own) {
    Set<Long> gone = new HashSet<>();
    boolean progress = true;
    while (progress) {
      progress = false;
      for (Record r : db.selectFrom(t).where(made).orderBy(id.desc()).fetch()) {
        if (!gone.contains(r.get(id)) && !Reimport.referenced(db, t, r, own)) {
          db.deleteFrom(t).where(id.eq(r.get(id))).execute();
          gone.add(r.get(id));
          count(t, 1);
          progress = true;
        }
      }
    }
  }
}
