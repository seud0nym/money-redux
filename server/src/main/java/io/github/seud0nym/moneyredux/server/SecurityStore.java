package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.db.Tables.CURRENCY;
import static io.github.seud0nym.moneyredux.server.db.Tables.INVESTMENT_LOT;
import static io.github.seud0nym.moneyredux.server.db.Tables.INVESTMENT_TXN;
import static io.github.seud0nym.moneyredux.server.db.Tables.SECURITY;
import static io.github.seud0nym.moneyredux.server.db.Tables.SECURITY_PRICE;
import static io.github.seud0nym.moneyredux.server.db.Tables.SECURITY_SPLIT;

import io.github.seud0nym.moneyredux.server.book.Uid;
import java.util.Map;
import java.util.Set;
import org.jooq.DSLContext;
import org.jooq.Record;

/**
 * Writes securities: create, update and delete, with every rule of the {@code security} table in
 * docs/schema-design.md checked first and refused with a code, so the database's own CHECKs are
 * never what the user sees. Run inside one database transaction.
 *
 * <p>The version is the row's {@code updated_at_ms}, which the {@code security_updated} trigger
 * moves on every change. Hiding and closing are edits; only a security with no history is deleted.
 */
final class SecurityStore {

  static final Set<String> FIELDS =
      Set.of(
          "name",
          "symbol",
          "exchange",
          "kind",
          "currencyCode",
          "hidden",
          "closed",
          "taxExempt",
          "maturityOn",
          "notes");

  static final Set<String> KINDS =
      Set.of(
          "share",
          "etf",
          "managed_fund",
          "term_deposit",
          "bond",
          "option",
          "index",
          "cash",
          "super",
          "crypto",
          "other");
  private static final int MAX_TEXT = 4_000;
  private static final int MAX_SHORT = 40;

  private final DSLContext dsl;

  SecurityStore(DSLContext dsl) {
    this.dsl = dsl;
  }

  /** Reads and checks the body of a create or an update. */
  static SecurityInput parse(io.javalin.http.Context ctx) {
    RequestBody b = RequestBody.read(ctx, FIELDS);
    String kind = b.requiredString("kind");
    if (!KINDS.contains(kind)) {
      throw RequestBody.badRequest("kind");
    }
    String maturityOn = b.optionalString("maturityOn");
    if (maturityOn != null && !RegisterHandler.isDate(maturityOn)) {
      throw RequestBody.badRequest("maturityOn");
    }
    return new SecurityInput(
        Lists.name(b.optionalString("name")),
        blankToNull(b.optionalString("symbol"), "symbol", MAX_SHORT),
        blankToNull(b.optionalString("exchange"), "exchange", MAX_SHORT),
        kind,
        b.requiredString("currencyCode"),
        b.optionalBoolean("hidden"),
        b.optionalBoolean("closed"),
        b.optionalBoolean("taxExempt"),
        maturityOn,
        blankToNull(b.optionalString("notes"), "notes", MAX_TEXT));
  }

  private static String blankToNull(String v, String field, int max) {
    if (v == null) {
      return null;
    }
    String s = v.strip();
    if (s.length() > max) {
      throw RequestBody.badRequest(field);
    }
    return s.isEmpty() ? null : s;
  }

  /** Makes a security; returns its uid. */
  String create(SecurityInput in) {
    lockForWrite();
    requireCurrency(in.currencyCode());
    String uid = Uid.next();
    dsl.insertInto(SECURITY)
        .set(SECURITY.UID, uid)
        .set(SECURITY.NAME, in.name())
        .set(SECURITY.SYMBOL, in.symbol())
        .set(SECURITY.EXCHANGE, in.exchange())
        .set(SECURITY.KIND, in.kind())
        .set(SECURITY.CURRENCY_CODE, in.currencyCode())
        .set(SECURITY.IS_HIDDEN, flag(in.hidden()))
        .set(SECURITY.IS_CLOSED, flag(in.closed()))
        .set(SECURITY.IS_TAX_EXEMPT, flag(in.taxExempt()))
        .set(SECURITY.MATURITY_ON, in.maturityOn())
        .set(SECURITY.NOTES, in.notes())
        .execute();
    return uid;
  }

