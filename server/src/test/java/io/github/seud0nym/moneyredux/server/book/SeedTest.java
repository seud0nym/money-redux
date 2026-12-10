package io.github.seud0nym.moneyredux.server.book;

import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT_GROUP;
import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT_KIND_DEFAULT;
import static io.github.seud0nym.moneyredux.server.db.Tables.BUDGET_GROUP;
import static io.github.seud0nym.moneyredux.server.db.Tables.CATEGORY;
import static io.github.seud0nym.moneyredux.server.db.Tables.CURRENCY;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN;
import static io.github.seud0nym.moneyredux.server.db.Tables.V_ACCOUNT_BALANCE;
import static io.github.seud0nym.moneyredux.server.db.Tables.V_CHK_CATEGORIES;
import static io.github.seud0nym.moneyredux.server.db.Tables.V_CHK_SPLIT_TOTALS;
import static io.github.seud0nym.moneyredux.server.db.Tables.V_CHK_TRANSFERS;
import static io.github.seud0nym.moneyredux.server.db.Tables.V_REGISTER;
import static io.github.seud0nym.moneyredux.server.db.Tables.V_SPLIT_EFFECTIVE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.seud0nym.moneyredux.common.log.Log;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The seed files load into a new book, through the generated jOOQ classes, and obey the schema. */
class SeedTest {

