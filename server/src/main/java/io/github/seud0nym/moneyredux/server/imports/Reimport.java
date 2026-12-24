package io.github.seud0nym.moneyredux.server.imports;

import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT;
import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT_GROUP;
import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT_KIND_DEFAULT;
import static io.github.seud0nym.moneyredux.server.db.Tables.BOOK;
import static io.github.seud0nym.moneyredux.server.db.Tables.BUDGET_GROUP;
import static io.github.seud0nym.moneyredux.server.db.Tables.BUDGET_LINE;
import static io.github.seud0nym.moneyredux.server.db.Tables.BUDGET_LINE_MONTH;
import static io.github.seud0nym.moneyredux.server.db.Tables.CATEGORY;
import static io.github.seud0nym.moneyredux.server.db.Tables.CLASSIFICATION;
import static io.github.seud0nym.moneyredux.server.db.Tables.CLASSIFICATION_VALUE;
import static io.github.seud0nym.moneyredux.server.db.Tables.CURRENCY;
import static io.github.seud0nym.moneyredux.server.db.Tables.IMPORT_RUN;
import static io.github.seud0nym.moneyredux.server.db.Tables.INSTITUTION;
import static io.github.seud0nym.moneyredux.server.db.Tables.INVESTMENT_LOT;
import static io.github.seud0nym.moneyredux.server.db.Tables.INVESTMENT_TXN;
import static io.github.seud0nym.moneyredux.server.db.Tables.LOAN;
import static io.github.seud0nym.moneyredux.server.db.Tables.LOAN_RATE;
import static io.github.seud0nym.moneyredux.server.db.Tables.LOT_DISPOSAL;
import static io.github.seud0nym.moneyredux.server.db.Tables.PAYEE;
import static io.github.seud0nym.moneyredux.server.db.Tables.PAYEE_ALIAS;
import static io.github.seud0nym.moneyredux.server.db.Tables.SAVINGS_GOAL;
import static io.github.seud0nym.moneyredux.server.db.Tables.SCHEDULE;
import static io.github.seud0nym.moneyredux.server.db.Tables.SCHEDULE_SPLIT;
import static io.github.seud0nym.moneyredux.server.db.Tables.SECURITY;
import static io.github.seud0nym.moneyredux.server.db.Tables.SECURITY_PRICE;
import static io.github.seud0nym.moneyredux.server.db.Tables.SPLIT_CLASSIFICATION;
import static io.github.seud0nym.moneyredux.server.db.Tables.STATEMENT;
import static io.github.seud0nym.moneyredux.server.db.Tables.STATEMENT_CLEARED_BEFORE;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN_CLASSIFICATION;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN_SPLIT;
import static io.github.seud0nym.moneyredux.server.db.Tables.USER_FORECAST_ACCOUNT;

import io.github.seud0nym.moneyredux.common.log.Ident;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.Uid;
import io.github.seud0nym.moneyredux.server.db.DefaultSchema;
import io.github.seud0nym.moneyredux.server.db.tables.records.CategoryRecord;
import io.github.seud0nym.moneyredux.server.imports.ImportException.Reason;
import io.github.seud0nym.moneyredux.server.log.Code;
import io.github.seud0nym.moneyredux.server.log.Field;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Predicate;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.ForeignKey;
import org.jooq.Record;
import org.jooq.Table;
import org.jooq.TableField;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;

/**
 * A re-import of the Money file a book was imported from (docs/schema-design.md, D15): Money wins.
 *
 * <p>The staging file is first imported in full into a book in memory, by the same {@link Writer}
 * and with the same checks as a first import. That fresh book is what Money holds now. The real
 * book is then brought to match it, table by table, in one transaction:
 *
 * <ul>
 *   <li>Rows are matched by table and key. An imported row's key is its Money id ({@code mny_id});
 *       an account's opening transaction (which has none) is keyed by its account; a row of a child
 *       table (a split line, a loan's rates, a budget line's months...) by its parent's key and its
 *       place in the parent (line number, month, date...).
 *   <li>First, what was made in the app and would leave an account from Money saying anything but
 *       what Money says is removed ({@link AppEntries}). The accounts made only in the app, and
 *       what is in them, are left alone.
 *   <li>A row in Money and not in the book is inserted; one in both that differs is updated to
 *       Money's values; one in the book and gone from Money is deleted, or hidden when rows made in
 *       the app still use it and its table can hide rows. Any other row still in use stops the
 *       re-import ({@code DELETED_ROW_IN_USE}).
 *   <li>Every column of an imported row is Money's, except the few the app owns ({@code appOwned}
 *       below: settings Money does not hold, such as an account's group). Those are kept. A
 *       transaction's schedule link and how a card is paid are the app's too, but where the book
 *       has none they are filled from Money's.
 *   <li>Money's two category headings, INCOME and EXPENSE, are taken out of a book that still has
 *       them as categories, and what is under them moves to the top level ({@link BookGroupings}).
 *   <li>A row updated or deleted that was edited in the app since the previous import ({@code
 *       updated_at_ms} later than that run's finish) is counted as a replaced app edit.
 *   <li>A transaction whose header or lines change moves on its revision, the version an editor
 *       holds: a header update by the {@code txn_updated} trigger, a change to its lines here
 *       ({@link #moveRevisions}). Moving the revision alone stamps nothing.
 * </ul>
 *
 * <p>Afterwards the book's imported rows are compared with the fresh book's again, and the check
 * views are run. Any difference stops the re-import and the book is left as it was. So does
 * anything removed that was made in the app, unless the user has confirmed that many rows ({@code
 * APP_ENTRIES_NOT_CONFIRMED}): found only here, so the user is told exactly what goes.
 *
 * <p>Logs carry counts, table names and Money ids only.
 */
final class Reimport {

  /**
   * A transaction's link to the schedule occurrence it paid: the app's, but filled from Money's
   * where the book has none ({@link #fillScheduleLinks}), never copied on insert (the fresh book's
   * schedule ids are not the book's).
   */
  private static final Set<TableField<?, ?>> SCHEDULE_LINK =
      Set.of(TXN.SCHEDULE_ID, TXN.SCHEDULE_OCCURRENCE_ON);

  /** A placeholder for a unique text column, while rows swap or reuse values. */
  private static final String PLACEHOLDER = "~reimport~";

  /** How one table is matched and written. */
  private static final class Spec {
    final Table<?> table;

    /** The surrogate key {@code id}, or null for a table keyed by its parent. */
    final TableField<?, Long> id;

    Table<?> parent;
    TableField<?, Long> parentField;

    /** A child row's place in its parent; null when a parent has at most one. */
    BiFunction<Side, Record, String> place;

    /** Whether a child row's place is its position among its parent's rows. */
    boolean ordinal;

    /** Column to the table it refers to. Compared by the referred row's key, not its id. */
    final Map<TableField<?, ?>, Table<?>> refs = new LinkedHashMap<>();

    /** References to the same table, written once every row is: transfer links. */
    final Set<TableField<?, ?>> late = new LinkedHashSet<>();

    /** Columns Money does not hold: set on insert, then the app's. */
    final Set<TableField<?, ?>> appOwned = new HashSet<>();

    /** Unique columns, given a placeholder while rows change. */
    final List<TableField<?, ?>> unique = new ArrayList<>();

    /** {@code is_hidden}, for a table whose rows gone from Money can be hidden. */
    TableField<?, Long> hidden;

    /** For a child table that also holds rows from elsewhere: the rows the import owns. */
    Predicate<Record> ownedOnly;

    /** Money's columns, in table order, without the late ones. */
    List<TableField<?, ?>> compared;

    @SuppressWarnings("unchecked")
    Spec(Table<?> table) {
      this.table = table;
      this.id = (TableField<?, Long>) table.field("id");
    }

    Spec child(
        TableField<?, Long> parentField, Table<?> parent, BiFunction<Side, Record, String> place) {
      this.parent = parent;
      this.parentField = parentField;
      this.place = place;
      refs.put(parentField, parent);
      return this;
    }

    Spec ref(TableField<?, ?> field, Table<?> to) {
      refs.put(field, to);
      return this;
    }

    Spec late(TableField<?, ?> field) {
      refs.put(field, table);
      late.add(field);
      return this;
    }

    Spec appOwned(TableField<?, ?>... fields) {
      appOwned.addAll(List.of(fields));
      return this;
    }

    Spec unique(TableField<?, ?>... fields) {
      unique.addAll(List.of(fields));
      return this;
    }

    Spec hidden(TableField<?, Long> field) {
      hidden = field;
      return this;
    }

    Spec done() {
      Set<String> skip =
          Set.of(
              "id", "uid", "created_at_ms", "updated_at_ms", "revision", "mny_id", "import_run_id");
      List<TableField<?, ?>> cols = new ArrayList<>();
      for (org.jooq.Field<?> f : table.fields()) {
        TableField<?, ?> tf = (TableField<?, ?>) f;
        if (!skip.contains(f.getName()) && !appOwned.contains(tf) && !late.contains(tf)) {
          cols.add(tf);
        }
      }
      compared = List.copyOf(cols);
      return this;
    }

    boolean isChild() {
      return parent != null;
    }

