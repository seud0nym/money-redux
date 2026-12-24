package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.db.Tables.BOOK;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.BookSetup;
import io.github.seud0nym.moneyredux.server.book.Uid;
import io.github.seud0nym.moneyredux.server.imports.MnyImport;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The cost of each holding of the committed synthetic sample beside the Cost Basis that Money's own
 * report gives it ({@code sample - investments (post-Telstra split).csv}).
 */
class SampleCostBasisTest {

  private static final Path SAMPLE =
      Path.of("../importer/mny/src/test/resources/synthetic/sample.mny");

  @TempDir Path tmp;

  private record Cost(CostMethod method, Long cents) {}

  @Test
  void holdingsWithoutLotsCostWhatMoneysReportSays() throws Exception {
    Path out = Files.createDirectories(tmp.resolve("out"));
    PrintStream quiet = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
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
            quiet);
    assertEquals(0, exit);

    Map<String, Cost> costs = new TreeMap<>();
    Log log = Log.consoleOnly(quiet);
    try (Book book = Book.create(tmp.resolve("book.db"), log)) {
      BookSetup.forMoneyImport(book.dsl(), "en");
      book.dsl()
          .insertInto(BOOK)
          .set(BOOK.ID, 1L)
          .set(BOOK.UID, Uid.next())
          .set(BOOK.NAME, "CANARY_BOOK")
          .set(BOOK.BASE_CURRENCY_CODE, "AUD")
          .execute();
      MnyImport.run(book, out.resolve("staging.sqlite"), log);
      for (InvestmentsHandler.AccountHoldings a :
          InvestmentsHandler.read(book.dsl(), LocalDate.of(2026, 12, 7))) {
        for (HoldingItem h : a.account().holdings()) {
          costs.put(
              a.account().name() + ": " + h.securityName(),
              new Cost(h.costMethod(), h.costBasisCents()));
        }
      }
    }

    // Money keeps no lots for these: what was paid for them, commission included.
    Map<String, Long> average =
        Map.of(
            "Investment: Cash Management Trust", 1_226_250L,
            "Investment: Savings Bond", 625_000L,
            "Investment: Other", 158_926_200L,
            "Company Superannuation: CoSuper", 10_005_000L,
            "Personal Superannuation: PerSuper", 2_520_000L,
            "Investment Transfers: Transferrable", 110_000L);
    average.forEach((k, v) -> assertEquals(new Cost(CostMethod.AVERAGE, v), costs.get(k), k));

    Map<String, Long> lots =
        Map.of(
            "Investment: Corporate Bond", 201_000L,
            "Investment: Government Bond", 80_800L,
            "Investment: Other Bond", 2_505_000L,
            "Investment: Index", 130_900L);
    lots.forEach((k, v) -> assertEquals(new Cost(CostMethod.LOTS, v), costs.get(k), k));
  }
}