  private static final Pattern UUID_V7 =
      Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}");

  /** The category roles code looks for (docs/schema-design.md, sections 3.3 and 3.5). */
  private static final List<String> ROLES =
      List.of(
          "investment_dividend",
          "investment_interest",
          "investment_other_income",
          "investment_other_expense",
          "investment_cap_gain",
          "loan_interest");

  @TempDir Path tmp;
  private Book book;

  @BeforeEach
  void setUp() {
    Log log =
        Log.consoleOnly(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
    book = Book.create(tmp.resolve("seed.db"), log);
  }

  @AfterEach
  void tearDown() {
    book.close();
  }

  @Test
  void currenciesLoadWithMinorUnitsAndNoneEnabled() {
    int n = Seed.currencies(book.dsl());
    assertTrue(n > 150, "the ISO 4217 list");
    assertEquals(n, book.dsl().fetchCount(CURRENCY));
    assertEquals(2L, minorUnits("AUD"));
    assertEquals(0L, minorUnits("JPY"));
    assertEquals(3L, minorUnits("KWD"));
    assertEquals(1L, book.dsl().fetchValue(CURRENCY.IS_HISTORIC, CURRENCY.CODE.eq("DEM")));
    assertEquals(0, book.dsl().fetchCount(CURRENCY, CURRENCY.IS_ENABLED.eq(1L)));
  }

  /**
   * Codes whose seeded minor units differ from the JDK's ISO 4217 table, with the seeded value. ROL
   * (Romanian leu, withdrawn 2005): the JDK has 0, the seed 2; not yet checked against ISO's list.
   */
  private static final Map<String, Long> SEED_DIFFERS_FROM_JDK = Map.of("ROL", 2L);

  /**
   * The seed's minor units are ISO 4217's, the scale of every amount in the currency, as the JDK's
   * own copy of the ISO table has them, historic codes included (BEF, GRD and PTE are 0; issue
   * 210).
   */
  @Test
  void currencyMinorUnitsMatchIso4217() {
    Seed.currencies(book.dsl());
    int checked = 0;
    for (var r : book.dsl().select(CURRENCY.CODE, CURRENCY.MINOR_UNITS).from(CURRENCY).fetch()) {
      String code = r.get(CURRENCY.CODE);
      long seeded = r.get(CURRENCY.MINOR_UNITS);
      Long known = SEED_DIFFERS_FROM_JDK.get(code);
      if (known != null) {
        assertEquals(known, seeded, code);
        continue;
      }
      assertEquals(
          java.util.Currency.getInstance(code).getDefaultFractionDigits(), (int) seeded, code);
      checked++;
    }
    assertTrue(checked > 150);
    assertEquals(0L, minorUnits("BEF"));
    assertEquals(0L, minorUnits("GRD"));
    assertEquals(0L, minorUnits("PTE"));
  }

  @Test
  void accountGroupsLoadForEnglish() {
    Map<String, Long> byKind = Seed.accountGroups(book.dsl(), "en");
    assertEquals(5, book.dsl().fetchCount(ACCOUNT_GROUP));
    assertEquals(Seed.ACCOUNT_KINDS, byKind.keySet(), "every kind has a default group");
    assertEquals(byKind.get("bank"), byKind.get("cash"));
    assertEquals(
        byKind,
        book.dsl()
            .select(ACCOUNT_KIND_DEFAULT.KIND, ACCOUNT_KIND_DEFAULT.ACCOUNT_GROUP_ID)
            .from(ACCOUNT_KIND_DEFAULT)
            .fetchMap(ACCOUNT_KIND_DEFAULT.KIND, ACCOUNT_KIND_DEFAULT.ACCOUNT_GROUP_ID),
        "the book stores the defaults it returns");
    for (String uid :
        book.dsl().select(ACCOUNT_GROUP.UID).from(ACCOUNT_GROUP).fetch(0, String.class)) {
      assertTrue(UUID_V7.matcher(uid).matches());
    }
  }

  @Test
  void budgetGroupsLoadForEnglishAndObeyTheSchema() {
    int n = Seed.budgetGroups(book.dsl(), "en-AU");
    assertEquals(5, n);
    assertEquals(n, book.dsl().fetchCount(BUDGET_GROUP));
    assertEquals(
        Seed.BUDGET_KINDS,
        Set.copyOf(book.dsl().select(BUDGET_GROUP.KIND).from(BUDGET_GROUP).fetch(0, String.class)));
    assertEquals(0, book.dsl().fetchCount(BUDGET_GROUP, BUDGET_GROUP.CREATED_AT_MS.le(0L)));
    for (String uid :
        book.dsl().select(BUDGET_GROUP.UID).from(BUDGET_GROUP).fetch(0, String.class)) {
      assertTrue(UUID_V7.matcher(uid).matches());
    }
  }

  @Test
  void aBadBudgetGroupFileNamesFileAndLineAndInsertsNothing() {
    // seed/zz/budget_group.csv: a good row, a blank line, then a bad sort_order on line 4.
    IllegalStateException e =
        assertThrows(IllegalStateException.class, () -> Seed.budgetGroups(book.dsl(), "zz"));
    assertTrue(e.getMessage().contains("seed/zz/budget_group.csv line 4"), e.getMessage());
    assertEquals(0, book.dsl().fetchCount(BUDGET_GROUP));
    // seed/zy/budget_group.csv: a good row, then a kind the table refuses (checked up front).
    e = assertThrows(IllegalStateException.class, () -> Seed.budgetGroups(book.dsl(), "zy"));
    assertTrue(e.getMessage().contains("seed/zy/budget_group.csv line 3"), e.getMessage());
    assertEquals(0, book.dsl().fetchCount(BUDGET_GROUP));
  }

  @Test
  void aBudgetGroupTheDatabaseRefusesRollsBackTheRowsAlreadyInserted() {
    // seed/zx/budget_group.csv has two valid rows; a trigger refuses the second at insert time,
    // after the first is in.
    book.dsl()
        .execute(
            "CREATE TRIGGER refuse_second BEFORE INSERT ON budget_group WHEN NEW.name = 'CANARY_BG_B'"
                + " BEGIN SELECT RAISE(ABORT, 'refused'); END");
    assertThrows(RuntimeException.class, () -> Seed.budgetGroups(book.dsl(), "zx"));
    assertEquals(0, book.dsl().fetchCount(BUDGET_GROUP));
  }

  @Test
  void categoriesLoadAsAConsistentTreeWithEveryRole() {
    int n = Seed.categories(book.dsl(), "en");
    assertEquals(n, book.dsl().fetchCount(CATEGORY));
    assertEquals(0, book.dsl().fetchCount(V_CHK_CATEGORIES));
    for (String role : ROLES) {
      assertNotNull(
          book.dsl().fetchOne(CATEGORY, CATEGORY.ROLE.eq(role)), "a category with role " + role);
    }
    assertTrue(book.dsl().fetchCount(CATEGORY, CATEGORY.DEPTH.eq(1L)) > 0);
    assertTrue(book.dsl().fetchCount(CATEGORY, CATEGORY.KIND.eq("income")) > 0);
    assertTrue(book.dsl().fetchCount(CATEGORY, CATEGORY.CREATED_AT_MS.le(0L)) == 0, "times set");
  }

  @Test
  void aLocaleFallsBackToItsLanguageAndThenToEnglish() {
    assertEquals("seed/en/category.csv", Seed.localised("en-AU", "category.csv"));
    assertEquals("seed/en/budget_group.csv", Seed.localised("en-AU", "budget_group.csv"));
    assertEquals("seed/en/budget_group.csv", Seed.localised("fr-CA", "budget_group.csv"));
    assertEquals("seed/en/category.csv", Seed.localised("fr-CA", "category.csv"));
    assertEquals("seed/en/category.csv", Seed.localised(null, "category.csv"));
    assertEquals("seed/en/category.csv", Seed.localised("../x", "category.csv"));
  }

  @Test
  void aMissingOrMalformedFileFailsWithoutLoading() {
    assertThrows(IllegalStateException.class, () -> Seed.read("seed/none.csv", "a"));
    assertThrows(
        IllegalStateException.class,
        () -> Seed.read("seed/currency.csv", "code,minor_units"),
        "a header that does not match");
    assertFalse(Seed.read("seed/currency.csv", "code,minor_units,is_historic").isEmpty());
  }

  @Test
  void aBadFieldNamesTheFileAndItsPhysicalLineAndInsertsNothing() {
    // Test fixture seed/zz/account_group.csv: a good row, a blank line, then a bad sort_order.
    IllegalStateException e =
        assertThrows(IllegalStateException.class, () -> Seed.accountGroups(book.dsl(), "zz"));
    assertTrue(e.getMessage().contains("seed/zz/account_group.csv line 4"), e.getMessage());
    assertEquals(0, book.dsl().fetchCount(ACCOUNT_GROUP));

    // seed/zy/category.csv: a child whose parent never appears.
    assertThrows(IllegalStateException.class, () -> Seed.categories(book.dsl(), "zy"));
    assertEquals(0, book.dsl().fetchCount(CATEGORY));
  }

  @Test
  void aRowTheDatabaseRefusesRollsBackTheRowsAlreadyInserted() {
    // seed/zz/category.csv: a good row, then an income row with an expense type (the CHECK refuses
    // it only at insert, after the first row is in).
    assertThrows(RuntimeException.class, () -> Seed.categories(book.dsl(), "zz"));
    assertEquals(0, book.dsl().fetchCount(CATEGORY));
  }

  @Test
  void uidsAreVersion7WithTheTimeFirst() {
    String a = Uid.of(0x0123_4567_89abL, -1L, -1L);
    assertEquals("01234567-89ab-7fff-bfff-ffffffffffff", a);
    String b = Uid.of(0L, 0L, 0L);
    assertEquals("00000000-0000-7000-8000-000000000000", b);
    assertTrue(UUID_V7.matcher(Uid.next()).matches());
  }

  @Test
  void generatedClassesUseLongForEveryIntegerAndViewAmount() {
    assertEquals(Long.class, TXN.AMOUNT_CENTS.getType());
    assertEquals(Long.class, V_ACCOUNT_BALANCE.BALANCE_CENTS.getType());
    assertEquals(Long.class, V_ACCOUNT_BALANCE.CLEARED_BALANCE_CENTS.getType());
    assertEquals(Long.class, V_REGISTER.RUNNING_BALANCE_CENTS.getType());
    assertEquals(Long.class, V_SPLIT_EFFECTIVE.IS_TAX_RELATED.getType());
    assertEquals(String.class, V_SPLIT_EFFECTIVE.EXPENSE_TYPE.getType());
    assertEquals(String.class, V_CHK_TRANSFERS.PROBLEM.getType());
    assertEquals(Long.class, V_CHK_SPLIT_TOTALS.SPLIT_TOTAL_CENTS.getType());
  }

  private long minorUnits(String code) {
    return book.dsl().fetchValue(CURRENCY.MINOR_UNITS, CURRENCY.CODE.eq(code));
  }
}