    String name() {
      return table.getName();
    }
  }

  /**
   * Every table a Money import writes, each after the tables it refers to (references to its own
   * table aside).
   */
  private static final List<Spec> SPECS =
      List.of(
          new Spec(INSTITUTION)
              .appOwned(INSTITUTION.WEBSITE, INSTITUTION.PHONE, INSTITUTION.CONTACT_NAME)
              .unique(INSTITUTION.NAME)
              .done(),
          new Spec(ACCOUNT)
              .ref(ACCOUNT.INSTITUTION_ID, INSTITUTION)
              .late(ACCOUNT.RELATED_ACCOUNT_ID)
              .appOwned(
                  ACCOUNT.ACCOUNT_GROUP_ID,
                  ACCOUNT.INCLUDE_IN_FORECAST,
                  ACCOUNT.SORT_ORDER,
                  ACCOUNT.IS_VALUE_ONLY,
                  ACCOUNT.ACCOUNT_NUMBER_LAST4,
                  ACCOUNT.ACCOUNT_NUMBER_SECRET,
                  ACCOUNT.MINIMUM_PAYMENT_CENTS,
                  ACCOUNT.PAYMENT_DUE_DAY,
                  ACCOUNT.STATEMENT_DAY,
                  ACCOUNT.PAYMENT_RULE,
                  ACCOUNT.ANNUAL_RATE_E6,
                  ACCOUNT.LOYALTY_PROGRAM_ID)
              .unique(ACCOUNT.NAME)
              .done(),
          // Parents before children: the import writes them in that order, so in id order.
          new Spec(CATEGORY)
              .ref(CATEGORY.PARENT_ID, CATEGORY)
              .appOwned(
                  CATEGORY.EXPENSE_TYPE,
                  CATEGORY.IS_TAX_RELATED,
                  CATEGORY.IS_HIDDEN,
                  CATEGORY.ROLE,
                  CATEGORY.SORT_ORDER)
              .unique(CATEGORY.NAME)
              .hidden(CATEGORY.IS_HIDDEN)
              .done(),
          new Spec(PAYEE)
              .appOwned(PAYEE.DEFAULT_CATEGORY_ID, PAYEE.NOTES)
              .hidden(PAYEE.IS_HIDDEN)
              .done(),
          new Spec(PAYEE_ALIAS)
              .child(
                  PAYEE_ALIAS.PAYEE_ID,
                  PAYEE,
                  (s, r) -> r.get(PAYEE_ALIAS.MATCH_TYPE) + "#" + r.get(PAYEE_ALIAS.PATTERN))
              .unique(PAYEE_ALIAS.PATTERN)
              .done(),
          new Spec(CLASSIFICATION).unique(CLASSIFICATION.NAME, CLASSIFICATION.MNY_SLOT).done(),
          new Spec(CLASSIFICATION_VALUE)
              .ref(CLASSIFICATION_VALUE.CLASSIFICATION_ID, CLASSIFICATION)
              .ref(CLASSIFICATION_VALUE.PARENT_ID, CLASSIFICATION_VALUE)
              .appOwned(CLASSIFICATION_VALUE.IS_HIDDEN)
              .unique(CLASSIFICATION_VALUE.NAME)
              .hidden(CLASSIFICATION_VALUE.IS_HIDDEN)
              .done(),
          new Spec(SECURITY)
              .appOwned(
                  SECURITY.EXCHANGE, SECURITY.IS_TAX_EXEMPT, SECURITY.MATURITY_ON, SECURITY.NOTES)
              .hidden(SECURITY.IS_HIDDEN)
              .done(),
          // Prices from Money only, from its price list or a security's latest transaction. The
          // app's
          // own (typed or downloaded) are not matched: AppEntries.removePrices removes them.
          withOwned(
              new Spec(SECURITY_PRICE)
                  .child(
                      SECURITY_PRICE.SECURITY_ID,
                      SECURITY,
                      (s, r) -> String.valueOf(r.get(SECURITY_PRICE.AS_OF)))
                  .done(),
              r -> AppEntries.MONEYS_PRICES.contains(r.get(SECURITY_PRICE.SOURCE))),
          new Spec(TXN)
              .ref(TXN.ACCOUNT_ID, ACCOUNT)
              .ref(TXN.PAYEE_ID, PAYEE)
              .appOwned(TXN.EXTERNAL_ID, TXN.SCHEDULE_ID, TXN.SCHEDULE_OCCURRENCE_ON)
              .done(),
          new Spec(INVESTMENT_TXN)
              .child(INVESTMENT_TXN.TXN_ID, TXN, null)
              .ref(INVESTMENT_TXN.SECURITY_ID, SECURITY)
              .ref(INVESTMENT_TXN.CATEGORY_ID, CATEGORY)
              .late(INVESTMENT_TXN.TRANSFER_TXN_ID)
              // Money's lot type is not known, so not imported (INVESTMENT_LOT_TYPE_DROPPED).
              .appOwned(INVESTMENT_TXN.LOT_METHOD)
              .done(),
          new Spec(TXN_SPLIT)
              .child(TXN_SPLIT.TXN_ID, TXN, (s, r) -> String.valueOf(r.get(TXN_SPLIT.LINE_NO)))
              .ref(TXN_SPLIT.CATEGORY_ID, CATEGORY)
              .ref(TXN_SPLIT.INVESTMENT_TXN_ID, INVESTMENT_TXN)
              .late(TXN_SPLIT.TRANSFER_SPLIT_ID)
              .appOwned(TXN_SPLIT.IS_TAX_RELATED, TXN_SPLIT.EXPENSE_TYPE)
              // One cash leg per investment activity: a leg Money moves to another line moves free.
              .unique(TXN_SPLIT.INVESTMENT_TXN_ID)
              .done(),
          new Spec(TXN_CLASSIFICATION)
              .child(
                  TXN_CLASSIFICATION.TXN_ID,
                  TXN,
                  (s, r) -> s.keyOf(CLASSIFICATION, r.get(TXN_CLASSIFICATION.CLASSIFICATION_ID)))
              .ref(TXN_CLASSIFICATION.CLASSIFICATION_ID, CLASSIFICATION)
              .ref(TXN_CLASSIFICATION.VALUE_ID, CLASSIFICATION_VALUE)
              .done(),
          new Spec(SPLIT_CLASSIFICATION)
              .child(
                  SPLIT_CLASSIFICATION.SPLIT_ID,
                  TXN_SPLIT,
                  (s, r) -> s.keyOf(CLASSIFICATION, r.get(SPLIT_CLASSIFICATION.CLASSIFICATION_ID)))
              .ref(SPLIT_CLASSIFICATION.CLASSIFICATION_ID, CLASSIFICATION)
              .ref(SPLIT_CLASSIFICATION.VALUE_ID, CLASSIFICATION_VALUE)
              .done(),
          new Spec(LOAN)
              .child(LOAN.ACCOUNT_ID, ACCOUNT, null)
              .ref(LOAN.INTEREST_CATEGORY_ID, CATEGORY)
              .done(),
          new Spec(LOAN_RATE)
              .child(
                  LOAN_RATE.ACCOUNT_ID,
                  LOAN,
                  (s, r) -> String.valueOf(r.get(LOAN_RATE.EFFECTIVE_ON)))
              .done(),
          new Spec(INVESTMENT_LOT)
              .ref(INVESTMENT_LOT.ACCOUNT_ID, ACCOUNT)
              .ref(INVESTMENT_LOT.SECURITY_ID, SECURITY)
              .ref(INVESTMENT_LOT.OPEN_TXN_ID, INVESTMENT_TXN)
              .done(),
          ordinal(
              new Spec(LOT_DISPOSAL)
                  .child(LOT_DISPOSAL.LOT_ID, INVESTMENT_LOT, null)
                  .ref(LOT_DISPOSAL.CLOSE_TXN_ID, INVESTMENT_TXN)
                  .done()),
          new Spec(SCHEDULE).ref(SCHEDULE.ACCOUNT_ID, ACCOUNT).ref(SCHEDULE.PAYEE_ID, PAYEE).done(),
          new Spec(SCHEDULE_SPLIT)
              .child(
                  SCHEDULE_SPLIT.SCHEDULE_ID,
                  SCHEDULE,
                  (s, r) -> String.valueOf(r.get(SCHEDULE_SPLIT.LINE_NO)))
              .ref(SCHEDULE_SPLIT.CATEGORY_ID, CATEGORY)
              .ref(SCHEDULE_SPLIT.TRANSFER_ACCOUNT_ID, ACCOUNT)
              .done(),
          new Spec(BUDGET_GROUP).done(),
          new Spec(BUDGET_LINE)
              .ref(BUDGET_LINE.GROUP_ID, BUDGET_GROUP)
              .ref(BUDGET_LINE.CATEGORY_ID, CATEGORY)
              .done(),
          new Spec(BUDGET_LINE_MONTH)
              .child(
                  BUDGET_LINE_MONTH.LINE_ID,
                  BUDGET_LINE,
                  (s, r) -> String.valueOf(r.get(BUDGET_LINE_MONTH.MONTH)))
              .done(),
          new Spec(SAVINGS_GOAL)
              .ref(SAVINGS_GOAL.ACCOUNT_ID, ACCOUNT)
              .appOwned(SAVINGS_GOAL.NOTES)
              .done());

