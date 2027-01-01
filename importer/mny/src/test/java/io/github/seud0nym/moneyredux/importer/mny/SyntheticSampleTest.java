package io.github.seud0nym.moneyredux.importer.mny;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.seud0nym.moneyredux.common.log.Log;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * End to end: runs {@code extract} on the committed synthetic samples (see the README beside them)
 * and checks the known values from the reports exported from Money. The samples are made-up data.
 */
class SyntheticSampleTest {

  static final String PASSWORD = "money-redux";

  /** Cash balance by account, in cents, from sample-account_balances.csv (Current Balance). */
  static final Map<String, Long> BALANCES = new LinkedHashMap<>();

  static {
    BALANCES.put("Asset", 65_000_000L);
    BALANCES.put("Bank", -24_000L);
    BALANCES.put("Car", 2_550_000L);
    BALANCES.put("Car Loan", -1_325_792L);
    BALANCES.put("Cash", 1_000L);
    BALANCES.put("Cheque with Overdraft", 11_400_678L);
    BALANCES.put("Company Superannuation (Contributions)", 0L);
    BALANCES.put("Credit Card Loyalty", -5_500L);
    BALANCES.put("Credit Card NPIF NAB", -43_400L);
    BALANCES.put("Credit Card PIF AB", -78_904L);
    BALANCES.put("Credit Card PIF NAB", 0L);
    BALANCES.put("Current", 20_000L);
    BALANCES.put("Employee Share Option (Cash)", 0L);
    BALANCES.put("Home", 250_000_000L);
    BALANCES.put("Home Equity Redraw Mortgage", -150_000_000L);
    BALANCES.put("Investment (Cash)", 26_947_800L);
    BALANCES.put("Investment Transfers (Cash)", 0L);
    BALANCES.put("Liability", -25_000L);
    BALANCES.put("Loan - Annual Payments", -26_190L);
    BALANCES.put("Loan - Fortnightly Payments", -188_735L);
    BALANCES.put("Loan - Four Monthly Payments", -367_147L);
    BALANCES.put("Loan - Quarterly Payments", -51_490L);
    BALANCES.put("Loan - Twice Monthly Payments", -461_888L);
    BALANCES.put("Loan - Weekly Payments", -45_439L);
    BALANCES.put("Mortgage", -109_643_350L);
    BALANCES.put("Personal Superannuation (Contributions)", 0L);
    BALANCES.put("Savings", 35_544_400L);
  }

  /** Value by investment account, in cents, from sample-investments.csv (Value, cash included). */
  static final Map<String, Long> INVESTMENT_VALUES = new LinkedHashMap<>();

  static {
    INVESTMENT_VALUES.put("Company Superannuation", 10_000_000L);
    INVESTMENT_VALUES.put("Investment", 203_542_800L);
    INVESTMENT_VALUES.put("Investment Transfers", 160_000L);
    INVESTMENT_VALUES.put("Personal Superannuation", 2_500_000L);
  }

  /** Holdings: "account / security" to quantity in units, from sample-investments.csv. */
  static final Map<String, String> HOLDINGS = new LinkedHashMap<>();

  static {
    HOLDINGS.put("Company Superannuation / CoSuper", "1000.000000");
    HOLDINGS.put("Investment / Cash Management Trust", "35.000000");
    HOLDINGS.put("Investment / Corporate Bond", "200.000000");
    HOLDINGS.put("Investment / Government Bond", "100.000000");
    HOLDINGS.put("Investment / Index", "13.000000");
    HOLDINGS.put("Investment / Other", "1300.000000");
    HOLDINGS.put("Investment / Other Bond", "500.000000");
    HOLDINGS.put("Investment / Savings Bond", "6000.000000");
    HOLDINGS.put("Investment / Telstra", "640.000000"); // after the 8-for-1 split
    HOLDINGS.put("Investment / Unit Trust", "186.000000");
    HOLDINGS.put("Investment Transfers / Transferrable", "10.000000");
    HOLDINGS.put("Investment Transfers / Unit Trust", "6.000000");
    HOLDINGS.put("Personal Superannuation / PerSuper", "25000.000000");
  }

