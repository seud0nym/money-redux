package io.github.seud0nym.moneyredux.server.book;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.SQLException;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/**
 * Flyway V1, part 1: conventions, book, users, currencies, accounts, payees, categories,
 * classifications, row-time and delete-recording triggers.
 */
class SchemaV1Test extends SchemaV1Support {

  static final Set<String> V1_TABLES =
      Set.of(
          "book",
          "app_user",
          "user_setting",
          "currency",
          "exchange_rate",
          "import_run",
          "deleted_row",
          "account_group",
          "institution",
          "account",
          "payee",
          "payee_alias",
          "category",
          "classification",
          "classification_value",
          "txn_classification",
          "split_classification",
          "txn",
          "txn_split",
          "statement");

  // ---- conventions ----

  @Test
  void migrationCreatesEveryV1TableAndEveryTableIsStrict() throws Exception {
    List<List<Object>> tables =
        rows(
            "select name, strict from pragma_table_list where schema = 'main' and type = 'table'"
                + " and name not like 'sqlite\\_%' escape '\\' and name != 'flyway_schema_history'");
    Set<String> names = new TreeSet<>();
    for (List<Object> t : tables) {
      names.add((String) t.get(0));
      assertEquals(1, ((Number) t.get(1)).intValue(), "not STRICT: " + t.get(0));
    }
    // Later migrations add tables; SchemaV2Test checks the exact set.
    assertTrue(names.containsAll(V1_TABLES), "missing V1 tables");
  }

  @Test
  void viewsExist() throws Exception {
    Set<String> views = new TreeSet<>();
    for (List<Object> r : rows("select name from sqlite_schema where type = 'view'")) {
      views.add((String) r.get(0));
    }
    for (String v :
        List.of(
            "v_account_balance",
            "v_register",
            "v_split_effective",
            "v_split_classification",
            "v_chk_split_totals",
            "v_chk_transfers",
            "v_chk_statement_links",
            "v_chk_categories")) {
      assertTrue(views.contains(v), "missing view " + v);
    }
  }

  @Test
  void uidMustBeALowercaseUuidV7AndUnique() throws Exception {
    String good = uid();
    exec("insert into account_group(uid, name, sort_order) values (?, 'CANARY_GROUP_1', 0)", good);
    assertRejected(
        "insert into account_group(uid, name, sort_order) values (?, 'CANARY_GROUP_2', 0)", good);
    // uppercase
    assertRejected(
        "insert into account_group(uid, name, sort_order) values (?, 'CANARY_GROUP_3', 0)",
        uid().toUpperCase());
    // version 4, not 7
    assertRejected(
        "insert into account_group(uid, name, sort_order) values"
            + " ('019a0001-0000-4000-8000-000000000001', 'CANARY_GROUP_4', 0)");
    // bad variant nibble
    assertRejected(
        "insert into account_group(uid, name, sort_order) values"
            + " ('019a0001-0000-7000-c000-000000000001', 'CANARY_GROUP_5', 0)");
    // wrong length and not a uuid
    assertRejected(
        "insert into account_group(uid, name, sort_order) values ('CANARY_NOT_A_UID', 'G6', 0)");
    assertRejected(
        "insert into account_group(uid, name, sort_order) values"
            + " ('019a0001-0000-7000-8000-0000000000012', 'G7', 0)");
  }

  @Test
  void datesMustBeRealIsoDates() throws Exception {
    long acct = account("CANARY_ACCT_DATES", "bank");
    assertRejected("update account set opened_on = '2024-2-30' where id = ?", acct);
    assertRejected("update account set opened_on = '2024-02-30' where id = ?", acct);
    assertRejected("update account set opened_on = '2024/01/01' where id = ?", acct);
    assertRejected("update account set opened_on = '2023-02-29' where id = ?", acct);
    exec("update account set opened_on = '2024-02-29' where id = ?", acct);
    exec("update account set opened_on = '2023-12-31' where id = ?", acct);
  }

  @Test
  void strictIntegerColumnsRejectTextAndFractions() throws Exception {
    long acct = account("CANARY_ACCT_STRICT", "bank");
    assertRejected("update account set sort_order = 'abc' where id = ?", acct);
    assertRejected("update account set sort_order = 1.5 where id = ?", acct);
    assertRejected("update account set is_favourite = 2 where id = ?", acct);
    assertRejected("update account set is_favourite = -1 where id = ?", acct);
  }

  // ---- row times ----

