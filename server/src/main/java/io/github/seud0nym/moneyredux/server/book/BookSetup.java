package io.github.seud0nym.moneyredux.server.book;

import static io.github.seud0nym.moneyredux.server.db.Tables.BOOK;
import static io.github.seud0nym.moneyredux.server.db.Tables.CURRENCY;

import org.jooq.DSLContext;
import org.jooq.exception.DataAccessException;

/**
 * Makes a freshly created book ready to use (docs/schema-design.md, sections 3.1 and 7): the single
 * {@code book} row, the currencies with the base currency enabled, and the starter account groups,
 * budget groups and categories. Run it once, after {@link Book#create}. A Money import loads only
 * the currencies and account groups (the same {@link Seed} code) and does not call this. Its budget
 * groups come from Money itself, written by the importer's {@code BudgetWriter}, so seeding them
 * too would duplicate them.
 *
 * <p>It makes no user: the first {@code app_user} and its {@code user_setting} row are made on
 * first use by {@link Users#ensure} (decision D17), which also covers a book made by a Money
 * import. Each account kind's default group is stored in {@code account_kind_default} (decision
 * D16), and every new account, imported or made in the app, takes its group from there.
 */
public final class BookSetup {

  private BookSetup() {}

  /**
   * Fills a new book, all or nothing: on any failure nothing is left in the book. A database error
   * is wrapped, so no library message escapes.
   *
   * @param name the book's name
   * @param baseCurrencyCode an ISO 4217 code that is not historic
   * @param locale a BCP 47 tag choosing the seed files; falls back to its language, then {@code en}
   * @throws BookException {@code INVALID_NAME}, {@code INVALID_BASE_CURRENCY}, {@code
   *     ALREADY_SET_UP} or {@code SETUP_FAILED}
   */
  public static void create(DSLContext dsl, String name, String baseCurrencyCode, String locale) {
    if (name == null || name.isBlank()) {
      throw new BookException(BookException.Reason.INVALID_NAME, null);
    }
    if (baseCurrencyCode == null) {
      throw new BookException(BookException.Reason.INVALID_BASE_CURRENCY, null);
    }
    try {
      fill(dsl, name, baseCurrencyCode, locale);
    } catch (DataAccessException e) {
      // The message can echo SQL with bound values, so only the wrapper's reason is kept.
      throw new BookException(BookException.Reason.SETUP_FAILED, e);
    }
  }

  private static void fill(DSLContext dsl, String name, String baseCurrencyCode, String locale) {
    dsl.transaction(
        cfg -> {
          DSLContext tx = cfg.dsl();
          if (tx.fetchExists(BOOK)) {
            throw new BookException(BookException.Reason.ALREADY_SET_UP, null);
          }
          Seed.currencies(tx);
          int enabled =
              tx.update(CURRENCY)
                  .set(CURRENCY.IS_ENABLED, 1L)
                  .where(CURRENCY.CODE.eq(baseCurrencyCode), CURRENCY.IS_HISTORIC.eq(0L))
                  .execute();
          if (enabled != 1) {
            throw new BookException(BookException.Reason.INVALID_BASE_CURRENCY, null);
          }
          tx.insertInto(BOOK)
              .set(BOOK.ID, 1L)
              .set(BOOK.UID, Uid.next())
              .set(BOOK.NAME, name)
              .set(BOOK.BASE_CURRENCY_CODE, baseCurrencyCode)
              .set(BOOK.BUDGET_START_MONTH, 1L)
              .execute();
          Seed.accountGroups(tx, locale);
          Seed.budgetGroups(tx, locale);
          Seed.categories(tx, locale);
        });
  }
}
