package io.github.seud0nym.moneyredux.server.book;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/**
 * Flyway V2, part 1: loans, loan rates, securities, prices and splits. Investment transactions,
 * lots and the check views are in {@link SchemaV2InvestmentTest}.
 */
class SchemaV2Test extends SchemaV2Support {

  static final Set<String> V2_TABLES =
      Set.of(
          "loan",
          "loan_rate",
          "security",
          "security_price",
          "security_split",
          "investment_txn",
          "investment_lot",
          "lot_disposal");

  // ---- conventions ----

  @Test
  void migrationContainsTheV1AndV2TablesAndEveryOneIsStrict() throws Exception {
    List<List<Object>> tables =
        rows(
            "select name, strict from pragma_table_list where schema = 'main' and type = 'table'"
                + " and name not like 'sqlite\\_%' escape '\\' and name != 'flyway_schema_history'");
    Set<String> names = new TreeSet<>();
    for (List<Object> t : tables) {
      names.add((String) t.get(0));
      assertEquals(1, ((Number) t.get(1)).intValue(), "not STRICT: " + t.get(0));
    }
    Set<String> expected = new TreeSet<>(SchemaV1Test.V1_TABLES);
    expected.addAll(V2_TABLES);
    assertTrue(names.containsAll(expected), "missing tables");
  }

  // ---- loan ----

  @Test
  void loanIsRefusedForAnAccountThatIsNotALoanAccount() throws Exception {
    long bank = account("CANARY_ACCT_NOT_LOAN", "bank");
    assertRejected("insert into loan(account_id, interest_rule) values (?, 'manual')", bank);
    long la = loanAccount("CANARY_LOAN_OK");
    exec("insert into loan(account_id, interest_rule) values (?, 'manual')", la);
    assertEquals(1, count("select count(*) from loan where account_id = ?", la));
  }

  @Test
  void loanCannotBeMovedToAnotherAccount() throws Exception {
    long la = loan(loanAccount("CANARY_LOAN_MOVE"));
    long bank = account("CANARY_ACCT_MOVE_BANK", "bank");
    long other = loanAccount("CANARY_LOAN_MOVE_OTHER");
    assertRejected("update loan set account_id = ? where account_id = ?", bank, la);
    assertRejected("update loan set account_id = ? where account_id = ?", other, la);
    // account_id is the rowid: the same move through rowid is refused too.
    assertRejected("update loan set rowid = ? where account_id = ?", bank, la);
    assertRejected("update loan set rowid = ? where account_id = ?", other, la);
    assertEquals(1, count("select count(*) from loan where account_id = ?", la));
    // Other columns can still change.
    exec("update loan set interest_rule = 'monthly_rate' where account_id = ?", la);
  }

  @Test
  void loanRateAndSecurityPriceKeysCannotChange() throws Exception {
    long la = loan(loanAccount("CANARY_LOAN_RATE_KEY"));
    long other = loan(loanAccount("CANARY_LOAN_RATE_KEY_2"));
    exec(
        "insert into loan_rate(account_id, effective_on, annual_rate_e6) values (?, '2024-01-01', 1)",
        la);
    assertRejected("update loan_rate set effective_on = '2024-02-01' where account_id = ?", la);
    assertRejected("update loan_rate set account_id = ? where account_id = ?", other, la);
    exec("update loan_rate set annual_rate_e6 = 2 where account_id = ?", la);

    long s = security("CANARY_SEC_PRICE_KEY");
    long s2 = security("CANARY_SEC_PRICE_KEY_2");
    exec(
        "insert into security_price(security_id, as_of, price_e10, source)"
            + " values (?, '2024-01-01', 1, 'manual')",
        s);
    assertRejected("update security_price set as_of = '2024-02-01' where security_id = ?", s);
    assertRejected("update security_price set security_id = ? where security_id = ?", s2, s);
    exec("update security_price set price_e10 = 2 where security_id = ?", s);
  }

  @Test
  void accountKindCannotLeaveLoanWhileALoanRowExists() throws Exception {
    long withLoan = loan(loanAccount("CANARY_LOAN_KIND_1"));
    long without = loanAccount("CANARY_LOAN_KIND_2");
    assertRejected("update account set kind = 'bank' where id = ?", withLoan);
    exec("update account set kind = 'bank' where id = ?", without);
    exec("delete from loan where account_id = ?", withLoan);
    exec("update account set kind = 'bank' where id = ?", withLoan);
    assertEquals("bank", scalarText("select kind from account where id = ?", withLoan));
  }

