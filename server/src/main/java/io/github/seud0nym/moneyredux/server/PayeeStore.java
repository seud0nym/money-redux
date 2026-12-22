package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.db.Tables.CATEGORY;
import static io.github.seud0nym.moneyredux.server.db.Tables.LOYALTY_PROGRAM_PAYEE;
import static io.github.seud0nym.moneyredux.server.db.Tables.PAYEE;
import static io.github.seud0nym.moneyredux.server.db.Tables.PAYEE_ALIAS;
import static io.github.seud0nym.moneyredux.server.db.Tables.SCHEDULE;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN;

import io.github.seud0nym.moneyredux.server.book.Uid;
import io.javalin.http.Context;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.impl.DSL;

/**
 * Edits and merges payees. Run inside one database transaction. The version covers the row and its
 * aliases.
 */
final class PayeeStore {

  private static final Set<String> FIELDS =
      Set.of("name", "hidden", "defaultCategoryUid", "notes", "aliases");
  private static final Set<String> ALIAS_FIELDS = Set.of("matchType", "pattern", "priority");
  private static final Set<String> MATCH_TYPES =
      Set.of("exact", "starts_with", "contains", "ends_with", "regex");
  private static final int MAX_NOTES = 4_000;

  private final DSLContext dsl;

  PayeeStore(DSLContext dsl) {
    this.dsl = dsl;
  }

  /** Reads and checks the body of an update. */
  static PayeeInput parse(Context ctx) {
    RequestBody b = RequestBody.read(ctx, FIELDS);
    String name = Lists.name(b.optionalString("name"));
    Boolean hidden = b.optionalBoolean("hidden");
    if (hidden == null) {
      throw RequestBody.badRequest("hidden");
    }
    String notes = b.optionalString("notes");
    if (notes != null && notes.length() > MAX_NOTES) {
      throw RequestBody.badRequest("notes");
    }
    List<PayeeAliasItem> aliases = new ArrayList<>();
    // No count limit of its own: a merge joins two lists, and the whole must still be savable.
    // The server's request size limit bounds it.
    List<RequestBody> sent = b.objects("aliases", ALIAS_FIELDS, Integer.MAX_VALUE);
    for (int i = 0; i < sent.size(); i++) {
      aliases.add(alias(sent.get(i), "aliases[" + i + "]."));
    }
    return new PayeeInput(
        name,
        hidden,
        b.optionalString("defaultCategoryUid"),
        notes == null || notes.isBlank() ? null : notes,
        aliases);
  }

  private static PayeeAliasItem alias(RequestBody b, String path) {
    String type = b.requiredString("matchType");
    if (!MATCH_TYPES.contains(type)) {
      throw RequestBody.badRequest(path + "matchType");
    }
    String pattern = Lists.name(b.optionalString("pattern"), path + "pattern");
    if (type.equals("regex")) {
      try {
        Pattern.compile(pattern);
      } catch (PatternSyntaxException e) {
        // The exception quotes the pattern, so nothing of it is kept.
        throw RequestBody.badRequest(path + "pattern");
      }
    }
    Long priority = b.optionalLong("priority");
    if (priority != null && priority < 0) {
      throw RequestBody.badRequest(path + "priority");
    }
    return new PayeeAliasItem(type, pattern, priority == null ? 0 : priority);
  }

  PayeeDetail detail(String uid) {
    Record r =
        dsl.select(PAYEE.ID, PAYEE.NAME, PAYEE.IS_HIDDEN, PAYEE.NOTES, CATEGORY.UID)
            .from(PAYEE)
            .leftJoin(CATEGORY)
            .on(CATEGORY.ID.eq(PAYEE.DEFAULT_CATEGORY_ID))
            .where(PAYEE.UID.eq(uid))
            .fetchOne();
    if (r == null) {
      throw notFound();
    }
    List<PayeeAliasItem> aliases =
        dsl.select(PAYEE_ALIAS.MATCH_TYPE, PAYEE_ALIAS.PATTERN, PAYEE_ALIAS.PRIORITY)
            .from(PAYEE_ALIAS)
            .where(PAYEE_ALIAS.PAYEE_ID.eq(r.get(PAYEE.ID)))
            .orderBy(PAYEE_ALIAS.PRIORITY, PAYEE_ALIAS.PATTERN, PAYEE_ALIAS.ID)
            .fetch(a -> new PayeeAliasItem(a.value1(), a.value2(), a.value3()));
    return new PayeeDetail(
        uid,
        r.get(PAYEE.NAME),
        r.get(PAYEE.IS_HIDDEN) == 1,
        r.get(CATEGORY.UID),
        r.get(PAYEE.NOTES),
        aliases,
        version(r.get(PAYEE.ID)));
  }

