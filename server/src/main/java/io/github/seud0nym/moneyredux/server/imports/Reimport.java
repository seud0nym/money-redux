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
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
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
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.jooq.Condition;
import org.jooq.Cursor;
import org.jooq.DSLContext;
import org.jooq.ForeignKey;
import org.jooq.Record;
import org.jooq.Record3;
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
 *       has none they are filled from Money's. So is the end of an account's number, which is
 *       Money's where it was read ({@link #writeAccountNumbers}).
 *   <li>Money's two category headings, INCOME and EXPENSE, are taken out of a book that still has
 *       them as categories, and what is under them moves to the top level ({@link BookGroupings}).
 *   <li>A row updated or deleted that was edited in the app since the previous import ({@code
 *       updated_at_ms} later than that run's finish) is counted as a replaced app edit.
 *   <li>A transaction whose header, lines or classifications change moves on its revision, the
 *       version an editor holds: a header update by the {@code txn_updated} trigger, the rest here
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
    BiFunction<Rows, Record, String> place;

    /** Whether a child row's place is its position among its parent's rows. */
    boolean ordinal;

    /** Column to the table it refers to. Compared by the referred row's key, not its id. */
    final Map<TableField<?, ?>, Table<?>> refs = new LinkedHashMap<>();

    /** A reference to the same table, written once every row is: a transfer link. */
    TableField<?, ?> late;

    /** Columns Money does not hold: set on insert, then the app's. */
    final Set<TableField<?, ?>> appOwned = new HashSet<>();

    /** Unique columns, given a placeholder while rows change. */
    final List<TableField<?, ?>> unique = new ArrayList<>();

    /** {@code is_hidden}, for a table whose rows gone from Money can be hidden. */
    TableField<?, Long> hidden;

    /** For a child table that also holds rows from elsewhere: the rows the import owns. */
    Predicate<Record> ownedOnly;

    /** Money's columns, in table order, without the late one. */
    List<TableField<?, ?>> compared;

    /**
     * For a table with a row or more for each transaction, price or lot: the columns kept of a row
     * of the book that differs, which are those that find it and what refers to it. Such a table's
     * rows are never all held whole (issue #502). Null for the others, whose rows are.
     */
    org.jooq.Field<?>[] kept;

    @SuppressWarnings("unchecked")
    Spec(Table<?> table) {
      this.table = table;
      this.id = (TableField<?, Long>) table.field("id");
    }

    Spec child(
        TableField<?, Long> parentField, Table<?> parent, BiFunction<Rows, Record, String> place) {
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
      late = field;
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

    /** See {@link #kept}. */
    Spec large() {
      Set<org.jooq.Field<?>> fields = new LinkedHashSet<>(table.getPrimaryKey().getFields());
      if (table.field("mny_id") != null) {
        fields.add(table.field("mny_id"));
      }
      for (Table<?> other : DefaultSchema.DEFAULT_SCHEMA.getTables()) {
        for (ForeignKey<?, ?> fk : other.getReferences()) {
          if (fk.getKey().getTable().equals(table)) {
            fields.addAll(fk.getKeyFields());
          }
        }
      }
      kept = fields.toArray(org.jooq.Field<?>[]::new);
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
        if (!skip.contains(f.getName()) && !appOwned.contains(tf) && !tf.equals(late)) {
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
                  .large()
                  .done(),
              r -> AppEntries.MONEYS_PRICES.contains(r.get(SECURITY_PRICE.SOURCE))),
          new Spec(TXN)
              .ref(TXN.ACCOUNT_ID, ACCOUNT)
              .ref(TXN.PAYEE_ID, PAYEE)
              .appOwned(TXN.EXTERNAL_ID, TXN.SCHEDULE_ID, TXN.SCHEDULE_OCCURRENCE_ON)
              .large()
              .done(),
          new Spec(INVESTMENT_TXN)
              .child(INVESTMENT_TXN.TXN_ID, TXN, null)
              .ref(INVESTMENT_TXN.SECURITY_ID, SECURITY)
              .ref(INVESTMENT_TXN.CATEGORY_ID, CATEGORY)
              .late(INVESTMENT_TXN.TRANSFER_TXN_ID)
              // Money's lot type is not known, so not imported (INVESTMENT_LOT_TYPE_DROPPED).
              .appOwned(INVESTMENT_TXN.LOT_METHOD)
              .large()
              .done(),
          new Spec(TXN_SPLIT)
              .child(TXN_SPLIT.TXN_ID, TXN, (s, r) -> String.valueOf(r.get(TXN_SPLIT.LINE_NO)))
              .ref(TXN_SPLIT.CATEGORY_ID, CATEGORY)
              .ref(TXN_SPLIT.INVESTMENT_TXN_ID, INVESTMENT_TXN)
              .late(TXN_SPLIT.TRANSFER_SPLIT_ID)
              .appOwned(TXN_SPLIT.IS_TAX_RELATED, TXN_SPLIT.EXPENSE_TYPE)
              // One cash leg per investment activity: a leg Money moves to another line moves free.
              .unique(TXN_SPLIT.INVESTMENT_TXN_ID)
              .large()
              .done(),
          new Spec(TXN_CLASSIFICATION)
              .child(
                  TXN_CLASSIFICATION.TXN_ID,
                  TXN,
                  (s, r) -> s.keyOf(CLASSIFICATION, r.get(TXN_CLASSIFICATION.CLASSIFICATION_ID)))
              .ref(TXN_CLASSIFICATION.CLASSIFICATION_ID, CLASSIFICATION)
              .ref(TXN_CLASSIFICATION.VALUE_ID, CLASSIFICATION_VALUE)
              .large()
              .done(),
          new Spec(SPLIT_CLASSIFICATION)
              .child(
                  SPLIT_CLASSIFICATION.SPLIT_ID,
                  TXN_SPLIT,
                  (s, r) -> s.keyOf(CLASSIFICATION, r.get(SPLIT_CLASSIFICATION.CLASSIFICATION_ID)))
              .ref(SPLIT_CLASSIFICATION.CLASSIFICATION_ID, CLASSIFICATION)
              .ref(SPLIT_CLASSIFICATION.VALUE_ID, CLASSIFICATION_VALUE)
              .large()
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
              .large()
              .done(),
          ordinal(
              new Spec(LOT_DISPOSAL)
                  .child(LOT_DISPOSAL.LOT_ID, INVESTMENT_LOT, null)
                  .ref(LOT_DISPOSAL.CLOSE_TXN_ID, INVESTMENT_TXN)
                  .large()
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

  /**
   * One row the import owns. Every row of the fresh book has one of these while the re-import runs,
   * so it holds no values of a {@link Spec#large} table's row: only a digest of them, to compare.
   */
  private static final class Row {
    final String key;
    final String parentKey;

    /** The key of the row the late column refers to. */
    final String late;

    /** 128 bits of the SHA-256 of Money's values, references as keys. */
    private final long digest1;

    private final long digest2;

    final long updatedAt;

    /**
     * The row's columns. Of a large table: null for a fresh row and for one to update by its id,
     * else only {@link Spec#kept}.
     */
    Record rec;

    /** For a fresh row, whether the book had one with its key when it was read. */
    boolean held;

    /**
     * In a table with ids, the id of the row in the book. For a fresh row, that of the book's row
     * with its key, or 0 while the book has none.
     */
    long bookId;

    Row(Record rec, String key, String parentKey, String late, long[] digest, long updatedAt) {
      this.rec = rec;
      this.key = key;
      this.parentKey = parentKey;
      this.late = late;
      this.digest1 = digest[0];
      this.digest2 = digest[1];
      this.updatedAt = updatedAt;
    }

    boolean sameLate(Row other) {
      return Objects.equals(late, other.late);
    }

    boolean same(Row other) {
      return digest1 == other.digest1 && digest2 == other.digest2 && sameLate(other);
    }

    /** Lets go of the values of a large table's row, but for those needed to write to it. */
    Row slim(Spec s) {
      if (s.kept != null) {
        rec = rec.into(s.kept);
      }
      return this;
    }
  }

  /** The digest of a row's values: two rows have the same one when all their values are equal. */
  private static final class Digest {
    private final MessageDigest sha;
    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream(256);
    private final DataOutputStream out = new DataOutputStream(bytes);

    Digest() {
      try {
        sha = MessageDigest.getInstance("SHA-256");
      } catch (NoSuchAlgorithmException e) {
        throw new IllegalStateException("no SHA-256", e); // Every Java has it.
      }
    }

    long[] of(List<Object> values) {
      bytes.reset();
      try {
        for (Object v : values) {
          // Each value's type and length go in too, so no two lists of values read the same.
          switch (v) {
            case null -> out.writeByte(0);
            case Long n -> {
              out.writeByte(1);
              out.writeLong(n);
            }
            case String t -> {
              byte[] b = t.getBytes(StandardCharsets.UTF_8);
              out.writeByte(2);
              out.writeInt(b.length);
              out.write(b);
            }
            default -> throw new IllegalStateException("column type");
          }
        }
      } catch (IOException e) {
        throw new UncheckedIOException(e); // Never: it writes to memory.
      }
      ByteBuffer digest = ByteBuffer.wrap(sha.digest(bytes.toByteArray()));
      return new long[] {digest.getLong(), digest.getLong()};
    }
  }

  /** The key of each id of one table, for ids added in ascending order. */
  private static final class KeysById {
    private long[] ids = new long[64];
    private String[] keys = new String[64];
    private int size;

    void add(long id, String key) {
      if (size > 0 && id <= ids[size - 1]) {
        throw new IllegalStateException("ids out of order");
      }
      if (size == ids.length) {
        ids = Arrays.copyOf(ids, size * 2);
        keys = Arrays.copyOf(keys, size * 2);
      }
      ids[size] = id;
      keys[size++] = key;
    }

    String get(long id) {
      int i = Arrays.binarySearch(ids, 0, size, id);
      return i < 0 ? null : keys[i];
    }
  }

  /**
   * Takes one row as it is read: its key (null when the import does not own it) and its parent's.
   */
  private interface RowReader {
    void row(String key, String parentKey, Record r);
  }

  /**
   * Reads the rows of one book, keyed, one at a time: the tables in the order of {@link #SPECS}, as
   * a row's key can hold its parent's. It holds the keys of the tables read, but no rows.
   */
  private static class Rows {
    private final DSLContext db;

    /** The fresh book in memory, where every row is the import's. */
    private final boolean fresh;

    private final Set<Long> mnyRuns;
    private final Map<Table<?>, KeysById> keyOfId = new HashMap<>();
    private final Digest digest = new Digest();

    Rows(DSLContext db, boolean fresh) {
      this.db = db;
      this.fresh = fresh;
      this.mnyRuns =
          new HashSet<>(
              db.select(IMPORT_RUN.ID)
                  .from(IMPORT_RUN)
                  .where(IMPORT_RUN.SOURCE.eq("mny"))
                  .fetch(IMPORT_RUN.ID));
    }

    /** The key of a row of {@code t} by its id: the import's key, else {@code a} and the id. */
    String keyOf(Table<?> t, Object id) {
      if (id == null) {
        return null;
      }
      KeysById keys = keyOfId.get(space(t));
      String key = keys == null ? null : keys.get(((Number) id).longValue());
      return key == null ? "?" + id : key;
    }

    /** The one copy of a key to hold, where another book's rows hold an equal one. */
    String shared(Spec s, String key) {
      return key;
    }

    private static boolean ownedKey(String key) {
      return key != null && !key.startsWith("a") && !key.startsWith("?");
    }

    /** Reads the rows of a table that the import owns. */
    void read(Spec s, Consumer<Row> owned) {
      if (s.id != null && s.refs.containsValue(s.table)) {
        // A row can refer to one after it, so the keys of all come first.
        readKeys(s, (key, parentKey, r) -> {});
      }
      List<Object> values = new ArrayList<>();
      readKeys(
          s,
          (key, parentKey, r) -> {
            if (key == null) {
              return;
            }
            values.clear();
            for (TableField<?, ?> f : s.compared) {
              Table<?> ref = s.refs.get(f);
              Object v = r.get(f);
              values.add(ref == null ? v : keyOf(ref, v));
            }
            Row row =
                new Row(
                    r,
                    key,
                    parentKey,
                    s.late == null ? null : keyOf(s.table, r.get(s.late)),
                    digest.of(values),
                    ((Number) r.get(s.table.field("updated_at_ms"))).longValue());
            if (!fresh && s.id != null) {
              row.bookId = r.get(s.id);
            }
            owned.accept(row);
          });
    }

    /** Reads every row of a table, in the order of its key columns. */
    void readKeys(Spec s, RowReader reader) {
      KeysById known = s.id == null ? null : keyOfId.get(s.table);
      KeysById adding = s.id == null || known != null ? null : new KeysById();
      if (adding != null) {
        keyOfId.put(s.table, adding);
      }
      Map<String, Integer> ordinals = new HashMap<>();
      try (Cursor<? extends Record> rows =
          db.selectFrom(s.table).orderBy(s.table.getPrimaryKey().getFields()).fetchLazy()) {
        for (Record r : rows) {
          String parentKey = s.isChild() ? keyOf(s.parent, r.get(s.parentField)) : null;
          String key;
          if (known != null) {
            String k = known.get(r.get(s.id));
            key = ownedKey(k) ? k : null;
          } else {
            key = shared(s, key(s, r, parentKey, ordinals));
          }
          if (adding != null) {
            long id = r.get(s.id);
            adding.add(id, key == null ? "a" + id : key);
          }
          reader.row(key, parentKey, r);
        }
      }
    }

    private String key(Spec s, Record r, String parentKey, Map<String, Integer> ordinals) {
      if (!s.isChild()) {
        return entityKey(s, r);
      }
      if (!ownedKey(parentKey) || (s.ownedOnly != null && !s.ownedOnly.test(r))) {
        return null;
      }
      if (s.ordinal) {
        return parentKey + "#" + ordinals.merge(parentKey, 1, Integer::sum);
      }
      return s.place == null ? parentKey : parentKey + "#" + s.place.apply(this, r);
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
  }

  /** The fresh book's rows, all held, by key. */
  private static final class FreshRows extends Rows {
    private final Map<Table<?>, LinkedHashMap<String, Row>> owned = new HashMap<>();

    FreshRows(DSLContext db) {
      super(db, true);
      for (Spec s : SPECS) {
        LinkedHashMap<String, Row> rows = new LinkedHashMap<>();
        read(
            s,
            r -> {
              if (s.kept != null) {
                r.rec = null;
              }
              rows.put(r.key, r);
            });
        owned.put(s.table, rows);
      }
    }

    LinkedHashMap<String, Row> owned(Spec s) {
      return owned.get(s.table);
    }

    /** The id the book's row of {@code t} with this key has, or null when the book has none. */
    Long bookIdIfHeld(Table<?> t, String key) {
      Row r = owned.get(space(t)).get(key);
      return r == null || r.bookId == 0 ? null : r.bookId;
    }

    /** The id the book's row of {@code t} with this key has. */
    Long bookId(Table<?> t, String key) {
      if (key == null) {
        return null;
      }
      Long id = bookIdIfHeld(t, key);
      if (id == null) {
        // Money refers to a row the book does not have: a bug here, stopped by the caller.
        throw new IllegalStateException("unresolved reference");
      }
      return id;
    }
  }

  /** The book's rows, whose keys are the fresh rows' own wherever Money has the row. */
  private static final class BookRows extends Rows {
    private final FreshRows fresh;

    BookRows(DSLContext db, FreshRows fresh) {
      super(db, false);
      this.fresh = fresh;
    }

    @Override
    String shared(Spec s, String key) {
      Row same = key == null ? null : fresh.owned(s).get(key);
      return same == null ? key : same.key;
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

  /** What the re-import needs of staging once the fresh book is made. */
  private record Source(
      String extractorVersion,
      String identity,
      String fileId,
      long savedAtMs,
      long extractedAtMs,
      Set<Long> groupings,
      List<Long> paidInFullWithNoDay) {

    static Source of(Staged s) {
      return new Source(
          s.extractorVersion(),
          s.sourceIdentity(),
          s.sourceFileId(),
          s.sourceSavedAtMs(),
          s.extractedAtMs(),
          s.groupings().ids(),
          s.accounts().stream()
              .filter(Staged.Account::paidInFullWithNoDay)
              .map(Staged.Account::id)
              .toList());
    }
  }

  /** What importing staging into the fresh book gave. */
  private record Imported(Source source, ImportResult money) {}

  /**
   * Re-imports a staging file into {@code book}.
   *
   * @param staging reads the staging file. It is read here, so that nothing holds its rows once the
   *     fresh book has them (issue #502).
   * @param confirmed what the user confirms. {@code ownFile}: the staging file comes from the
   *     book's own Money file. Only a book that recorded no id of Money's for its file uses it,
   *     when the salt is not the one recorded and the file has an id, or when it recorded no salt
   *     either: the file's identity is then recorded, in the re-import's transaction. Any other
   *     book ignores it. {@code older}: a snapshot saved earlier than the last import's is to be
   *     imported all the same (design D15b).
   * @throws ImportException with a reason; the book is unchanged
   */
  static ImportResult run(
      Book book, Supplier<Staged> staging, MnyImport.Confirmed confirmed, Log log) {
    try (Book scratch = Book.inMemory(log)) {
      Imported imported = importFresh(book, scratch, staging, confirmed, log);
      FreshRows fresh = new FreshRows(scratch.dsl());
      return book.dsl()
          .transactionResult(
              cfg -> new Reimport(cfg.dsl(), scratch, fresh, imported, confirmed, log).sync());
    }
  }

  private static Imported importFresh(
      Book book, Book scratch, Supplier<Staged> staging, MnyImport.Confirmed confirmed, Log log) {
    Staged staged = staging.get();
    // Cheap refusals first, before the fresh import.
    checkIdentity(book.dsl(), staged.sourceIdentity(), staged.sourceFileId(), confirmed.ownFile());
    staged.checkSourceTimes();
    checkOrder(book.dsl(), staged.sourceSavedAtMs(), confirmed.older());
    copyReferenceRows(book.dsl(), scratch.dsl());
    ImportResult money =
        scratch.dsl().transactionResult(cfg -> new Writer(cfg.dsl(), staged, log).run());
    return new Imported(Source.of(staged), money);
  }

  /**
   * Id, date and amount of each transaction from Money, in id order and a row at a time (issue
   * #502). An investment's own amount is 0, so its total stands for it.
   */
  private static Cursor<Record3<Long, String, Long>> moneysTxns(DSLContext db) {
    return db.select(
            TXN.MNY_ID, TXN.POSTED_ON, DSL.coalesce(INVESTMENT_TXN.TOTAL_CENTS, TXN.AMOUNT_CENTS))
        .from(TXN)
        .leftJoin(INVESTMENT_TXN)
        .on(INVESTMENT_TXN.TXN_ID.eq(TXN.ID))
        .where(TXN.MNY_ID.isNotNull())
        .orderBy(TXN.MNY_ID)
        .fetchLazy();
  }

  /** How a staging file was found to be from the book's Money file. */
  private enum Match {
    /** The salt in the file's header is the one recorded. */
    SALT,
    /** Money replaced the salt, but the file's own id is the one recorded. */
    FILE_ID,
    /** The book cannot tell, and the user confirmed that the file is its own. */
    CONFIRMED
  }

  /**
   * Refuses a staging file that is not from the book's Money file (design D15). Money can replace
   * the salt when it closes a file, so another salt alone does not mean another file. Anything but
   * {@link Match#SALT} must also pass {@link #checkSameTxns}.
   */
  private static Match checkIdentity(
      DSLContext db, String sourceIdentity, String sourceFileId, boolean ownFileConfirmed) {
    Record r = db.select(BOOK.MNY_IDENTITY, BOOK.MNY_FILE_IDENTITY).from(BOOK).fetchOne();
    if (r == null) {
      throw new ImportException(Reason.NO_BOOK);
    }
    if (sourceIdentity == null) {
      throw new ImportException(Reason.SOURCE_IDENTITY_MISSING);
    }
    String identity = r.get(BOOK.MNY_IDENTITY);
    String fileId = r.get(BOOK.MNY_FILE_IDENTITY);
    if (sourceIdentity.equals(identity)) {
      return Match.SALT;
    }
    if (fileId != null && fileId.equals(sourceFileId)) {
      return Match.FILE_ID;
    }
    // With an id on one side only, there is nothing to know the file by from now on.
    if (identity != null && (fileId != null || sourceFileId == null)) {
      throw new ImportException(Reason.DIFFERENT_FILE);
    }
    if (!ownFileConfirmed) {
      throw new ImportException(Reason.BOOK_IDENTITY_MISSING);
    }
    return Match.CONFIRMED;
  }

  /**
   * Refuses a file that is not the book's by its contents, whatever its ids or the user say: rows
   * are matched by Money id alone, so another file's would replace the book's. At least half of the
   * book's transactions from Money must have the same date and amount in the file. The rest allows
   * for what was changed since, in Money or in the app.
   */
  private static void checkSameTxns(DSLContext db, DSLContext fresh) {
    long all = 0;
    long same = 0;
    try (var ours = moneysTxns(db);
        var theirs = moneysTxns(fresh)) {
      var their = theirs.fetchNext();
      for (var our : ours) {
        all++;
        while (their != null && their.value1() < our.value1()) {
          their = theirs.fetchNext();
        }
        if (our.equals(their)) {
          same++;
        }
      }
    }
    if (same < all - same) {
      throw new ImportException(Reason.DIFFERENT_FILE);
    }
  }

  /**
   * Refuses a snapshot saved earlier than the last done Money import's (design D15b), unless the
   * user confirms it. An equal time is the same snapshot again. A last run that recorded no saved
   * time (one before V5) is not compared.
   */
  private static void checkOrder(DSLContext db, long savedAtMs, boolean olderConfirmed) {
    Long last =
        db.select(IMPORT_RUN.SOURCE_SAVED_AT_MS)
            .from(IMPORT_RUN)
            .where(IMPORT_RUN.SOURCE.eq("mny").and(IMPORT_RUN.STATUS.eq("done")))
            .orderBy(IMPORT_RUN.ID.desc())
            .limit(1)
            .fetchOne(IMPORT_RUN.SOURCE_SAVED_AT_MS);
    if (last != null && savedAtMs < last && !olderConfirmed) {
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

  /** The fresh book: what Money holds now. Closed once the book is written. */
  private final Book scratch;

  private final FreshRows fresh;

  /** The budget's start month, a book setting the budget import sets from Money. */
  private final long startMonth;

  private final Source source;
  private final ImportResult money;

  /** What the user confirmed (see {@link #run}). */
  private final MnyImport.Confirmed confirmed;

  private final Log log;
  private final Map<Table<?>, EnumMap<SyncAction, Long>> counts = new LinkedHashMap<>();
  private final Map<Table<?>, Set<String>> keptHidden = new HashMap<>();

  /** Rows gone from Money and already hidden, whose names nothing needs: left as they are. */
  private final Map<Table<?>, Set<String>> leftHidden = new HashMap<>();

  private long runId;
  private long lastFinish;

  /** Keys of rows going whose children, also going, the app edited: by the parent's table. */
  private final Map<Table<?>, Set<String>> editedBelow = new HashMap<>();

  private Reimport(
      DSLContext db,
      Book scratch,
      FreshRows fresh,
      Imported imported,
      MnyImport.Confirmed confirmed,
      Log log) {
    this.db = db;
    this.scratch = scratch;
    this.fresh = fresh;
    this.startMonth =
        scratch.dsl().select(BOOK.BUDGET_START_MONTH).from(BOOK).fetchOne(0, Long.class);
    this.source = imported.source();
    this.money = imported.money();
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

  /**
   * Records what the file is known by now; a failure later on rolls it back with the rest. Compared
   * in Java: neither value may be in a query's condition (docs/privacy-and-logging.md).
   */
  private void recordIdentity() {
    Record r = db.select(BOOK.MNY_IDENTITY, BOOK.MNY_FILE_IDENTITY).from(BOOK).fetchSingle();
    String fileId = source.fileId() == null ? r.get(BOOK.MNY_FILE_IDENTITY) : source.fileId();
    if (source.identity().equals(r.get(BOOK.MNY_IDENTITY))
        && Objects.equals(fileId, r.get(BOOK.MNY_FILE_IDENTITY))) {
      return;
    }
    db.update(BOOK)
        .set(BOOK.MNY_IDENTITY, source.identity())
        .set(BOOK.MNY_FILE_IDENTITY, fileId)
        .execute();
  }

  private ImportResult sync() {
    Match match = checkIdentity(db, source.identity(), source.fileId(), confirmed.ownFile());
    boolean adopt = match == Match.CONFIRMED;
    checkOrder(db, source.savedAtMs(), confirmed.older());
    if (!applies(db)) {
      throw new ImportException(Reason.NO_BOOK);
    }
    if (match != Match.SALT) {
      checkSameTxns(db, scratch.dsl());
    }
    recordIdentity();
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
            .set(IMPORT_RUN.SOURCE_SAVED_AT_MS, source.savedAtMs())
            .set(IMPORT_RUN.SOURCE_EXTRACTED_AT_MS, source.extractedAtMs())
            .set(IMPORT_RUN.STARTED_AT_MS, startedAt)
            .set(IMPORT_RUN.STATUS, "running")
            .returning(IMPORT_RUN.ID)
            .fetchOne(IMPORT_RUN.ID);
    BookGroupings groupings = new BookGroupings(db, source.groupings());
    groupings.moveUp();
    adoptSameNames();
    AppEntries app = new AppEntries(db);
    app.removeFromMoneysAccounts();
    Map<Spec, Plan> plans = plans();
    Map<Long, String> expenseTypes = expenseTypes();
    // Before the writes, which take rows out of the plans.
    Set<String> partsChanged = txnsWithChangedParts(plans);
    partsChanged.removeAll(plans.get(spec(TXN)).inserts);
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
      write(s, plans.get(s), expenseTypes);
    }
    for (Spec s : SPECS) {
      writeLate(s, plans.get(s));
    }
    TooDeepCategories.Result putBack = tooDeep.putBack(app);
    if (putBack.unmerged() != null) {
      stopForAppRow(spec(CATEGORY), putBack.unmerged().getMnyId());
    }
    counts.get(CATEGORY).merge(SyncAction.UPDATED, putBack.moved(), Long::sum);
    fillCardPayments(plans.get(spec(ACCOUNT)), writeAccountNumbers(plans.get(spec(ACCOUNT))));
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
    moveRevisions(partsChanged);
    db.update(BOOK)
        .set(BOOK.BUDGET_START_MONTH, startMonth)
        .where(BOOK.BUDGET_START_MONTH.ne(startMonth))
        .execute();

    // Nothing more is read from the fresh book. Closed here and not after the commit, so that a
    // failure to close it cannot fail a re-import that is done.
    scratch.close();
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
      Long mny = f.rec.get(ACCOUNT.MNY_ID);
      if (!db.fetchExists(ACCOUNT, ACCOUNT.MNY_ID.eq(mny))) {
        db.update(ACCOUNT)
            .set(ACCOUNT.MNY_ID, mny)
            .where(ACCOUNT.MNY_ID.isNull().and(ACCOUNT.NAME.eq(f.rec.get(ACCOUNT.NAME))))
            .execute();
      }
    }
    // Parents before children, so a parent has its Money id by the time a child looks for it.
    Map<Long, Long> mnyOfFresh = new HashMap<>();
    for (Row f : fresh.owned(spec(CATEGORY)).values()) {
      Long mny = f.rec.get(CATEGORY.MNY_ID);
      mnyOfFresh.put(f.rec.get(CATEGORY.ID), mny);
      if (db.fetchExists(CATEGORY, CATEGORY.MNY_ID.eq(mny))) {
        continue;
      }
      Condition place = CATEGORY.PARENT_ID.isNull();
      Long parent = f.rec.get(CATEGORY.PARENT_ID);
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
          .and(CATEGORY.KIND.eq(f.rec.get(CATEGORY.KIND)))
          .and(CATEGORY.NAME.eq(f.rec.get(CATEGORY.NAME)))
          .execute();
    }
    adoptSameValues();
  }

  /** As for categories: the same classification and parent, parents first. */
  private void adoptSameValues() {
    Map<Long, Long> classificationMny = new HashMap<>();
    for (Row f : fresh.owned(spec(CLASSIFICATION)).values()) {
      classificationMny.put(f.rec.get(CLASSIFICATION.ID), f.rec.get(CLASSIFICATION.MNY_ID));
    }
    Map<Long, Long> mnyOfFresh = new HashMap<>();
    for (Row f : fresh.owned(spec(CLASSIFICATION_VALUE)).values()) {
      Long mny = f.rec.get(CLASSIFICATION_VALUE.MNY_ID);
      mnyOfFresh.put(f.rec.get(CLASSIFICATION_VALUE.ID), mny);
      if (db.fetchExists(CLASSIFICATION_VALUE, CLASSIFICATION_VALUE.MNY_ID.eq(mny))) {
        continue;
      }
      Long classification =
          db.select(CLASSIFICATION.ID)
              .from(CLASSIFICATION)
              .where(
                  CLASSIFICATION.MNY_ID.eq(
                      classificationMny.get(f.rec.get(CLASSIFICATION_VALUE.CLASSIFICATION_ID))))
              .fetchOne(CLASSIFICATION.ID);
      if (classification == null) {
        continue; // The classification is new, so nothing of the app's is in it.
      }
      Condition place = CLASSIFICATION_VALUE.PARENT_ID.isNull();
      Long parent = f.rec.get(CLASSIFICATION_VALUE.PARENT_ID);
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
          .and(CLASSIFICATION_VALUE.NAME.eq(f.rec.get(CLASSIFICATION_VALUE.NAME)))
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
      Record f = fresh.owned(spec(CATEGORY)).get(e.getKey()).rec;
      Long parent = f.get(CATEGORY.PARENT_ID);
      Condition place = CATEGORY.PARENT_ID.isNull().and(CATEGORY.KIND.eq(f.get(CATEGORY.KIND)));
      if (parent != null) {
        Long id = fresh.bookIdIfHeld(CATEGORY, fresh.keyOf(CATEGORY, parent));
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
        out.put(app.get(CATEGORY.ID), e.getValue().rec.get(CATEGORY.ID));
      }
    }
    return out;
  }

  /** As {@link #setAsideCategories}: the same classification and parent. */
  private Map<Long, Long> setAsideValues(Plan p) {
    Map<Long, Long> out = new LinkedHashMap<>();
    for (Map.Entry<String, Row> e : p.updates.entrySet()) {
      Record f = fresh.owned(spec(CLASSIFICATION_VALUE)).get(e.getKey()).rec;
      Long classification =
          fresh.bookIdIfHeld(
              CLASSIFICATION,
              fresh.keyOf(CLASSIFICATION, f.get(CLASSIFICATION_VALUE.CLASSIFICATION_ID)));
      if (classification == null) {
        continue; // The classification is new, so nothing of the app's is in it.
      }
      Long parent = f.get(CLASSIFICATION_VALUE.PARENT_ID);
      Condition place = CLASSIFICATION_VALUE.PARENT_ID.isNull();
      if (parent != null) {
        Long id =
            fresh.bookIdIfHeld(CLASSIFICATION_VALUE, fresh.keyOf(CLASSIFICATION_VALUE, parent));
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
        out.put(app.get(CLASSIFICATION_VALUE.ID), e.getValue().rec.get(CLASSIFICATION_VALUE.ID));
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
      Record f = fresh.owned(s).get(key).rec;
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
      goneNames.put(r.rec.get(CATEGORY.ID), r.rec.get(CATEGORY.NAME));
    }
    TooDeepCategories tooDeep = new TooDeepCategories(db, moneyCategoryDepths(), goneNames);
    for (Row r : p.gone) {
      if (tooDeep.setAside(r.rec.get(CATEGORY.ID))) {
        leftHidden.get(CATEGORY).remove(r.key);
      }
    }
    return tooDeep;
  }

  /** The depth Money gives each of its categories in the book, by the book's id. */
  private Map<Long, Long> moneyCategoryDepths() {
    Map<Long, Long> out = new HashMap<>();
    for (Row f : fresh.owned(spec(CATEGORY)).values()) {
      if (f.bookId != 0) {
        out.put(f.bookId, f.rec.get(CATEGORY.DEPTH));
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
    for (Map.Entry<String, Row> e : p.updates.entrySet()) {
      Row f = fresh.owned(s).get(e.getKey());
      Row r = e.getValue();
      if (Objects.equals(f.rec.get(CATEGORY.KIND), r.rec.get(CATEGORY.KIND))) {
        continue;
      }
      long id = r.rec.get(CATEGORY.ID);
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
        stopForAppRow(s, r.rec.get(CATEGORY.MNY_ID));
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
    String extractor = source.extractorVersion() == null ? "unknown" : source.extractorVersion();
    return "staging " + MnyImport.STAGING_VERSION + "; extractor " + extractor + "; re-import";
  }

  /** What each table needs, from one reading of the book. */
  private Map<Spec, Plan> plans() {
    BookRows book = new BookRows(db, fresh);
    Map<Spec, Plan> plans = new LinkedHashMap<>();
    for (Spec s : SPECS) {
      plans.put(s, plan(book, s));
    }
    return plans;
  }

  private Plan plan(BookRows book, Spec s) {
    Plan p = new Plan();
    LinkedHashMap<String, Row> money = fresh.owned(s);
    Map<String, Row> differ = new HashMap<>();
    book.read(
        s,
        r -> {
          Row f = money.get(r.key);
          if (f == null) {
            p.gone.add(r.slim(s));
            return;
          }
          f.held = true;
          f.bookId = r.bookId;
          if (!f.same(r)) {
            differ.put(f.key, r.slim(s));
            if (s.kept != null && s.id != null) {
              r.rec = null; // Its id is enough to update it, and every row can have changed.
            }
          }
        });
    // In the fresh book's order.
    for (Row f : money.values()) {
      Row r = differ.get(f.key);
      if (!f.held) {
        p.inserts.add(f.key);
        if (f.late != null) {
          p.late.add(f);
        }
      } else if (r != null) {
        p.updates.put(f.key, r);
        if (!f.sameLate(r)) {
          p.late.add(f);
        }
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
    if (s.unique.isEmpty() && s.late == null) {
      for (Row r : p.gone) {
        if (alreadyHidden(s, r)) {
          leftHidden.get(s.table).add(r.key);
        }
      }
      return;
    }
    Set<String> lateChanges = new HashSet<>();
    for (Row f : p.late) {
      lateChanges.add(f.key);
    }
    List<Row> rows = new ArrayList<>(p.gone);
    rows.addAll(p.updates.values());
    for (Row r : rows) {
      boolean gone = !p.updates.containsKey(r.key);
      if (gone && alreadyHidden(s, r) && !nameNeeded(s, r)) {
        leftHidden.get(s.table).add(r.key);
        continue;
      }
      Map<org.jooq.Field<?>, Object> m = new LinkedHashMap<>();
      for (TableField<?, ?> f : s.unique) {
        m.put(f, f.getType() == String.class ? PLACEHOLDER + r.rec.get("uid") : null);
      }
      if (!gone && s.table.equals(CATEGORY)) {
        m.put(CATEGORY.PARENT_ID, null);
        m.put(CATEGORY.DEPTH, 0L);
      }
      if (s.late != null && (gone || lateChanges.contains(r.key))) {
        m.put(s.late, null);
      }
      if (!m.isEmpty()) {
        db.update(s.table).set(m).where(at(s, r)).execute();
      }
    }
  }

  private static boolean alreadyHidden(Spec s, Row r) {
    return s.hidden != null && ((Number) r.rec.get(s.hidden)).longValue() == 1L;
  }

  /** Whether a fresh row has one of this row's unique values, so it must give it up first. */
  private boolean nameNeeded(Spec s, Row r) {
    for (TableField<?, ?> u : s.unique) {
      Object v = r.rec.get(u);
      for (Row f : fresh.owned(s).values()) {
        Object w = f.rec.get(u);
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
  private void write(Spec s, Plan p, Map<Long, String> expenseTypes) {
    writeRows(s, p);
    if (s.table.equals(CATEGORY)) {
      restoreExpenseTypes(expenseTypes);
    }
  }

  /** The expense type of each category of the book that has one, by its id. */
  private Map<Long, String> expenseTypes() {
    return db.select(CATEGORY.ID, CATEGORY.EXPENSE_TYPE)
        .from(CATEGORY)
        .where(CATEGORY.EXPENSE_TYPE.isNotNull())
        .fetchMap(CATEGORY.ID, CATEGORY.EXPENSE_TYPE);
  }

  /**
   * A category whose kind changes clears its subcategories' expense types (the schema's cascade),
   * an app setting. A subcategory Money then moves under an expense category gets its own back.
   */
  private void restoreExpenseTypes(Map<Long, String> expenseTypes) {
    for (Row f : fresh.owned(spec(CATEGORY)).values()) {
      String type = expenseTypes.get(f.bookId);
      if (type != null && "expense".equals(f.rec.get(CATEGORY.KIND))) {
        db.update(CATEGORY)
            .set(CATEGORY.EXPENSE_TYPE, type)
            .where(CATEGORY.ID.eq(f.bookId).and(CATEGORY.EXPENSE_TYPE.isNull()))
            .execute();
      }
    }
  }

  private void writeRows(Spec s, Plan p) {
    if (p.inserts.isEmpty() && p.updates.isEmpty()) {
      return;
    }
    fresh.readKeys(
        s,
        (key, parentKey, money) -> {
          if (p.inserts.contains(key)) {
            insert(s, fresh.owned(s).get(key), money);
            add(s, SyncAction.INSERTED);
          } else if (p.updates.containsKey(key)) {
            update(s, p.updates.get(key), money);
          }
        });
  }

  private void update(Spec s, Row r, Record money) {
    Map<org.jooq.Field<?>, Object> m = values(s, money);
    if (s.table.equals(TXN)) {
      m.put(TXN.IMPORT_RUN_ID, runId);
      moveOtherSides(r.bookId, (Long) m.get(TXN.ACCOUNT_ID));
    }
    keepAppOwnedValid(s, money, m);
    db.update(s.table).set(m).where(at(s, r)).execute();
    add(s, SyncAction.UPDATED);
    if (r.updatedAt > lastFinish) {
      add(s, SyncAction.REPLACED_APP_EDITS);
    }
  }

  /**
   * Moves on the revision of the other side of each transfer of a transaction that is about to
   * change account. The other side shows that account, so an editor still holding it would make the
   * transfer again, to the old account, on its next save.
   */
  private void moveOtherSides(long txnId, long accountId) {
    var mine = TXN_SPLIT.as("mine");
    var other = TXN_SPLIT.as("other");
    var changing = TXN.as("changing");
    db.update(TXN)
        .set(TXN.REVISION, TXN.REVISION.plus(1L))
        .where(
            TXN.ID.in(
                DSL.select(other.TXN_ID)
                    .from(changing)
                    .join(mine)
                    .on(mine.TXN_ID.eq(changing.ID))
                    .join(other)
                    .on(other.ID.eq(mine.TRANSFER_SPLIT_ID))
                    .where(changing.ID.eq(txnId))
                    .and(changing.ACCOUNT_ID.ne(accountId))))
        .execute();
  }

  /**
   * The app's columns that the schema allows only with some values of Money's (an account's kind, a
   * category's kind): cleared when Money's value no longer allows them. They are already clear
   * otherwise, so setting them is harmless.
   */
  private static void keepAppOwnedValid(Spec s, Record money, Map<org.jooq.Field<?>, Object> m) {
    if (s.table.equals(ACCOUNT)) {
      String kind = money.get(ACCOUNT.KIND);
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
    } else if (s.table.equals(CATEGORY) && !"expense".equals(money.get(CATEGORY.KIND))) {
      m.put(CATEGORY.EXPENSE_TYPE, null);
    }
  }

  private void insert(Spec s, Row f, Record money) {
    Map<org.jooq.Field<?>, Object> m = values(s, money);
    for (TableField<?, ?> a : s.appOwned) {
      if (!SCHEDULE_LINK.contains(a)) {
        m.put(a, money.get(a));
      }
    }
    if (s.table.field("uid") != null) {
      m.put(s.table.field("uid"), Uid.next());
    }
    if (s.table.field("mny_id") != null) {
      m.put(s.table.field("mny_id"), money.get(s.table.field("mny_id")));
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
      f.bookId = db.insertInto(s.table).set(m).returningResult(s.id).fetchOne(0, Long.class);
    } else {
      db.insertInto(s.table).set(m).execute();
    }
  }

  /** Money's values of a fresh row, references resolved to the book's ids. */
  private Map<org.jooq.Field<?>, Object> values(Spec s, Record money) {
    Map<org.jooq.Field<?>, Object> m = new LinkedHashMap<>();
    for (TableField<?, ?> col : s.compared) {
      Table<?> ref = s.refs.get(col);
      Object v = money.get(col);
      m.put(col, ref == null ? v : fresh.bookId(ref, fresh.keyOf(ref, v)));
    }
    return m;
  }

  /**
   * Money's "paid in full" on each imported card of the book that has neither a statement day nor a
   * payment rule (D15, D20): a card the user has set either on keeps both, and so does one Money no
   * longer pays in full. A fill on a row not otherwise written counts as an update.
   *
   * @param counted ids of rows not in the plan that are counted as updated already
   */
  private void fillCardPayments(Plan p, Set<Long> counted) {
    Spec s = spec(ACCOUNT);
    for (Row f : fresh.owned(s).values()) {
      String rule = f.rec.get(ACCOUNT.PAYMENT_RULE);
      if (rule == null) {
        continue;
      }
      int filled =
          db.update(ACCOUNT)
              .set(ACCOUNT.STATEMENT_DAY, f.rec.get(ACCOUNT.STATEMENT_DAY))
              .set(ACCOUNT.PAYMENT_RULE, rule)
              .where(ACCOUNT.ID.eq(f.bookId))
              .and(ACCOUNT.STATEMENT_DAY.isNull())
              .and(ACCOUNT.PAYMENT_RULE.isNull())
              .execute();
      if (filled == 1
          && !p.inserts.contains(f.key)
          && !p.updates.containsKey(f.key)
          && !counted.contains(f.bookId)) {
        add(s, SyncAction.UPDATED);
      }
    }
  }

  /**
   * The end of the account number, and the whole one when the book keeps them, on each imported
   * account whose number was read from Money (D15). One with no number in Money, or one that could
   * not be read, keeps what the app has. A change on a row not otherwise written counts as an
   * update, and as a replaced app edit where the row was edited in the app and had other last four;
   * a whole number filled in or removed replaces no edit.
   *
   * @return the ids of the rows counted here
   */
  private Set<Long> writeAccountNumbers(Plan p) {
    Spec s = spec(ACCOUNT);
    // Compared in Java: the column is never in a query predicate (docs/privacy-and-logging.md).
    var now =
        db.select(
                ACCOUNT.ID,
                ACCOUNT.ACCOUNT_NUMBER_LAST4,
                ACCOUNT.ACCOUNT_NUMBER_SECRET,
                ACCOUNT.UPDATED_AT_MS)
            .from(ACCOUNT)
            .fetchMap(ACCOUNT.ID);
    boolean keepFull = MnyImport.keepsFullAccountNumbers(db);
    Set<Long> counted = new HashSet<>();
    for (Row f : fresh.owned(s).values()) {
      String last4 = f.rec.get(ACCOUNT.ACCOUNT_NUMBER_LAST4);
      if (last4 == null) {
        continue;
      }
      Record book = now.get(f.bookId);
      String old = book.get(ACCOUNT.ACCOUNT_NUMBER_LAST4);
      boolean same = last4.equals(old);
      byte[] oldFull = book.get(ACCOUNT.ACCOUNT_NUMBER_SECRET);
      byte[] full = keepFull ? f.rec.get(ACCOUNT.ACCOUNT_NUMBER_SECRET) : null;
      if (keepFull && full == null && same) {
        // The file was read before the user chose to keep whole numbers: it says nothing of this
        // one.
        full = oldFull;
      }
      if (same && Arrays.equals(full, oldFull)) {
        continue;
      }
      db.update(ACCOUNT)
          .set(ACCOUNT.ACCOUNT_NUMBER_LAST4, last4)
          .set(ACCOUNT.ACCOUNT_NUMBER_SECRET, full)
          .where(ACCOUNT.ID.eq(f.bookId))
          .execute();
      if (!p.inserts.contains(f.key) && !p.updates.containsKey(f.key)) {
        add(s, SyncAction.UPDATED);
        counted.add(f.bookId);
        if (!same && old != null && book.get(ACCOUNT.UPDATED_AT_MS) > lastFinish) {
          add(s, SyncAction.REPLACED_APP_EDITS);
        }
      }
    }
    return counted;
  }

  /**
   * What Money holds, except that a card paid in full with no closing day counts only while the
   * book's card has neither setting: the count asks the user to set them.
   */
  private Map<ImportCount, Long> moneyCounts() {
    Map<ImportCount, Long> m = new EnumMap<>(money.counts());
    long unset =
        source.paidInFullWithNoDay().stream()
            .filter(
                mny ->
                    db.fetchExists(
                        ACCOUNT,
                        ACCOUNT.MNY_ID.eq(mny),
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
    try (Cursor<? extends Record> links =
        scratch
            .dsl()
            .select(TXN.ID, TXN.SCHEDULE_ID, TXN.SCHEDULE_OCCURRENCE_ON)
            .from(TXN)
            .where(TXN.SCHEDULE_ID.isNotNull())
            .orderBy(TXN.ID)
            .fetchLazy()) {
      for (Record paid : links) {
        String key = fresh.keyOf(TXN, paid.get(TXN.ID));
        String schedule = fresh.keyOf(SCHEDULE, paid.get(TXN.SCHEDULE_ID));
        int filled =
            db.update(TXN)
                .set(TXN.SCHEDULE_OCCURRENCE_ON, paid.get(TXN.SCHEDULE_OCCURRENCE_ON))
                .set(TXN.SCHEDULE_ID, fresh.bookId(SCHEDULE, schedule))
                .where(TXN.ID.eq(fresh.bookId(TXN, key)).and(TXN.SCHEDULE_ID.isNull()))
                .execute();
        if (filled == 1 && !p.inserts.contains(key) && !p.updates.containsKey(key)) {
          add(s, SyncAction.UPDATED);
        }
      }
    }
  }

  /**
   * The keys of the transactions with a line, an investment's figures, or a classification of
   * theirs or of a line, that the plans insert, update (a transfer link included) or delete.
   */
  private Set<String> txnsWithChangedParts(Map<Spec, Plan> plans) {
    Set<String> keys = parentsOfChanged(TXN_SPLIT, plans);
    keys.addAll(parentsOfChanged(INVESTMENT_TXN, plans));
    keys.addAll(parentsOfChanged(TXN_CLASSIFICATION, plans));
    for (String line : parentsOfChanged(SPLIT_CLASSIFICATION, plans)) {
      // A line's key is its transaction's key and its place there.
      keys.add(line.substring(0, line.lastIndexOf('#')));
    }
    return keys;
  }

  /** The keys of the parents of the table's rows that its plan inserts, updates or deletes. */
  private Set<String> parentsOfChanged(Table<?> t, Map<Spec, Plan> plans) {
    Spec s = spec(t);
    Plan p = plans.get(s);
    Set<String> keys = new LinkedHashSet<>();
    p.updates.values().forEach(r -> keys.add(r.parentKey));
    p.gone.forEach(r -> keys.add(r.parentKey));
    p.late.forEach(f -> keys.add(f.parentKey));
    LinkedHashMap<String, Row> rows = fresh.owned(s);
    p.inserts.forEach(k -> keys.add(rows.get(k).parentKey));
    return keys;
  }

  /**
   * Moves on the revision of each of these transactions that is still in the book, so an editor
   * holding its old version is refused ({@code TxnStore}). A header update has moved it already;
   * once more does no harm. Setting only the revision leaves {@code updated_at_ms}, so the next
   * re-import does not take this for an edit made in the app.
   */
  private void moveRevisions(Set<String> txnKeys) {
    List<Long> ids = new ArrayList<>();
    for (String key : txnKeys) {
      Long id = fresh.bookIdIfHeld(TXN, key);
      if (id != null) { // Else it is gone from Money, and from the book.
        ids.add(id);
      }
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
      m.put(s.late, fresh.bookId(s.table, f.late));
      Condition where =
          s.id != null ? s.id.eq(f.bookId) : s.parentField.eq(fresh.bookId(s.parent, f.key));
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
      Object mny = s.table.field("mny_id") == null ? null : pending.get(0).rec.get("mny_id");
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
      keptHidden.get(s.table).add(r.key);
      if (leftHidden.get(s.table).contains(r.key)) {
        continue; // Hidden by an earlier re-import, and nothing about it changes.
      }
      Map<org.jooq.Field<?>, Object> m = new LinkedHashMap<>();
      for (TableField<?, ?> f : s.unique) {
        m.put(f, r.rec.get(f));
      }
      m.put(s.hidden, 1L);
      try {
        db.update(s.table).set(m).where(at(s, r)).execute();
      } catch (DataAccessException e) {
        // Its name was taken meanwhile by a row Money added: hiding it would make a duplicate.
        long mny = ((Number) r.rec.get("mny_id")).longValue();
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
        if (referenced(s.table, r.rec)) {
          continue;
        }
        db.deleteFrom(s.table).where(at(s, r)).execute();
        add(s, SyncAction.DELETED);
        // An app edit lost with the row: for a child row, only while its parent stays (a line the
        // app added to, or changed in, a row Money still has). A parent that goes counts its own,
        // and once for any edit of its children: editing only a line stamps the line, not the
        // parent (issue #147), and the children go first.
        boolean counts = !s.isChild() || fresh.owned.get(s.parent).containsKey(r.parentKey);
        boolean edited =
            r.updatedAt > lastFinish || editedBelow.getOrDefault(s.table, Set.of()).contains(r.key);
        if (edited && counts) {
          add(s, SyncAction.REPLACED_APP_EDITS);
        } else if (edited) {
          editedBelow.computeIfAbsent(s.parent, k -> new HashSet<>()).add(r.parentKey);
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
    BookRows after = new BookRows(db, fresh);
    boolean ok = true;
    for (Spec s : SPECS) {
      LinkedHashMap<String, Row> want = fresh.owned(s);
      Set<String> hidden = keptHidden.get(s.table);
      long[] same = {0};
      long[] extra = {0};
      after.read(
          s,
          r -> {
            Row f = want.get(r.key);
            if (f == null) {
              extra[0] += hidden.contains(r.key) ? 0 : 1;
            } else if (f.same(r)) {
              same[0]++;
            }
          });
      long wrong = want.size() - same[0] + extra[0];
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

  /** Finds a row of the book. */
  private static Condition at(Spec s, Row r) {
    return s.id != null ? s.id.eq(r.bookId) : pk(s.table, r.rec);
  }

  private static Condition pk(Table<?> table, Record rec) {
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