  /** Replaces the editable fields if the security is still at {@code version}. */
  void update(String uid, long version, SecurityInput in) {
    lockForWrite();
    Record cur = current(uid, version);
    long id = cur.get(SECURITY.ID);
    if (!cur.get(SECURITY.CURRENCY_CODE).equals(in.currencyCode())) {
      requireCurrency(in.currencyCode());
      if (currencyLocked(id)) {
        throw new ApiException(
            400, ErrorCode.SECURITY_CURRENCY_LOCKED, Map.of("field", "currencyCode"));
      }
    }
    if (in.hidden() == null) {
      throw RequestBody.badRequest("hidden");
    }
    if (in.closed() == null) {
      throw RequestBody.badRequest("closed");
    }
    if (in.taxExempt() == null) {
      throw RequestBody.badRequest("taxExempt");
    }
    dsl.update(SECURITY)
        .set(SECURITY.NAME, in.name())
        .set(SECURITY.SYMBOL, in.symbol())
        .set(SECURITY.EXCHANGE, in.exchange())
        .set(SECURITY.KIND, in.kind())
        .set(SECURITY.CURRENCY_CODE, in.currencyCode())
        .set(SECURITY.IS_HIDDEN, flag(in.hidden()))
        .set(SECURITY.IS_CLOSED, flag(in.closed()))
        .set(SECURITY.IS_TAX_EXEMPT, flag(in.taxExempt()))
        .set(SECURITY.MATURITY_ON, in.maturityOn())
        .set(SECURITY.NOTES, in.notes())
        .where(SECURITY.ID.eq(id))
        .execute();
  }

  /** Deletes a security with no history, if it is still at {@code version}. */
  void delete(String uid, long version) {
    lockForWrite();
    long id = current(uid, version).get(SECURITY.ID);
    if (hasHistory(id)) {
      throw new ApiException(409, ErrorCode.SECURITY_IN_USE, Map.of());
    }
    dsl.deleteFrom(SECURITY).where(SECURITY.ID.eq(id)).execute();
  }

  private Record current(String uid, long version) {
    Record cur =
        dsl.select(SECURITY.ID, SECURITY.CURRENCY_CODE, SECURITY.UPDATED_AT_MS)
            .from(SECURITY)
            .where(SECURITY.UID.eq(uid))
            .fetchOne();
    if (cur == null) {
      throw new ApiException(404, ErrorCode.NOT_FOUND, Map.of());
    }
    if (cur.get(SECURITY.UPDATED_AT_MS) != version) {
      throw new ApiException(409, ErrorCode.STALE, Map.of());
    }
    return cur;
  }

  /** Whether a price or a transaction (a lot only exists with one) holds the currency. */
  static boolean currencyLocked(DSLContext dsl, long securityId) {
    return dsl.fetchExists(SECURITY_PRICE, SECURITY_PRICE.SECURITY_ID.eq(securityId))
        || dsl.fetchExists(INVESTMENT_TXN, INVESTMENT_TXN.SECURITY_ID.eq(securityId))
        || dsl.fetchExists(INVESTMENT_LOT, INVESTMENT_LOT.SECURITY_ID.eq(securityId));
  }

  static boolean hasHistory(DSLContext dsl, long securityId) {
    return currencyLocked(dsl, securityId)
        || dsl.fetchExists(SECURITY_SPLIT, SECURITY_SPLIT.SECURITY_ID.eq(securityId));
  }

  private boolean currencyLocked(long id) {
    return currencyLocked(dsl, id);
  }

  private boolean hasHistory(long id) {
    return hasHistory(dsl, id);
  }

  private void requireCurrency(String code) {
    if (!dsl.fetchExists(CURRENCY, CURRENCY.CODE.eq(code))) {
      throw new ApiException(400, ErrorCode.UNKNOWN_REFERENCE, Map.of("field", "currencyCode"));
    }
  }

  private static long flag(Boolean v) {
    return Boolean.TRUE.equals(v) ? 1L : 0L;
  }

  private void lockForWrite() {
    dsl.update(SECURITY)
        .set(SECURITY.KIND, SECURITY.KIND)
        .where(org.jooq.impl.DSL.falseCondition())
        .execute();
  }
}