  /** Replaces the payee's fields and aliases if it is still at {@code version}. */
  void update(String uid, long version, PayeeInput in) {
    lockForWrite();
    long id = current(uid, version).get(PAYEE.ID);
    Long categoryId = null;
    if (in.defaultCategoryUid() != null) {
      categoryId =
          dsl.select(CATEGORY.ID)
              .from(CATEGORY)
              .where(CATEGORY.UID.eq(in.defaultCategoryUid()))
              .fetchOne(CATEGORY.ID);
      if (categoryId == null) {
        throw new ApiException(
            400, ErrorCode.UNKNOWN_REFERENCE, Map.of("field", "defaultCategoryUid"));
      }
    }
    // Always written, so a change of only the aliases moves the version too.
    dsl.update(PAYEE)
        .set(PAYEE.NAME, in.name())
        .set(PAYEE.IS_HIDDEN, in.hidden() ? 1L : 0L)
        .set(PAYEE.DEFAULT_CATEGORY_ID, categoryId)
        .set(PAYEE.NOTES, in.notes())
        .where(PAYEE.ID.eq(id))
        .execute();
    updateAliases(id, in.aliases());
  }

  /** Makes the payee's alias rows the ones sent, keeping the row of each that stays. */
  private void updateAliases(long id, List<PayeeAliasItem> sent) {
    Map<String, Record> kept = new LinkedHashMap<>();
    for (Record r : dsl.select().from(PAYEE_ALIAS).where(PAYEE_ALIAS.PAYEE_ID.eq(id)).fetch()) {
      kept.put(key(r.get(PAYEE_ALIAS.MATCH_TYPE), r.get(PAYEE_ALIAS.PATTERN)), r);
    }
    Map<String, PayeeAliasItem> wanted = new LinkedHashMap<>();
    for (int i = 0; i < sent.size(); i++) {
      PayeeAliasItem a = sent.get(i);
      boolean repeated = wanted.put(key(a.matchType(), a.pattern()), a) != null;
      if (repeated
          || dsl.fetchExists(
              PAYEE_ALIAS,
              PAYEE_ALIAS
                  .MATCH_TYPE
                  .eq(a.matchType())
                  .and(PAYEE_ALIAS.PATTERN.eq(a.pattern()))
                  .and(PAYEE_ALIAS.PAYEE_ID.ne(id)))) {
        throw new ApiException(
            409, ErrorCode.CONFLICT, Map.of("field", "aliases[" + i + "].pattern"));
      }
    }
    kept.forEach(
        (key, r) -> {
          if (!wanted.containsKey(key)) {
            dsl.deleteFrom(PAYEE_ALIAS).where(PAYEE_ALIAS.ID.eq(r.get(PAYEE_ALIAS.ID))).execute();
          }
        });
    wanted.forEach(
        (key, a) -> {
          Record r = kept.get(key);
          if (r == null) {
            dsl.insertInto(PAYEE_ALIAS)
                .set(PAYEE_ALIAS.UID, Uid.next())
                .set(PAYEE_ALIAS.PAYEE_ID, id)
                .set(PAYEE_ALIAS.MATCH_TYPE, a.matchType())
                .set(PAYEE_ALIAS.PATTERN, a.pattern())
                .set(PAYEE_ALIAS.PRIORITY, a.priority())
                .execute();
          } else if (!r.get(PAYEE_ALIAS.PATTERN).equals(a.pattern())
              || r.get(PAYEE_ALIAS.PRIORITY) != a.priority()) {
            dsl.update(PAYEE_ALIAS)
                .set(PAYEE_ALIAS.PATTERN, a.pattern())
                .set(PAYEE_ALIAS.PRIORITY, a.priority())
                .where(PAYEE_ALIAS.ID.eq(r.get(PAYEE_ALIAS.ID)))
                .execute();
          }
        });
  }

  /** Two aliases are one when SQLite's NOCASE, which folds ASCII only, says so. */
  private static String key(String matchType, String pattern) {
    StringBuilder b = new StringBuilder(matchType).append('\n');
    pattern.chars().forEach(c -> b.append((char) (c >= 'A' && c <= 'Z' ? c + 32 : c)));
    return b.toString();
  }

