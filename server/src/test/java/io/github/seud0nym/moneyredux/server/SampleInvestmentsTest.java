package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.db.Tables.BOOK;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.BookSetup;
import io.github.seud0nym.moneyredux.server.book.Uid;
import io.github.seud0nym.moneyredux.server.imports.MnyImport;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jooq.DSLContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The investments of the committed synthetic sample beside what Money's own reports say: each
 * holding's cost ({@code sample - investments (post-Telstra split).csv}) and share of the portfolio
 * (its Portfolio Manager), and every investment transaction ({@code sample - investment
 * transactions (post-Telstra split).csv}).
 */
class SampleInvestmentsTest {

  private static final Path SAMPLES = Path.of("../importer/mny/src/test/resources/synthetic");

  /** The day after Money's reports were made. */
  private static final LocalDate TODAY = LocalDate.of(2026, 12, 7);

  /** Activities as Money's reports name them. */
  private static final Map<String, String> ACTIVITIES =
      Map.ofEntries(
          Map.entry("Buy", "buy"),
          Map.entry("Sell", "sell"),
          Map.entry("Dividend", "dividend"),
          Map.entry("Interest", "interest"),
          Map.entry("Other Income", "other_income"),
          Map.entry("Other Expense", "other_expense"),
          Map.entry("Return of Capital", "return_of_capital"),
          Map.entry("Reinvest Dividend", "reinvest_dividend"),
          Map.entry("Reinvest Interest", "reinvest_interest"),
          Map.entry("Add shares", "add_shares"),
          Map.entry("Remove shares", "remove_shares"),
          Map.entry("Short Sell", "short_sell"),
          Map.entry("Cover Short", "cover_short"),
          Map.entry("Untaxed Capital Gains Dist", "cap_gain_untaxed"),
          Map.entry("Cap Gains with Taper Relief", "cap_gain_tapered"),
          Map.entry("Taxed Capital Gains Dist", "cap_gain_taxed"),
          Map.entry("Reinvest Untaxed Cap Gains", "reinvest_cap_gain_untaxed"),
          Map.entry("Reinvest Tapered Cap Gains", "reinvest_cap_gain_tapered"),
          Map.entry("Reinvest Taxed Cap Gains", "reinvest_cap_gain_taxed"),
          Map.entry("Transfer In", "transfer_in"),
          Map.entry("Transfer Out", "transfer_out"),
          Map.entry("Transfer In Short", "transfer_in_short"),
          Map.entry("Transfer Out Short", "transfer_out_short"));

  /** Money shows a bond's price as 100 times what a unit of it costs. */
  private static final Set<String> BONDS =
      Set.of("Corporate Bond", "Government Bond", "Other Bond");

  @TempDir static Path tmp;

  private static Book book;

  private record Cost(CostMethod method, Long cents) {}

