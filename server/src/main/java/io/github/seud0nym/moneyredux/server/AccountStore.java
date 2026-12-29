package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT;
import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT_GROUP;
import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT_KIND_DEFAULT;
import static io.github.seud0nym.moneyredux.server.db.Tables.CURRENCY;
import static io.github.seud0nym.moneyredux.server.db.Tables.INSTITUTION;
import static io.github.seud0nym.moneyredux.server.db.Tables.LOYALTY_PROGRAM;
import static io.github.seud0nym.moneyredux.server.db.Tables.SCHEDULE;
import static io.github.seud0nym.moneyredux.server.db.Tables.SCHEDULE_SPLIT;
import static io.github.seud0nym.moneyredux.server.db.Tables.STATEMENT;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN;

import io.github.seud0nym.moneyredux.server.book.Uid;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.Record;
import org.jooq.Record1;
import org.jooq.Table;
import org.jooq.impl.DSL;

/**
 * Writes accounts: create and update, with every rule of the {@code account} table in
 * docs/schema-design.md checked first and refused with a code and parameters, so that the
 * database's own CHECKs are never what the user sees. Run inside one database transaction.
 *
 * <p>The version is the row's {@code updated_at_ms}, which the {@code account_updated} trigger
 * moves on every change (strictly: at least one more than before), so a second editor holding the
 * old version is refused with {@link ErrorCode#STALE}. The write lock is taken before the version
 * is read, as {@link TxnStore} does.
 */
final class AccountStore {

  static final Set<String> FIELDS =
      Set.of(
          "name",
          "kind",
          "currencyCode",
          "groupUid",
          "institutionUid",
          "openedOn",
          "closedOn",
          "relatedAccountUid",
          "favourite",
          "includeInForecast",
          "sortOrder",
          "accountNumberLast4",
          "creditLimitCents",
          "minimumPaymentCents",
          "paymentDueDay",
          "statementDay",
          "paymentRule",
          "annualRateE6",
          "loyaltyProgramUid",
          "notes");

  private static final Set<String> KINDS =
      Set.of("bank", "credit_card", "cash", "asset", "liability", "loan", "investment");
  static final String CREDIT_CARD = "credit_card";

  private static final Set<String> FORECAST_KINDS = Set.of("bank", "cash", "credit_card");
  private static final int MAX_TEXT = 4_000;

  private final DSLContext dsl;

  /** The cash account the write left out of the forecast, or null. */
  private String leftOutOfForecast;

  AccountStore(DSLContext dsl) {
    this.dsl = dsl;
  }

  /**
   * A parsed body. {@code groupSet}: {@code groupUid} was sent, so a create without it takes its
   * kind's default group and one with {@code null} has none. Kept out of {@link AccountInput}
   * because that record is the published request body.
   */
  record Parsed(AccountInput input, boolean groupSet) {}

  /** Reads and checks the body of a create or an update. */
  static Parsed parse(io.javalin.http.Context ctx) {
    RequestBody b = RequestBody.read(ctx, FIELDS);
    String last4 = b.optionalString("accountNumberLast4");
    if (last4 != null && last4.length() > 4) {
      throw RequestBody.badRequest("accountNumberLast4");
    }
    String notes = b.optionalString("notes");
    String kind = b.requiredString("kind");
    if (!KINDS.contains(kind)) {
      throw RequestBody.badRequest("kind");
    }
    Long credit = b.optionalLong("creditLimitCents");
    Long minimum = b.optionalLong("minimumPaymentCents");
    Long dueDay = b.optionalLong("paymentDueDay");
    if (credit != null && credit < 0) {
      throw RequestBody.badRequest("creditLimitCents");
    }
    if (minimum != null && minimum < 0) {
      throw RequestBody.badRequest("minimumPaymentCents");
    }
    checkDayOfMonth(dueDay, "paymentDueDay");
    Long statementDay = b.optionalLong("statementDay");
    checkDayOfMonth(statementDay, "statementDay");
    String paymentRule = b.optionalString("paymentRule");
    // The table also reserves 'minimum' (D20), which nothing works out yet.
    if (paymentRule != null && !paymentRule.equals(ScheduleStore.STATEMENT_BALANCE)) {
      throw RequestBody.badRequest("paymentRule");
    }
    String closedOn = b.optionalString("closedOn");
    if (closedOn != null && !RegisterHandler.isDate(closedOn)) {
      throw RequestBody.badRequest("closedOn");
    }
    AccountInput in =
        new AccountInput(
            Lists.name(b.optionalString("name")),
            kind,
            b.requiredString("currencyCode"),
            b.optionalString("groupUid"),
            b.optionalString("institutionUid"),
            b.requiredDate("openedOn"),
            closedOn,
            b.optionalString("relatedAccountUid"),
            b.optionalBoolean("favourite"),
            b.optionalBoolean("includeInForecast"),
            b.optionalLong("sortOrder"),
            last4,
            credit,
            minimum,
            dueDay,
            statementDay,
            paymentRule,
            b.optionalLong("annualRateE6"),
            b.optionalString("loyaltyProgramUid"),
            notes);
    return new Parsed(in, b.has("groupUid"));
  }