  /**
   * Moves everything that names the payee to {@code intoUid} and deletes it, if it is still at
   * {@code version}. The other keeps its own values; a default category or notes it lacks are taken
   * from the one merged away. Where both earn in the same loyalty program, its rate stays.
   */
  void merge(String uid, long version, String intoUid) {
    lockForWrite();
    Record from = current(uid, version);
    long id = from.get(PAYEE.ID);
    if (uid.equals(intoUid)) {
      throw RequestBody.badRequest("intoUid");
    }
    Long into = dsl.select(PAYEE.ID).from(PAYEE).where(PAYEE.UID.eq(intoUid)).fetchOne(PAYEE.ID);
    if (into == null) {
      throw new ApiException(400, ErrorCode.UNKNOWN_REFERENCE, Map.of("field", "intoUid"));
    }
    // The other side of a moved transaction's transfer moves on too, as in any edit of it.
    TxnStore.touchAll(dsl, DSL.select(TXN.ID).from(TXN).where(TXN.PAYEE_ID.eq(id)));
    dsl.update(TXN).set(TXN.PAYEE_ID, into).where(TXN.PAYEE_ID.eq(id)).execute();
    dsl.update(SCHEDULE).set(SCHEDULE.PAYEE_ID, into).where(SCHEDULE.PAYEE_ID.eq(id)).execute();
    dsl.update(PAYEE_ALIAS)
        .set(PAYEE_ALIAS.PAYEE_ID, into)
        .where(PAYEE_ALIAS.PAYEE_ID.eq(id))
        .execute();
    dsl.deleteFrom(LOYALTY_PROGRAM_PAYEE)
        .where(LOYALTY_PROGRAM_PAYEE.PAYEE_ID.eq(id))
        .and(
            LOYALTY_PROGRAM_PAYEE.PROGRAM_ID.in(
                DSL.select(LOYALTY_PROGRAM_PAYEE.PROGRAM_ID)
                    .from(LOYALTY_PROGRAM_PAYEE)
                    .where(LOYALTY_PROGRAM_PAYEE.PAYEE_ID.eq(into))))
        .execute();
    dsl.update(LOYALTY_PROGRAM_PAYEE)
        .set(LOYALTY_PROGRAM_PAYEE.PAYEE_ID, into)
        .where(LOYALTY_PROGRAM_PAYEE.PAYEE_ID.eq(id))
        .execute();
    dsl.update(PAYEE)
        .set(
            PAYEE.DEFAULT_CATEGORY_ID,
            DSL.coalesce(
                PAYEE.DEFAULT_CATEGORY_ID,
                DSL.val(from.get(PAYEE.DEFAULT_CATEGORY_ID), PAYEE.DEFAULT_CATEGORY_ID)))
        .set(PAYEE.NOTES, DSL.coalesce(PAYEE.NOTES, DSL.val(from.get(PAYEE.NOTES), PAYEE.NOTES)))
        .where(PAYEE.ID.eq(into))
        .execute();
    dsl.deleteFrom(PAYEE).where(PAYEE.ID.eq(id)).execute();
  }

  private Record current(String uid, long version) {
    Record cur = dsl.select().from(PAYEE).where(PAYEE.UID.eq(uid)).fetchOne();
    if (cur == null) {
      throw notFound();
    }
    if (version(cur.get(PAYEE.ID)) != version) {
      throw new ApiException(409, ErrorCode.STALE, Map.of());
    }
    return cur;
  }

  /**
   * The payee's version: the first 53 bits of a SHA-256 digest of its row and its aliases, as a
   * schedule's ({@link ScheduleWriter#version}). The row's own time would not do: a re-import adds
   * and removes aliases without writing the payee. It is a digest of data values, so it is never
   * logged (docs/privacy-and-logging.md).
   */
  private long version(long id) {
    MessageDigest md;
    try {
      md = MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is missing", e);
    }
    ScheduleWriter.digest(md, 'p', dsl.select().from(PAYEE).where(PAYEE.ID.eq(id)).fetchSingle());
    for (Record r :
        dsl.select()
            .from(PAYEE_ALIAS)
            .where(PAYEE_ALIAS.PAYEE_ID.eq(id))
            .orderBy(PAYEE_ALIAS.ID)
            .fetch()) {
      ScheduleWriter.digest(md, 'a', r);
    }
    return ByteBuffer.wrap(md.digest()).getLong() & ScheduleWriter.VERSION_MASK;
  }

  private static ApiException notFound() {
    return new ApiException(404, ErrorCode.NOT_FOUND, Map.of());
  }

  /** Takes the write lock before the version is read, as {@link SecurityStore} does. */
  private void lockForWrite() {
    dsl.update(PAYEE).set(PAYEE.NAME, PAYEE.NAME).where(DSL.falseCondition()).execute();
  }
}