  @BeforeAll
  static void importTheSample() throws Exception {
    Path out = Files.createDirectories(tmp.resolve("out"));
    PrintStream quiet = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
    int exit =
        io.github.seud0nym.moneyredux.importer.mny.Main.run(
            new String[] {
              "extract",
              "--money",
              SAMPLES.resolve("sample.mny").toString(),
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

    Log log = Log.consoleOnly(quiet);
    book = Book.create(tmp.resolve("book.db"), log);
    BookSetup.forMoneyImport(book.dsl(), "en");
    book.dsl()
        .insertInto(BOOK)
        .set(BOOK.ID, 1L)
        .set(BOOK.UID, Uid.next())
        .set(BOOK.NAME, "CANARY_BOOK")
        .set(BOOK.BASE_CURRENCY_CODE, "AUD")
        .execute();
    MnyImport.run(book, out.resolve("staging.sqlite"), log);
  }

  @AfterAll
  static void close() {
    if (book != null) {
      book.close();
    }
  }

  private static List<InvestmentAccount> accounts() {
    return InvestmentsHandler.accounts(book.dsl(), TODAY);
  }

  @Test
  void holdingsWithoutLotsCostWhatMoneysReportSays() {
    Map<String, Cost> costs = new TreeMap<>();
    for (InvestmentAccount a : accounts()) {
      for (HoldingItem h : a.holdings()) {
        costs.put(a.name() + ": " + h.securityName(), new Cost(h.costMethod(), h.costBasisCents()));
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

  @Test
  void eachHoldingHasTheShareOfThePortfolioThatMoneyShows() {
    Map<String, String> shares = new TreeMap<>();
    for (InvestmentAccount a : accounts()) {
      for (HoldingItem h : a.holdings()) {
        shares.put(
            a.name() + ": " + h.securityName(),
            BigDecimal.valueOf(h.shareE6(), 4).setScale(2, RoundingMode.HALF_UP).toPlainString());
      }
    }
    // The %Port column of its Holdings view. The rest of the 100% is cash, 12.46%.
    assertEquals(
        new TreeMap<>(
            Map.ofEntries(
                Map.entry("Company Superannuation: CoSuper", "4.63"),
                Map.entry("Investment: Cash Management Trust", "0.57"),
                Map.entry("Investment: Corporate Bond", "0.09"),
                Map.entry("Investment: Government Bond", "0.04"),
                Map.entry("Investment: Index", "0.06"),
                Map.entry("Investment: Other", "60.13"),
                Map.entry("Investment: Other Bond", "1.16"),
                Map.entry("Investment: Savings Bond", "0.28"),
                Map.entry("Investment: Telstra", "18.50"),
                Map.entry("Investment: Unit Trust", "0.86"),
                Map.entry("Investment Transfers: Transferrable", "0.05"),
                Map.entry("Investment Transfers: Unit Trust", "0.03"),
                Map.entry("Personal Superannuation: PerSuper", "1.16"))),
        shares);
  }

  @Test
  void theGainAndTheIncomeOfAHoldingMakeTheGainThatMoneyShows() {
    Map<String, Long> gains = new TreeMap<>();
    Map<String, Long> income = new TreeMap<>();
    for (InvestmentAccount a : accounts()) {
      for (HoldingItem h : a.holdings()) {
        String name = a.name() + ": " + h.securityName();
        if (h.incomeCents() != 0) {
          income.put(name, h.incomeCents());
        }
        if (h.unrealisedGainCents() != null) {
          gains.put(name, h.unrealisedGainCents() + h.incomeCents());
        }
      }
    }
    // Unit Trust has every kind of income once, and an other expense: worked out from Money's
    // report of its transactions. Its gain is unknown here, as it has a short sale open.
    assertEquals(
        new TreeMap<>(
            Map.of(
                "Investment: Index", 30_400L,
                "Investment: Telstra", 1_400_000L,
                "Investment: Unit Trust", 1_434_300L)),
        income);
    // The Gain column of Money's Portfolio Manager counts both.
    assertEquals(29_500L, gains.get("Investment: Index"));
    assertEquals(-28_926_200L, gains.get("Investment: Other"));
    // Money's is -26,410.00: it takes the returned capital off the cost (#563).
    assertEquals(-2_681_000L, gains.get("Investment: Telstra"));
  }

  @Test
  void eachHoldingHasTheDateOfItsLastTransactionInMoneysReport() {
    InvestmentAccount account =
        accounts().stream().filter(a -> a.name().equals("Investment")).findFirst().orElseThrow();
    Map<String, String> dates = new TreeMap<>();
    account.holdings().forEach(h -> dates.put(h.securityName(), h.lastTransactionOn()));
    // A dividend counts, reinvested or not: Money's Portfolio Manager leaves Index's out.
    assertEquals(
        new TreeMap<>(
            Map.of(
                "Cash Management Trust", "2026-12-02",
                "Corporate Bond", "2020-01-01",
                "Government Bond", "2020-02-02",
                "Index", "2026-07-01",
                "Other", "2010-10-10",
                "Other Bond", "2023-03-03",
                "Savings Bond", "2021-06-06",
                "Telstra", "2026-12-02",
                "Unit Trust", "2026-12-03")),
        dates);
  }

  @Test
  void everyInvestmentTransactionHasTheFiguresOfMoneysReport() throws Exception {
    List<String> expected = new ArrayList<>();
    for (String line :
        Files.readAllLines(
            SAMPLES.resolve("sample - investment transactions (post-Telstra split).csv"))) {
      if (line.matches("[0-9]{4}-.*")) {
        expected.add(ofReport(line));
      }
    }
    assertEquals(53, expected.size());

    List<String> actual = new ArrayList<>();
    for (InvestmentAccount a : accounts()) {
      InvestmentTxnPage page =
          InvestmentTxnsHandler.read(
              book.dsl(),
              a.uid(),
              TODAY.toString(),
              null,
              null,
              null,
              RegisterHandler.Direction.FORWARD,
              RegisterHandler.MAX_LIMIT);
      assertEquals(page.totalRows(), page.rows().size());
      page.rows().forEach(r -> actual.add(ofRow(r)));
    }
    Collections.sort(expected);
    Collections.sort(actual);
    assertEquals(String.join("\n", expected), String.join("\n", actual));
  }

  @Test
  void transactionsEnteredOnMoneysHoldingsKeepCostAndGainRight() {
    // Rolled back: the other tests compare the book with Money's reports.
    assertThrows(
        RollbackTheEntries.class,
        () ->
            book.dsl()
                .transaction(
                    tx -> {
                      checkEntries(tx.dsl());
                      throw new RollbackTheEntries();
                    }));
  }

  private static final class RollbackTheEntries extends RuntimeException {
    private static final long serialVersionUID = 1L;
  }

  private static void checkEntries(DSLContext dsl) {
    String account =
        InvestmentsHandler.accounts(dsl, TODAY).stream()
            .filter(a -> a.name().equals("Investment"))
            .findFirst()
            .orElseThrow()
            .uid();
    InvestmentEntries entries = new InvestmentEntries(dsl);

    // Index has lots in Money, whose cost is 1,309.00.
    HoldingItem index = holding(dsl, "Index");
    long units = index.quantityE8() / 100_000_000L;
    String bought =
        entries.trade(account, "buy", "2026-12-03", index.securityUid(), 10, 2_000, null);
    HoldingItem more = holding(dsl, "Index");
    assertEquals(CostMethod.LOTS, more.costMethod());
    assertEquals(index.quantityE8() + 1_000_000_000L, more.quantityE8());
    assertEquals(130_900L + 20_000L, more.costBasisCents());
    assertEquals(index.realisedGainCents(), more.realisedGainCents());

    // All that Money had and 4 of the app's: first in, first out.
    entries.trade(account, "sell", "2026-12-04", index.securityUid(), units + 4, 2_500, null);
    HoldingItem less = holding(dsl, "Index");
    assertEquals(CostMethod.LOTS, less.costMethod());
    assertEquals(12_000L, less.costBasisCents(), "6 of the 10 bought here are left");
    long proceeds = (units + 4) * 2_500;
    assertEquals(
        index.realisedGainCents() + proceeds - 130_900L - 8_000L, less.realisedGainCents());
    assertEquals(
        ErrorCode.HOLDING_TOO_SMALL,
        assertThrows(ApiException.class, () -> entries.delete(bought)).code());

    // Savings Bond has none, so it is by average cost, and stays so.
    HoldingItem bond = holding(dsl, "Savings Bond");
    entries.trade(account, "buy", "2026-12-03", bond.securityUid(), 1, 5_000, null);
    HoldingItem bonds = holding(dsl, "Savings Bond");
    assertEquals(CostMethod.AVERAGE, bonds.costMethod());
    assertEquals(625_000L + 5_000L, bonds.costBasisCents());
  }

  private static HoldingItem holding(DSLContext dsl, String security) {
    return InvestmentsHandler.accounts(dsl, TODAY).stream()
        .filter(a -> a.name().equals("Investment"))
        .flatMap(a -> a.holdings().stream())
        .filter(h -> h.securityName().equals(security))
        .findFirst()
        .orElseThrow();
  }

  /** A line of the report: date, investment, activity, quantity, price, commission and total. */
  private static String ofReport(String line) {
    List<String> fields = new ArrayList<>();
    Matcher m = Pattern.compile("(?:^|,)(?:\"([^\"]*)\"|([^,\"]*))").matcher(line);
    while (m.find()) {
      fields.add(m.group(1) != null ? m.group(1) : m.group(2));
    }
    assertEquals(7, fields.size());
    String activity = ACTIVITIES.get(fields.get(2));
    BigDecimal price = number(fields.get(4));
    // The report prints a price of 0.00 on one side of a transfer and none on the other.
    boolean noPrice = price != null && price.signum() == 0 && activity.startsWith("transfer_");
    return String.join(
        "|",
        fields.get(0),
        fields.get(1),
        activity,
        text(number(fields.get(3))),
        text(noPrice ? null : price),
        text(number(fields.get(5))),
        text(number(fields.get(6))));
  }

  private static String ofRow(InvestmentTxnRow r) {
    BigDecimal price = scaled(r.priceE10(), 10);
    return String.join(
        "|",
        r.postedOn(),
        r.securityName(),
        r.activity(),
        text(scaled(r.quantityE8(), 8)),
        text(price != null && BONDS.contains(r.securityName()) ? price.movePointRight(2) : price),
        // The report leaves a commission of 0 out.
        text(
            r.commissionCents() == null || r.commissionCents() == 0
                ? null
                : scaled(r.commissionCents(), 2)),
        text(scaled(r.totalCents(), 2)));
  }

  private static BigDecimal number(String field) {
    String digits = field.replace("AU$", "").replace(",", "");
    return digits.isEmpty() ? null : new BigDecimal(digits);
  }

  private static BigDecimal scaled(Long value, int scale) {
    return value == null ? null : BigDecimal.valueOf(value, scale);
  }

  private static String text(BigDecimal value) {
    return value == null ? "" : value.stripTrailingZeros().toPlainString();
  }
}