  /**
   * Kind by security, named after its type in Money, for every security in the sample but Money's
   * built-in indexes.
   */
  static final Map<String, String> SECURITY_KINDS =
      Map.ofEntries(
          Map.entry("Telstra", "share"),
          Map.entry("Unit Trust", "managed_fund"),
          Map.entry("Savings Bond", "bond"),
          Map.entry("Cash Management Trust", "cash"),
          Map.entry("Corporate Bond", "bond"),
          Map.entry("Government Bond", "bond"),
          Map.entry("Other Bond", "bond"),
          Map.entry("Index", "index"),
          Map.entry("*Cash*", "cash"),
          Map.entry("Other", "other"),
          Map.entry("CoSuper", "other"),
          Map.entry("PerSuper", "other"),
          Map.entry("Transferrable", "other"));

  /** Scheduled bills from sample-scheduled_bills.csv: next due, frequency, interval, amount. */
  static final List<String> BILLS =
      List.of(
          "2026-12-06|monthly|1|-200000",
          "2026-12-07|semi_monthly|1|-10540",
          "2026-12-08|weekly|1|-7609",
          "2026-12-10|weekly|2|-12850",
          "2026-12-15|monthly|1|-5500",
          "2026-12-16|semi_monthly|1|-21500",
          "2026-12-27|monthly|1|-676481",
          "2026-12-31|monthly|1|1072300",
          "2027-01-01|monthly|1|-22452",
          "2027-01-01|monthly|3|-13358",
          "2027-01-02|monthly|1|-2200",
          "2027-01-02|monthly|1|-9900",
          "2027-02-01|monthly|4|-20345",
          "2027-03-01|yearly|1|-28810",
          "2028-12-01|yearly|2|-45500");

  @TempDir static Path tmp;

  @BeforeAll
  static void quiet() {
    Log.silenceLibraryLogging();
  }

  static Path sample(String name) throws URISyntaxException {
    return Path.of(SyntheticSampleTest.class.getResource("/synthetic/" + name).toURI());
  }

  static Path extract(String file, String password, String run) throws Exception {
    Path out = Files.createDirectories(tmp.resolve(run));
    Path logs = out.resolve("logs");
    Map<String, String> env = password == null ? Map.of() : Map.of(Main.PASSWORD_ENV, password);
    TestRun.Result r =
        TestRun.run(
            env,
            Faults.NONE,
            logs,
            "extract",
            "--money",
            sample(file).toString(),
            "--out",
            out.toString(),
            "--logs",
            logs.toString(),
            "--private",
            out.resolve("private").toString());
    assertEquals(0, r.exit(), "extract failed:\n" + r.console());
    // Nothing from the sample (file names, the password, account or security names) may be logged.
    String output = r.all();
    List<String> secrets =
        new ArrayList<>(List.of("sample.mny", "passworded", PASSWORD, "X523417"));
    secrets.addAll(BALANCES.keySet().stream().filter(n -> n.length() > 6).toList());
    secrets.addAll(HOLDINGS.keySet().stream().map(h -> h.substring(h.indexOf(" / ") + 3)).toList());
    for (String secret : secrets) {
      assertFalse(
          output.contains(secret),
          "extract output leaked sample text (index " + secrets.indexOf(secret) + ")");
    }
    assertFalse(output.contains("TXN_NUMBER_FORM_UNKNOWN"), "every number's form is understood");
    return out.resolve("staging.sqlite");
  }

  static Connection open(Path staging) throws SQLException {
    return DriverManager.getConnection("jdbc:sqlite:" + staging);
  }

  static Map<String, Long> longs(Connection c, String sql) throws SQLException {
    Map<String, Long> m = new LinkedHashMap<>();
    try (Statement s = c.createStatement();
        ResultSet rs = s.executeQuery(sql)) {
      while (rs.next()) {
        m.put(rs.getString(1), rs.getLong(2));
      }
    }
    return m;
  }

  static List<String> strings(Connection c, String sql) throws SQLException {
    List<String> l = new ArrayList<>();
    try (Statement s = c.createStatement();
        ResultSet rs = s.executeQuery(sql)) {
      while (rs.next()) {
        l.add(rs.getString(1));
      }
    }
    return l;
  }

