package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.db.Tables.BUDGET_LINE;
import static io.github.seud0nym.moneyredux.server.db.Tables.CATEGORY;
import static io.github.seud0nym.moneyredux.server.db.Tables.INVESTMENT_TXN;
import static io.github.seud0nym.moneyredux.server.db.Tables.LOAN;
import static io.github.seud0nym.moneyredux.server.db.Tables.PAYEE;
import static io.github.seud0nym.moneyredux.server.db.Tables.SCHEDULE_SPLIT;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN_SPLIT;

import io.javalin.http.Context;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.impl.DSL;

/**
 * Edits, moves and merges categories. Run inside one database transaction. The version is the row's
 * {@code updated_at_ms}.
 */
public final class CategoryStore {

  private static final Set<String> FIELDS = Set.of("name", "hidden");

  /** The deepest level: depth is 0 to 2. */
  private static final int MAX_DEPTH = 2;

  private final DSLContext dsl;

  CategoryStore(DSLContext dsl) {
    this.dsl = dsl;
  }

  /** Reads and checks the body of an update. */
  static CategoryInput parse(Context ctx) {
    RequestBody b = RequestBody.read(ctx, FIELDS);
    String name = Lists.name(b.optionalString("name"));
    Boolean hidden = b.optionalBoolean("hidden");
    if (hidden == null) {
      throw RequestBody.badRequest("hidden");
    }
    return new CategoryInput(name, hidden);
  }

  CategoryDetail detail(String uid) {
    Record r = row(uid);
    List<String> path = new ArrayList<>();
    String parentUid = null;
    Record cur = r;
    // Depth is at most 2, so this stops; the bound also stops a corrupt cycle.
    for (int i = 0; cur != null && i <= MAX_DEPTH; i++) {
      path.add(0, cur.get(CATEGORY.NAME));
      Long parent = cur.get(CATEGORY.PARENT_ID);
      cur = parent == null ? null : byId(parent);
      if (i == 0 && cur != null) {
        parentUid = cur.get(CATEGORY.UID);
      }
    }
    return new CategoryDetail(
        uid,
        r.get(CATEGORY.NAME),
        parentUid,
        r.get(CATEGORY.DEPTH).intValue(),
        r.get(CATEGORY.KIND),
        path,
        r.get(CATEGORY.IS_HIDDEN) == 1,
        r.get(CATEGORY.UPDATED_AT_MS));
  }

  /** Renames, hides or unhides the category if it is still at {@code version}. */
  void update(String uid, long version, CategoryInput in) {
    lockForWrite();
    Record cur = current(uid, version);
    long id = cur.get(CATEGORY.ID);
    checkNameFree(cur.get(CATEGORY.PARENT_ID), cur.get(CATEGORY.KIND), in.name(), id);
    dsl.update(CATEGORY)
        .set(CATEGORY.NAME, in.name())
        .set(CATEGORY.IS_HIDDEN, in.hidden() ? 1L : 0L)
        .where(CATEGORY.ID.eq(id))
        .execute();
  }

  /**
   * Puts the category, with its subcategories, under {@code parentUid} (null: the top level), if it
   * is still at {@code version}. Refused across kinds, into itself or its own subcategories, below
   * the third level, or beside a sibling of the same name.
   */
  void move(String uid, long version, String parentUid) {
    lockForWrite();
    Record cur = current(uid, version);
    long id = cur.get(CATEGORY.ID);
    Long parentId = null;
    long depth = 0;
    if (parentUid != null) {
      Record parent = dsl.select().from(CATEGORY).where(CATEGORY.UID.eq(parentUid)).fetchOne();
      if (parent == null) {
        throw new ApiException(400, ErrorCode.UNKNOWN_REFERENCE, Map.of("field", "parentUid"));
      }
      if (isUnder(parent, id)) {
        throw new ApiException(400, ErrorCode.MOVE_CYCLE, Map.of("field", "parentUid"));
      }
      if (!Objects.equals(cur.get(CATEGORY.KIND), parent.get(CATEGORY.KIND))) {
        throw new ApiException(400, ErrorCode.MOVE_KIND_MISMATCH, Map.of("field", "parentUid"));
      }
      parentId = parent.get(CATEGORY.ID);
      depth = parent.get(CATEGORY.DEPTH) + 1;
    }
    if (depth + height(id) > MAX_DEPTH) {
      throw new ApiException(400, ErrorCode.MOVE_TOO_DEEP, Map.of("field", "parentUid"));
    }
    checkNameFree(parentId, cur.get(CATEGORY.KIND), cur.get(CATEGORY.NAME), id);
    // Parent and depth together, as the schema checks one against the other; the subcategories'
    // depths follow (category_cascade).
    dsl.update(CATEGORY)
        .set(CATEGORY.PARENT_ID, parentId)
        .set(CATEGORY.DEPTH, depth)
        .where(CATEGORY.ID.eq(id))
        .execute();
  }