  @Test
  void insertSetsBothTimesToNowUnlessBothAreSupplied() throws Exception {
    long before = System.currentTimeMillis();
    long id = group("CANARY_GROUP_TIMES");
    long oneSupplied =
        insert(
            "insert into account_group(uid, name, sort_order, created_at_ms)"
                + " values (?, 'CANARY_GROUP_TIMES_1', 0, 7)",
            uid());
    long after = System.currentTimeMillis();
    for (long g : new long[] {id, oneSupplied}) {
      long created = scalarLong("select created_at_ms from account_group where id = ?", g);
      long updated = scalarLong("select updated_at_ms from account_group where id = ?", g);
      assertEquals(created, updated);
      assertTrue(created >= before && created <= after, "time " + created);
    }
    // A synced or restored row keeps the times it brings.
    long bothSupplied =
        insert(
            "insert into account_group(uid, name, sort_order, created_at_ms, updated_at_ms)"
                + " values (?, 'CANARY_GROUP_TIMES_2', 0, 1, 2)",
            uid());
    assertEquals(
        1, scalarLong("select created_at_ms from account_group where id = ?", bothSupplied));
    assertEquals(
        2, scalarLong("select updated_at_ms from account_group where id = ?", bothSupplied));
  }

  @Test
  void updateAdvancesUpdatedAtAndKeepsCreatedAt() throws Exception {
    long id = group("CANARY_GROUP_UPD");
    long created = scalarLong("select created_at_ms from account_group where id = ?", id);
    long oldUpdated = scalarLong("select updated_at_ms from account_group where id = ?", id);
    exec("update account_group set sort_order = 9 where id = ?", id);
    long updated = scalarLong("select updated_at_ms from account_group where id = ?", id);
    assertTrue(updated > oldUpdated, "strictly later even within the same millisecond");
    assertEquals(created, scalarLong("select created_at_ms from account_group where id = ?", id));
  }

  @Test
  void updateThatSetsUpdatedAtExplicitlyKeepsTheGivenValue() throws Exception {
    long id = group("CANARY_GROUP_SYNC");
    exec("update account_group set updated_at_ms = 12345 where id = ?", id);
    assertEquals(12345, scalarLong("select updated_at_ms from account_group where id = ?", id));
  }

  @Test
  void rowTimesOnTablesWithUpdatedAtOnly() throws Exception {
    long before = System.currentTimeMillis();
    currency("XTA");
    long u =
        insert(
            "insert into app_user(uid, subject, display_name) values (?, 'CANARY_SUBJ_T', 'CANARY_USER')",
            uid());
    exec(
        "insert into user_setting(user_id, locale, fy_start_month, fy_start_day, first_day_of_week)"
            + " values (?, 'en-AU', 7, 1, 1)",
        u);
    long after = System.currentTimeMillis();
    long cur = scalarLong("select updated_at_ms from currency where code = 'XTA'");
    long set = scalarLong("select updated_at_ms from user_setting where user_id = ?", u);
    assertTrue(cur >= before && cur <= after);
    assertTrue(set >= before && set <= after);
    exec("update user_setting set first_day_of_week = 7 where user_id = ?", u);
    assertTrue(scalarLong("select updated_at_ms from user_setting where user_id = ?", u) > set);
  }

  // ---- tombstones ----

  private void assertTombstoneFor(String table, String key, long before) throws SQLException {
    long after = System.currentTimeMillis();
    assertEquals(
        1,
        count("select count(*) from deleted_row where table_name = ? and row_key = ?", table, key),
        "tombstone for " + table);
    long at =
        scalarLong(
            "select deleted_at_ms from deleted_row where table_name = ? and row_key = ?",
            table,
            key);
    assertTrue(at >= before && at <= after, "deleted_at_ms " + at);
  }

  private void deleteAndExpectTombstone(String table, long id) throws SQLException {
    String key = uidOf(table, id);
    long before = System.currentTimeMillis();
    assertEquals(1, exec("delete from " + table + " where id = ?", id));
    assertTombstoneFor(table, key, before);
  }