  static void assertSampleValues(Path staging) throws Exception {
    try (Connection c = open(staging)) {
      // Cash balances of the non-investment accounts.
      Map<String, Long> balances =
          longs(
              c,
              "SELECT a.name, b.balance_cents FROM account a"
                  + " JOIN v_account_balance b ON b.account_id = a.id"
                  + " WHERE a.kind <> 'investment' ORDER BY a.name");
      Map<String, Long> expected = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
      expected.putAll(BALANCES);
      Map<String, Long> actual = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
      actual.putAll(balances);
      assertEquals(expected, actual, "account balances");

      // Investment account values, as Money shows them.
      Map<String, Long> values =
          longs(
              c,
              "SELECT a.name, v.value_cents FROM account a"
                  + " JOIN v_account_value v ON v.account_id = a.id"
                  + " WHERE a.kind = 'investment' ORDER BY a.name");
      for (Map.Entry<String, Long> e : INVESTMENT_VALUES.entrySet()) {
        assertEquals(e.getValue(), values.get(e.getKey()), "value of " + e.getKey());
      }

      // Holdings: exact quantities (e6 scaled integers, rendered without floating point).
      Map<String, Long> holdings =
          longs(
              c,
              "SELECT a.name || ' / ' || s.name, h.quantity_e6 FROM holding h"
                  + " JOIN account a ON a.id = h.account_id"
                  + " JOIN security s ON s.id = h.security_id ORDER BY 1");
      Map<String, String> held = new LinkedHashMap<>();
      holdings.forEach((k, v) -> held.put(k, units(v)));
      assertEquals(HOLDINGS, new java.util.TreeMap<>(held), "holdings");

      // Security kinds from Money's type codes, which are kept.
      List<String> kinds =
          strings(c, "SELECT name || '|' || kind || '|' || src_type FROM security ORDER BY name");
      Map<String, String> named = new java.util.TreeMap<>();
      List<String> others = new ArrayList<>();
      for (String k : kinds) {
        String[] f = k.split("\\|");
        if (SECURITY_KINDS.containsKey(f[0])) {
          named.put(f[0], f[1]);
        } else {
          others.add(f[1] + "|" + f[2]);
        }
      }
      assertEquals(new java.util.TreeMap<>(SECURITY_KINDS), named, "security kinds");
      assertEquals(
          List.of("index|7", "index|7", "index|7"), others, "Money's three built-in indexes");

      // Scheduled bills.
      List<String> bills =
          strings(
              c,
              "SELECT next_due_on || '|' || frequency || '|' || interval_count || '|'"
                  + " || amount_cents FROM schedule ORDER BY next_due_on, amount_cents");
      List<String> wanted = new ArrayList<>(BILLS);
      wanted.sort(null);
      assertEquals(wanted.size(), bills.size(), "number of scheduled bills");
      assertEquals(wanted, bills.stream().sorted().toList(), "scheduled bills");

      assertEquals(
          Map.of("average", 3L, "fixed", 11L),
          longs(
              c, "SELECT amount_method, occurrences_done FROM schedule WHERE occurrences_done > 0"),
          "payments made of each bill (Electricity has later rows with an old count)");

      // Bill links: every payment of a staged schedule carries its schedule, occurrence and iinst.
      assertEquals(
          Map.of("linked", 14L),
          longs(c, "SELECT 'linked', COUNT(*) FROM txn WHERE schedule_id IS NOT NULL"),
          "payments linked to a schedule (11 payslips of one, 3 of another, one void)");
      assertEquals(
          Map.of("bad", 0L),
          longs(
              c,
              "SELECT 'bad', COUNT(*) FROM txn WHERE schedule_id IS NOT NULL AND"
                  + " (schedule_occurrence_on IS NOT posted_on OR src_bill_iinst IS NULL)"),
          "linked payments sit on their occurrence date with a source iinst");
      assertEquals(
          Map.of("fixed", 6L, "average", 1L, "loan", 8L),
          longs(c, "SELECT amount_method, COUNT(*) FROM schedule GROUP BY amount_method"),
          "schedule amount methods (no card_spending)");
      assertEquals(
          Map.of("3", 1L),
          longs(
              c,
              "SELECT estimate_count, COUNT(*) FROM schedule WHERE amount_method = 'average'"
                  + " GROUP BY estimate_count"),
          "estimate count of the average schedule");
      assertEquals(
          Map.of("fixed", 4L),
          longs(
              c,
              "SELECT amount_method, COUNT(*) FROM schedule WHERE src_cc_pmt = 1"
                  + " GROUP BY amount_method"),
          "card payment templates are fixed");

      // Payment numbers as Money's loan pages show them, without its marker and padding.
      assertEquals(
          IntStream.rangeClosed(1, 12).mapToObj(String::valueOf).toList(),
          strings(
              c,
              "SELECT t.number FROM txn t JOIN account a ON a.id = t.account_id"
                  + " WHERE a.name = 'Car Loan' AND t.number IS NOT NULL ORDER BY t.posted_on"),
          "Car Loan payment numbers");
      assertEquals(
          Map.of("payments", 53L, "with a number of another form", 0L),
          longs(
              c,
              "SELECT 'payments', COUNT(t.number) FROM txn t JOIN account a ON a.id = t.account_id"
                  + " WHERE a.kind = 'loan' UNION ALL"
                  + " SELECT 'with a number of another form', COUNT(*) FROM txn t"
                  + " JOIN account a ON a.id = t.account_id"
                  + " WHERE a.kind = 'loan' AND t.number GLOB '*[^0-9]*'"),
          "loan payment numbers");

      // Institutions, favourites, limits and notes (sample-account_balances.csv).
      assertEquals(
          List.of("Big Bank", "Other Bank"),
          strings(c, "SELECT name FROM institution ORDER BY name"),
          "institutions");
      Map<String, Long> instOf =
          longs(
              c,
              "SELECT a.name, i.id FROM account a JOIN institution i ON i.id = a.institution_id");
      Map<String, String> instName = new LinkedHashMap<>();
      for (String n : instOf.keySet()) {
        instName.put(
            n,
            strings(
                    c,
                    "SELECT i.name FROM account a JOIN institution i ON i.id = a.institution_id"
                        + " WHERE a.name = '"
                        + n.replace("'", "''")
                        + "'")
                .get(0));
      }
      Map<String, String> wantInst = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
      wantInst.put("Bank", "Big Bank");
      wantInst.put("Current", "Big Bank");
      wantInst.put("Cheque with Overdraft", "Big Bank");
      wantInst.put("Savings", "Other Bank");
      Map<String, String> gotInst = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
      gotInst.putAll(instName);
      assertEquals(wantInst, gotInst, "institution by account");

      Map<String, Long> credit =
          longs(
              c,
              "SELECT name, credit_limit_cents FROM account"
                  + " WHERE credit_limit_cents IS NOT NULL ORDER BY name");
      Map<String, Long> wantCredit = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
      wantCredit.put("Credit Card Loyalty", 150_000L);
      wantCredit.put("Credit Card NPIF NAB", 500_000L);
      wantCredit.put("Credit Card PIF AB", 1_000_000L);
      wantCredit.put("Credit Card PIF NAB", 200_000L);
      wantCredit.put("Home Equity Redraw Mortgage", 1_000_000L);
      Map<String, Long> gotCredit = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
      gotCredit.putAll(credit);
      assertEquals(wantCredit, gotCredit, "credit limits");

      Map<String, Long> rawNonCard =
          longs(
              c,
              "SELECT name, src_limit_cents FROM account"
                  + " WHERE src_limit_cents IS NOT NULL AND credit_limit_cents IS NULL"
                  + " ORDER BY name");
      Map<String, Long> wantRaw = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
      wantRaw.put("Cheque with Overdraft", -100_000L);
      wantRaw.put("Savings", 100_000L);
      wantRaw.put("Liability", 0L);
      Map<String, Long> gotRaw = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
      gotRaw.putAll(rawNonCard);
      assertEquals(wantRaw, gotRaw, "raw limits of accounts without a credit limit");
      assertEquals(
          -150_000L,
          longs(c, "SELECT name, src_limit_cents FROM account WHERE name = 'Credit Card Loyalty'")
              .get("Credit Card Loyalty"),
          "a card's raw limit is the negated credit limit");

      // Cards paid in full (ACCT.cpm): the sample's names say which (PIF, NPIF). Only PIF AB was
      // balanced against statements, the last one for 1 to 30 November 2026.
      Map<String, Long> wantInFull = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
      wantInFull.put("Credit Card Loyalty", 0L);
      wantInFull.put("Credit Card NPIF NAB", 0L);
      wantInFull.put("Credit Card PIF AB", 1L);
      wantInFull.put("Credit Card PIF NAB", 1L);
      wantInFull.put("Home Equity Redraw Mortgage", 0L);
      Map<String, Long> gotInFull = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
      gotInFull.putAll(
          longs(
              c,
              "SELECT name, is_paid_in_full FROM account WHERE is_paid_in_full IS NOT NULL"
                  + " ORDER BY name"));
      assertEquals(wantInFull, gotInFull, "cards paid in full");
      assertEquals(
          Map.of("Credit Card PIF AB", -1L),
          longs(c, "SELECT name, statement_day FROM account WHERE statement_day IS NOT NULL"),
          "statement closing days");
      assertEquals(
          List.of("2026-11-30"),
          strings(c, "SELECT last_statement_on FROM account WHERE last_statement_on IS NOT NULL"),
          "last statement dates");

      assertEquals(
          List.of("Asset", "Car", "Cash", "Employee Share Option", "Home"),
          strings(c, "SELECT name FROM account WHERE is_favourite = 1 ORDER BY name"),
          "favourites");
      assertEquals(
          List.of(),
          strings(c, "SELECT name FROM account WHERE notes IS NOT NULL"),
          "no account has notes in the sample");

      // Payee name variations (README, Payees): hidden rows whose parent is the payee.
      assertEquals(
          List.of("Boss|Employer|1", "Manager|Employer|1", "The Boss|Employer|1"),
          strings(
              c,
              "SELECT v.name || '|' || p.name || '|' || v.is_hidden FROM payee v"
                  + " JOIN payee p ON p.id = v.parent_id ORDER BY v.name"),
          "payee name variations");
      assertEquals(
          List.of(),
          strings(c, "SELECT name FROM payee WHERE is_hidden = 1 AND parent_id IS NULL"),
          "every hidden payee is a name variation");

      // Classifications (README, Classifications): the slot is CT.ctid, and Money's category
      // dimension (ctid 0) has none.
      assertEquals(
          List.of("1|Test Classification", "2|Other"),
          strings(
              c,
              "SELECT slot || '|' || name FROM classification WHERE slot IS NOT NULL ORDER BY slot"),
          "classification slots");
      assertEquals(
          List.of(
              "Other|Class|", "Other|Not a subclass|",
              "Test Classification|Sub Level|Top Level", "Test Classification|Top Level|"),
          strings(
              c,
              "SELECT c.name || '|' || v.name || '|' || COALESCE(p.name, '')"
                  + " FROM classification_value v JOIN classification c ON c.id = v.classification_id"
                  + " LEFT JOIN classification_value p ON p.id = v.parent_id ORDER BY 1"),
          "classification values and sub-values");
      assertEquals(
          List.of(
              "2026-11-11|1|Sub Level", "2026-11-11|2|Not a subclass",
              "2026-12-04|1|Top Level", "2026-12-04|2|Class"),
          strings(
              c,
              "SELECT t.posted_on || '|' || tc.slot || '|' || v.name FROM txn_classification tc"
                  + " JOIN txn t ON t.id = tc.txn_id JOIN account a ON a.id = t.account_id"
                  + " JOIN classification_value v ON v.id = tc.value_id"
                  + " WHERE a.name = 'Credit Card PIF AB' ORDER BY 1"),
          "classified transactions");
      assertEquals(
          List.of("4"),
          strings(c, "SELECT COUNT(*) FROM txn_classification"),
          "only those two transactions are classified");
      assertEquals(
          List.of(),
          strings(
              c,
              "SELECT c.name FROM category c JOIN classification_value v ON v.name = c.name"
                  + " WHERE v.name IN ('Top Level', 'Sub Level', 'Class', 'Not a subclass')"),
          "classification values are not categories");
      assertEquals(
          List.of("EXPENSE|expense", "INCOME|income"),
          strings(
              c, "SELECT name || '|' || kind FROM category WHERE is_grouping = 1 ORDER BY name"),
          "Money's two category headings");
      assertEquals(
          List.of(),
          strings(c, "SELECT id FROM category WHERE is_grouping = 0 AND parent_id IS NULL"),
          "every other category is under one of them");

      // Each loan's payment schedule names the loan on its principal line, and only there: no
      // schedule is worked out from a loan without one.
      assertEquals(
          List.of(
              "Car Loan|monthly|1|0",
              "Loan - Annual Payments|yearly|1|0",
              "Loan - Fortnightly Payments|weekly|2|0",
              "Loan - Four Monthly Payments|monthly|4|0",
              "Loan - Quarterly Payments|monthly|3|0",
              "Loan - Twice Monthly Payments|semi_monthly|1|0",
              "Loan - Weekly Payments|weekly|1|0",
              "Mortgage|monthly|1|0"),
          strings(
              c,
              "SELECT a.name || '|' || sc.frequency || '|' || sc.interval_count || '|'"
                  + " || s.split_no FROM schedule_split s"
                  + " JOIN schedule sc ON sc.id = s.schedule_id"
                  + " JOIN loan l ON l.account_id = s.transfer_account_id"
                  + " JOIN account a ON a.id = l.account_id"
                  + " WHERE sc.amount_method = 'loan' AND s.category_id IS NULL ORDER BY a.name"),
          "loan payment schedules and their loans");
      assertEquals(
          List.of("Company Superannuation (Contributions)|2026-12-31|0"),
          strings(
              c,
              "SELECT a.name || '|' || sc.next_due_on || '|' || s.amount_cents"
                  + " FROM schedule_split s JOIN schedule sc ON sc.id = s.schedule_id"
                  + " JOIN account a ON a.id = s.transfer_account_id"
                  + " WHERE a.kind <> 'loan'"),
          "the pay deposit's transfer line");

      // Loans: every loan account has terms.
      List<String> loansWithoutTerms =
          strings(
              c,
              "SELECT a.name FROM account a LEFT JOIN loan l ON l.account_id = a.id"
                  + " WHERE a.kind = 'loan' AND l.account_id IS NULL");
      assertTrue(loansWithoutTerms.isEmpty(), "loan accounts without terms: " + loansWithoutTerms);
    }
  }

