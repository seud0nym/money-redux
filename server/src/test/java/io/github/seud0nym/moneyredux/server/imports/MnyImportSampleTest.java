package io.github.seud0nym.moneyredux.server.imports;

import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT;
import static io.github.seud0nym.moneyredux.server.db.Tables.BOOK;
import static io.github.seud0nym.moneyredux.server.db.Tables.BUDGET_GROUP;
import static io.github.seud0nym.moneyredux.server.db.Tables.BUDGET_LINE;
import static io.github.seud0nym.moneyredux.server.db.Tables.CATEGORY;
import static io.github.seud0nym.moneyredux.server.db.Tables.CLASSIFICATION;
import static io.github.seud0nym.moneyredux.server.db.Tables.CLASSIFICATION_VALUE;
import static io.github.seud0nym.moneyredux.server.db.Tables.INVESTMENT_TXN;
import static io.github.seud0nym.moneyredux.server.db.Tables.LOAN;
import static io.github.seud0nym.moneyredux.server.db.Tables.LOAN_RATE;
import static io.github.seud0nym.moneyredux.server.db.Tables.PAYEE;
import static io.github.seud0nym.moneyredux.server.db.Tables.PAYEE_ALIAS;
import static io.github.seud0nym.moneyredux.server.db.Tables.SAVINGS_GOAL;
import static io.github.seud0nym.moneyredux.server.db.Tables.SCHEDULE;
import static io.github.seud0nym.moneyredux.server.db.Tables.SCHEDULE_SPLIT;
import static io.github.seud0nym.moneyredux.server.db.Tables.SECURITY;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN_CLASSIFICATION;
import static io.github.seud0nym.moneyredux.server.db.Tables.V_ACCOUNT_BALANCE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.seud0nym.moneyredux.server.Holdings;
import io.github.seud0nym.moneyredux.server.book.ReadOnlyFile;
import io.github.seud0nym.moneyredux.server.db.DefaultSchema;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Runs the importer's {@code extract} on the committed synthetic sample, then imports the staging
 * file. The names asserted here are the sample's made-up text (see its README): fine in assertions,
 * never in logs.
 */
class MnyImportSampleTest {

  private static final Path SAMPLE =
      Path.of("../importer/mny/src/test/resources/synthetic/sample.mny");

  @TempDir Path tmp;