  @Test
  void loanMoneyAndCountColumnsAreNullOrNonNegative() throws Exception {
    long la = loan(loanAccount("CANARY_LOAN_COLS"));
    for (String col :
        List.of("original_principal_cents", "payment_cents", "payment_count", "balloon_cents")) {
      assertRejected("update loan set " + col + " = -1 where account_id = ?", la);
      exec("update loan set " + col + " = 0 where account_id = ?", la);
      exec("update loan set " + col + " = 123456 where account_id = ?", la);
      exec("update loan set " + col + " = null where account_id = ?", la);
    }
  }

  @Test
  void loanInterestRuleMustBeAKnownRule() throws Exception {
    long a = loanAccount("CANARY_LOAN_RULE_1");
    long b = loanAccount("CANARY_LOAN_RULE_2");
    long c = loanAccount("CANARY_LOAN_RULE_3");
    long d = loanAccount("CANARY_LOAN_RULE_4");
    assertRejected("insert into loan(account_id, interest_rule) values (?, 'CANARY_RULE')", a);
    assertRejected("insert into loan(account_id, interest_rule) values (?, null)", a);
    exec("insert into loan(account_id, interest_rule) values (?, 'monthly_rate')", b);
    exec("insert into loan(account_id, interest_rule) values (?, 'daily_365')", c);
    exec("insert into loan(account_id, interest_rule) values (?, 'manual')", d);
  }

  @Test
  void deletingAnAccountCascadesItsLoanAndRatesAndLeavesOnlyTheAccountTombstone() throws Exception {
    long la = loan(loanAccount("CANARY_LOAN_CASCADE"));
    exec(
        "insert into loan_rate(account_id, effective_on, annual_rate_e6) values (?, '2024-01-01', 5500000)",
        la);
    String key = uidOf("account", la);
    exec("delete from account where id = ?", la);
    assertEquals(0, count("select count(*) from loan"));
    assertEquals(0, count("select count(*) from loan_rate"));
    assertEquals(List.of(key), tombstones("account"));
    assertEquals(List.of(), tombstones("loan"));
    assertEquals(List.of(), tombstones("loan_rate"));
  }

  @Test
  void deletingACategoryClearsLoanInterestCategory() throws Exception {
    long la = loan(loanAccount("CANARY_LOAN_CAT"));
    long cat = category(null, 0, "expense", "CANARY_CAT_INTEREST");
    exec("update loan set interest_category_id = ? where account_id = ?", cat, la);
    exec("delete from category where id = ?", cat);
    assertEquals(1, count("select count(*) from loan where account_id = ?", la));
    assertEquals(null, scalar("select interest_category_id from loan where account_id = ?", la));
  }

  @Test
  void deletingALoanLeavesALoanTombstoneAndNoRateTombstones() throws Exception {
    long la = loan(loanAccount("CANARY_LOAN_TOMB"));
    exec(
        "insert into loan_rate(account_id, effective_on, annual_rate_e6) values (?, '2024-01-01', 1)",
        la);
    String acct = uidOf("account", la);
    exec("delete from loan where account_id = ?", la);
    assertEquals(0, count("select count(*) from loan_rate"));
    assertEquals(List.of("[\"" + acct + "\"]"), tombstones("loan"));
    assertEquals(List.of(), tombstones("loan_rate"));
  }

  // ---- loan_rate ----

  @Test
  void loanRateRequiresALoanRow() throws Exception {
    long noLoan = loanAccount("CANARY_LOAN_NO_ROW");
    long la = loan(loanAccount("CANARY_LOAN_RATE_OK"));
    assertRejected(
        "insert into loan_rate(account_id, effective_on, annual_rate_e6) values (?, '2024-01-01', 1)",
        noLoan);
    exec(
        "insert into loan_rate(account_id, effective_on, annual_rate_e6) values (?, '2024-01-01', 1)",
        la);
  }

  @Test
  void loanRateRulesOnRateDateAndKey() throws Exception {
    long la = loan(loanAccount("CANARY_LOAN_RATE_RULES"));
    String ins = "insert into loan_rate(account_id, effective_on, annual_rate_e6) values (?, ?, ?)";
    assertRejected(ins, la, "2024-01-01", -1);
    assertRejected(ins, la, "2024-02-30", 1);
    assertRejected(ins, la, null, 1);
    assertRejected(ins, la, "2024-01-01", null);
    exec(ins, la, "2024-01-01", 0);
    assertRejected(ins, la, "2024-01-01", 5);
    exec(ins, la, "2024-12-31", 6_250_000);
    assertEquals(2, count("select count(*) from loan_rate where account_id = ?", la));
  }