  private static Spec withOwned(Spec s, Predicate<Record> owned) {
    s.ownedOnly = owned;
    return s;
  }

  private static Spec ordinal(Spec s) {
    s.ordinal = true;
    return s;
  }

  /**
   * The table whose keys a reference to {@code t} is read in: an investment activity and a loan are
   * keyed by their transaction and account.
   */
  private static Table<?> space(Table<?> t) {
    if (t.equals(INVESTMENT_TXN)) {
      return TXN;
    }
    if (t.equals(LOAN)) {
      return ACCOUNT;
    }
    return t;
  }

  /** One row the import owns: its key and Money's values, references as keys. */
  private record Row(
      Record rec,
      String key,
      String parentKey,
      List<Object> values,
      List<Object> late,
      long updatedAt) {}

  /** The rows of one book, keyed. */
  private static final class Side {
    private final DSLContext db;

    /** The fresh book in memory, where every row is the import's. */
    private final boolean fresh;

    private final Set<Long> mnyRuns;
    private final Map<Table<?>, Map<Long, String>> keyOfId = new HashMap<>();
    private final Map<Table<?>, Map<String, Long>> idOfKey = new HashMap<>();
    private final Map<Table<?>, LinkedHashMap<String, Row>> owned = new HashMap<>();

    Side(DSLContext db, boolean fresh) {
      this.db = db;
      this.fresh = fresh;
      this.mnyRuns =
          new HashSet<>(
              db.select(IMPORT_RUN.ID)
                  .from(IMPORT_RUN)
                  .where(IMPORT_RUN.SOURCE.eq("mny"))
                  .fetch(IMPORT_RUN.ID));
      for (Spec s : SPECS) {
        load(s);
      }
    }

    LinkedHashMap<String, Row> owned(Spec s) {
      return owned.get(s.table);
    }

    /** The key of a row of {@code t} by its id: the import's key, else {@code a} and the id. */
    String keyOf(Table<?> t, Object id) {
      if (id == null) {
        return null;
      }
      String key = keyOfId.getOrDefault(space(t), Map.of()).get(((Number) id).longValue());
      return key == null ? "?" + id : key;
    }

    /** The id of the row of {@code t} with this key, or null when the book has none. */
    Long idIfHeld(Table<?> t, String key) {
      return idOfKey.getOrDefault(space(t), Map.of()).get(key);
    }

    /** The id of the row of {@code t} with this key. */
    Long idOf(Table<?> t, String key) {
      if (key == null) {
        return null;
      }
      Long id = idOfKey.getOrDefault(space(t), Map.of()).get(key);
      if (id == null) {
        // Money refers to a row the book does not have: a bug here, stopped by the caller.
        throw new IllegalStateException("unresolved reference");
      }
      return id;
    }

    void register(Table<?> t, String key, long id) {
      keyOfId.computeIfAbsent(space(t), k -> new HashMap<>()).put(id, key);
      idOfKey.computeIfAbsent(space(t), k -> new HashMap<>()).put(key, id);
    }

    private static boolean ownedKey(String key) {
      return key != null && !key.startsWith("a") && !key.startsWith("?");
    }

    private void load(Spec s) {
      List<? extends Record> rows =
          db.selectFrom(s.table).orderBy(s.table.getPrimaryKey().getFields()).fetch();
      List<String> keys = new ArrayList<>(rows.size());
      List<String> parents = new ArrayList<>(rows.size());
      Map<String, Integer> ordinals = new HashMap<>();
      for (Record r : rows) {
        String parentKey = null;
        String key = null;
        if (!s.isChild()) {
          key = entityKey(s, r);
        } else {
          parentKey = keyOf(s.parent, r.get(s.parentField));
          if (ownedKey(parentKey) && (s.ownedOnly == null || s.ownedOnly.test(r))) {
            if (s.ordinal) {
              key = parentKey + "#" + ordinals.merge(parentKey, 1, Integer::sum);
            } else if (s.place == null) {
              key = parentKey;
            } else {
              key = parentKey + "#" + s.place.apply(this, r);
            }
          }
        }
        if (s.id != null) {
          long id = r.get(s.id);
          register(s.table, key == null ? "a" + id : key, id);
        }
        keys.add(key);
        parents.add(parentKey);
      }
      LinkedHashMap<String, Row> own = new LinkedHashMap<>();
      for (int i = 0; i < rows.size(); i++) {
        String key = keys.get(i);
        if (key == null) {
          continue;
        }
        Record r = rows.get(i);
        own.put(
            key,
            new Row(
                r,
                key,
                parents.get(i),
                canonical(s, r, s.compared),
                canonical(s, r, s.late),
                ((Number) r.get(s.table.field("updated_at_ms"))).longValue()));
      }
      owned.put(s.table, own);
    }

    private String entityKey(Spec s, Record r) {
      Object mny = r.get(s.table.field("mny_id"));
      if (mny != null) {
        return "m" + mny;
      }
      // D8: an account's opening balance transaction has no Money id; it is keyed by its account.
      if (s.table.equals(TXN)
          && "opening".equals(r.get(TXN.KIND))
          && (fresh || mnyRuns.contains(r.get(TXN.IMPORT_RUN_ID)))) {
        String account = keyOf(ACCOUNT, r.get(TXN.ACCOUNT_ID));
        if (ownedKey(account)) {
          return "o" + account;
        }
      }
      return null;
    }

    private List<Object> canonical(Spec s, Record r, java.util.Collection<TableField<?, ?>> cols) {
      List<Object> out = new ArrayList<>(cols.size());
      for (TableField<?, ?> f : cols) {
        Table<?> ref = s.refs.get(f);
        Object v = r.get(f);
        out.add(ref == null ? v : keyOf(ref, v));
      }
      return out;
    }
  }

  /** What one table needs. */
  private static final class Plan {
    /** Keys of fresh rows the book does not have. */
    final Set<String> inserts = new HashSet<>();

    /** Key to the book's row, for rows that differ. */
    final Map<String, Row> updates = new LinkedHashMap<>();

    final List<Row> gone = new ArrayList<>();

    /** Fresh rows whose late columns must be written. */
    final List<Row> late = new ArrayList<>();
  }

  // ----------------------------------------------------------------------------------------------

  /** Whether the book already has a Money import, so the next is a re-import. */
  static boolean applies(DSLContext db) {
    return db.fetchExists(
        IMPORT_RUN, IMPORT_RUN.SOURCE.eq("mny").and(IMPORT_RUN.STATUS.eq("done")));
  }

  /**
   * Re-imports {@code staged} into {@code book}.
   *
   * @param confirmed what the user confirms. {@code ownFile}: {@code staged} comes from the book's
   *     own Money file. Only a book with no recorded identity (imported before it existed) uses it:
   *     the staging file's identity is then recorded, in the re-import's transaction. A book that
   *     has an identity ignores it. {@code older}: a snapshot saved earlier than the last import's
   *     is to be imported all the same (design D15b).
   * @throws ImportException with a reason; the book is unchanged
   */
  static ImportResult run(Book book, Staged staged, MnyImport.Confirmed confirmed, Log log) {
    // Cheap refusals first, before the fresh import.
    checkIdentity(book.dsl(), staged, confirmed.ownFile());
    staged.checkSourceTimes();
    checkOrder(book.dsl(), staged, confirmed.older());
    ImportResult money;
    Side fresh;
    long startMonth;
    // The fresh book is read whole and closed before the book's transaction, so nothing can fail
    // after that commits.
    try (Book scratch = Book.inMemory(log)) {
      copyReferenceRows(book.dsl(), scratch.dsl());
      money = scratch.dsl().transactionResult(cfg -> new Writer(cfg.dsl(), staged, log).run());
      fresh = new Side(scratch.dsl(), true);
      startMonth = scratch.dsl().select(BOOK.BUDGET_START_MONTH).from(BOOK).fetchOne(0, Long.class);
    }
    return book.dsl()
        .transactionResult(
            cfg ->
                new Reimport(cfg.dsl(), fresh, startMonth, staged, money, confirmed, log).sync());
  }

  /**
   * Refuses a staging file that is not from the book's Money file.
   *
   * @return whether the staging file's identity is to be adopted: the book has none and the user
   *     confirmed the file is the book's own
   */
  private static boolean checkIdentity(DSLContext db, Staged staged, boolean ownFileConfirmed) {
    Record r = db.select(BOOK.BASE_CURRENCY_CODE, BOOK.MNY_IDENTITY).from(BOOK).fetchOne();
    if (r == null) {
      throw new ImportException(Reason.NO_BOOK);
    }
    if (staged.sourceIdentity() == null) {
      throw new ImportException(Reason.SOURCE_IDENTITY_MISSING);
    }
    String identity = r.get(BOOK.MNY_IDENTITY);
    if (identity == null) {
      if (ownFileConfirmed) {
        return true;
      }
      throw new ImportException(Reason.BOOK_IDENTITY_MISSING);
    }
    if (!identity.equals(staged.sourceIdentity())) {
      throw new ImportException(Reason.DIFFERENT_FILE);
    }
    return false;
  }