  static String units(long e6) {
    return String.format(Locale.ROOT, "%d.%06d", e6 / 1_000_000L, e6 % 1_000_000L);
  }

  @Test
  void sampleMatchesKnownValues() throws Exception {
    Path staging = extract("sample.mny", null, "plain");
    assertSampleValues(staging);
    // Numbers typed in Money, digits only or not (sample README). passworded.mny has none.
    try (Connection c = open(staging)) {
      assertEquals(
          List.of(
              "Bank 2026-11-01 VOID",
              "Bank 2026-11-16 123456",
              "Cheque with Overdraft 2026-07-14 1",
              "Cheque with Overdraft 2026-08-14 2",
              "Cheque with Overdraft 2026-09-14 3",
              "Cheque with Overdraft 2026-10-14 4",
              "Cheque with Overdraft 2026-11-15 5",
              "Cheque with Overdraft 2026-12-01 6",
              "Credit Card Loyalty 2026-11-30 X523417",
              "Savings 2000-01-01 2A6"),
          strings(
              c,
              "SELECT a.name || ' ' || t.posted_on || ' ' || t.number FROM txn t"
                  + " JOIN account a ON a.id = t.account_id"
                  + " WHERE a.kind <> 'loan' AND t.number IS NOT NULL ORDER BY 1"),
          "transaction numbers");
    }
  }