  @Test
  void deletingALoanRateRecordsAJsonArrayKeyOfAccountAndDate() throws Exception {
    long la = loan(loanAccount("CANARY_LOAN_RATE_TOMB"));
    exec(
        "insert into loan_rate(account_id, effective_on, annual_rate_e6) values (?, '2024-03-01', 7)",
        la);
    String acct = uidOf("account", la);
    exec("delete from loan_rate where account_id = ?", la);
    assertEquals(List.of("[\"" + acct + "\",\"2024-03-01\"]"), tombstones("loan_rate"));
  }

  // ---- security ----

  @Test
  void securityKindMustBeKnownAndCurrencyMustExist() throws Exception {
    currency("AUD");
    String ins =
        "insert into security(uid, name, kind, currency_code) values (?, 'CANARY_SEC_KIND', ?, ?)";
    assertRejected(ins, uid(), "CANARY_KIND", "AUD");
    assertRejected(ins, uid(), "share", "ZZZ");
    for (String kind :
        List.of(
            "share",
            "etf",
            "managed_fund",
            "term_deposit",
            "bond",
            "option",
            "index",
            "cash",
            "super",
            "crypto",
            "other")) {
      exec(ins, uid(), kind, "AUD");
    }
    assertEquals(11, count("select count(*) from security"));
  }

  @Test
  void securityNamesNeedNotBeUniqueButMatchWithoutRegardToCase() throws Exception {
    security("CANARY_SEC_DUP");
    security("CANARY_SEC_DUP");
    assertEquals(2, count("select count(*) from security where name = 'canary_sec_dup'"));
  }

  @Test
  void securityFlagsDefaultToZeroAndMustBeZeroOrOne() throws Exception {
    long s = security("CANARY_SEC_FLAGS");
    exec(
        "insert into security(uid, name, kind, currency_code) values (?, 'CANARY_SEC_DEFAULTS', 'etf', 'AUD')",
        uid());
    assertEquals(
        0,
        count(
            "select count(*) from security where name = 'CANARY_SEC_DEFAULTS'"
                + " and (is_hidden != 0 or is_closed != 0 or is_tax_exempt != 0)"));
    for (String col : List.of("is_hidden", "is_closed", "is_tax_exempt")) {
      assertRejected("update security set " + col + " = 2 where id = ?", s);
      exec("update security set " + col + " = 1 where id = ?", s);
    }
  }

  @Test
  void securityMaturityDateMustBeARealDateAndMnyIdUnique() throws Exception {
    long s = security("CANARY_SEC_MAT");
    long t = security("CANARY_SEC_MAT_2");
    assertRejected("update security set maturity_on = '2024-02-30' where id = ?", s);
    exec("update security set maturity_on = '2024-02-29' where id = ?", s);
    exec("update security set maturity_on = null where id = ?", s);
    exec("update security set mny_id = 4242 where id = ?", s);
    assertRejected("update security set mny_id = 4242 where id = ?", t);
    exec("update security set mny_id = 4243 where id = ?", t);
  }

  @Test
  void deletingASecurityCascadesItsPricesAndSplitsWithoutPriceTombstones() throws Exception {
    long s = security("CANARY_SEC_CASCADE");
    exec(
        "insert into security_price(security_id, as_of, price_e10, source) values (?, '2024-01-01', 100, 'manual')",
        s);
    exec(
        "insert into security_split(uid, security_id, effective_on, new_units, old_units) values (?, ?, '2024-01-01', 2, 1)",
        uid(),
        s);
    exec("delete from security where id = ?", s);
    assertEquals(0, count("select count(*) from security_price"));
    assertEquals(0, count("select count(*) from security_split"));
    assertEquals(List.of(), tombstones("security_price"));
  }

  @Test
  void deletingASecurityRecordsItsUid() throws Exception {
    long s = security("CANARY_SEC_TOMB");
    String key = uidOf("security", s);
    exec("delete from security where id = ?", s);
    assertEquals(List.of(key), tombstones("security"));
  }

  // ---- security_price ----