  /** Whether {@code r} is the category {@code id} or anything under it. */
  private boolean isUnder(Record r, long id) {
    Record cur = r;
    // Depth is at most 2, so this stops; the bound also stops a corrupt cycle.
    for (int i = 0; cur != null && i <= MAX_DEPTH; i++) {
      if (cur.get(CATEGORY.ID) == id) {
        return true;
      }
      Long parent = cur.get(CATEGORY.PARENT_ID);
      cur = parent == null ? null : byId(parent);
    }
    return false;
  }

  /** How many levels of subcategories the category has: 0 to 2. */
  private int height(long id) {
    List<Long> children =
        dsl.select(CATEGORY.ID).from(CATEGORY).where(CATEGORY.PARENT_ID.eq(id)).fetch(CATEGORY.ID);
    if (children.isEmpty()) {
      return 0;
    }
    return dsl.fetchExists(CATEGORY, CATEGORY.PARENT_ID.in(children)) ? 2 : 1;
  }

  private void checkNameFree(Long parentId, String kind, String name, long id) {
    // A top-level name may be used once by income and once by expense.
    Condition siblings =
        parentId == null
            ? CATEGORY.PARENT_ID.isNull().and(CATEGORY.KIND.eq(kind))
            : CATEGORY.PARENT_ID.eq(parentId);
    if (dsl.fetchExists(CATEGORY, siblings.and(CATEGORY.NAME.eq(name)).and(CATEGORY.ID.ne(id)))) {
      throw nameConflict();
    }
  }

  /**
   * Moves everything that names the category to {@code intoUid}, its subcategories included, and
   * deletes it, if it is still at {@code version}. The other takes over a system role it lacks.
   */
  void merge(String uid, long version, String intoUid) {
    lockForWrite();
    Record from = current(uid, version);
    Record into = dsl.select().from(CATEGORY).where(CATEGORY.UID.eq(intoUid)).fetchOne();
    if (into == null) {
      throw new ApiException(400, ErrorCode.UNKNOWN_REFERENCE, Map.of("field", "intoUid"));
    }
    long id = from.get(CATEGORY.ID);
    long intoId = into.get(CATEGORY.ID);
    checkMerge(from, into);

    moveReferences(dsl, id, intoId);
    // It may share a name with one of its own subcategories, which is about to take its place.
    // The API strips names, so none it saved starts with a tab.
    dsl.update(CATEGORY).set(CATEGORY.NAME, "\t" + uid).where(CATEGORY.ID.eq(id)).execute();
    dsl.update(CATEGORY)
        .set(CATEGORY.PARENT_ID, intoId)
        .set(CATEGORY.DEPTH, into.get(CATEGORY.DEPTH) + 1)
        .where(CATEGORY.PARENT_ID.eq(id))
        .execute();
    String role = from.get(CATEGORY.ROLE);
    dsl.deleteFrom(CATEGORY).where(CATEGORY.ID.eq(id)).execute();
    // After the delete: a role belongs to one category at a time.
    if (role != null) {
      dsl.update(CATEGORY).set(CATEGORY.ROLE, role).where(CATEGORY.ID.eq(intoId)).execute();
    }
  }