  /**
   * Refuses a snapshot saved earlier than the last done Money import's (design D15b), unless the
   * user confirms it. An equal time is the same snapshot again. A last run that recorded no saved
   * time (one before V5) is not compared.
   */
  private static void checkOrder(DSLContext db, Staged staged, boolean olderConfirmed) {
    Long last =
        db.select(IMPORT_RUN.SOURCE_SAVED_AT_MS)
            .from(IMPORT_RUN)
            .where(IMPORT_RUN.SOURCE.eq("mny").and(IMPORT_RUN.STATUS.eq("done")))
            .orderBy(IMPORT_RUN.ID.desc())
            .limit(1)
            .fetchOne(IMPORT_RUN.SOURCE_SAVED_AT_MS);
    if (last != null && staged.sourceSavedAtMs() < last && !olderConfirmed) {
      throw new ImportException(Reason.SOURCE_OLDER);
    }
  }

  /**
   * The rows a fresh import needs from the book: its currencies, account groups and their kind
   * defaults (with the same ids, so a new account's group is the book's) and the {@code book} row.
   */
  private static void copyReferenceRows(DSLContext from, DSLContext to) {
    for (Table<?> t : List.of(CURRENCY, ACCOUNT_GROUP, ACCOUNT_KIND_DEFAULT, BOOK)) {
      for (Record r : from.selectFrom(t).fetch()) {
        to.insertInto(t).set(r.intoMap()).execute();
      }
    }
  }

  // ----------------------------------------------------------------------------------------------

  private final DSLContext db;
  private final Side fresh;

  /** The budget's start month, a book setting the budget import sets from Money. */
  private final long startMonth;

  private final Staged staged;
  private final ImportResult money;

  /** What the user confirmed (see {@link #run}). */
  private final MnyImport.Confirmed confirmed;

  private final Log log;
  private final Map<Table<?>, EnumMap<SyncAction, Long>> counts = new LinkedHashMap<>();
  private final Map<Table<?>, Set<String>> keptHidden = new HashMap<>();

  /** Rows gone from Money and already hidden, whose names nothing needs: left as they are. */
  private final Map<Table<?>, Set<String>> leftHidden = new HashMap<>();

  private Side real;
  private long runId;
  private long lastFinish;

  /** Keys of rows going whose children, also going, the app edited: by the parent's table. */
  private final Map<Table<?>, Set<String>> editedBelow = new HashMap<>();

  private Reimport(
      DSLContext db,
      Side fresh,
      long startMonth,
      Staged staged,
      ImportResult money,
      MnyImport.Confirmed confirmed,
      Log log) {
    this.db = db;
    this.fresh = fresh;
    this.startMonth = startMonth;
    this.staged = staged;
    this.money = money;
    this.confirmed = confirmed;
    this.log = log;
    for (Spec s : SPECS) {
      EnumMap<SyncAction, Long> m = new EnumMap<>(SyncAction.class);
      for (SyncAction a : SyncAction.values()) {
        m.put(a, 0L);
      }
      counts.put(s.table, m);
      keptHidden.put(s.table, new HashSet<>());
      leftHidden.put(s.table, new HashSet<>());
    }
  }

  private void add(Spec s, SyncAction a) {
    counts.get(s.table).merge(a, 1L, Long::sum);
  }

  private ImportResult sync() {
    boolean adopt = checkIdentity(db, staged, confirmed.ownFile());
    checkOrder(db, staged, confirmed.older());
    if (!applies(db)) {
      throw new ImportException(Reason.NO_BOOK);
    }
    if (adopt) {
      // Issue #109: a book imported before the identity existed takes this file's, as a first
      // import would have; any failure below rolls it back with the rest.
      int adopted =
          db.update(BOOK)
              .set(BOOK.MNY_IDENTITY, staged.sourceIdentity())
              .where(BOOK.MNY_IDENTITY.isNull())
              .execute();
      if (adopted != 1) {
        throw new ImportException(Reason.WRITE_FAILED);
      }
    }
    lastFinish =
        db.select(DSL.max(IMPORT_RUN.FINISHED_AT_MS))
            .from(IMPORT_RUN)
            .where(IMPORT_RUN.SOURCE.eq("mny").and(IMPORT_RUN.STATUS.eq("done")))
            .fetchOne(0, Long.class);
    long startedAt = System.currentTimeMillis();
    runId =
        db.insertInto(IMPORT_RUN)
            .set(IMPORT_RUN.UID, Uid.next())
            .set(IMPORT_RUN.SOURCE, "mny")
            .set(IMPORT_RUN.SOURCE_VERSION, sourceVersion())
            .set(IMPORT_RUN.SOURCE_SAVED_AT_MS, staged.sourceSavedAtMs())
            .set(IMPORT_RUN.SOURCE_EXTRACTED_AT_MS, staged.extractedAtMs())
            .set(IMPORT_RUN.STARTED_AT_MS, startedAt)
            .set(IMPORT_RUN.STATUS, "running")
            .returning(IMPORT_RUN.ID)
            .fetchOne(IMPORT_RUN.ID);
    BookGroupings groupings = new BookGroupings(db, staged.groupings().ids());
    groupings.moveUp();
    adoptSameNames();
    AppEntries app = new AppEntries(db);
    app.removeFromMoneysAccounts();
    real = new Side(db, false);

    Map<Spec, Plan> plans = new LinkedHashMap<>();
    for (Spec s : SPECS) {
      plans.put(s, plan(s));
    }
    // Before the writes, which take rows out of the plans.
    Set<String> linesChanged = txnsWithChangedLines(plans.get(spec(TXN_SPLIT)));
    linesChanged.removeAll(plans.get(spec(TXN)).inserts);
    checkCategoryKinds(spec(CATEGORY), plans.get(spec(CATEGORY)));
    // Before the writes, which the names would clash with; merged once Money's rows are written.
    Map<Long, Long> categoriesInTheWay = setAsideCategories(plans.get(spec(CATEGORY)));
    Map<Long, Long> valuesInTheWay = setAsideValues(plans.get(spec(CLASSIFICATION_VALUE)));
    for (Spec s : SPECS) {
      clear(s, plans.get(s));
    }
    // Before a security gone from Money is deleted, which would take its prices uncounted.
    Set<String> moneysPrices = fresh.owned(spec(SECURITY_PRICE)).keySet();
    app.removePrices((mny, asOf) -> moneysPrices.contains("m" + mny + "#" + asOf));
    takeAliases(plans.get(spec(PAYEE_ALIAS)));
    // Rows gone from Money that nothing uses go first, so they are not in the way of the writes
    // (a category moved deeper still holding a child Money deleted).
    for (int i = SPECS.size() - 1; i >= 0; i--) {
      Spec s = SPECS.get(i);
      deleteUnused(s, plans.get(s).gone);
    }
    // Once the unused ones are gone, and before Money's are written under or above them.
    TooDeepCategories tooDeep = setAsideTooDeep(plans.get(spec(CATEGORY)));
    for (Spec s : SPECS) {
      write(s, plans.get(s));
    }
    for (Spec s : SPECS) {
      writeLate(s, plans.get(s));
    }
    TooDeepCategories.Result putBack = tooDeep.putBack(app);
    if (putBack.unmerged() != null) {
      stopForAppRow(spec(CATEGORY), putBack.unmerged().getMnyId());
    }
    counts.get(CATEGORY).merge(SyncAction.UPDATED, putBack.moved(), Long::sum);
    fillCardPayments(plans.get(spec(ACCOUNT)));
    fillScheduleLinks(plans.get(spec(TXN)));
    categoriesInTheWay.forEach(
        (from, into) -> {
          if (!app.mergeCategory(from, into)) {
            stopForAppRow(
                spec(CATEGORY),
                db.select(CATEGORY.MNY_ID)
                    .from(CATEGORY)
                    .where(CATEGORY.ID.eq(into))
                    .fetchOne(CATEGORY.MNY_ID));
          }
        });
    CategoryRecord unmerged = groupings.name(app);
    if (unmerged != null) {
      stopForAppRow(spec(CATEGORY), unmerged.getMnyId());
    }
    valuesInTheWay.forEach(app::mergeValue);
    // Once Money's rows are back to Money's payees and categories, and before the rows gone from
    // Money, which the app's may still use.
    app.removeUnused();
    // First what nothing uses now that Money's rows are written, such as a hidden category that was
    // the default of a payee gone from Money: it must not be in the way of moving the rest up.
    for (int i = SPECS.size() - 1; i >= 0; i--) {
      Spec s = SPECS.get(i);
      deleteUnused(s, plans.get(s).gone);
    }
    groupings
        .empty()
        .forEach(
            (t, n) -> {
              counts.get(t).merge(SyncAction.UPDATED, n, Long::sum);
              counts.get(t).merge(SyncAction.REPLACED_APP_EDITS, n, Long::sum);
            });
    for (int i = SPECS.size() - 1; i >= 0; i--) {
      Spec s = SPECS.get(i);
      remove(s, plans.get(s));
    }
    // Again: a category may have been in use only as the default of a payee that has just gone.
    app.removeUnused();
    moveRevisions(linesChanged);
    db.update(BOOK)
        .set(BOOK.BUDGET_START_MONTH, startMonth)
        .where(BOOK.BUDGET_START_MONTH.ne(startMonth))
        .execute();

    verify();
    Writer.checkViews(db, log);

    // Money has no statements, so no spec has them: only what the app's lost is counted.
    EnumMap<SyncAction, Long> statements = new EnumMap<>(SyncAction.class);
    statements.put(SyncAction.MADE_UNFINISHED, app.unfinishedStatements());
    counts.put(STATEMENT, statements);
    app.removed().forEach((t, n) -> counts.get(t).put(SyncAction.APP_REMOVED, n));
    List<String> appAccounts = appAccounts();
    AppRemoval removal = app.removal(appAccounts);
    if (removal.total() > 0 && !Objects.equals(confirmed.removals(), removal.total())) {
      throw new ImportException(removal);
    }

    Map<String, Map<SyncAction, Long>> synced = new LinkedHashMap<>();
    for (Spec s : SPECS) {
      synced.put(s.name(), counts.get(s.table));
    }
    synced.put(STATEMENT.getName(), statements);
    ImportResult result = new ImportResult(runId, moneyCounts(), synced, adopt, appAccounts);
    db.update(IMPORT_RUN)
        .set(IMPORT_RUN.STATUS, "done")
        .set(IMPORT_RUN.FINISHED_AT_MS, Math.max(startedAt, System.currentTimeMillis()))
        .set(IMPORT_RUN.COUNTS_JSON, countsJson(result))
        .where(IMPORT_RUN.ID.eq(runId))
        .execute();
    return result;
  }

