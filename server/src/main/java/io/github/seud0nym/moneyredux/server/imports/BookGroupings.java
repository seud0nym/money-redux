package io.github.seud0nym.moneyredux.server.imports;

import static io.github.seud0nym.moneyredux.server.db.Tables.BUDGET_LINE;
import static io.github.seud0nym.moneyredux.server.db.Tables.CATEGORY;
import static io.github.seud0nym.moneyredux.server.db.Tables.INVESTMENT_TXN;
import static io.github.seud0nym.moneyredux.server.db.Tables.LOAN;
import static io.github.seud0nym.moneyredux.server.db.Tables.PAYEE;
import static io.github.seud0nym.moneyredux.server.db.Tables.SCHEDULE_SPLIT;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN_SPLIT;

import io.github.seud0nym.moneyredux.server.TxnStore;
import io.github.seud0nym.moneyredux.server.db.tables.records.CategoryRecord;
import io.github.seud0nym.moneyredux.server.imports.ImportException.Reason;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jooq.DSLContext;
import org.jooq.Table;
import org.jooq.TableField;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;

/**
 * Money's two category headings ({@link Groupings}) in a book imported while they were kept as
 * categories (docs/schema-design.md, D15; issue #452). A re-import takes them out. Money's own rows
 * are put right by the re-import itself, as for any other change; this is the rest of what is under
 * a heading or names one: what was made in the app, and categories gone from Money that the app's
 * rows still use.
 */
final class BookGroupings {

  private static final String PLACEHOLDER = "~grouping~";

  private final DSLContext db;

  /** The headings in the book, by id. Empty once a re-import has taken them out. */
  private final Map<Long, CategoryRecord> headings;

  /** Categories moved up whose name was in use there, with the name each is to have. */
  private final Map<Long, String> unnamed = new LinkedHashMap<>();

  BookGroupings(DSLContext db, Set<Long> mnyIds) {
    this.db = db;
    this.headings = db.selectFrom(CATEGORY).where(CATEGORY.MNY_ID.in(mnyIds)).fetchMap(CATEGORY.ID);
  }

  /**
   * Moves the categories made in the app from under a heading to the top level, with what is under
   * them (the schema's cascade). Done first, so that they are where Money's of the same name now
   * goes. One whose name is taken there waits for {@link #name}.
   */
  void moveUp() {
    for (CategoryRecord r :
        db.selectFrom(CATEGORY)
            .where(CATEGORY.MNY_ID.isNull().and(CATEGORY.PARENT_ID.in(headings.keySet())))
            .orderBy(CATEGORY.ID)
            .fetch()) {
      long id = r.getId();
      String name = r.getName();
      if (atTop(r.getKind(), name) != null) {
        unnamed.put(id, name);
        name = PLACEHOLDER + r.getUid();
      }
      db.update(CATEGORY)
          .set(CATEGORY.NAME, name)
          .setNull(CATEGORY.PARENT_ID)
          .set(CATEGORY.DEPTH, 0L)
          .where(CATEGORY.ID.eq(id))
          .execute();
    }
  }

  /**
   * Once Money's rows are written: a category that waited takes its name if that is free now, and
   * otherwise is merged into the one that has it, as where Money renames one onto the app's.
   *
   * @return the category one could not be merged into, since both have a system role; else null
   */
  CategoryRecord name(AppEntries app) {
    for (Map.Entry<Long, String> e : unnamed.entrySet()) {
      String kind =
          db.select(CATEGORY.KIND)
              .from(CATEGORY)
              .where(CATEGORY.ID.eq(e.getKey()))
              .fetchSingle(CATEGORY.KIND);
      CategoryRecord same = atTop(kind, e.getValue());
      if (same == null) {
        db.update(CATEGORY)
            .set(CATEGORY.NAME, e.getValue())
            .where(CATEGORY.ID.eq(e.getKey()))
            .execute();
      } else if (!app.mergeCategory(e.getKey(), same.getId())) {
        return same;
      }
    }
    return null;
  }

  private CategoryRecord atTop(String kind, String name) {
    return db.selectFrom(CATEGORY)
        .where(CATEGORY.PARENT_ID.isNull())
        .and(CATEGORY.KIND.eq(kind))
        .and(CATEGORY.NAME.eq(name))
        .fetchOne();
  }

  /**
   * Once everything of Money's is written: takes out of each heading what is still under it, and
   * takes the heading off what still names it, so that nothing is in the way of deleting it. Under
   * it are categories gone from Money that the app's rows use, which are to stay hidden. A line,
   * payee or loan has no category instead, as in the import; a budget line with no name of its own
   * takes the heading's.
   *
   * @return how many rows lost the category they named, by table
   */
  Map<Table<?>, Long> empty() {
    Map<Table<?>, Long> cleared = new LinkedHashMap<>();
    for (CategoryRecord heading : headings.values()) {
      long id = heading.getId();
      for (CategoryRecord r : db.selectFrom(CATEGORY).where(CATEGORY.PARENT_ID.eq(id)).fetch()) {
        try {
          db.update(CATEGORY)
              .setNull(CATEGORY.PARENT_ID)
              .set(CATEGORY.DEPTH, 0L)
              .where(CATEGORY.ID.eq(r.getId()))
              .execute();
        } catch (DataAccessException e) {
          // One hidden by an earlier re-import: another has its name at the top level.
          throw new ImportException(Reason.HIDDEN_NAME_TAKEN, e, r.getMnyId());
        }
      }
      // An editor holding an affected transaction is refused: it changed (txn.revision).
      TxnStore.touchAll(
          db,
          DSL.select(TXN_SPLIT.TXN_ID)
              .from(TXN_SPLIT)
              .where(TXN_SPLIT.CATEGORY_ID.eq(id))
              .union(
                  DSL.select(INVESTMENT_TXN.TXN_ID)
                      .from(INVESTMENT_TXN)
                      .where(INVESTMENT_TXN.CATEGORY_ID.eq(id))));
      db.update(BUDGET_LINE)
          .set(BUDGET_LINE.NAME, heading.getName())
          .where(BUDGET_LINE.CATEGORY_ID.eq(id).and(BUDGET_LINE.NAME.isNull()))
          .execute();
      for (TableField<?, Long> f :
          List.of(
              PAYEE.DEFAULT_CATEGORY_ID,
              TXN_SPLIT.CATEGORY_ID,
              INVESTMENT_TXN.CATEGORY_ID,
              LOAN.INTEREST_CATEGORY_ID,
              SCHEDULE_SPLIT.CATEGORY_ID,
              BUDGET_LINE.CATEGORY_ID)) {
        long n = db.update(f.getTable()).setNull(f).where(f.eq(id)).execute();
        if (n > 0) {
          cleared.merge(f.getTable(), n, Long::sum);
        }
      }
    }
    return cleared;
  }
}