  @Test
  void deletingAUserDataRowRecordsItsUidAsATombstone() throws Exception {
    deleteAndExpectTombstone("account_group", group("CANARY_GROUP_DEL"));
    deleteAndExpectTombstone("institution", institution("CANARY_INST_DEL"));
    deleteAndExpectTombstone("account", account("CANARY_ACCT_DEL", "bank"));
    long payee = payee("CANARY_PAYEE_DEL");
    long alias =
        insert(
            "insert into payee_alias(uid, payee_id, match_type, pattern, priority)"
                + " values (?, ?, 'exact', 'CANARY_PATTERN_DEL', 0)",
            uid(),
            payee);
    deleteAndExpectTombstone("payee_alias", alias);
    deleteAndExpectTombstone("payee", payee);
    deleteAndExpectTombstone("category", category(null, 0, "expense", "CANARY_CAT_DEL"));
    long cls = classification("CANARY_CLASS_DEL");
    deleteAndExpectTombstone(
        "classification_value", classificationValue(cls, null, "CANARY_VAL_DEL"));
    deleteAndExpectTombstone("classification", cls);
    long acct = account("CANARY_ACCT_DEL2", "bank");
    deleteAndExpectTombstone("txn", standardTxn(acct, "2024-01-31", 0));
    deleteAndExpectTombstone(
        "statement",
        insert(
            "insert into statement(uid, account_id, statement_on, opening_balance_cents,"
                + " closing_balance_cents, status) values (?, ?, '2024-01-31', 0, 0, 'done')",
            uid(),
            acct));
    currency("XTB");
    currency("XTC");
    deleteAndExpectTombstone(
        "exchange_rate",
        insert(
            "insert into exchange_rate(uid, from_code, to_code, as_of, rate_e12, source)"
                + " values (?, 'XTB', 'XTC', '2024-01-01', 1000000000000, 'manual')",
            uid()));
    deleteAndExpectTombstone(
        "import_run",
        insert(
            "insert into import_run(uid, source, started_at_ms, status)"
                + " values (?, 'mny', 1, 'running')",
            uid()));
    deleteAndExpectTombstone(
        "app_user",
        insert(
            "insert into app_user(uid, subject, display_name)"
                + " values (?, 'CANARY_SUBJ_DEL', 'CANARY_USER_DEL')",
            uid()));
  }

  @Test
  void deletingACurrencyRecordsItsCodeAsTheTombstoneKey() throws Exception {
    currency("XTD");
    long before = System.currentTimeMillis();
    exec("delete from currency where code = 'XTD'");
    assertTombstoneFor("currency", "XTD", before);
  }

  @Test
  void deletingATxnClassificationRowDirectlyRecordsAJsonArrayKey() throws Exception {
    long acct = account("CANARY_ACCT_TC", "bank");
    long t = standardTxn(acct, "2024-05-01", 0);
    long cls = classification("CANARY_CLASS_TC");
    long val = classificationValue(cls, null, "CANARY_VAL_TC");
    exec(
        "insert into txn_classification(txn_id, classification_id, value_id) values (?, ?, ?)",
        t,
        cls,
        val);
    String key = "[\"" + uidOf("txn", t) + "\",\"" + uidOf("classification", cls) + "\"]";
    long before = System.currentTimeMillis();
    exec("delete from txn_classification where txn_id = ?", t);
    assertTombstoneFor("txn_classification", key, before);
  }

  @Test
  void deletingASplitClassificationRowDirectlyRecordsAJsonArrayKey() throws Exception {
    long acct = account("CANARY_ACCT_SC", "bank");
    long[] a = oneLineTxn(acct, "2024-05-01", 100);
    long cls = classification("CANARY_CLASS_SC");
    long val = classificationValue(cls, null, "CANARY_VAL_SC");
    exec(
        "insert into split_classification(split_id, classification_id, value_id) values (?, ?, ?)",
        a[1],
        cls,
        val);
    String key = "[\"" + uidOf("txn_split", a[1]) + "\",\"" + uidOf("classification", cls) + "\"]";
    long before = System.currentTimeMillis();
    exec("delete from split_classification where split_id = ?", a[1]);
    assertTombstoneFor("split_classification", key, before);
  }

  @Test
  void deletingAUserSettingRowRecordsTheUserUidAsAJsonArray() throws Exception {
    long u =
        insert(
            "insert into app_user(uid, subject, display_name) values (?, 'CANARY_SUBJ_US', 'CANARY_USER_US')",
            uid());
    exec(
        "insert into user_setting(user_id, locale, fy_start_month, fy_start_day, first_day_of_week)"
            + " values (?, 'en-AU', 7, 1, 1)",
        u);
    String key = "[\"" + uidOf("app_user", u) + "\"]";
    long before = System.currentTimeMillis();
    exec("delete from user_setting where user_id = ?", u);
    assertTombstoneFor("user_setting", key, before);
  }

  @Test
  void deletingAnAppUserCascadesToItsSettings() throws Exception {
    long u =
        insert(
            "insert into app_user(uid, subject, display_name) values (?, 'CANARY_SUBJ_CS', 'CANARY_USER_CS')",
            uid());
    exec(
        "insert into user_setting(user_id, locale, fy_start_month, fy_start_day, first_day_of_week)"
            + " values (?, 'en-AU', 7, 1, 1)",
        u);
    exec("delete from app_user where id = ?", u);
    assertEquals(0, count("select count(*) from user_setting where user_id = ?", u));
  }