  /**
   * An account, category or classification value made in the app that Money now has too, under the
   * same name (a category or value, in the same place), is the same one: it takes Money's id, and
   * from there on is Money's like any imported row. What uses it stays on it. Without this the two
   * would clash and stop the re-import.
   */
  private void adoptSameNames() {
    for (Row f : fresh.owned(spec(ACCOUNT)).values()) {
      Long mny = f.rec().get(ACCOUNT.MNY_ID);
      if (!db.fetchExists(ACCOUNT, ACCOUNT.MNY_ID.eq(mny))) {
        db.update(ACCOUNT)
            .set(ACCOUNT.MNY_ID, mny)
            .where(ACCOUNT.MNY_ID.isNull().and(ACCOUNT.NAME.eq(f.rec().get(ACCOUNT.NAME))))
            .execute();
      }
    }
    // Parents before children, so a parent has its Money id by the time a child looks for it.
    Map<Long, Long> mnyOfFresh = new HashMap<>();
    for (Row f : fresh.owned(spec(CATEGORY)).values()) {
      Long mny = f.rec().get(CATEGORY.MNY_ID);
      mnyOfFresh.put(f.rec().get(CATEGORY.ID), mny);
      if (db.fetchExists(CATEGORY, CATEGORY.MNY_ID.eq(mny))) {
        continue;
      }
      Condition place = CATEGORY.PARENT_ID.isNull();
      Long parent = f.rec().get(CATEGORY.PARENT_ID);
      if (parent != null) {
        Long id =
            db.select(CATEGORY.ID)
                .from(CATEGORY)
                .where(CATEGORY.MNY_ID.eq(mnyOfFresh.get(parent)))
                .fetchOne(CATEGORY.ID);
        if (id == null) {
          continue; // The parent is new too, so nothing of the app's is under it.
        }
        place = CATEGORY.PARENT_ID.eq(id);
      }
      db.update(CATEGORY)
          .set(CATEGORY.MNY_ID, mny)
          .where(CATEGORY.MNY_ID.isNull())
          .and(place)
          .and(CATEGORY.KIND.eq(f.rec().get(CATEGORY.KIND)))
          .and(CATEGORY.NAME.eq(f.rec().get(CATEGORY.NAME)))
          .execute();
    }
    adoptSameValues();
  }

  /** As for categories: the same classification and parent, parents first. */
  private void adoptSameValues() {
    Map<Long, Long> classificationMny = new HashMap<>();
    for (Row f : fresh.owned(spec(CLASSIFICATION)).values()) {
      classificationMny.put(f.rec().get(CLASSIFICATION.ID), f.rec().get(CLASSIFICATION.MNY_ID));
    }
    Map<Long, Long> mnyOfFresh = new HashMap<>();
    for (Row f : fresh.owned(spec(CLASSIFICATION_VALUE)).values()) {
      Long mny = f.rec().get(CLASSIFICATION_VALUE.MNY_ID);
      mnyOfFresh.put(f.rec().get(CLASSIFICATION_VALUE.ID), mny);
      if (db.fetchExists(CLASSIFICATION_VALUE, CLASSIFICATION_VALUE.MNY_ID.eq(mny))) {
        continue;
      }
      Long classification =
          db.select(CLASSIFICATION.ID)
              .from(CLASSIFICATION)
              .where(
                  CLASSIFICATION.MNY_ID.eq(
                      classificationMny.get(f.rec().get(CLASSIFICATION_VALUE.CLASSIFICATION_ID))))
              .fetchOne(CLASSIFICATION.ID);
      if (classification == null) {
        continue; // The classification is new, so nothing of the app's is in it.
      }
      Condition place = CLASSIFICATION_VALUE.PARENT_ID.isNull();
      Long parent = f.rec().get(CLASSIFICATION_VALUE.PARENT_ID);
      if (parent != null) {
        Long id =
            db.select(CLASSIFICATION_VALUE.ID)
                .from(CLASSIFICATION_VALUE)
                .where(CLASSIFICATION_VALUE.MNY_ID.eq(mnyOfFresh.get(parent)))
                .fetchOne(CLASSIFICATION_VALUE.ID);
        if (id == null) {
          continue; // The parent is new too, so nothing of the app's is under it.
        }
        place = CLASSIFICATION_VALUE.PARENT_ID.eq(id);
      }
      db.update(CLASSIFICATION_VALUE)
          .set(CLASSIFICATION_VALUE.MNY_ID, mny)
          .where(CLASSIFICATION_VALUE.MNY_ID.isNull())
          .and(CLASSIFICATION_VALUE.CLASSIFICATION_ID.eq(classification))
          .and(place)
          .and(CLASSIFICATION_VALUE.NAME.eq(f.rec().get(CLASSIFICATION_VALUE.NAME)))
          .execute();
    }
  }

  /**
   * The app's categories that have the name and place one of Money's is about to take, by being
   * renamed or moved (a new one of Money's takes the app's over, in {@link #adoptSameNames}). Each
   * gives up its name here.
   *
   * @return the app's category id to Money's
   */
  private Map<Long, Long> setAsideCategories(Plan p) {
    Map<Long, Long> out = new LinkedHashMap<>();
    for (Map.Entry<String, Row> e : p.updates.entrySet()) {
      Record f = fresh.owned(spec(CATEGORY)).get(e.getKey()).rec();
      Long parent = f.get(CATEGORY.PARENT_ID);
      Condition place = CATEGORY.PARENT_ID.isNull().and(CATEGORY.KIND.eq(f.get(CATEGORY.KIND)));
      if (parent != null) {
        Long id = real.idIfHeld(CATEGORY, fresh.keyOf(CATEGORY, parent));
        if (id == null) {
          continue; // The parent is new too, so nothing of the app's is under it.
        }
        place = CATEGORY.PARENT_ID.eq(id);
      }
      Record app =
          db.select(CATEGORY.ID, CATEGORY.UID)
              .from(CATEGORY)
              .where(CATEGORY.MNY_ID.isNull())
              .and(place)
              .and(CATEGORY.NAME.eq(f.get(CATEGORY.NAME)))
              .fetchOne();
      if (app != null) {
        db.update(CATEGORY)
            .set(CATEGORY.NAME, PLACEHOLDER + app.get(CATEGORY.UID))
            .where(CATEGORY.ID.eq(app.get(CATEGORY.ID)))
            .execute();
        out.put(app.get(CATEGORY.ID), e.getValue().rec().get(CATEGORY.ID));
      }
    }
    return out;
  }

