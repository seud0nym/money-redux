package io.github.seud0nym.moneyredux.server.imports;

import static io.github.seud0nym.moneyredux.server.db.Tables.CATEGORY;

import io.github.seud0nym.moneyredux.server.db.tables.records.CategoryRecord;
import io.github.seud0nym.moneyredux.server.imports.ImportException.Reason;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jooq.DSLContext;

/**
 * The categories Money does not have (made in the app, or gone from Money and still used) that
 * would be below the third level once the re-import has put Money's categories where Money has them
 * (docs/schema-design.md, D15; issue #413). Each moves up beside its old parent. They are set aside
 * before Money's are written, so the schema never sees a fourth level, and put back afterwards.
 */
final class TooDeepCategories {

  private static final String PLACEHOLDER = "~too-deep~";

  /** The deepest level a category can have. */
  private static final long MAX_DEPTH = 2;

  /**
   * @param depth where it would be under its old parent
   * @param before the category as it was
   */
  private record Aside(long depth, CategoryRecord before) {}

  private final DSLContext db;

  /** Parents first. */
  private final List<Aside> aside = new ArrayList<>();

  /**
   * @param moneyDepths the depth Money gives each of its categories in the book, by the book's id
   */
  TooDeepCategories(DSLContext db, Map<Long, Long> moneyDepths) {
    this.db = db;
    Map<Long, CategoryRecord> all = db.selectFrom(CATEGORY).fetchMap(CATEGORY.ID);
    Map<Long, Long> depths = new HashMap<>(moneyDepths);
    for (CategoryRecord r : all.values()) {
      long depth = depth(r, all, depths);
      if (depth > MAX_DEPTH) {
        aside.add(new Aside(depth, r));
      }
    }
    aside.sort(Comparator.comparingLong(Aside::depth).thenComparing(a -> a.before().getId()));
    for (Aside a : aside) {
      db.update(CATEGORY)
          .set(CATEGORY.NAME, PLACEHOLDER + a.before().getUid())
          .setNull(CATEGORY.PARENT_ID)
          .set(CATEGORY.DEPTH, 0L)
          .where(CATEGORY.ID.eq(a.before().getId()))
          .execute();
    }
  }

  private static long depth(
      CategoryRecord r, Map<Long, CategoryRecord> all, Map<Long, Long> depths) {
    Long known = depths.get(r.getId());
    if (known == null) {
      known = r.getParentId() == null ? 0 : depth(all.get(r.getParentId()), all, depths) + 1;
      depths.put(r.getId(), known);
    }
    return known;
  }

  /** What {@link #putBack} did. */
  record Result(long moved, CategoryRecord unmerged) {}

  /**
   * Once Money's categories are written: puts each one under the nearest of its old parent and that
   * parent's ancestors with room for it. One made in the app whose name is taken there is merged
   * into the one that has it.
   *
   * @return how many made in the app moved, and the category one could not be merged into, since
   *     both have a system role (else null)
   */
  Result putBack(AppEntries app) {
    Map<Long, Long> mergedInto = new HashMap<>();
    long moved = 0;
    for (Aside a : aside) {
      CategoryRecord c = a.before();
      CategoryRecord parent = fetch(mergedInto.getOrDefault(c.getParentId(), c.getParentId()));
      while (parent.getDepth() >= MAX_DEPTH) {
        parent = fetch(parent.getParentId());
      }
      CategoryRecord same =
          db.selectFrom(CATEGORY)
              .where(CATEGORY.PARENT_ID.eq(parent.getId()))
              .and(CATEGORY.NAME.eq(c.getName()))
              .fetchOne();
      if (same == null) {
        // The kind is the parent's, which Money may have changed (never for one made in the app).
        var update =
            db.update(CATEGORY)
                .set(CATEGORY.NAME, c.getName())
                .set(CATEGORY.PARENT_ID, parent.getId())
                .set(CATEGORY.DEPTH, parent.getDepth() + 1)
                .set(CATEGORY.KIND, parent.getKind());
        if (!"expense".equals(parent.getKind())) {
          update = update.setNull(CATEGORY.EXPENSE_TYPE);
        }
        update.where(CATEGORY.ID.eq(c.getId())).execute();
        if (c.getMnyId() == null) {
          moved++;
        }
      } else if (c.getMnyId() != null) {
        throw new ImportException(Reason.HIDDEN_NAME_TAKEN, null, c.getMnyId());
      } else if (app.mergeCategory(c.getId(), same.getId())) {
        mergedInto.put(c.getId(), same.getId());
      } else {
        return new Result(moved, same);
      }
    }
    return new Result(moved, null);
  }

  private CategoryRecord fetch(long id) {
    return db.selectFrom(CATEGORY).where(CATEGORY.ID.eq(id)).fetchSingle();
  }
}