  @Test
  void passwordedSampleGivesTheSameValues() throws Exception {
    assertSampleValues(extract("passworded.mny", PASSWORD, "passworded"));
  }

  /** The sample README, Category settings: as Money's category pages show them. */
  @Test
  void categorySettingsAreWhatMoneyShows() throws Exception {
    Path staging = extract("sample.mny", null, "categories");
    try (Connection c = open(staging)) {
      // Coffee has no type stored in Money. passworded.mny has none of the changes made for this.
      assertEquals(
          List.of(
              "Bills : Newspaper|0|1|necessary|0",
              "Dining : Coffee|0|0|necessary|-1",
              "EXPENSE : Charitable Donations|1|0|discretionary|1",
              "EXPENSE : Pet Care|1|0|necessary|0",
              "Food : Dining Out|0|0|discretionary|1",
              "Food : Groceries|0|0|necessary|0",
              "INCOME : Wages & Salary|1|0||2"),
          strings(
              c,
              "SELECT p.name || ' : ' || c.name || '|' || c.is_tax_related || '|' || c.is_hidden"
                  + " || '|' || COALESCE(c.expense_type, '') || '|' || c.src_ltype"
                  + " FROM category c JOIN category p ON p.id = c.parent_id WHERE c.name IN"
                  + " ('Newspaper', 'Coffee', 'Charitable Donations', 'Pet Care',"
                  + " 'Dining Out', 'Wages & Salary') OR (c.name = 'Groceries' AND p.name = 'Food')"
                  + " ORDER BY 1"),
          "category settings");
      assertEquals(
          List.of("Newspaper"),
          strings(c, "SELECT name FROM category WHERE is_hidden = 1"),
          "the only category deleted in Money");
      assertEquals(
          List.of(),
          strings(
              c,
              "SELECT id FROM category"
                  + " WHERE kind = 'expense' AND is_grouping = 0 AND expense_type IS NULL"),
          "every expense category has a type");
    }
  }
}