  @Test
  void deletedRowPrimaryKeyIsTableNameAndRowKey() throws Exception {
    exec(
        "insert into deleted_row(table_name, row_key, deleted_at_ms) values ('payee', 'CANARY_KEY', 1)");
    assertRejected(
        "insert into deleted_row(table_name, row_key, deleted_at_ms) values ('payee', 'CANARY_KEY', 2)");
    assertEquals(1, count("select count(*) from deleted_row where row_key = 'CANARY_KEY'"));
  }

  // ---- book ----

  @Test
  void bookIsASingleRowWithValidMonthAndCurrency() throws Exception {
    currency("XTE");
    exec("delete from book");
    exec(
        "insert into book(id, uid, name, base_currency_code, budget_start_month)"
            + " values (1, ?, 'CANARY_BOOK', 'XTE', 1)",
        uid());
    assertRejected(
        "insert into book(id, uid, name, base_currency_code, budget_start_month)"
            + " values (2, ?, 'CANARY_BOOK_2', 'XTE', 1)",
        uid());
    assertRejected("update book set budget_start_month = 0 where id = 1");
    assertRejected("update book set budget_start_month = 13 where id = 1");
    exec("update book set budget_start_month = 12 where id = 1");
    assertRejected("update book set base_currency_code = 'QQQ' where id = 1");
    assertRejected("delete from currency where code = 'XTE'");
  }

  // ---- currency ----

  @Test
  void currencyCodeIsThreeUppercaseLettersAndMinorUnitsZeroToFour() throws Exception {
    String ins =
        "insert into currency(code, minor_units, is_historic, is_enabled) values (?, ?, 0, 1)";
    assertRejected(ins, "au", 2);
    assertRejected(ins, "AUDD", 2);
    assertRejected(ins, "AU", 2);
    assertRejected(ins, "AU1", 2);
    assertRejected(ins, "XTF", 5);
    assertRejected(ins, "XTF", -1);
    exec(ins, "XTF", 0);
    exec(ins, "XTG", 4);
    assertRejected(
        "insert into currency(code, minor_units, is_historic, is_enabled) values ('XTH', 2, 2, 1)");
    assertRejected(
        "insert into currency(code, minor_units, is_historic, is_enabled) values ('XTH', 2, 0, 2)");
  }

  @Test
  void aCurrencyUsedByAnAccountCannotBeDeleted() throws Exception {
    accountIn("CANARY_ACCT_CUR", "bank", "XTI");
    assertRejected("delete from currency where code = 'XTI'");
  }

  @Test
  void exchangeRateRules() throws Exception {
    currency("XTJ");
    currency("XTK");
    String ins =
        "insert into exchange_rate(uid, from_code, to_code, as_of, rate_e12, source)"
            + " values (?, ?, ?, ?, ?, ?)";
    exec(ins, uid(), "XTJ", "XTK", "2024-01-01", 1_500_000_000_000L, "manual");
    assertRejected(ins, uid(), "XTJ", "XTJ", "2024-01-01", 1_000_000_000_000L, "manual");
    assertRejected(ins, uid(), "XTJ", "XTK", "2024-01-02", 0L, "manual");
    assertRejected(ins, uid(), "XTJ", "XTK", "2024-01-02", -5L, "manual");
    assertRejected(ins, uid(), "XTJ", "XTK", "2024-01-01", 2_000_000_000_000L, "import");
    assertRejected(ins, uid(), "XTJ", "XTK", "2024-01-02", 1L, "guess");
    assertRejected(ins, uid(), "XTJ", "XTK", "2024-02-30", 1L, "manual");
    assertRejected(ins, uid(), "XTJ", "QQQ", "2024-01-02", 1L, "manual");
    exec(ins, uid(), "XTK", "XTJ", "2024-01-01", 666_000_000_000L, "download");
    exec(ins, uid(), "XTJ", "XTK", "2024-01-02", 1L, "import");
  }

  @Test
  void importRunRules() throws Exception {
    String ins =
        "insert into import_run(uid, source, started_at_ms, finished_at_ms, status, counts_json)"
            + " values (?, ?, ?, ?, ?, ?)";
    for (String s : List.of("mny", "qif", "ofx", "csv", "download")) {
      exec(ins, uid(), s, 100L, null, "running", null);
    }
    assertRejected(ins, uid(), "xls", 100L, null, "running", null);
    assertRejected(ins, uid(), "mny", 100L, null, "paused", null);
    assertRejected(ins, uid(), "mny", 100L, 99L, "done", null);
    exec(ins, uid(), "mny", 100L, 100L, "done", "{\"accounts\":3}");
    assertRejected(ins, uid(), "mny", 100L, 200L, "done", "{not json");
    exec(ins, uid(), "mny", 100L, 200L, "failed", null);
    assertRejected(ins, uid(), "mny", 100L, null, "done", null); // finished needs a finish time
    assertRejected(ins, uid(), "mny", 100L, null, "failed", null);
  }

  // ---- user_setting ----