  /** As {@link #setAsideCategories}: the same classification and parent. */
  private Map<Long, Long> setAsideValues(Plan p) {
    Map<Long, Long> out = new LinkedHashMap<>();
    for (Map.Entry<String, Row> e : p.updates.entrySet()) {
      Record f = fresh.owned(spec(CLASSIFICATION_VALUE)).get(e.getKey()).rec();
      Long classification =
          real.idIfHeld(
              CLASSIFICATION,
              fresh.keyOf(CLASSIFICATION, f.get(CLASSIFICATION_VALUE.CLASSIFICATION_ID)));
      if (classification == null) {
        continue; // The classification is new, so nothing of the app's is in it.
      }
      Long parent = f.get(CLASSIFICATION_VALUE.PARENT_ID);
      Condition place = CLASSIFICATION_VALUE.PARENT_ID.isNull();
      if (parent != null) {
        Long id = real.idIfHeld(CLASSIFICATION_VALUE, fresh.keyOf(CLASSIFICATION_VALUE, parent));
        if (id == null) {
          continue; // The parent is new too, so nothing of the app's is under it.
        }
        place = CLASSIFICATION_VALUE.PARENT_ID.eq(id);
      }
      Record app =
          db.select(CLASSIFICATION_VALUE.ID, CLASSIFICATION_VALUE.UID)
              .from(CLASSIFICATION_VALUE)
              .where(CLASSIFICATION_VALUE.MNY_ID.isNull())
              .and(CLASSIFICATION_VALUE.CLASSIFICATION_ID.eq(classification))
              .and(place)
              .and(CLASSIFICATION_VALUE.NAME.eq(f.get(CLASSIFICATION_VALUE.NAME)))
              .fetchOne();
      if (app != null) {
        db.update(CLASSIFICATION_VALUE)
            .set(CLASSIFICATION_VALUE.NAME, PLACEHOLDER + app.get(CLASSIFICATION_VALUE.UID))
            .where(CLASSIFICATION_VALUE.ID.eq(app.get(CLASSIFICATION_VALUE.ID)))
            .execute();
        out.put(app.get(CLASSIFICATION_VALUE.ID), e.getValue().rec().get(CLASSIFICATION_VALUE.ID));
      }
    }
    return out;
  }

  /**
   * Takes each name variation about to be inserted from the payee made in the app that has it: a
   * merge in the app moves a payee's aliases to the other, and an alias belongs to one payee only.
   * Money's replaces it, as an edit made in the app.
   */
  private void takeAliases(Plan p) {
    Spec s = spec(PAYEE_ALIAS);
    for (String key : p.inserts) {
      Record f = fresh.owned(s).get(key).rec();
      int taken =
          db.deleteFrom(PAYEE_ALIAS)
              .where(PAYEE_ALIAS.MATCH_TYPE.eq(f.get(PAYEE_ALIAS.MATCH_TYPE)))
              .and(PAYEE_ALIAS.PATTERN.eq(f.get(PAYEE_ALIAS.PATTERN)))
              .and(
                  PAYEE_ALIAS.PAYEE_ID.in(
                      DSL.select(PAYEE.ID).from(PAYEE).where(PAYEE.MNY_ID.isNull())))
              .execute();
      if (taken > 0) {
        add(s, SyncAction.REPLACED_APP_EDITS);
      }
    }
  }

  /**
   * The categories Money does not have that Money's places would put too deep. One gone from Money
   * that was already hidden gets its name back with the others.
   */
  private TooDeepCategories setAsideTooDeep(Plan p) {
    Map<Long, String> goneNames = new HashMap<>();
    for (Row r : p.gone) {
      goneNames.put(r.rec().get(CATEGORY.ID), r.rec().get(CATEGORY.NAME));
    }
    TooDeepCategories tooDeep = new TooDeepCategories(db, moneyCategoryDepths(), goneNames);
    for (Row r : p.gone) {
      if (tooDeep.setAside(r.rec().get(CATEGORY.ID))) {
        leftHidden.get(CATEGORY).remove(r.key());
      }
    }
    return tooDeep;
  }

  /** The depth Money gives each of its categories in the book, by the book's id. */
  private Map<Long, Long> moneyCategoryDepths() {
    Map<Long, Long> out = new HashMap<>();
    Map<String, Row> moneys = fresh.owned(spec(CATEGORY));
    for (Row r : real.owned(spec(CATEGORY)).values()) {
      Row f = moneys.get(r.key());
      if (f != null) {
        out.put(r.rec().get(CATEGORY.ID), f.rec().get(CATEGORY.DEPTH));
      }
    }
    return out;
  }

  /** The names of the accounts made only in the app. */
  private List<String> appAccounts() {
    return db.select(ACCOUNT.NAME)
        .from(ACCOUNT)
        .where(ACCOUNT.MNY_ID.isNull())
        .orderBy(ACCOUNT.NAME)
        .fetch(ACCOUNT.NAME);
  }

  private static Spec spec(Table<?> t) {
    for (Spec s : SPECS) {
      if (s.table.equals(t)) {
        return s;
      }
    }
    throw new IllegalArgumentException("no spec");
  }

  /**
   * A category whose kind Money changes takes its subcategories with it (the schema's cascade). A
   * subcategory made in the app would be changed by that, so the re-import stops instead.
   */
  private void checkCategoryKinds(Spec s, Plan p) {
    int kind = s.compared.indexOf(CATEGORY.KIND);
    for (Map.Entry<String, Row> e : p.updates.entrySet()) {
      Row f = fresh.owned(s).get(e.getKey());
      Row r = e.getValue();
      if (Objects.equals(f.values().get(kind), r.values().get(kind))) {
        continue;
      }
      long id = r.rec().get(CATEGORY.ID);
      boolean appBelow =
          db.fetchExists(
              CATEGORY,
              CATEGORY
                  .MNY_ID
                  .isNull()
                  .and(
                      CATEGORY
                          .PARENT_ID
                          .eq(id)
                          .or(
                              CATEGORY.PARENT_ID.in(
                                  DSL.select(DSL.field("id", Long.class))
                                      .from(DSL.table("category"))
                                      .where(DSL.field("parent_id", Long.class).eq(id))))));
      if (appBelow) {
        stopForAppRow(s, r.rec().get(CATEGORY.MNY_ID));
      }
    }
  }

  private void stopForAppRow(Spec s, Long mny) {
    var event =
        log.event(Code.IMPORT_CHECK_FAILED)
            .with(Field.CHECK, Ident.of(s.name(), 1))
            .with(Field.COUNT, 1);
    if (mny != null) {
      event.with(Field.MNY_ID, mny);
    }
    event.emit();
    throw new ImportException(Reason.APP_ROW_CONFLICT, null, mny);
  }

  private String sourceVersion() {
    String extractor = staged.extractorVersion() == null ? "unknown" : staged.extractorVersion();
    return "staging " + MnyImport.STAGING_VERSION + "; extractor " + extractor + "; re-import";
  }

  private Plan plan(Spec s) {
    Plan p = new Plan();
    LinkedHashMap<String, Row> book = real.owned(s);
    for (Row f : fresh.owned(s).values()) {
      Row r = book.get(f.key());
      if (r == null) {
        p.inserts.add(f.key());
        if (f.late().stream().anyMatch(Objects::nonNull)) {
          p.late.add(f);
        }
        continue;
      }
      boolean lateDiffers = !f.late().equals(r.late());
      if (!f.values().equals(r.values()) || lateDiffers) {
        p.updates.put(f.key(), r);
      }
      if (lateDiffers) {
        p.late.add(f);
      }
    }
    Set<String> keys = fresh.owned(s).keySet();
    for (Row r : book.values()) {
      if (!keys.contains(r.key())) {
        p.gone.add(r);
      }
    }
    return p;
  }

  /**
   * Before any row is written: unique columns of rows that change or go get a placeholder, and the
   * late references of rows that change or go are cleared, so that values can move between rows.
   * Categories that change also go to the top level, to be put back parents first: one moved in the
   * app may otherwise still hold another that is yet to leave, below the third level.
   */
  private void clear(Spec s, Plan p) {
    if (s.unique.isEmpty() && s.late.isEmpty()) {
      for (Row r : p.gone) {
        if (alreadyHidden(s, r)) {
          leftHidden.get(s.table).add(r.key());
        }
      }
      return;
    }
    Set<String> lateChanges = new HashSet<>();
    for (Row f : p.late) {
      lateChanges.add(f.key());
    }
    List<Row> rows = new ArrayList<>(p.gone);
    rows.addAll(p.updates.values());
    for (Row r : rows) {
      boolean gone = !p.updates.containsKey(r.key());
      if (gone && alreadyHidden(s, r) && !nameNeeded(s, r)) {
        leftHidden.get(s.table).add(r.key());
        continue;
      }
      Map<org.jooq.Field<?>, Object> m = new LinkedHashMap<>();
      for (TableField<?, ?> f : s.unique) {
        m.put(f, f.getType() == String.class ? PLACEHOLDER + r.rec().get("uid") : null);
      }
      if (!gone && s.table.equals(CATEGORY)) {
        m.put(CATEGORY.PARENT_ID, null);
        m.put(CATEGORY.DEPTH, 0L);
      }
      if (gone || lateChanges.contains(r.key())) {
        for (TableField<?, ?> f : s.late) {
          m.put(f, null);
        }
      }
      if (!m.isEmpty()) {
        db.update(s.table).set(m).where(pk(s.table, r.rec())).execute();
      }
    }
  }

  private static boolean alreadyHidden(Spec s, Row r) {
    return s.hidden != null && ((Number) r.rec().get(s.hidden)).longValue() == 1L;
  }

  /** Whether a fresh row has one of this row's unique values, so it must give it up first. */
  private boolean nameNeeded(Spec s, Row r) {
    for (TableField<?, ?> u : s.unique) {
      Object v = r.rec().get(u);
      for (Row f : fresh.owned(s).values()) {
        Object w = f.rec().get(u);
        if (v instanceof String a && w instanceof String b
            ? a.equalsIgnoreCase(b)
            : v != null && v.equals(w)) {
          return true;
        }
      }
    }
    return false;
  }

