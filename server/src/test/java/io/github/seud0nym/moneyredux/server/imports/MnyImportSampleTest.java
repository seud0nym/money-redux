package io.github.seud0nym.moneyredux.server.imports;

import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT;
import static io.github.seud0nym.moneyredux.server.db.Tables.CLASSIFICATION;
import static io.github.seud0nym.moneyredux.server.db.Tables.CLASSIFICATION_VALUE;
import static io.github.seud0nym.moneyredux.server.db.Tables.PAYEE;
import static io.github.seud0nym.moneyredux.server.db.Tables.PAYEE_ALIAS;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN_CLASSIFICATION;
import static io.github.seud0nym.moneyredux.server.db.Tables.V_ACCOUNT_BALANCE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.seud0nym.moneyredux.server.book.ReadOnlyFile;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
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
  void sampleImportsAndMatchesTheKnownBalancesAliasesAndClassifications() throws Exception {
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
      ImportResult r = MnyImport.run(bk.book, staging, bk.groups, bk.log);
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
    }
  }
}