  @Test
  void userSettingRules() throws Exception {
    long u =
        insert(
            "insert into app_user(uid, subject, display_name) values (?, 'CANARY_SUBJ_RULES', 'CANARY_USER_R')",
            uid());
    String ins =
        "insert into user_setting(user_id, locale, fy_start_month, fy_start_day, first_day_of_week)"
            + " values (?, 'en-AU', ?, ?, ?)";
    assertRejected(ins, u, 0, 1, 1);
    assertRejected(ins, u, 13, 1, 1);
    assertRejected(ins, u, 2, 30, 1);
    assertRejected(ins, u, 4, 31, 1);
    assertRejected(ins, u, 7, 0, 1);
    assertRejected(ins, u, 7, 1, 0);
    assertRejected(ins, u, 7, 1, 8);
    exec(ins, u, 12, 31, 7);
    exec("delete from user_setting where user_id = ?", u);
    exec(ins, u, 7, 1, 1);
    assertRejected(ins, u, 7, 1, 1); // one row per user
    exec("update user_setting set fy_start_month = 2, fy_start_day = 28 where user_id = ?", u);
    assertRejected("update user_setting set fy_start_day = 29 where user_id = ?", u);
  }

  @Test
  void appUserSubjectIsUnique() throws Exception {
    String ins = "insert into app_user(uid, subject, display_name) values (?, ?, 'CANARY_USER_U')";
    exec(ins, uid(), "CANARY_SUBJ_UNIQ");
    assertRejected(ins, uid(), "CANARY_SUBJ_UNIQ");
  }

  // ---- account ----

  @Test
  void accountNameIsUniqueIgnoringCase() throws Exception {
    account("Cheque CANARY", "bank");
    assertRejected(
        "insert into account(uid, name, kind, currency_code, opened_on, is_value_only,"
            + " is_favourite, include_in_forecast, sort_order)"
            + " values (?, 'CHEQUE CANARY', 'bank', 'AUD', '2020-01-01', 0, 0, 1, 0)",
        uid());
  }

  @Test
  void accountKindIsAnEnum() throws Exception {
    for (String k :
        List.of("bank", "credit_card", "cash", "asset", "liability", "loan", "investment")) {
      account("CANARY_KIND_" + k, k);
    }
    long a = account("CANARY_KIND_BOGUS", "bank");
    assertRejected("update account set kind = 'wallet' where id = ?", a);
  }

  @Test
  void closedOnMustNotBeBeforeOpenedOn() throws Exception {
    long a = account("CANARY_ACCT_CLOSE", "bank");
    assertRejected("update account set closed_on = '2019-12-31' where id = ?", a);
    exec("update account set closed_on = '2020-01-01' where id = ?", a);
    exec("update account set closed_on = '2024-06-30' where id = ?", a);
    exec("update account set closed_on = null where id = ?", a);
  }

  @Test
  void relatedAccountCannotBeSelfAndIsClearedWhenTheOtherIsDeleted() throws Exception {
    long inv = account("CANARY_ACCT_INV", "investment");
    long cash = account("CANARY_ACCT_CASH", "bank");
    assertRejected("update account set related_account_id = id where id = ?", inv);
    exec("update account set related_account_id = ? where id = ?", cash, inv);
    exec("delete from account where id = ?", cash);
    assertNull(scalar("select related_account_id from account where id = ?", inv));
  }

  @Test
  void creditCardFieldsOnlyOnCreditCards() throws Exception {
    long bank = account("CANARY_ACCT_BANK", "bank");
    assertRejected("update account set credit_limit_cents = 100 where id = ?", bank);
    assertRejected("update account set minimum_payment_cents = 100 where id = ?", bank);
    assertRejected("update account set payment_due_day = 5 where id = ?", bank);

    long card = account("CANARY_ACCT_CARD", "credit_card");
    exec(
        "update account set credit_limit_cents = 500000, minimum_payment_cents = 2500,"
            + " payment_due_day = 31 where id = ?",
        card);
    exec("update account set credit_limit_cents = 0, minimum_payment_cents = 0 where id = ?", card);
    exec("update account set payment_due_day = -1 where id = ?", card);
    assertRejected("update account set credit_limit_cents = -1 where id = ?", card);
    assertRejected("update account set minimum_payment_cents = -1 where id = ?", card);
    assertRejected("update account set payment_due_day = 0 where id = ?", card);
    assertRejected("update account set payment_due_day = 32 where id = ?", card);
    assertRejected("update account set payment_due_day = -2 where id = ?", card);
  }