  /** Makes an account; returns its uid. */
  String create(AccountInput in, boolean groupSet) {
    lockForWrite();
    checkNotes(in.notes());
    checkKindRules(in, false);
    checkDates(in);
    requireCurrency(in.currencyCode());
    Long groupId =
        groupSet
            ? ref(ACCOUNT_GROUP, ACCOUNT_GROUP.ID, ACCOUNT_GROUP.UID, in.groupUid(), "groupUid")
            : dsl.select(ACCOUNT_KIND_DEFAULT.ACCOUNT_GROUP_ID)
                .from(ACCOUNT_KIND_DEFAULT)
                .where(ACCOUNT_KIND_DEFAULT.KIND.eq(in.kind()))
                .fetchOne(ACCOUNT_KIND_DEFAULT.ACCOUNT_GROUP_ID);
    Long institutionId =
        ref(INSTITUTION, INSTITUTION.ID, INSTITUTION.UID, in.institutionUid(), "institutionUid");
    Long relatedId =
        ref(ACCOUNT, ACCOUNT.ID, ACCOUNT.UID, in.relatedAccountUid(), "relatedAccountUid");
    Long loyaltyId =
        ref(
            LOYALTY_PROGRAM,
            LOYALTY_PROGRAM.ID,
            LOYALTY_PROGRAM.UID,
            in.loyaltyProgramUid(),
            "loyaltyProgramUid");
    requireNameFree(in.name(), null);
    String uid = Uid.next();
    dsl.insertInto(ACCOUNT)
        .set(ACCOUNT.UID, uid)
        .set(ACCOUNT.NAME, in.name())
        .set(ACCOUNT.KIND, in.kind())
        .set(ACCOUNT.ACCOUNT_GROUP_ID, groupId)
        .set(ACCOUNT.INSTITUTION_ID, institutionId)
        .set(ACCOUNT.CURRENCY_CODE, in.currencyCode())
        .set(ACCOUNT.OPENED_ON, in.openedOn())
        .set(ACCOUNT.CLOSED_ON, in.closedOn())
        .set(ACCOUNT.RELATED_ACCOUNT_ID, relatedId)
        .set(ACCOUNT.IS_VALUE_ONLY, 0L)
        .set(ACCOUNT.IS_FAVOURITE, flag(in.favourite(), false))
        .set(
            ACCOUNT.INCLUDE_IN_FORECAST,
            flag(in.includeInForecast(), FORECAST_KINDS.contains(in.kind())))
        .set(ACCOUNT.SORT_ORDER, in.sortOrder() == null ? 0L : in.sortOrder())
        .set(ACCOUNT.ACCOUNT_NUMBER_LAST4, in.accountNumberLast4())
        .set(ACCOUNT.CREDIT_LIMIT_CENTS, in.creditLimitCents())
        .set(ACCOUNT.MINIMUM_PAYMENT_CENTS, in.minimumPaymentCents())
        .set(ACCOUNT.PAYMENT_DUE_DAY, in.paymentDueDay())
        .set(ACCOUNT.STATEMENT_DAY, in.statementDay())
        .set(ACCOUNT.PAYMENT_RULE, in.paymentRule())
        .set(ACCOUNT.ANNUAL_RATE_E6, in.annualRateE6())
        .set(ACCOUNT.LOYALTY_PROGRAM_ID, loyaltyId)
        .set(ACCOUNT.NOTES, in.notes())
        .execute();
    if (relatedId != null) {
      leaveOutOfForecast(
          dsl.select(ACCOUNT.ID).from(ACCOUNT).where(ACCOUNT.UID.eq(uid)).fetchOne(ACCOUNT.ID),
          relatedId);
    }
    return uid;
  }