  @Test
  void securityPriceRulesOnPriceSourceDateAndKey() throws Exception {
    long s = security("CANARY_SEC_PRICE");
    String ins =
        "insert into security_price(security_id, as_of, price_e10, source) values (?, ?, ?, ?)";
    assertRejected(ins, s, "2024-01-01", -1, "manual");
    assertRejected(ins, s, "2024-01-01", 1, "CANARY_SOURCE");
    assertRejected(ins, s, "2024-13-01", 1, "manual");
    assertRejected(ins, 999999, "2024-01-01", 1, "manual");
    exec(ins, s, "2024-01-01", 0, "manual");
    assertRejected(ins, s, "2024-01-01", 5, "import");
    for (String source : List.of("import", "transaction", "download")) {
      exec(
          ins,
          s,
          "2024-02-0" + (1 + List.of("import", "transaction", "download").indexOf(source)),
          12_3450000000L,
          source);
    }
    assertEquals(4, count("select count(*) from security_price where security_id = ?", s));
  }

  @Test
  void deletingASecurityPriceRecordsAJsonArrayKeyOfSecurityAndDate() throws Exception {
    long s = security("CANARY_SEC_PRICE_TOMB");
    exec(
        "insert into security_price(security_id, as_of, price_e10, source) values (?, '2024-06-30', 1, 'manual')",
        s);
    String key = uidOf("security", s);
    exec("delete from security_price where security_id = ?", s);
    assertEquals(List.of("[\"" + key + "\",\"2024-06-30\"]"), tombstones("security_price"));
  }

  // ---- security_split ----

  @Test
  void securitySplitUnitsMustBePositiveAndDateReal() throws Exception {
    long s = security("CANARY_SEC_SPLIT");
    String ins =
        "insert into security_split(uid, security_id, effective_on, new_units, old_units)"
            + " values (?, ?, ?, ?, ?)";
    assertRejected(ins, uid(), s, "2024-01-01", 0, 1);
    assertRejected(ins, uid(), s, "2024-01-01", 2, 0);
    assertRejected(ins, uid(), s, "2024-01-01", -2, 1);
    assertRejected(ins, uid(), s, "2023-02-29", 2, 1);
    assertRejected(ins, uid(), null, "2024-01-01", 2, 1);
    exec(ins, uid(), s, "2024-02-29", 3, 2);
  }

  @Test
  void deletingASecuritySplitRecordsItsUid() throws Exception {
    long s = security("CANARY_SEC_SPLIT_TOMB");
    long sp =
        insert(
            "insert into security_split(uid, security_id, effective_on, new_units, old_units) values (?, ?, '2024-01-01', 2, 1)",
            uid(),
            s);
    String key = uidOf("security_split", sp);
    exec("delete from security_split where id = ?", sp);
    assertEquals(List.of(key), tombstones("security_split"));
  }

  // ---- row times ----

  @Test
  void securityRowTimesBehaveLikeV1() throws Exception {
    long before = System.currentTimeMillis();
    long s = security("CANARY_SEC_TIMES");
    long after = System.currentTimeMillis();
    long created = scalarLong("select created_at_ms from security where id = ?", s);
    long updated = scalarLong("select updated_at_ms from security where id = ?", s);
    assertEquals(created, updated);
    assertTrue(created >= before && created <= after);
    exec("update security set notes = 'CANARY_NOTE' where id = ?", s);
    assertTrue(scalarLong("select updated_at_ms from security where id = ?", s) > updated);
    assertEquals(created, scalarLong("select created_at_ms from security where id = ?", s));
    exec("update security set updated_at_ms = 12345 where id = ?", s);
    assertEquals(12345, scalarLong("select updated_at_ms from security where id = ?", s));
  }

  @Test
  void rowTimesOnTablesWithUpdatedAtOnly() throws Exception {
    long before = System.currentTimeMillis();
    long la = loan(loanAccount("CANARY_LOAN_TIMES"));
    long s = security("CANARY_SEC_TIMES_2");
    exec(
        "insert into security_price(security_id, as_of, price_e10, source) values (?, '2024-01-01', 1, 'manual')",
        s);
    long after = System.currentTimeMillis();
    long loanTime = scalarLong("select updated_at_ms from loan where account_id = ?", la);
    long priceTime =
        scalarLong("select updated_at_ms from security_price where security_id = ?", s);
    assertTrue(loanTime >= before && loanTime <= after);
    assertTrue(priceTime >= before && priceTime <= after);
    exec("update loan set payment_cents = 5 where account_id = ?", la);
    exec("update security_price set price_e10 = 2 where security_id = ?", s);
    assertTrue(scalarLong("select updated_at_ms from loan where account_id = ?", la) > loanTime);
    assertTrue(
        scalarLong("select updated_at_ms from security_price where security_id = ?", s)
            > priceTime);
  }
}
