package io.github.seud0nym.moneyredux.server.imports;

import io.github.seud0nym.moneyredux.server.imports.ImportException.Reason;
import java.sql.Connection;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.Name;
import org.jooq.Record;
import org.jooq.Result;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.jooq.impl.SQLDataType;

/**
 * The rows of a staging file that the import reads, in Money id order: the core ledger here, with
 * {@link StagedInvestments} and {@link StagedPlanning}. The staging schema has no generated jOOQ
 * classes (it belongs to the importer), so these few fixed queries are plain SQL; none takes a
 * parameter.
 */
record Staged(
    String extractorVersion,
    String sourceIdentity,
    String sourceFileId,
    Long sourceSavedAtMs,
    Long extractedAtMs,
    List<Institution> institutions,
    List<Account> accounts,
    List<Payee> payees,
    List<Category> categories,
    Groupings groupings,
    List<Classification> classifications,
    List<Value> values,
    List<Txn> txns,
    List<Split> splits,
    List<SplitTransfer> splitTransfers,
    List<TxnClass> txnClasses,
    List<SplitClass> splitClasses,
    Map<Long, Long> balances,
    StagedInvestments investments,
    StagedPlanning planning) {

  record Institution(long id, String name, String notes, boolean hidden) {}

  record Account(
      long id,
      String name,
      String kind,
      String openedOn,
      String closedOn,
      long openingCents,
      Long relatedId,
      Long institutionId,
      boolean favourite,
      Long creditLimitCents,
      Long srcLimitCents,
      String notes,
      boolean paidInFull,
      Long statementDay,
      String accountNumberLast4,
      boolean accountNumberLocked,
      String accountNumberFull) {

    @Override
    public String toString() {
      return "Account[]"; // it has the account's number: never in a log or an error
    }

    /** An open card paid in full whose closing day Money does not tell (D20). */
    boolean paidInFullWithNoDay() {
      return paidInFull && statementDay == null && closedOn == null;
    }
  }

  record Payee(long id, String name, Long parentId, boolean hidden) {}

  /** Money's headings left out ({@link Groupings}): one under a heading has no parent. */
  record Category(long id, Long parentId, String name, String kind) {}

  record Classification(long id, String name, Long slot) {}

  record Value(long id, Long classificationId, String name, Long parentId) {}

  record Txn(
      long id,
      long accountId,
      String postedOn,
      String number,
      Long payeeId,
      String memo,
      long amountCents,
      Long transferTxnId,
      String clearedState,
      boolean isVoid,
      Long scheduleId,
      String scheduleOccurrenceOn) {}

  /** {@code categoryId} is null too where Money names one of its headings. */
  record Split(long txnId, long splitNo, Long categoryId, long amountCents, String memo) {}

  record SplitTransfer(long txnId, long splitNo, long transferTxnId) {}

  record TxnClass(long txnId, long slot, long valueId) {}

  record SplitClass(long txnId, long splitNo, long slot, long valueId) {}

  /** The Money file's identity, if it is one (64 lowercase hex digits); else null. */
  private static String identity(String value) {
    return value != null && value.matches("[0-9a-f]{64}") ? value : null;
  }

  /**
   * An ISO-8601 instant as epoch milliseconds; null when absent, not an instant, or before 1970
   * (the column holds none).
   */
  private static Long epochMs(String value) {
    if (value == null) {
      return null;
    }
    try {
      long ms = Instant.parse(value).toEpochMilli();
      return ms >= 0 ? ms : null;
    } catch (DateTimeException | ArithmeticException e) {
      return null;
    }
  }

  /**
   * Refuses a staging file whose source times are missing, or whose source was saved after it was
   * extracted (design D15b): that time is ahead of the clock, and recording it would make every
   * later save look older.
   */
  void checkSourceTimes() {
    if (sourceSavedAtMs == null || extractedAtMs == null) {
      throw new ImportException(Reason.SOURCE_TIME_MISSING);
    }
    if (sourceSavedAtMs > extractedAtMs) {
      throw new ImportException(Reason.SOURCE_TIME_FUTURE);
    }
  }

  /**
   * @throws ImportException {@code STAGING_VERSION} when the file is another schema version; any
   *     other exception means the file is not a readable staging file
   */
  static Staged read(Connection connection, int version) {
    DSLContext db = DSL.using(connection, SQLDialect.SQLITE);
    Map<String, String> meta = new HashMap<>();
    for (Record r : rows(db, "SS", "select key, value from meta")) {
      meta.put(r.get(0, String.class), r.get(1, String.class));
    }
    // meta first: a SQLite file without the staging tables is not a staging file at all.
    Object userVersion = db.fetchValue("pragma user_version");
    if (!(userVersion instanceof Number n)
        || n.intValue() != version
        || !String.valueOf(version).equals(meta.get("schema_version"))) {
      throw new ImportException(Reason.STAGING_VERSION);
    }
    Map<Long, Long> balances = new HashMap<>();
    for (Record r : rows(db, "LL", "select account_id, balance_cents from v_account_balance")) {
      balances.put(r.get(0, Long.class), r.get(1, Long.class));
    }
    Groupings groupings =
        new Groupings(
            Set.copyOf(
                rows(db, "L", "select id from category where is_grouping = 1")
                    .map(r -> lng(r, 0))));
    return new Staged(
        meta.get("extractor_version"),
        identity(meta.get("source_identity")),
        identity(meta.get("source_file_id")),
        epochMs(meta.get("source_mtime")),
        epochMs(meta.get("extracted_at")),
        rows(db, "LSSL", "select id, name, notes, is_hidden from institution order by id")
            .map(r -> new Institution(lng(r, 0), str(r, 1), str(r, 2), bool(r, 3))),
        rows(
                db,
                "LSSSSLLLLLLSLLSLS",
                "select id, name, kind, opened_on, closed_on, opening_balance_cents,"
                    + " related_account_id, institution_id, is_favourite, credit_limit_cents,"
                    + " src_limit_cents, notes, is_paid_in_full, statement_day,"
                    + " account_number_last4, account_number_state = 'locked',"
                    + " account_number_full"
                    + " from account order by id")
            .map(
                r ->
                    new Account(
                        lng(r, 0),
                        str(r, 1),
                        str(r, 2),
                        str(r, 3),
                        str(r, 4),
                        lng(r, 5),
                        opt(r, 6),
                        opt(r, 7),
                        bool(r, 8),
                        opt(r, 9),
                        opt(r, 10),
                        str(r, 11),
                        bool(r, 12),
                        opt(r, 13),
                        str(r, 14),
                        bool(r, 15),
                        str(r, 16))),
        rows(db, "LSLL", "select id, name, parent_id, is_hidden from payee order by id")
            .map(r -> new Payee(lng(r, 0), str(r, 1), opt(r, 2), bool(r, 3))),
        rows(
                db,
                "LLSS",
                "select id, parent_id, name, kind from category where is_grouping = 0 order by id")
            .map(
                r ->
                    new Category(
                        lng(r, 0),
                        groupings.contains(opt(r, 1)) ? null : opt(r, 1),
                        str(r, 2),
                        str(r, 3))),
        groupings,
        rows(db, "LSL", "select id, name, slot from classification order by id")
            .map(r -> new Classification(lng(r, 0), str(r, 1), opt(r, 2))),
        rows(
                db,
                "LLSL",
                "select id, classification_id, name, parent_id from classification_value order by id")
            .map(r -> new Value(lng(r, 0), opt(r, 1), str(r, 2), opt(r, 3))),
        rows(
                db,
                "LLSSLSLLSLLS",
                "select id, account_id, posted_on, number, payee_id, memo, amount_cents,"
                    + " transfer_txn_id, cleared_state, is_void, schedule_id,"
                    + " schedule_occurrence_on from txn order by id")
            .map(
                r ->
                    new Txn(
                        lng(r, 0),
                        lng(r, 1),
                        str(r, 2),
                        str(r, 3),
                        opt(r, 4),
                        str(r, 5),
                        lng(r, 6),
                        opt(r, 7),
                        str(r, 8),
                        bool(r, 9),
                        opt(r, 10),
                        str(r, 11))),
        rows(
                db,
                "LLLLS",
                "select txn_id, split_no, category_id, amount_cents, memo from txn_split"
                    + " order by txn_id, split_no")
            .map(
                r ->
                    new Split(
                        lng(r, 0),
                        lng(r, 1),
                        groupings.drop(opt(r, 2), ImportCount.TXN_SPLIT_CATEGORY_GROUPING),
                        lng(r, 3),
                        str(r, 4))),
        rows(
                db,
                "LLL",
                "select txn_id, split_no, transfer_txn_id from split_transfer"
                    + " order by txn_id, split_no")
            .map(r -> new SplitTransfer(lng(r, 0), lng(r, 1), lng(r, 2))),
        rows(
                db,
                "LLL",
                "select txn_id, slot, value_id from txn_classification order by txn_id, slot")
            .map(r -> new TxnClass(lng(r, 0), lng(r, 1), lng(r, 2))),
        rows(
                db,
                "LLLL",
                "select txn_id, split_no, slot, value_id from txn_split_classification"
                    + " order by txn_id, split_no, slot")
            .map(r -> new SplitClass(lng(r, 0), lng(r, 1), lng(r, 2), lng(r, 3))),
        balances,
        StagedInvestments.read(db),
        StagedPlanning.read(db, groupings));
  }

  /**
   * Runs one fixed query, reading column i as {@code types.charAt(i)} says: {@code L} a 64-bit
   * integer, {@code S} text. Without the types the driver reads a column declared {@code INTEGER}
   * as a 32-bit int, and a value past 2^31 (a quantity x 10^6 above 2,147 units) wraps.
   */
  static Result<Record> rows(DSLContext db, String types, String sql) {
    Field<?>[] fields = new Field<?>[types.length()];
    for (int i = 0; i < fields.length; i++) {
      Name name = DSL.name("c" + i);
      fields[i] =
          types.charAt(i) == 'S'
              ? DSL.field(name, SQLDataType.VARCHAR)
              : DSL.field(name, SQLDataType.BIGINT);
    }
    return db.resultQuery(sql).coerce(fields).fetch();
  }

  private static long lng(Record r, int i) {
    return r.get(i, Long.class);
  }

  private static Long opt(Record r, int i) {
    return r.get(i, Long.class);
  }

  private static String str(Record r, int i) {
    return r.get(i, String.class);
  }

  private static boolean bool(Record r, int i) {
    Long v = r.get(i, Long.class);
    return v != null && v != 0;
  }
}