  /**
   * The uid of the cash account that {@link #create} or {@link #update} also changed, by linking an
   * investment account to it; null when there is none.
   */
  String leftOutOfForecast() {
    return leftOutOfForecast;
  }

  /**
   * A bank or cash account just linked to an investment account holds its cash, so it leaves the
   * forecast (docs/schema-design.md, section 3.2). Only when the link is made: after that the
   * setting is the user's. A cash account that names the investment account was linked already.
   */
  private void leaveOutOfForecast(long investmentId, long cashId) {
    leftOutOfForecast =
        dsl.update(ACCOUNT)
            .set(ACCOUNT.INCLUDE_IN_FORECAST, 0L)
            .where(ACCOUNT.ID.eq(cashId))
            .and(ACCOUNT.KIND.in(Holdings.CASH_KINDS))
            .and(ACCOUNT.INCLUDE_IN_FORECAST.eq(1L))
            .and(ACCOUNT.RELATED_ACCOUNT_ID.isDistinctFrom(investmentId))
            .returning(ACCOUNT.UID)
            .fetchOne(ACCOUNT.UID);
  }

  /**
   * Replaces the editable fields if the account is still at {@code version}. A value an import left
   * that these rules would refuse (a related account on a cash account, long notes) may be sent
   * back unchanged, so the rest of such an account can still be changed.
   */
  void update(String uid, long version, AccountInput in) {
    lockForWrite();
    Record cur =
        dsl.select(
                ACCOUNT.ID,
                ACCOUNT.KIND,
                ACCOUNT.CURRENCY_CODE,
                ACCOUNT.ACCOUNT_NUMBER_LAST4,
                ACCOUNT.UPDATED_AT_MS,
                ACCOUNT.RELATED_ACCOUNT_ID,
                ACCOUNT.NOTES)
            .from(ACCOUNT)
            .where(ACCOUNT.UID.eq(uid))
            .fetchOne();
    if (cur == null) {
      throw new ApiException(404, ErrorCode.NOT_FOUND, Map.of());
    }
    if (cur.get(ACCOUNT.UPDATED_AT_MS) != version) {
      throw new ApiException(409, ErrorCode.STALE, Map.of());
    }
    long id = cur.get(ACCOUNT.ID);
    if (!cur.get(ACCOUNT.KIND).equals(in.kind())) {
      throw new ApiException(400, ErrorCode.ACCOUNT_KIND_FIXED, Map.of("field", "kind"));
    }
    if (in.favourite() == null) {
      throw RequestBody.badRequest("favourite");
    }
    if (in.includeInForecast() == null) {
      throw RequestBody.badRequest("includeInForecast");
    }
    if (in.sortOrder() == null) {
      throw RequestBody.badRequest("sortOrder");
    }
    if (!Objects.equals(cur.get(ACCOUNT.NOTES), in.notes())) {
      checkNotes(in.notes());
    }
    Long storedRelated = cur.get(ACCOUNT.RELATED_ACCOUNT_ID);
    boolean relatedKept =
        storedRelated != null
            && dsl.fetchExists(
                ACCOUNT, ACCOUNT.ID.eq(storedRelated).and(ACCOUNT.UID.eq(in.relatedAccountUid())));
    checkKindRules(in, relatedKept);
    checkDates(in);
    if (!cur.get(ACCOUNT.CURRENCY_CODE).equals(in.currencyCode())) {
      requireCurrency(in.currencyCode());
      if (currencyLocked(dsl, id)) {
        throw new ApiException(
            400, ErrorCode.ACCOUNT_CURRENCY_LOCKED, Map.of("field", "currencyCode"));
      }
    }
    Long groupId =
        ref(ACCOUNT_GROUP, ACCOUNT_GROUP.ID, ACCOUNT_GROUP.UID, in.groupUid(), "groupUid");
    Long institutionId =
        ref(INSTITUTION, INSTITUTION.ID, INSTITUTION.UID, in.institutionUid(), "institutionUid");
    Long relatedId =
        ref(ACCOUNT, ACCOUNT.ID, ACCOUNT.UID, in.relatedAccountUid(), "relatedAccountUid");
    if (relatedId != null && relatedId == id) {
      throw new ApiException(
          400, ErrorCode.ACCOUNT_RELATED_SELF, Map.of("field", "relatedAccountUid"));
    }
    Long loyaltyId =
        ref(
            LOYALTY_PROGRAM,
            LOYALTY_PROGRAM.ID,
            LOYALTY_PROGRAM.UID,
            in.loyaltyProgramUid(),
            "loyaltyProgramUid");
    requireNameFree(in.name(), id);
    dsl.update(ACCOUNT)
        .set(ACCOUNT.NAME, in.name())
        .set(ACCOUNT.ACCOUNT_GROUP_ID, groupId)
        .set(ACCOUNT.INSTITUTION_ID, institutionId)
        .set(ACCOUNT.CURRENCY_CODE, in.currencyCode())
        .set(ACCOUNT.OPENED_ON, in.openedOn())
        .set(ACCOUNT.CLOSED_ON, in.closedOn())
        .set(ACCOUNT.RELATED_ACCOUNT_ID, relatedId)
        .set(ACCOUNT.IS_FAVOURITE, flag(in.favourite(), false))
        .set(ACCOUNT.INCLUDE_IN_FORECAST, flag(in.includeInForecast(), false))
        .set(ACCOUNT.SORT_ORDER, in.sortOrder())
        .set(ACCOUNT.ACCOUNT_NUMBER_LAST4, in.accountNumberLast4())
        .set(ACCOUNT.CREDIT_LIMIT_CENTS, in.creditLimitCents())
        .set(ACCOUNT.MINIMUM_PAYMENT_CENTS, in.minimumPaymentCents())
        .set(ACCOUNT.PAYMENT_DUE_DAY, in.paymentDueDay())
        .set(ACCOUNT.STATEMENT_DAY, in.statementDay())
        .set(ACCOUNT.PAYMENT_RULE, in.paymentRule())
        .set(ACCOUNT.ANNUAL_RATE_E6, in.annualRateE6())
        .set(ACCOUNT.LOYALTY_PROGRAM_ID, loyaltyId)
        .set(ACCOUNT.NOTES, in.notes())
        .where(ACCOUNT.ID.eq(id))
        .execute();
    if (!Objects.equals(cur.get(ACCOUNT.ACCOUNT_NUMBER_LAST4), in.accountNumberLast4())) {
      // The whole number the book has, if any, is not this account's any more.
      dsl.update(ACCOUNT).setNull(ACCOUNT.ACCOUNT_NUMBER_SECRET).where(ACCOUNT.ID.eq(id)).execute();
    }
    if (in.kind().equals("investment")
        && relatedId != null
        && !Objects.equals(relatedId, storedRelated)) {
      leaveOutOfForecast(id, relatedId);
    }
  }

