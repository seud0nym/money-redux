package io.github.seud0nym.moneyredux.server.book;

import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT_GROUP;
import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT_KIND_DEFAULT;
import static io.github.seud0nym.moneyredux.server.db.Tables.APP_USER;
import static io.github.seud0nym.moneyredux.server.db.Tables.BOOK;
import static io.github.seud0nym.moneyredux.server.db.Tables.BUDGET_GROUP;
import static io.github.seud0nym.moneyredux.server.db.Tables.CATEGORY;
import static io.github.seud0nym.moneyredux.server.db.Tables.CURRENCY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.BookException.Reason;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Creating a book's content: the book row, base currency and seeds. Synthetic names only. */
class BookSetupTest {

  @TempDir Path tmp;
  private Book book;

  @BeforeEach
  void setUp() {
    Log log =
        Log.consoleOnly(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
    book = Book.create(tmp.resolve("setup.sqlite"), log);
  }

  @AfterEach
  void tearDown() {
    book.close();
  }

  private void assertNothingLoaded() {
    assertEquals(0, book.dsl().fetchCount(BOOK));
    assertEquals(0, book.dsl().fetchCount(CURRENCY));
    assertEquals(0, book.dsl().fetchCount(ACCOUNT_GROUP));
    assertEquals(0, book.dsl().fetchCount(ACCOUNT_KIND_DEFAULT));
    assertEquals(0, book.dsl().fetchCount(BUDGET_GROUP));
  }

  /** The kinds with a stored default group; each names a group that exists. */
  private Set<String> storedDefaultKinds() {
    assertEquals(
        0,
        book.dsl()
            .fetchCount(
                ACCOUNT_KIND_DEFAULT,
                ACCOUNT_KIND_DEFAULT.ACCOUNT_GROUP_ID.notIn(
                    book.dsl().select(ACCOUNT_GROUP.ID).from(ACCOUNT_GROUP))));
    return Set.copyOf(book.dsl().fetchValues(ACCOUNT_KIND_DEFAULT.KIND));
  }

  @Test
  void happyPathMakesTheRowEnablesTheBaseCurrencyAndLoadsSeeds() {
    BookSetup.create(book.dsl(), "CANARY_BOOK_NAME", "AUD", "en-AU");
    assertEquals(1, book.dsl().fetchCount(BOOK));
    var row = book.dsl().selectFrom(BOOK).fetchOne();
    assertEquals(1L, row.getId());
    assertEquals("CANARY_BOOK_NAME", row.getName());
    assertEquals("AUD", row.getBaseCurrencyCode());
    assertEquals(1L, row.getBudgetStartMonth());
    assertTrue(
        row.getUid()
            .matches("[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}"));
    assertEquals(1, book.dsl().fetchCount(CURRENCY, CURRENCY.IS_ENABLED.eq(1L)));
    assertEquals(1L, book.dsl().fetchValue(CURRENCY.IS_ENABLED, CURRENCY.CODE.eq("AUD")));
    assertTrue(book.dsl().fetchCount(CURRENCY) > 150);
    assertEquals(Seed.ACCOUNT_KINDS, storedDefaultKinds());
    assertTrue(book.dsl().fetchCount(ACCOUNT_GROUP) > 0);
    assertTrue(book.dsl().fetchCount(CATEGORY) > 0);
    assertEquals(5, book.dsl().fetchCount(BUDGET_GROUP));
  }

  @Test
  void makesNoUser() {
    // Decision D17: the first user and its settings are made on first use (Users.ensure).
    BookSetup.create(book.dsl(), "B", "AUD", "en-AU");
    assertEquals(0, book.dsl().fetchCount(APP_USER));
  }

  @Test
  void unknownBaseCurrencyIsRefusedAndLeavesNothing() {
    BookException e =
        assertThrows(BookException.class, () -> BookSetup.create(book.dsl(), "B", "ZZZ", "en"));
    assertEquals(Reason.INVALID_BASE_CURRENCY, e.reason());
    assertNothingLoaded();
  }

  @Test
  void historicBaseCurrencyIsRefusedAndLeavesNothing() {
    BookException e =
        assertThrows(BookException.class, () -> BookSetup.create(book.dsl(), "B", "DEM", "en"));
    assertEquals(Reason.INVALID_BASE_CURRENCY, e.reason());
    assertNothingLoaded();
  }

  @Test
  void blankNameIsRefused() {
    BookException e =
        assertThrows(BookException.class, () -> BookSetup.create(book.dsl(), "  ", "AUD", "en"));
    assertEquals(Reason.INVALID_NAME, e.reason());
    assertNothingLoaded();
  }

  @Test
  void unknownLocaleFallsBackToEnglish() {
    BookSetup.create(book.dsl(), "B", "USD", "xx-YY");
    assertEquals(Seed.ACCOUNT_KINDS, storedDefaultKinds());
    assertTrue(book.dsl().fetchCount(CATEGORY) > 0);
  }

  @Test
  void secondCallIsRefusedAndChangesNothing() {
    BookSetup.create(book.dsl(), "First", "AUD", "en");
    int categories = book.dsl().fetchCount(CATEGORY);
    BookException e =
        assertThrows(
            BookException.class, () -> BookSetup.create(book.dsl(), "Second", "USD", "en"));
    assertEquals(Reason.ALREADY_SET_UP, e.reason());
    assertEquals("First", book.dsl().fetchValue(BOOK.NAME));
    assertEquals(categories, book.dsl().fetchCount(CATEGORY));
    assertEquals(1, book.dsl().fetchCount(CURRENCY, CURRENCY.IS_ENABLED.eq(1L)));
  }

  @Test
  void aFailureAfterEarlierStepsRollsEverythingBack() {
    // A category already holding a role the seeds use (role is unique) makes the last step fail,
    // after the currencies, the book row and the account groups were written.
    book.dsl()
        .insertInto(CATEGORY)
        .set(CATEGORY.UID, Uid.next())
        .set(CATEGORY.DEPTH, 0L)
        .set(CATEGORY.KIND, "expense")
        .set(CATEGORY.NAME, "CANARY_PRE")
        .set(CATEGORY.ROLE, "loan_interest")
        .execute();
    BookException e =
        assertThrows(
            BookException.class,
            () -> BookSetup.create(book.dsl(), "CANARY_BOOK_NAME", "AUD", "en"));
    assertEquals(Reason.SETUP_FAILED, e.reason());
    assertNull(e.getMessage());
    assertNothingLoaded();
    assertEquals(1, book.dsl().fetchCount(CATEGORY));
  }

  @Test
  void moneyImportSetupLoadsCurrenciesAndAccountGroupsOnly() {
    Map<String, Long> groups = BookSetup.forMoneyImport(book.dsl(), "en-AU");
    assertEquals(Seed.ACCOUNT_KINDS, groups.keySet());
    assertTrue(book.dsl().fetchCount(CURRENCY) > 150);
    assertTrue(book.dsl().fetchCount(ACCOUNT_GROUP) > 0);
    assertEquals(groups.size(), book.dsl().fetchCount(ACCOUNT_KIND_DEFAULT));
    assertEquals(0, book.dsl().fetchCount(BUDGET_GROUP));
    assertEquals(0, book.dsl().fetchCount(CATEGORY));
  }

  @Test
  void moneyImportSetupFailureRollsBackEverything() {
    // A kind default already present makes the account groups step fail, after the currencies.
    long group =
        book.dsl()
            .insertInto(ACCOUNT_GROUP)
            .set(ACCOUNT_GROUP.UID, Uid.next())
            .set(ACCOUNT_GROUP.NAME, "CANARY_PRE")
            .set(ACCOUNT_GROUP.SORT_ORDER, 0L)
            .returningResult(ACCOUNT_GROUP.ID)
            .fetchOne()
            .value1();
    book.dsl()
        .insertInto(ACCOUNT_KIND_DEFAULT)
        .set(ACCOUNT_KIND_DEFAULT.KIND, Seed.ACCOUNT_KINDS.iterator().next())
        .set(ACCOUNT_KIND_DEFAULT.ACCOUNT_GROUP_ID, group)
        .execute();
    BookException e =
        assertThrows(BookException.class, () -> BookSetup.forMoneyImport(book.dsl(), "en"));
    assertEquals(Reason.SETUP_FAILED, e.reason());
    assertNull(e.getMessage());
    assertEquals(0, book.dsl().fetchCount(CURRENCY));
    assertEquals(1, book.dsl().fetchCount(ACCOUNT_GROUP));
    assertEquals(1, book.dsl().fetchCount(ACCOUNT_KIND_DEFAULT));
  }
}