  @Test
  void annualRateIsNullForLoansAndInvestments() throws Exception {
    long bank = account("CANARY_ACCT_RATE_BANK", "bank");
    exec("update account set annual_rate_e6 = 6500000 where id = ?", bank);
    long loan = account("CANARY_ACCT_RATE_LOAN", "loan");
    assertRejected("update account set annual_rate_e6 = 1 where id = ?", loan);
    long inv = account("CANARY_ACCT_RATE_INV", "investment");
    assertRejected("update account set annual_rate_e6 = 1 where id = ?", inv);
  }

  @Test
  void valueOnlyOnlyForAssetAndInvestmentAccounts() throws Exception {
    long bank = account("CANARY_ACCT_VO_BANK", "bank");
    assertRejected("update account set is_value_only = 1 where id = ?", bank);
    exec("update account set is_value_only = 1 where id = ?", account("CANARY_ACCT_VO_A", "asset"));
    exec(
        "update account set is_value_only = 1 where id = ?",
        account("CANARY_ACCT_VO_I", "investment"));
  }

  @Test
  void accountNumberLast4AndSecret() throws Exception {
    long a = account("CANARY_ACCT_NUM", "bank");
    assertRejected("update account set account_number_last4 = 'ABCDE' where id = ?", a);
    exec("update account set account_number_last4 = '0000' where id = ?", a);
    exec("update account set account_number_secret = ? where id = ?", new byte[] {1, 2, 3}, a);
    assertRejected("update account set account_number_secret = 'CANARY_TEXT' where id = ?", a);
  }

  @Test
  void deletingAGroupOrInstitutionClearsTheAccountReference() throws Exception {
    long a = account("CANARY_ACCT_REF", "bank");
    long g = group("CANARY_GROUP_REF");
    long i = institution("CANARY_INST_REF");
    exec("update account set account_group_id = ?, institution_id = ? where id = ?", g, i, a);
    exec("delete from account_group where id = ?", g);
    exec("delete from institution where id = ?", i);
    assertNull(scalar("select account_group_id from account where id = ?", a));
    assertNull(scalar("select institution_id from account where id = ?", a));
  }

  @Test
  void groupAndInstitutionNamesAreUniqueIgnoringCase() throws Exception {
    group("CANARY_Group_Dup");
    assertRejected(
        "insert into account_group(uid, name, sort_order) values (?, 'canary_group_dup', 0)",
        uid());
    institution("CANARY_Inst_Dup");
    assertRejected("insert into institution(uid, name) values (?, 'canary_inst_dup')", uid());
  }

  // ---- payee ----

  @Test
  void payeeNamesNeedNotBeUnique() throws Exception {
    payee("CANARY_PAYEE_1");
    payee("CANARY_PAYEE_1");
    payee("canary_payee_1");
    assertEquals(3, count("select count(*) from payee where name = 'CANARY_PAYEE_1'"));
  }

  @Test
  void payeeAliasRules() throws Exception {
    long p = payee("CANARY_PAYEE_AL");
    String ins =
        "insert into payee_alias(uid, payee_id, match_type, pattern, priority)"
            + " values (?, ?, ?, ?, 0)";
    for (String m : List.of("exact", "starts_with", "contains", "ends_with", "regex")) {
      exec(ins, uid(), p, m, "CANARY_PAT_" + m);
    }
    assertRejected(ins, uid(), p, "fuzzy", "CANARY_PAT_FUZZY");
    assertRejected(ins, uid(), p, "exact", "canary_pat_exact");
    long other = payee("CANARY_PAYEE_AL2");
    assertRejected(ins, uid(), other, "exact", "CANARY_PAT_exact");
    exec(ins, uid(), other, "contains", "CANARY_PAT_exact");
    exec("delete from payee where id = ?", p);
    assertEquals(0, count("select count(*) from payee_alias where payee_id = ?", p));
    assertEquals(1, count("select count(*) from payee_alias where payee_id = ?", other));
  }

  @Test
  void aPayeeUsedByATransactionCannotBeDeleted() throws Exception {
    long acct = account("CANARY_ACCT_PAYEE", "bank");
    long p = payee("CANARY_PAYEE_USED");
    long t = standardTxn(acct, "2024-04-01", 0);
    exec("update txn set payee_id = ? where id = ?", p, t);
    assertRejected("delete from payee where id = ?", p);
    exec("update txn set payee_id = null where id = ?", t);
    exec("delete from payee where id = ?", p);
  }

  // ---- category ----