  @Test
  void sampleImportsAndMatchesItsKnownValues() throws Exception {
    assertTrue(Files.isRegularFile(SAMPLE), "synthetic sample is beside the importer");
    Path out = Files.createDirectories(tmp.resolve("out"));
    ByteArrayOutputStream console = new ByteArrayOutputStream();
    int exit =
        io.github.seud0nym.moneyredux.importer.mny.Main.run(
            new String[] {
              "extract",
              "--money",
              SAMPLE.toString(),
              "--out",
              out.toString(),
              "--logs",
              tmp.resolve("logs").toString(),
              "--private",
              tmp.resolve("private").toString()
            },
            Map.of(),
            new PrintStream(console, true, StandardCharsets.UTF_8));
    // The console carries the importer's typed events only: reason codes and counts.
    assertEquals(0, exit, () -> "the sample extracts: " + console.toString(StandardCharsets.UTF_8));
    Path staging = out.resolve("staging.sqlite");
    assertTrue(Files.isRegularFile(staging));

    Path bookDir = Files.createDirectories(tmp.resolve("book"));
    try (BookFixture bk = BookFixture.create(bookDir, true)) {
      ImportResult r;
      try {
        r = MnyImport.run(bk.book, staging, bk.log);
      } catch (ImportException e) {
        // Reason codes, Money ids and the book's typed log only: no sample text.
        throw new AssertionError(
            "import stopped: " + e.reason() + " at " + e.mnyId() + "\n" + bk.logged(), e);
      }
      assertNotNull(r);

      // Every non-investment account balance equals staging's.
      int compared = 0;
      try (var c = ReadOnlyFile.connect(staging);
          var st = c.createStatement();
          var rs =
              st.executeQuery(
                  "select a.id, b.balance_cents from account a"
                      + " join v_account_balance b on b.account_id = a.id"
                      + " where a.kind <> 'investment'")) {
        while (rs.next()) {
          long appId =
              bk.dsl()
                  .select(ACCOUNT.ID)
                  .from(ACCOUNT)
                  .where(ACCOUNT.MNY_ID.eq(rs.getLong(1)))
                  .fetchOne()
                  .value1();
          long app =
              bk.dsl()
                  .select(V_ACCOUNT_BALANCE.BALANCE_CENTS)
                  .from(V_ACCOUNT_BALANCE)
                  .where(V_ACCOUNT_BALANCE.ACCOUNT_ID.eq(appId))
                  .fetchOne()
                  .value1();
          assertEquals(rs.getLong(2), app);
          compared++;
        }
      }
      assertTrue(compared > 0);

      // Money's INCOME and EXPENSE headings are not categories (issue 452), and the 53 lines that
      // name INCOME itself, the principal of loan payments, have none.
      assertEquals(2L, r.count(ImportCount.CATEGORY_GROUPING));
      assertEquals(53L, r.count(ImportCount.TXN_SPLIT_CATEGORY_GROUPING));
      assertEquals(0, bk.dsl().fetchCount(CATEGORY, CATEGORY.NAME.in("INCOME", "EXPENSE")));
      for (String kind : new String[] {"income", "expense"}) {
        assertTrue(
            bk.dsl().fetchCount(CATEGORY, CATEGORY.PARENT_ID.isNull(), CATEGORY.KIND.eq(kind)) > 1,
            kind);
      }

      // Payee Employer has its three name variations as exact aliases, and they are not payees.
      long employer =
          bk.dsl()
              .select(PAYEE.ID)
              .from(PAYEE)
              .where(PAYEE.NAME.eq("Employer"))
              .fetchOne()
              .value1();
      Set<String> patterns = new HashSet<>();
      for (var a :
          bk.dsl().selectFrom(PAYEE_ALIAS).where(PAYEE_ALIAS.PAYEE_ID.eq(employer)).fetch()) {
        assertEquals("exact", a.getMatchType());
        patterns.add(a.getPattern());
      }
      assertEquals(Set.of("Boss", "Manager", "The Boss"), patterns);
      assertEquals(0, bk.dsl().fetchCount(PAYEE, PAYEE.NAME.in("Boss", "Manager", "The Boss")));

      // Classifications and values.
      assertEquals(
          1L,
          bk.dsl()
              .selectFrom(CLASSIFICATION)
              .where(CLASSIFICATION.NAME.eq("Test Classification"))
              .fetchOne()
              .getMnySlot());
      assertEquals(
          2L,
          bk.dsl()
              .selectFrom(CLASSIFICATION)
              .where(CLASSIFICATION.NAME.eq("Other"))
              .fetchOne()
              .getMnySlot());
      Set<String> values = new HashSet<>();
      bk.dsl().selectFrom(CLASSIFICATION_VALUE).fetch().forEach(v -> values.add(v.getName()));
      assertTrue(values.containsAll(Set.of("Top Level", "Sub Level", "Class", "Not a subclass")));
      var top =
          bk.dsl()
              .selectFrom(CLASSIFICATION_VALUE)
              .where(CLASSIFICATION_VALUE.NAME.eq("Top Level"))
              .fetchOne();
      var sub =
          bk.dsl()
              .selectFrom(CLASSIFICATION_VALUE)
              .where(CLASSIFICATION_VALUE.NAME.eq("Sub Level"))
              .fetchOne();
      assertEquals(top.getId(), sub.getParentId());
      assertEquals(4, bk.dsl().fetchCount(TXN_CLASSIFICATION));

      // Investments: the Telstra holding is 640 units after its split (sample README), worked out
      // from the imported activities; every holding and account value was checked by the import.
      long telstra =
          bk.dsl()
              .select(SECURITY.ID)
              .from(SECURITY)
              .where(SECURITY.NAME.eq("Telstra"))
              .fetchSingle()
              .value1();
      long units = 0;
      for (var a :
          bk.dsl()
              .select(INVESTMENT_TXN.ACTIVITY, INVESTMENT_TXN.QUANTITY_E8)
              .from(INVESTMENT_TXN)
              .join(TXN)
              .on(TXN.ID.eq(INVESTMENT_TXN.TXN_ID))
              .where(INVESTMENT_TXN.SECURITY_ID.eq(telstra))
              .and(TXN.IS_VOID.eq(0L))
              .and(INVESTMENT_TXN.QUANTITY_E8.isNotNull())
              .fetch()) {
        if (Holdings.ADDS.contains(a.value1())) {
          units += a.value2();
        } else if (Holdings.REMOVES.contains(a.value1())) {
          units -= a.value2();
        }
      }
      assertEquals(640L * 100_000_000L, units);
      assertTrue(r.count(ImportCount.INVESTMENT_TXN) > 0);
      assertTrue(r.count(ImportCount.INVESTMENT_LOT) > 0);

      // Each security has the kind Money holds (issue 557); the sample names them after it.
      Map<String, String> kinds = new java.util.TreeMap<>();
      bk.dsl().selectFrom(SECURITY).fetch().forEach(s -> kinds.put(s.getName(), s.getKind()));
      assertEquals("share", kinds.get("Telstra"));
      assertEquals("managed_fund", kinds.get("Unit Trust"));
      assertEquals("cash", kinds.get("Cash Management Trust"));
      assertEquals("cash", kinds.get("*Cash*"));
      assertEquals("index", kinds.get("Index"));
      for (String bond : new String[] {"Savings", "Corporate", "Government", "Other"}) {
        assertEquals("bond", kinds.get(bond + " Bond"), bond);
      }
      for (String other : new String[] {"Other", "CoSuper", "PerSuper", "Transferrable"}) {
        assertEquals("other", kinds.get(other), other);
      }
      assertEquals(4, bk.dsl().fetchCount(SECURITY, SECURITY.KIND.eq("index")));

      // Cards (issue 261): Money pays the two PIF cards in full, but only one was ever balanced
      // against a statement (November 2026, month end), so only it has a closing day.
      var cards =
          bk.dsl()
              .selectFrom(ACCOUNT)
              .where(ACCOUNT.PAYMENT_RULE.isNotNull().or(ACCOUNT.STATEMENT_DAY.isNotNull()))
              .fetch();
      assertEquals(1, cards.size());
      assertEquals("Credit Card PIF AB", cards.get(0).getName());
      assertEquals("statement_balance", cards.get(0).getPaymentRule());
      assertEquals(-1L, cards.get(0).getStatementDay());
      assertEquals(1L, r.count(ImportCount.CARD_PAID_IN_FULL));
      assertEquals(1L, r.count(ImportCount.CARD_PAID_IN_FULL_NO_STATEMENT_DAY));

      // Loans, schedules and the budget (sample-scheduled_bills.csv, sample README).
      assertEquals(8, bk.dsl().fetchCount(LOAN));
      assertEquals(8, bk.dsl().fetchCount(LOAN_RATE));
      assertEquals(15, bk.dsl().fetchCount(SCHEDULE));
      var mortgage =
          bk.dsl()
              .select(SCHEDULE.NEXT_DUE_ON, SCHEDULE.AMOUNT_CENTS)
              .from(SCHEDULE)
              .join(PAYEE)
              .on(PAYEE.ID.eq(SCHEDULE.PAYEE_ID))
              .where(PAYEE.NAME.eq("Big Bank"))
              .fetchSingle();
      assertEquals("2026-12-27", mortgage.value1());
      assertEquals(-676_481L, mortgage.value2());

      // Bill links (staging 9): every entered payment's occurrence date is its posted date.
      assertEquals(14, bk.dsl().fetchCount(TXN, TXN.SCHEDULE_ID.isNotNull()));
      assertEquals(
          14,
          bk.dsl()
              .fetchCount(
                  TXN, TXN.SCHEDULE_ID.isNotNull(), TXN.SCHEDULE_OCCURRENCE_ON.eq(TXN.POSTED_ON)));
      assertEquals(14L, r.count(ImportCount.SCHEDULE_LINK));
      // Each loan's interest rule comes from its payment schedule: monthly or every n weeks. The
      // other four (yearly, quarterly, four-monthly, twice-monthly) have no rule in the app, so
      // their schedules keep staging's lines (issue 101).
      Map<String, String> rules = new java.util.TreeMap<>();
      bk.dsl()
          .select(ACCOUNT.NAME, LOAN.INTEREST_RULE)
          .from(LOAN)
          .join(ACCOUNT)
          .on(ACCOUNT.ID.eq(LOAN.ACCOUNT_ID))
          .fetch()
          .forEach(l -> rules.put(l.value1(), l.value2()));
      assertEquals(
          Map.of(
              "Car Loan", "monthly_rate",
              "Mortgage", "monthly_rate",
              "Loan - Weekly Payments", "daily_365",
              "Loan - Fortnightly Payments", "daily_365",
              "Loan - Annual Payments", "manual",
              "Loan - Four Monthly Payments", "manual",
              "Loan - Quarterly Payments", "manual",
              "Loan - Twice Monthly Payments", "manual"),
          rules);
      assertEquals(4L, r.count(ImportCount.LOAN_INTEREST_MANUAL));
      assertEquals(4L, r.count(ImportCount.SCHEDULE_LOAN_PAYMENT));
      // Every loan's schedule transfers its principal to the loan; the four worked out say so.
      assertEquals(
          8,
          bk.dsl()
              .fetchCount(
                  SCHEDULE_SPLIT
                      .join(LOAN)
                      .on(LOAN.ACCOUNT_ID.eq(SCHEDULE_SPLIT.TRANSFER_ACCOUNT_ID))));
      for (String part : new String[] {"principal", "interest"}) {
        assertEquals(
            4, bk.dsl().fetchCount(SCHEDULE_SPLIT, SCHEDULE_SPLIT.LOAN_PART.eq(part)), part);
      }
      // A loan's payment numbers are as Money shows them (issue 722).
      assertEquals(
          IntStream.rangeClosed(1, 12).mapToObj(String::valueOf).toList(),
          bk.dsl()
              .select(TXN.NUMBER)
              .from(TXN)
              .join(ACCOUNT)
              .on(ACCOUNT.ID.eq(TXN.ACCOUNT_ID))
              .where(ACCOUNT.NAME.eq("Car Loan"))
              .and(TXN.NUMBER.isNotNull())
              .orderBy(TXN.POSTED_ON)
              .fetch(TXN.NUMBER));
      // Amount methods.
      assertEquals(
          1,
          bk.dsl()
              .fetchCount(
                  SCHEDULE, SCHEDULE.AMOUNT_METHOD.eq("average"), SCHEDULE.ESTIMATE_COUNT.eq(3L)));
      assertEquals(1, bk.dsl().fetchCount(SCHEDULE, SCHEDULE.AMOUNT_METHOD.eq("average")));
      assertEquals(4, bk.dsl().fetchCount(SCHEDULE, SCHEDULE.AMOUNT_METHOD.eq("loan")));
      assertEquals(10, bk.dsl().fetchCount(SCHEDULE, SCHEDULE.AMOUNT_METHOD.eq("fixed")));
      assertEquals(0, bk.dsl().fetchCount(SCHEDULE, SCHEDULE.AMOUNT_METHOD.eq("card_spending")));
      assertEquals(4L, r.count(ImportCount.SCHEDULE_LOAN_METHOD_FIXED));

      assertTrue(bk.dsl().fetchCount(BUDGET_LINE) > 0);
      // The book started with no budget groups, so every one came from Money.
      assertTrue(bk.dsl().fetchCount(BUDGET_GROUP) > 0);
      assertEquals(0, bk.dsl().fetchCount(BUDGET_GROUP, BUDGET_GROUP.MNY_ID.isNull()));
      assertEquals(1, bk.dsl().fetchCount(SAVINGS_GOAL));

      // The book records the sample's identity, and a re-import of the same file changes nothing
      // (issue #27): not one row written in any table.
      String identity = bk.dsl().select(BOOK.MNY_IDENTITY).from(BOOK).fetchOne(BOOK.MNY_IDENTITY);
      assertTrue(identity.matches("[0-9a-f]{64}"));
      java.util.Map<String, Object> before = new java.util.LinkedHashMap<>();
      for (var t : DefaultSchema.DEFAULT_SCHEMA.getTables()) {
        if (t.getPrimaryKey() != null && !t.getName().equals("import_run")) {
          before.put(
              t.getName(),
              bk.dsl().selectFrom(t).orderBy(t.getPrimaryKey().getFields()).fetch().intoMaps());
        }
      }
      ImportResult again = MnyImport.run(bk.book, staging, bk.log);
      assertTrue(again.reimport());
      for (SyncAction a : SyncAction.values()) {
        assertEquals(0L, again.synced(a), a.key());
      }
      for (var t : DefaultSchema.DEFAULT_SCHEMA.getTables()) {
        if (before.containsKey(t.getName())) {
          assertEquals(
              before.get(t.getName()),
              bk.dsl().selectFrom(t).orderBy(t.getPrimaryKey().getFields()).fetch().intoMaps(),
              t.getName());
        }
      }

      // Sample text never reaches a log or the console: the book's, the extractor's console and
      // the extractor's log files.
      StringBuilder all = new StringBuilder(bk.logged());
      all.append(console.toString(StandardCharsets.UTF_8));
      try (var files = Files.walk(tmp.resolve("logs"))) {
        for (Path f : files.filter(Files::isRegularFile).toList()) {
          all.append(Files.readString(f, StandardCharsets.UTF_8));
        }
      }
      String text = all.toString();
      for (String name : new String[] {"Employer", "Boss", "Manager", "Top Level", "Uniqlo"}) {
        assertFalse(text.contains(name), name);
      }
      assertFalse(text.contains(tmp.toString()));
      assertFalse(text.contains(identity), "the file identity is never logged");
    }
  }