  private static void checkNotes(String notes) {
    if (notes != null && notes.length() > MAX_TEXT) {
      throw RequestBody.badRequest("notes");
    }
  }

  /** The rules that depend on the account's kind. */
  private static void checkKindRules(AccountInput in, boolean relatedKept) {
    boolean card = in.kind().equals(CREDIT_CARD);
    if (!card) {
      notAllowed(in.creditLimitCents(), "creditLimitCents", in);
      notAllowed(in.minimumPaymentCents(), "minimumPaymentCents", in);
      notAllowed(in.paymentDueDay(), "paymentDueDay", in);
      notAllowed(in.statementDay(), "statementDay", in);
      notAllowed(in.paymentRule(), "paymentRule", in);
    }
    if (in.paymentRule() != null && in.statementDay() == null) {
      throw RequestBody.badRequest("statementDay");
    }
    if (in.kind().equals("loan") || in.kind().equals("investment")) {
      // Loans keep their rates in loan_rate; an investment has none.
      notAllowed(in.annualRateE6(), "annualRateE6", in);
    }
    if (!in.kind().equals("investment") && !relatedKept) {
      notAllowed(in.relatedAccountUid(), "relatedAccountUid", in);
    }
  }

  /** A day of the month: 1 to 31, or -1 for the last day. */
  private static void checkDayOfMonth(Long day, String field) {
    if (day != null && !((day >= 1 && day <= 31) || day == -1)) {
      throw RequestBody.badRequest(field);
    }
  }