  /** Inserts and updates, in the fresh book's order (a parent before its children). */
  private void write(Spec s, Plan p) {
    writeRows(s, p);
    if (s.table.equals(CATEGORY)) {
      restoreExpenseTypes(s);
    }
  }

  /**
   * A category whose kind changes clears its subcategories' expense types (the schema's cascade),
   * an app setting. A subcategory Money then moves under an expense category gets its own back.
   */
  private void restoreExpenseTypes(Spec s) {
    for (Row r : real.owned(s).values()) {
      String type = r.rec().get(CATEGORY.EXPENSE_TYPE);
      Row f = fresh.owned(s).get(r.key());
      if (type != null && f != null && "expense".equals(f.rec().get(CATEGORY.KIND))) {
        db.update(CATEGORY)
            .set(CATEGORY.EXPENSE_TYPE, type)
            .where(CATEGORY.ID.eq(r.rec().get(CATEGORY.ID)).and(CATEGORY.EXPENSE_TYPE.isNull()))
            .execute();
      }
    }
  }

  private void writeRows(Spec s, Plan p) {
    for (Row f : fresh.owned(s).values()) {
      if (p.inserts.contains(f.key())) {
        insert(s, f);
        add(s, SyncAction.INSERTED);
      } else if (p.updates.containsKey(f.key())) {
        Row r = p.updates.get(f.key());
        Map<org.jooq.Field<?>, Object> m = values(s, f);
        if (s.table.equals(TXN)) {
          m.put(TXN.IMPORT_RUN_ID, runId);
        }
        keepAppOwnedValid(s, f, m);
        db.update(s.table).set(m).where(pk(s.table, r.rec())).execute();
        add(s, SyncAction.UPDATED);
        if (r.updatedAt() > lastFinish) {
          add(s, SyncAction.REPLACED_APP_EDITS);
        }
      }
    }
  }

  /**
   * The app's columns that the schema allows only with some values of Money's (an account's kind, a
   * category's kind): cleared when Money's value no longer allows them. They are already clear
   * otherwise, so setting them is harmless.
   */
  private static void keepAppOwnedValid(Spec s, Row f, Map<org.jooq.Field<?>, Object> m) {
    if (s.table.equals(ACCOUNT)) {
      String kind = f.rec().get(ACCOUNT.KIND);
      if (!"credit_card".equals(kind)) {
        m.put(ACCOUNT.MINIMUM_PAYMENT_CENTS, null);
        m.put(ACCOUNT.PAYMENT_DUE_DAY, null);
        m.put(ACCOUNT.STATEMENT_DAY, null);
        m.put(ACCOUNT.PAYMENT_RULE, null);
      }
      if ("loan".equals(kind) || "investment".equals(kind)) {
        m.put(ACCOUNT.ANNUAL_RATE_E6, null);
      }
      if (!"asset".equals(kind) && !"investment".equals(kind)) {
        m.put(ACCOUNT.IS_VALUE_ONLY, 0L);
      }
    } else if (s.table.equals(CATEGORY) && !"expense".equals(f.rec().get(CATEGORY.KIND))) {
      m.put(CATEGORY.EXPENSE_TYPE, null);
    }
  }

  private void insert(Spec s, Row f) {
    Map<org.jooq.Field<?>, Object> m = values(s, f);
    for (TableField<?, ?> a : s.appOwned) {
      if (!SCHEDULE_LINK.contains(a)) {
        m.put(a, f.rec().get(a));
      }
    }
    if (s.table.field("uid") != null) {
      m.put(s.table.field("uid"), Uid.next());
    }
    if (s.table.field("mny_id") != null) {
      m.put(s.table.field("mny_id"), f.rec().get(s.table.field("mny_id")));
    }
    if (s.table.equals(TXN)) {
      m.put(TXN.IMPORT_RUN_ID, runId);
    }
    if (s.ownedOnly != null) {
      // A row from elsewhere in the same place (a price typed on the same day): Money wins.
      Condition same = DSL.noCondition();
      for (TableField<?, ?> k : s.table.getPrimaryKey().getFields()) {
        same = same.and(eq(k, m.get(k)));
      }
      if (db.deleteFrom(s.table).where(same).execute() > 0) {
        add(s, SyncAction.REPLACED_APP_EDITS);
      }
    }
    if (s.id != null) {
      long id = db.insertInto(s.table).set(m).returningResult(s.id).fetchOne(0, Long.class);
      real.register(s.table, f.key(), id);
    } else {
      db.insertInto(s.table).set(m).execute();
    }
  }

  /** Money's values of a fresh row, references resolved to the book's ids. */
  private Map<org.jooq.Field<?>, Object> values(Spec s, Row f) {
    Map<org.jooq.Field<?>, Object> m = new LinkedHashMap<>();
    for (int i = 0; i < s.compared.size(); i++) {
      TableField<?, ?> col = s.compared.get(i);
      Table<?> ref = s.refs.get(col);
      m.put(col, ref == null ? f.rec().get(col) : real.idOf(ref, (String) f.values().get(i)));
    }
    return m;
  }

  /**
   * Money's "paid in full" on each imported card of the book that has neither a statement day nor a
   * payment rule (D15, D20): a card the user has set either on keeps both, and so does one Money no
   * longer pays in full. A fill on a row not otherwise written counts as an update.
   */
  private void fillCardPayments(Plan p) {
    Spec s = spec(ACCOUNT);
    for (Row f : fresh.owned(s).values()) {
      String rule = f.rec().get(ACCOUNT.PAYMENT_RULE);
      if (rule == null) {
        continue;
      }
      int filled =
          db.update(ACCOUNT)
              .set(ACCOUNT.STATEMENT_DAY, f.rec().get(ACCOUNT.STATEMENT_DAY))
              .set(ACCOUNT.PAYMENT_RULE, rule)
              .where(ACCOUNT.ID.eq(real.idOf(ACCOUNT, f.key())))
              .and(ACCOUNT.STATEMENT_DAY.isNull())
              .and(ACCOUNT.PAYMENT_RULE.isNull())
              .execute();
      if (filled == 1 && !p.inserts.contains(f.key()) && !p.updates.containsKey(f.key())) {
        add(s, SyncAction.UPDATED);
      }
    }
  }

  /**
   * What Money holds, except that a card paid in full with no closing day counts only while the
   * book's card has neither setting: the count asks the user to set them.
   */
  private Map<ImportCount, Long> moneyCounts() {
    Map<ImportCount, Long> m = new EnumMap<>(money.counts());
    long unset =
        staged.accounts().stream()
            .filter(Staged.Account::paidInFullWithNoDay)
            .filter(
                a ->
                    db.fetchExists(
                        ACCOUNT,
                        ACCOUNT.MNY_ID.eq(a.id()),
                        ACCOUNT.STATEMENT_DAY.isNull(),
                        ACCOUNT.PAYMENT_RULE.isNull()))
            .count();
    m.put(ImportCount.CARD_PAID_IN_FULL_NO_STATEMENT_DAY, unset);
    return m;
  }

  /**
   * Money's link from a bill payment to the schedule occurrence it paid, on each imported
   * transaction of the book that has none (D15): a link the app set is kept, and so is one Money no
   * longer has. Run once every schedule is written. A fill on a row not otherwise written counts as
   * an update.
   */
  private void fillScheduleLinks(Plan p) {
    Spec s = spec(TXN);
    for (Row f : fresh.owned(s).values()) {
      Object schedule = f.rec().get(TXN.SCHEDULE_ID);
      if (schedule == null) {
        continue;
      }
      int filled =
          db.update(TXN)
              .set(TXN.SCHEDULE_OCCURRENCE_ON, f.rec().get(TXN.SCHEDULE_OCCURRENCE_ON))
              .set(TXN.SCHEDULE_ID, real.idOf(SCHEDULE, fresh.keyOf(SCHEDULE, schedule)))
              .where(TXN.ID.eq(real.idOf(TXN, f.key())).and(TXN.SCHEDULE_ID.isNull()))
              .execute();
      if (filled == 1 && !p.inserts.contains(f.key()) && !p.updates.containsKey(f.key())) {
        add(s, SyncAction.UPDATED);
      }
    }
  }

  /**
   * The keys of the transactions whose lines the plan inserts, updates (a transfer link included)
   * or deletes.
   */
  private Set<String> txnsWithChangedLines(Plan p) {
    Set<String> keys = new LinkedHashSet<>();
    p.updates.values().forEach(r -> keys.add(r.parentKey()));
    p.gone.forEach(r -> keys.add(r.parentKey()));
    p.late.forEach(f -> keys.add(f.parentKey()));
    LinkedHashMap<String, Row> lines = fresh.owned(spec(TXN_SPLIT));
    p.inserts.forEach(k -> keys.add(lines.get(k).parentKey()));
    return keys;
  }