  /**
   * Money replaced the salt between the two committed samples, which are one file (sample README).
   * The older one is imported, then the newer is re-imported with no confirmation.
   */
  @Test
  void aSampleWhoseSaltMoneyReplacedIsStillTheSameFile() throws Exception {
    Path older = staging("passworded.mny", Map.of("MONEY_PASSWORD", "money-redux"));
    Path newer = staging("sample.mny", Map.of());
    try (BookFixture bk = BookFixture.create(Files.createDirectories(tmp.resolve("book")), true)) {
      MnyImport.run(bk.book, older, bk.log);
      var before =
          bk.dsl().select(BOOK.MNY_IDENTITY, BOOK.MNY_FILE_IDENTITY).from(BOOK).fetchSingle();

      ImportResult again = MnyImport.run(bk.book, newer, bk.log);

      assertTrue(again.reimport());
      assertFalse(again.identityAdopted());
      var after =
          bk.dsl().select(BOOK.MNY_IDENTITY, BOOK.MNY_FILE_IDENTITY).from(BOOK).fetchSingle();
      // assertTrue, not assertEquals: a failure must not print an identity.
      assertFalse(before.value1().equals(after.value1()), "the salts differ");
      assertTrue(before.value2().equals(after.value2()), "the file's own id is the same");
      assertFalse(bk.logged().contains(after.value2()), "the file's id is never logged");
    }
  }

  private Path staging(String sample, Map<String, String> env) throws Exception {
    Path out = Files.createDirectories(tmp.resolve("out-" + sample));
    ByteArrayOutputStream console = new ByteArrayOutputStream();
    int exit =
        io.github.seud0nym.moneyredux.importer.mny.Main.run(
            new String[] {
              "extract",
              "--money",
              SAMPLE.resolveSibling(sample).toString(),
              "--out",
              out.toString(),
              "--logs",
              tmp.resolve("logs").toString(),
              "--no-report"
            },
            env,
            new PrintStream(console, true, StandardCharsets.UTF_8));
    assertEquals(0, exit, () -> "the sample extracts: " + console.toString(StandardCharsets.UTF_8));
    return out.resolve("staging.sqlite");
  }
}