  private void checkMerge(Record from, Record into) {
    long id = from.get(CATEGORY.ID);
    // The target must not be the category itself or anything under it.
    if (isUnder(into, id)) {
      throw RequestBody.badRequest("intoUid");
    }
    if (!Objects.equals(from.get(CATEGORY.KIND), into.get(CATEGORY.KIND))) {
      throw new ApiException(400, ErrorCode.MERGE_KIND_MISMATCH, Map.of("field", "intoUid"));
    }
    if (from.get(CATEGORY.ROLE) != null && into.get(CATEGORY.ROLE) != null) {
      throw new ApiException(409, ErrorCode.MERGE_ROLE_CONFLICT, Map.of());
    }
    List<Record> children =
        new ArrayList<>(dsl.select().from(CATEGORY).where(CATEGORY.PARENT_ID.eq(id)).fetch());
    if (children.isEmpty()) {
      return;
    }
    boolean grandchildren =
        dsl.fetchExists(
            CATEGORY,
            CATEGORY.PARENT_ID.in(children.stream().map(c -> c.get(CATEGORY.ID)).toList()));
    if (into.get(CATEGORY.DEPTH) + (grandchildren ? 2 : 1) > MAX_DEPTH) {
      throw new ApiException(400, ErrorCode.MERGE_TOO_DEEP, Map.of("field", "intoUid"));
    }
    for (Record child : children) {
      if (dsl.fetchExists(
          CATEGORY,
          CATEGORY
              .PARENT_ID
              .eq(into.get(CATEGORY.ID))
              .and(CATEGORY.ID.ne(id))
              .and(CATEGORY.NAME.eq(child.get(CATEGORY.NAME))))) {
        throw nameConflict();
      }
    }
  }

  /**
   * Moves everything that names the category {@code id}, its subcategories aside, to {@code into}.
   */
  public static void moveReferences(DSLContext dsl, long id, long into) {
    // An editor holding an affected transaction is refused: its lines changed (txn.revision).
    TxnStore.touchAll(
        dsl,
        DSL.select(TXN_SPLIT.TXN_ID)
            .from(TXN_SPLIT)
            .where(TXN_SPLIT.CATEGORY_ID.eq(id))
            .union(
                DSL.select(INVESTMENT_TXN.TXN_ID)
                    .from(INVESTMENT_TXN)
                    .where(INVESTMENT_TXN.CATEGORY_ID.eq(id))));
    dsl.update(TXN_SPLIT)
        .set(TXN_SPLIT.CATEGORY_ID, into)
        .where(TXN_SPLIT.CATEGORY_ID.eq(id))
        .execute();
    dsl.update(INVESTMENT_TXN)
        .set(INVESTMENT_TXN.CATEGORY_ID, into)
        .where(INVESTMENT_TXN.CATEGORY_ID.eq(id))
        .execute();
    dsl.update(SCHEDULE_SPLIT)
        .set(SCHEDULE_SPLIT.CATEGORY_ID, into)
        .where(SCHEDULE_SPLIT.CATEGORY_ID.eq(id))
        .execute();
    dsl.update(BUDGET_LINE)
        .set(BUDGET_LINE.CATEGORY_ID, into)
        .where(BUDGET_LINE.CATEGORY_ID.eq(id))
        .execute();
    dsl.update(PAYEE)
        .set(PAYEE.DEFAULT_CATEGORY_ID, into)
        .where(PAYEE.DEFAULT_CATEGORY_ID.eq(id))
        .execute();
    dsl.update(LOAN)
        .set(LOAN.INTEREST_CATEGORY_ID, into)
        .where(LOAN.INTEREST_CATEGORY_ID.eq(id))
        .execute();
  }

  private Record row(String uid) {
    Record r = dsl.select().from(CATEGORY).where(CATEGORY.UID.eq(uid)).fetchOne();
    if (r == null) {
      throw new ApiException(404, ErrorCode.NOT_FOUND, Map.of());
    }
    return r;
  }

  private Record byId(long id) {
    return dsl.select().from(CATEGORY).where(CATEGORY.ID.eq(id)).fetchOne();
  }

  private Record current(String uid, long version) {
    Record cur = row(uid);
    if (cur.get(CATEGORY.UPDATED_AT_MS) != version) {
      throw new ApiException(409, ErrorCode.STALE, Map.of());
    }
    return cur;
  }

  private static ApiException nameConflict() {
    return new ApiException(409, ErrorCode.CONFLICT, Map.of("field", "name"));
  }

  /** Takes the write lock before the version is read, as {@link SecurityStore} does. */
  private void lockForWrite() {
    dsl.update(CATEGORY).set(CATEGORY.NAME, CATEGORY.NAME).where(DSL.falseCondition()).execute();
  }
}