  /**
   * Moves on the revision of each transaction whose lines changed and that is still in the book, so
   * an editor holding its old version is refused ({@code TxnStore}). A header update has moved it
   * already; once more does no harm. Setting only the revision leaves {@code updated_at_ms}, so the
   * next re-import does not take this for an edit made in the app.
   */
  private void moveRevisions(Set<String> txnKeys) {
    List<Long> ids = new ArrayList<>();
    for (String key : txnKeys) {
      ids.add(real.idOf(TXN, key));
    }
    // In batches, well under SQLite's limit on bound values.
    for (int i = 0; i < ids.size(); i += 500) {
      db.update(TXN)
          .set(TXN.REVISION, TXN.REVISION.plus(1L))
          .where(TXN.ID.in(ids.subList(i, Math.min(ids.size(), i + 500))))
          .execute();
    }
  }

  /** Transfer links, once both sides exist. */
  private void writeLate(Spec s, Plan p) {
    for (Row f : p.late) {
      Map<org.jooq.Field<?>, Object> m = new LinkedHashMap<>();
      int i = 0;
      for (TableField<?, ?> col : s.late) {
        m.put(col, real.idOf(s.table, (String) f.late().get(i++)));
      }
      Condition where =
          s.id != null
              ? s.id.eq(real.idOf(s.table, f.key()))
              : s.parentField.eq(real.idOf(s.parent, f.key()));
      db.update(s.table).set(m).where(where).execute();
    }
  }

  /**
   * Rows gone from Money, deleted once nothing else uses them. A row still used by rows made in the
   * app is hidden where its table can hide rows; otherwise the re-import stops.
   */
  private void remove(Spec s, Plan p) {
    List<Row> pending = p.gone;
    deleteUnused(s, pending);
    if (pending.isEmpty()) {
      return;
    }
    if (s.hidden == null) {
      Object mny = s.table.field("mny_id") == null ? null : pending.get(0).rec().get("mny_id");
      var event =
          log.event(Code.IMPORT_CHECK_FAILED)
              .with(Field.CHECK, Ident.of(s.name(), 1))
              .with(Field.COUNT, pending.size());
      if (mny != null) {
        event.with(Field.MNY_ID, ((Number) mny).longValue());
      }
      event.emit();
      throw new ImportException(
          Reason.DELETED_ROW_IN_USE, null, mny == null ? null : ((Number) mny).longValue());
    }
    for (Row r : pending) {
      keptHidden.get(s.table).add(r.key());
      if (leftHidden.get(s.table).contains(r.key())) {
        continue; // Hidden by an earlier re-import, and nothing about it changes.
      }
      Map<org.jooq.Field<?>, Object> m = new LinkedHashMap<>();
      for (TableField<?, ?> f : s.unique) {
        m.put(f, r.rec().get(f));
      }
      m.put(s.hidden, 1L);
      try {
        db.update(s.table).set(m).where(pk(s.table, r.rec())).execute();
      } catch (DataAccessException e) {
        // Its name was taken meanwhile by a row Money added: hiding it would make a duplicate.
        long mny = ((Number) r.rec().get("mny_id")).longValue();
        log.event(Code.IMPORT_CHECK_FAILED)
            .with(Field.CHECK, Ident.of(s.name(), 1))
            .with(Field.COUNT, 1)
            .with(Field.MNY_ID, mny)
            .emit();
        throw new ImportException(Reason.HIDDEN_NAME_TAKEN, e, mny);
      }
      if (!alreadyHidden(s, r)) {
        add(s, SyncAction.HIDDEN);
      }
    }
  }

  /** Deletes the rows of {@code pending} that nothing uses, and takes them out of it. */
  private void deleteUnused(Spec s, List<Row> pending) {
    boolean progress = true;
    while (progress && !pending.isEmpty()) {
      progress = false;
      for (var it = pending.iterator(); it.hasNext(); ) {
        Row r = it.next();
        if (referenced(s.table, r.rec())) {
          continue;
        }
        db.deleteFrom(s.table).where(pk(s.table, r.rec())).execute();
        add(s, SyncAction.DELETED);
        // An app edit lost with the row: for a child row, only while its parent stays (a line the
        // app added to, or changed in, a row Money still has). A parent that goes counts its own,
        // and once for any edit of its children: editing only a line stamps the line, not the
        // parent (issue #147), and the children go first.
        boolean counts = !s.isChild() || fresh.owned.get(s.parent).containsKey(r.parentKey());
        boolean edited =
            r.updatedAt() > lastFinish
                || editedBelow.getOrDefault(s.table, Set.of()).contains(r.key());
        if (edited && counts) {
          add(s, SyncAction.REPLACED_APP_EDITS);
        } else if (edited) {
          editedBelow.computeIfAbsent(s.parent, k -> new HashSet<>()).add(r.parentKey());
        }
        it.remove();
        progress = true;
      }
    }
  }

  /**
   * Whether any row of any table refers to this one. Three do not count: a transaction's schedule
   * link, as a schedule gone from Money goes, and the link with it (the schema's {@code ON DELETE
   * SET NULL} keeps the occurrence date); a user's forecast choice, which is only a view of the
   * accounts there are and loses one that goes ({@code ON DELETE CASCADE}); and a statement's note
   * that a transaction was cleared before it, which goes with the transaction in the same way.
   */
  private boolean referenced(Table<?> table, Record rec) {
    return referenced(db, table, rec, Set.of());
  }

  /**
   * @param own child tables whose rows are part of this one, so not a use of it
   */
  static boolean referenced(DSLContext db, Table<?> table, Record rec, Set<Table<?>> own) {
    for (Table<?> other : DefaultSchema.DEFAULT_SCHEMA.getTables()) {
      for (ForeignKey<?, ?> fk : other.getReferences()) {
        if (!fk.getKey().getTable().equals(table)
            || own.contains(fk.getTable())
            || fk.getTable().equals(USER_FORECAST_ACCOUNT)
            || fk.getTable().equals(STATEMENT_CLEARED_BEFORE)
            || (fk.getTable().equals(TXN) && fk.getFields().contains(TXN.SCHEDULE_ID))) {
          continue;
        }
        Condition c = DSL.noCondition();
        boolean possible = true;
        for (int i = 0; i < fk.getFields().size(); i++) {
          Object v = rec.get(fk.getKeyFields().get(i));
          if (v == null) {
            possible = false;
            break;
          }
          c = c.and(eq(fk.getFields().get(i), v));
        }
        if (possible && db.fetchExists(other, c)) {
          return true;
        }
      }
    }
    return false;
  }

  /** The book's imported rows, read again, must be the fresh book's. */
  private void verify() {
    Side after = new Side(db, false);
    boolean ok = true;
    for (Spec s : SPECS) {
      LinkedHashMap<String, Row> want = fresh.owned(s);
      LinkedHashMap<String, Row> have = after.owned(s);
      long wrong = 0;
      for (Row f : want.values()) {
        Row r = have.get(f.key());
        if (r == null || !f.values().equals(r.values()) || !f.late().equals(r.late())) {
          wrong++;
        }
      }
      for (String key : have.keySet()) {
        if (!want.containsKey(key) && !keptHidden.get(s.table).contains(key)) {
          wrong++;
        }
      }
      if (wrong > 0) {
        ok = false;
        log.event(Code.IMPORT_CHECK_FAILED)
            .with(Field.CHECK, Ident.of(s.name(), 1))
            .with(Field.COUNT, wrong)
            .emit();
      }
    }
    Long month = db.select(BOOK.BUDGET_START_MONTH).from(BOOK).fetchOne(0, Long.class);
    if (month == null || month != startMonth) {
      ok = false;
      log.event(Code.IMPORT_CHECK_FAILED)
          .with(Field.CHECK, Ident.of(BOOK.getName(), 1))
          .with(Field.COUNT, 1)
          .emit();
    }
    if (!ok) {
      throw new ImportException(Reason.REIMPORT_MISMATCH);
    }
  }

  static Condition pk(Table<?> table, Record rec) {
    Condition c = DSL.noCondition();
    for (TableField<?, ?> f : table.getPrimaryKey().getFields()) {
      c = c.and(eq(f, rec.get(f)));
    }
    return c;
  }

  @SuppressWarnings("unchecked")
  private static Condition eq(org.jooq.Field<?> f, Object v) {
    return ((org.jooq.Field<Object>) f).eq(v);
  }

  private static String countsJson(ImportResult r) {
    StringBuilder b = new StringBuilder("{\"replaced_app_edits\":");
    b.append(r.synced(SyncAction.REPLACED_APP_EDITS));
    b.append(",\"identity_adopted\":").append(r.identityAdopted() ? 1 : 0);
    b.append(",\"tables\":{");
    boolean firstTable = true;
    for (Map.Entry<String, Map<SyncAction, Long>> t : r.synced().entrySet()) {
      b.append(firstTable ? "" : ",").append('"').append(t.getKey()).append("\":{");
      firstTable = false;
      boolean first = true;
      for (Map.Entry<SyncAction, Long> a : t.getValue().entrySet()) {
        b.append(first ? "" : ",").append('"').append(a.getKey().key()).append("\":");
        b.append(a.getValue());
        first = false;
      }
      b.append('}');
    }
    b.append("},\"money\":{");
    boolean first = true;
    for (Map.Entry<ImportCount, Long> e : r.counts().entrySet()) {
      b.append(first ? "" : ",").append('"').append(e.getKey().key()).append("\":");
      b.append(e.getValue());
      first = false;
    }
    return b.append("}}").toString();
  }
}
