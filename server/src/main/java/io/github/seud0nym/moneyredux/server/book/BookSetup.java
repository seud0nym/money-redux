package io.github.seud0nym.moneyredux.server.book;

import static io.github.seud0nym.moneyredux.server.db.Tables.BOOK;
import static io.github.seud0nym.moneyredux.server.db.Tables.CURRENCY;

import java.util.Map;
import org.jooq.DSLContext;
import org.jooq.exception.DataAccessException;

/**
 * Makes a freshly created book ready to use (docs/schema-design.md, sections 3.1 and 7): the single
 * {@code book} row, the currencies with the base currency enabled, and the starter account groups,
 * budget groups and categories. Run it once, after {@link Book#create}. A book made for a Money
 * import uses {@link #forMoneyImport(DSLContext, String, String, String)} instead, inside the
 * import's transaction: its budget groups come from Money itself, written by the importer's {@code
 * BudgetWriter}, so seeding them too would duplicate them.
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
    check(name, baseCurrencyCode);
    try {
      fill(dsl, name, baseCurrencyCode, locale);
    } catch (DataAccessException e) {
      // The message can echo SQL with bound values, so only the wrapper's reason is kept.
      throw new BookException(BookException.Reason.SETUP_FAILED, e);
    }
  }

  /**
   * Sets up a book for a Money import (docs/schema-design.md, section 7): the currencies and the
   * account groups with their {@code account_kind_default} rows, in one transaction, and never
   * budget groups or categories, which come from Money. It does not write the {@code book} row or
   * choose the base currency. Run it once, after {@link Book#create}.
   *
   * @param locale a BCP 47 tag choosing the account group file; falls back to its language, then
   *     {@code en}
   * @return each account kind mapped to the id of its default account group
   * @throws BookException {@code SETUP_FAILED}, with nothing left in the book
   */
  public static Map<String, Long> forMoneyImport(DSLContext dsl, String locale) {
    try {
      return dsl.transactionResult(
          cfg -> {
            Seed.currencies(cfg.dsl());
            return Seed.accountGroups(cfg.dsl(), locale);
          });
    } catch (DataAccessException e) {
      // The message can echo SQL with bound values, so only the wrapper's reason is kept.
      throw new BookException(BookException.Reason.SETUP_FAILED, e);
    }
  }

  /**
   * Makes a new book for its first Money import (docs/schema-design.md, section 7): the {@code
   * book} row with its name and base currency, the currencies with the base currency enabled, and
   * the account groups with their {@code account_kind_default} rows; never budget groups or
   * categories, which come from Money. Run it inside the import's transaction, so a failed import
   * leaves no {@code book} row behind and the user can try again.
   *
   * @param name the book's name
   * @param baseCurrencyCode an ISO 4217 code that is not historic
   * @param locale a BCP 47 tag choosing the account group file; falls back to its language, then
   *     {@code en}
   * @throws BookException {@code INVALID_NAME}, {@code INVALID_BASE_CURRENCY}, {@code
   *     ALREADY_SET_UP} or {@code SETUP_FAILED}, with nothing left in the book
   */
  public static void forMoneyImport(
      DSLContext dsl, String name, String baseCurrencyCode, String locale) {
    check(name, baseCurrencyCode);
    try {
      dsl.transaction(
          cfg -> {
            DSLContext tx = cfg.dsl();
            writeBook(tx, name, baseCurrencyCode);
            Seed.accountGroups(tx, locale);
          });
    } catch (DataAccessException e) {
      // The message can echo SQL with bound values, so only the wrapper's reason is kept.
      throw new BookException(BookException.Reason.SETUP_FAILED, e);
    }
  }

  private static void check(String name, String baseCurrencyCode) {
    if (name == null || name.isBlank()) {
      throw new BookException(BookException.Reason.INVALID_NAME, null);
    }
    if (baseCurrencyCode == null) {
      throw new BookException(BookException.Reason.INVALID_BASE_CURRENCY, null);
    }
  }

  private static void fill(DSLContext dsl, String name, String baseCurrencyCode, String locale) {
    dsl.transaction(
        cfg -> {
          DSLContext tx = cfg.dsl();
          writeBook(tx, name, baseCurrencyCode);
          Seed.accountGroups(tx, locale);
          Seed.budgetGroups(tx, locale);
          Seed.categories(tx, locale);
        });
  }

  /** The currencies, the base one enabled, and the {@code book} row; the book must have none. */
  private static void writeBook(DSLContext tx, String name, String baseCurrencyCode) {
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
  }
}