  @Test
  void categoryDepthAndKindFollowTheParent() throws Exception {
    long root = category(null, 0, "expense", "CANARY_ROOT");
    long child = category(root, 1, "expense", "CANARY_CHILD");
    long grand = category(child, 2, "expense", "CANARY_GRAND");
    String ins =
        "insert into category(uid, parent_id, depth, kind, name, is_tax_related, is_hidden)"
            + " values (?, ?, ?, ?, ?, 0, 0)";
    assertRejected(ins, uid(), grand, 3, "expense", "CANARY_FOURTH");
    assertRejected(ins, uid(), root, 2, "expense", "CANARY_WRONG_DEPTH");
    assertRejected(ins, uid(), root, 0, "expense", "CANARY_WRONG_DEPTH_0");
    assertRejected(ins, uid(), null, 1, "expense", "CANARY_ROOT_DEPTH_1");
    assertRejected(ins, uid(), root, 1, "income", "CANARY_WRONG_KIND");
    assertRejected(ins, uid(), root, 1, "transfer", "CANARY_BAD_KIND");
    assertEquals(0, count("select count(*) from category where name like 'CANARY_WRONG%'"));
  }

  @Test
  void changingARootCategoryKindCascadesToDescendants() throws Exception {
    long root = category(null, 0, "income", "CANARY_ROOT_K");
    long child = category(root, 1, "income", "CANARY_CHILD_K");
    long grand = category(child, 2, "income", "CANARY_GRAND_K");
    exec("update category set kind = 'expense' where id = ?", root);
    assertEquals("expense", scalarText("select kind from category where id = ?", child));
    assertEquals("expense", scalarText("select kind from category where id = ?", grand));
    assertEquals(0, count("select count(*) from v_chk_categories"));
  }

  @Test
  void aMoveThatWouldPutADescendantBelowDepth2IsRefusedEvenUnderOrIgnore() throws Exception {
    long other = category(null, 0, "expense", "CANARY_OTHER_ROOT");
    long root = category(null, 0, "expense", "CANARY_MOVE_ROOT");
    long child = category(root, 1, "expense", "CANARY_MOVE_CHILD");
    long grand = category(child, 2, "expense", "CANARY_MOVE_GRAND");
    String move = "update or ignore category set parent_id = ?, depth = 1 where id = ?";
    assertRejected(move, other, root);
    assertEquals(0L, scalarLong("select depth from category where id = ?", root));
    assertEquals(2L, scalarLong("select depth from category where id = ?", grand));
    assertEquals(0, count("select count(*) from v_chk_categories"));
    // A move that fits is allowed, and the subtree follows.
    exec("delete from category where id = ?", grand);
    exec(move, other, root);
    assertEquals(2L, scalarLong("select depth from category where id = ?", child));
    assertEquals(0, count("select count(*) from v_chk_categories"));
  }

  @Test
  void aCategoryCannotBeItsOwnParent() throws Exception {
    long root = category(null, 0, "expense", "CANARY_SELF_ROOT");
    assertRejected("update category set parent_id = id, depth = 1 where id = ?", root);
    assertEquals(0L, scalarLong("select depth from category where id = ?", root));
  }

  @Test
  void aClassificationValueCannotMoveUnderItsOwnDescendant() throws Exception {
    long c = classification("CANARY_CLASS_CYCLE");
    long a = classificationValue(c, null, "CANARY_VAL_A");
    long b = classificationValue(c, a, "CANARY_VAL_B");
    long d = classificationValue(c, b, "CANARY_VAL_D");
    long e = classificationValue(c, null, "CANARY_VAL_E");
    assertRejected("update classification_value set parent_id = ? where id = ?", d, a);
    assertRejected("update classification_value set parent_id = ? where id = ?", b, a);
    exec("update classification_value set parent_id = ? where id = ?", e, b);
    assertEquals(e, scalarLong("select parent_id from classification_value where id = ?", b));
    // One statement inserting two rows that name each other as parent.
    assertRejected(
        "insert into classification_value(id, uid, classification_id, parent_id, name, is_hidden)"
            + " values (9001, ?, ?, 9002, 'CANARY_VAL_X', 0), (9002, ?, ?, 9001, 'CANARY_VAL_Y', 0)",
        uid(),
        c,
        uid(),
        c);
    assertEquals(0, count("select count(*) from classification_value where id in (9001, 9002)"));
  }

  @Test
  void expenseTypeIsOnlyForExpenseCategories() throws Exception {
    long inc = category(null, 0, "income", "CANARY_INC_ET");
    long exp = category(null, 0, "expense", "CANARY_EXP_ET");
    assertRejected("update category set expense_type = 'necessary' where id = ?", inc);
    exec("update category set expense_type = 'necessary' where id = ?", exp);
    exec("update category set expense_type = 'discretionary' where id = ?", exp);
    assertRejected("update category set expense_type = 'sometimes' where id = ?", exp);
  }