  private static void notAllowed(Object value, String field, AccountInput in) {
    if (value != null) {
      throw new ApiException(
          400, ErrorCode.ACCOUNT_FIELD_NOT_ALLOWED, Map.of("field", field, "kind", in.kind()));
    }
  }

  private static void checkDates(AccountInput in) {
    if (in.closedOn() != null && in.closedOn().compareTo(in.openedOn()) < 0) {
      throw new ApiException(
          400, ErrorCode.ACCOUNT_CLOSED_BEFORE_OPENED, Map.of("field", "closedOn"));
    }
  }

  /**
   * Whether the account's currency can no longer change (docs/schema-design.md, D21): it came from
   * Money, which is the source of truth for it, or a transaction, a statement or a schedule (its
   * own account, or the other side of a transfer line) already holds amounts in it.
   */
  static boolean currencyLocked(DSLContext dsl, long accountId) {
    return dsl.fetchExists(ACCOUNT, ACCOUNT.ID.eq(accountId).and(ACCOUNT.MNY_ID.isNotNull()))
        || dsl.fetchExists(TXN, TXN.ACCOUNT_ID.eq(accountId))
        || dsl.fetchExists(STATEMENT, STATEMENT.ACCOUNT_ID.eq(accountId))
        || dsl.fetchExists(SCHEDULE, SCHEDULE.ACCOUNT_ID.eq(accountId))
        || dsl.fetchExists(SCHEDULE_SPLIT, SCHEDULE_SPLIT.TRANSFER_ACCOUNT_ID.eq(accountId));
  }

  /**
   * Refuses amounts entered in a currency the account is no longer in. The caller holds the write
   * lock, so the currency cannot change before its write.
   *
   * @param field the request field that names the currency the amounts were entered in
   */
  static void requireEntryCurrency(String enteredIn, String current, String field) {
    if (!current.equals(enteredIn)) {
      throw new ApiException(
          409, ErrorCode.ACCOUNT_CURRENCY_CHANGED, Map.of("field", field, "currency", current));
    }
  }

  private void requireCurrency(String code) {
    if (!dsl.fetchExists(CURRENCY, CURRENCY.CODE.eq(code))) {
      throw new ApiException(400, ErrorCode.UNKNOWN_REFERENCE, Map.of("field", "currencyCode"));
    }
  }

  private void requireNameFree(String name, Long exceptId) {
    var clash = ACCOUNT.NAME.eq(name);
    if (exceptId != null) {
      clash = clash.and(ACCOUNT.ID.ne(exceptId));
    }
    if (dsl.fetchExists(ACCOUNT, clash)) {
      throw new ApiException(409, ErrorCode.CONFLICT, Map.of("field", "name"));
    }
  }

  /** The id behind a uid, null for a null uid; a uid that names nothing is refused. */
  private Long ref(
      Table<?> table, Field<Long> idField, Field<String> uidField, String uid, String field) {
    if (uid == null) {
      return null;
    }
    Record1<Long> r = dsl.select(idField).from(table).where(uidField.eq(uid)).fetchOne();
    if (r == null) {
      throw new ApiException(400, ErrorCode.UNKNOWN_REFERENCE, Map.of("field", field));
    }
    return r.value1();
  }

  private static long flag(Boolean v, boolean dflt) {
    return (v == null ? dflt : v) ? 1L : 0L;
  }

  private void lockForWrite() {
    dsl.update(ACCOUNT).set(ACCOUNT.KIND, ACCOUNT.KIND).where(DSL.falseCondition()).execute();
  }
}