  @Test
  void categoryNamesAreUniqueAmongSiblingsAndTopLevelPerKind() throws Exception {
    long a = category(null, 0, "expense", "CANARY_Bonus");
    category(null, 0, "income", "CANARY_Bonus");
    String ins =
        "insert into category(uid, parent_id, depth, kind, name, is_tax_related, is_hidden)"
            + " values (?, ?, ?, ?, ?, 0, 0)";
    assertRejected(ins, uid(), null, 0, "expense", "CANARY_Bonus");
    assertRejected(ins, uid(), null, 0, "expense", "canary_bonus");
    long b = category(null, 0, "expense", "CANARY_Other");
    category(a, 1, "expense", "CANARY_Sub");
    category(b, 1, "expense", "CANARY_Sub"); // same name under another parent
    assertRejected(ins, uid(), a, 1, "expense", "canary_SUB");
  }

  @Test
  void categoryRoleIsUnique() throws Exception {
    long a = category(null, 0, "income", "CANARY_ROLE_A");
    long b = category(null, 0, "income", "CANARY_ROLE_B");
    exec("update category set role = 'canary_role' where id = ?", a);
    assertRejected("update category set role = 'canary_role' where id = ?", b);
    exec("update category set role = null where id = ?", b); // many nulls are fine
  }

  @Test
  void categoryWithChildrenOrSplitsCannotBeDeletedAndPayeeDefaultIsCleared() throws Exception {
    long root = category(null, 0, "expense", "CANARY_ROOT_D");
    long child = category(root, 1, "expense", "CANARY_CHILD_D");
    assertRejected("delete from category where id = ?", root);

    long acct = account("CANARY_ACCT_CATDEL", "bank");
    long t = standardTxn(acct, "2024-04-02", -100);
    split(t, 0, -100, child);
    assertRejected("delete from category where id = ?", child);

    long other = category(null, 0, "expense", "CANARY_ROOT_D2");
    long p = payee("CANARY_PAYEE_DEFCAT");
    exec("update payee set default_category_id = ? where id = ?", other, p);
    exec("delete from category where id = ?", other);
    assertNull(scalar("select default_category_id from payee where id = ?", p));
  }

  @Test
  void categoryCheckViewIsEmptyOnConsistentData() throws Exception {
    long root = category(null, 0, "expense", "CANARY_ROOT_V");
    long child = category(root, 1, "expense", "CANARY_CHILD_V");
    category(child, 2, "expense", "CANARY_GRAND_V");
    assertEquals(0, count("select count(*) from v_chk_categories"));
  }

  // ---- classifications ----

  @Test
  void classificationValueRules() throws Exception {
    long c1 = classification("CANARY_CLASS_1");
    long c2 = classification("CANARY_CLASS_2");
    assertRejected(
        "insert into classification(uid, name, sort_order) values (?, 'canary_class_1', 0)", uid());
    long top = classificationValue(c1, null, "CANARY_TOP");
    assertRejected(
        "insert into classification_value(uid, classification_id, parent_id, name, is_hidden)"
            + " values (?, ?, null, 'canary_top', 0)",
        uid(),
        c1);
    classificationValue(c2, null, "CANARY_TOP"); // other classification: fine
    classificationValue(c1, top, "CANARY_SUB");
    assertRejected(
        "insert into classification_value(uid, classification_id, parent_id, name, is_hidden)"
            + " values (?, ?, ?, 'canary_sub', 0)",
        uid(),
        c1,
        top);
    // parent from another classification: composite FK rejects
    assertRejected(
        "insert into classification_value(uid, classification_id, parent_id, name, is_hidden)"
            + " values (?, ?, ?, 'CANARY_CROSS', 0)",
        uid(),
        c2,
        top);
    // history is RESTRICTed
    assertRejected("delete from classification_value where id = ?", top);
    assertRejected("delete from classification where id = ?", c1);
  }

  @Test
  void aValueCannotBeStoredUnderAnotherClassification() throws Exception {
    long acct = account("CANARY_ACCT_CV", "bank");
    long[] a = oneLineTxn(acct, "2024-05-02", 100);
    long c1 = classification("CANARY_CLASS_A");
    long c2 = classification("CANARY_CLASS_B");
    long v1 = classificationValue(c1, null, "CANARY_VAL_A");
    String t =
        "insert into txn_classification(txn_id, classification_id, value_id) values (?, ?, ?)";
    String s =
        "insert into split_classification(split_id, classification_id, value_id) values (?, ?, ?)";
    assertRejected(t, a[0], c2, v1);
    assertRejected(s, a[1], c2, v1);
    exec(t, a[0], c1, v1);
    exec(s, a[1], c1, v1);
    // one value per classification on a txn and on a split
    long v1b = classificationValue(c1, null, "CANARY_VAL_A2");
    assertRejected(t, a[0], c1, v1b);
    assertRejected(s, a[1], c1, v1b);
    // a used value cannot be deleted
    assertRejected("delete from classification_value where id = ?", v1);
  }
}
