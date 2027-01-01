package io.github.seud0nym.moneyredux.importer.mny;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.seud0nym.moneyredux.common.fs.OwnerOnly;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.importer.mny.fixtures.SyntheticMoney;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class StageTest {

  static final LocalDate D0 = SyntheticMoney.DATE.toLocalDate();

  @TempDir static Path tmp;
  static Path money;
  static Path goodOut;
  static TestRun.Result good;

  @BeforeAll
  static void extractOnce() throws Exception {
    Log.silenceLibraryLogging();
    money = SyntheticMoney.create(tmp);
    goodOut = Files.createDirectories(tmp.resolve("good"));
    good = extract(goodOut);
  }

  static TestRun.Result extract(Path out) throws Exception {
    Path logs = out.resolve("logs");
    return TestRun.run(
        Map.of(),
        Faults.NONE,
        logs,
        "extract",
        "--money",
        money.toString(),
        "--out",
        out.toString(),
        "--logs",
        logs.toString(),
        "--private",
        out.resolve("private").toString());
  }

  static TestRun.Result stage(Path out, Path raw) throws Exception {
    Path logs = out.resolve("logs-stage");
    return TestRun.run(
        Map.of(),
        Faults.NONE,
        logs,
        "stage",
        "--raw",
        raw.toString(),
        "--out",
        out.toString(),
        "--logs",
        logs.toString(),
        "--private",
        out.resolve("private").toString());
  }

  /**
   * A copy of the good raw archive, altered by SQL, in a fresh out directory that already has a
   * good staging.
   */
  static Path[] alteredRaw(String name, String... sql) throws Exception {
    Path out = Files.createDirectories(tmp.resolve(name));
    Files.copy(goodOut.resolve("staging.sqlite"), out.resolve("staging.sqlite"));
    Path raw = out.resolve("raw-altered.sqlite");
    Files.copy(goodOut.resolve("raw.sqlite"), raw, StandardCopyOption.REPLACE_EXISTING);
    try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + raw);
        Statement st = c.createStatement()) {
      for (String s : sql) {
        st.execute(s);
      }
    }
    return new Path[] {out, raw};
  }

  static List<List<Object>> rows(String sql) throws Exception {
    List<List<Object>> out = new ArrayList<>();
    try (Connection c =
            DriverManager.getConnection("jdbc:sqlite:" + goodOut.resolve("staging.sqlite"));
        Statement st = c.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      int n = rs.getMetaData().getColumnCount();
      while (rs.next()) {
        List<Object> r = new ArrayList<>();
        for (int i = 1; i <= n; i++) {
          Object o = rs.getObject(i);
          r.add(o instanceof Integer x ? Long.valueOf(x) : o);
        }
        out.add(r);
      }
    }
    return out;
  }

  static List<Object> row(Object... v) {
    List<Object> r = new ArrayList<>();
    for (Object o : v) {
      r.add(o instanceof Integer x ? Long.valueOf(x) : o);
    }
    return r;
  }

  @Test
  void extractPublishesRawAndStaging() throws Exception {
    assertEquals(Main.EXIT_PASS, good.exit(), good.console());
    assertTrue(good.console().contains("event=raw.published"));
    assertTrue(
        good.console().contains("event=stage.verified mismatches=0 checks_failed=0 result=PASS"),
        good.console());
    assertTrue(good.console().contains("event=stage.published rows="), good.console());
    assertTrue(good.console().contains("event=report.written"));
    assertTrue(good.console().contains("published=true"));
    Path staging = goodOut.resolve("staging.sqlite");
    assertFalse(Files.exists(goodOut.resolve("staging.sqlite.tmp")));
    assertTrue(OwnerOnly.isPrivateFile(staging), "staging.sqlite is owner-only, on Windows too");
    Path priv = goodOut.resolve("private");
    assertTrue(OwnerOnly.isPrivateDirectory(priv), "so is the private directory");
    assertTrue(OwnerOnly.isPrivateFile(priv.resolve("report.txt")), "and the report");
    if (Posix.supported(staging)) {
      assertEquals(
          "rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(staging)));
      Path report = goodOut.resolve("private").resolve("report.txt");
      assertEquals(
          "rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(report)));
      assertEquals(
          "rwx------",
          PosixFilePermissions.toString(Files.getPosixFilePermissions(goodOut.resolve("private"))));
    }
  }

  @Test
  void accountsAreMappedWithFallbacks() throws Exception {
    LocalDate fileStart = D0.plusDays(2);
    assertEquals(
        List.of(
            row(1, SyntheticMoney.ACCOUNT, "bank", D0.toString(), null, 9876543, null, 0),
            row(
                2,
                SyntheticMoney.ACCOUNT.toLowerCase() + " (2)",
                "credit_card",
                D0.plusDays(3).toString(),
                null,
                -9876543,
                null,
                1),
            row(3, "Account 3", "investment", fileStart.toString(), null, 0, 4, 5),
            row(
                4,
                SyntheticMoney.ACCOUNT + "_CASH",
                "cash",
                D0.plusDays(7).toString(),
                D0.plusDays(2345).toString(),
                9876543,
                3,
                2),
            row(6, SyntheticMoney.ACCOUNT + "_LOAN", "loan", D0.toString(), null, 0, null, 6),
            row(
                7,
                SyntheticMoney.ACCOUNT + "_ASSET",
                "asset",
                fileStart.toString(),
                null,
                9876543,
                null,
                3),
            row(
                8,
                SyntheticMoney.ACCOUNT + "_LIAB",
                "liability",
                D0.toString(),
                null,
                9876543,
                null,
                4)),
        rows(
            "SELECT id, name, kind, opened_on, closed_on, opening_balance_cents, related_account_id,"
                + " src_type FROM account ORDER BY id"));
  }

  @Test
  void accountCountsAndAdjustmentsAreLogged() {
    String c = good.console();
    for (String expected :
        List.of(
            "event=stage.account_kind src_type=0 kind=BANK count=1",
            "event=stage.account_kind src_type=6 kind=LOAN count=1",
            "event=stage.entity entity=ACCOUNT rows_source=9 rows_staged=7 rows_skipped=2 match=true",
            "event=stage.entity entity=CATEGORY rows_source=14 rows_staged=11 rows_skipped=3 match=true",
            "event=stage.entity entity=PAYEE rows_source=6 rows_staged=6 rows_skipped=0 match=true",
            "entity=ACCOUNT adjustment=SKIPPED_SPECIAL_ROW count=2",
            "event=stage.account_numbers account_numbers=UNLOCKED decoded=1 locked=0",
            "entity=ACCOUNT adjustment=NAME_DUPLICATE_RENAMED count=1",
            "entity=ACCOUNT adjustment=NAME_MISSING count=1",
            "entity=ACCOUNT adjustment=NAME_TRIMMED count=1",
            "entity=ACCOUNT adjustment=OPEN_DATE_FROM_FIRST_TXN count=1",
            "entity=ACCOUNT adjustment=OPEN_DATE_FROM_FILE_START count=2",
            "entity=ACCOUNT adjustment=OPEN_DATE_MOVED_TO_FIRST_TXN count=1",
            "entity=ACCOUNT adjustment=OPENING_BALANCE_NULL count=2",
            "entity=ACCOUNT adjustment=CLOSED_ON_FROM_LAST_TXN count=1",
            "entity=ACCOUNT adjustment=RELATED_DANGLING count=2",
            "event=stage.entity entity=INSTITUTION rows_source=3 rows_staged=3 rows_skipped=0 match=true",
            "entity=INSTITUTION adjustment=NAME_MISSING count=1",
            "entity=INSTITUTION adjustment=NAME_DUPLICATE_RENAMED count=1",
            "entity=ACCOUNT adjustment=INSTITUTION_DANGLING count=1",
            "entity=ACCOUNT adjustment=LIMIT_NOT_CREDIT_CARD count=1",
            "event=stage.column_profile table=ACCT table_no=1 column=hfi rows=9 nulls=4",
            "event=stage.column_profile table=ACCT table_no=1 column=amtLimit rows=9 nulls=7",
            "event=stage.column_profile table=ACCT table_no=1 column=mComment rows=9 nulls=8",
            "event=stage.column_profile table=FI table_no=8 column=szFull rows=3 nulls=1",
            "entity=CATEGORY adjustment=PARENT_DANGLING count=1",
            "entity=CATEGORY adjustment=PARENT_CYCLE count=1",
            "entity=CATEGORY adjustment=LEAF_FROM_PATH count=1",
            "entity=CATEGORY adjustment=KIND_FROM_PARENT count=1",
            "entity=CATEGORY adjustment=KIND_DIFFERS_FROM_PARENT count=1",
            "entity=CATEGORY adjustment=HIDDEN_KEPT count=1",
            "entity=CATEGORY adjustment=NAME_DUPLICATE_RENAMED count=1",
            "entity=CATEGORY adjustment=NAME_MISSING count=1",
            "entity=PAYEE adjustment=NAME_MISSING count=1",
            "entity=PAYEE adjustment=NAME_TRIMMED count=1",
            "entity=PAYEE adjustment=PARENT_DANGLING count=1",
            "entity=PAYEE adjustment=HIDDEN_KEPT count=2",
            "event=stage.column_profile table=ACCT table_no=1 column=dtOpen rows=9 nulls=4",
            "event=stage.check check=v_chk_transfers rows=0",
            "event=stage.code_count entity=SCHEDULE column=all.frq src_type=3 count=4",
            "event=stage.code_count entity=SCHEDULE column=all.template src_type=1 count=3",
            "event=stage.code_count entity=SCHEDULE column=all.template src_type=2 count=3",
            "event=stage.code_count entity=SCHEDULE column=all.template src_type=4 count=1",
            "event=stage.code_count entity=SCHEDULE column=head.rows src_type=5 count=1",
            "event=stage.code_count entity=SCHEDULE column=latest.cFrqInst_x1000 src_type=500 count=1",
            "event=stage.category_type depth=0 src_type=0 count=3",
            "event=stage.category_type depth=2 src_type=-1 count=1",
            "event=stage.check check=foreign_key_check rows=0")) {
      assertTrue(c.contains(expected), "missing: " + expected + "\n" + c);
    }
  }

  @Test
  void theEndOfAnAccountNumberIsStagedAndTheMarkerAccountIsNot() throws Exception {
    assertEquals(
        List.of(row(1, "decoded", "7310")),
        rows(
            "SELECT id, account_number_state, account_number_last4 FROM account"
                + " WHERE account_number_state != 'none'"));
    assertEquals(
        List.of(), rows("SELECT id FROM account WHERE name LIKE '%MoneyRedux%' OR id = 9"));
  }

  @Test
  void aWholeAccountNumberIsStagedOnlyWhenAsked() throws Exception {
    String numbers =
        "SELECT account_number_full FROM account WHERE account_number_full IS NOT NULL";
    assertEquals(List.of(), rows(numbers));

    Path[] d = alteredRaw("full_numbers");
    TestRun.Result r =
        TestRun.run(
            Map.of(),
            Faults.NONE,
            d[0].resolve("logs-stage"),
            "stage",
            "--raw",
            d[1].toString(),
            "--out",
            d[0].toString(),
            "--logs",
            d[0].resolve("logs-stage").toString(),
            "--no-report",
            "--full-account-numbers");
    assertEquals(Main.EXIT_PASS, r.exit(), r.console());
    assertFalse(r.all().contains(SyntheticMoney.ACCOUNT_NUMBER), "never logged");
    // Without its timings: a run lasting ms=7310 is not a leak.
    String untimed = CanaryTest.withoutTimings(r.all());
    assertFalse(untimed.contains("7310"), "never logged:\n" + untimed);
    try (Connection c =
            DriverManager.getConnection("jdbc:sqlite:" + d[0].resolve("staging.sqlite"));
        Statement st = c.createStatement();
        ResultSet rs = st.executeQuery(numbers)) {
      assertTrue(rs.next());
      assertEquals(SyntheticMoney.ACCOUNT_NUMBER, rs.getString(1));
      assertFalse(rs.next());
    }
  }

  @Test
  void withoutTheMarkerAccountNumbersAreLeftLocked() throws Exception {
    Path[] d = alteredRaw("no_marker", "UPDATE ACCT SET szFull = 'CANARY_OTHER' WHERE hacct = 9");
    TestRun.Result r = stage(d[0], d[1]);
    assertEquals(Main.EXIT_PASS, r.exit(), r.console());
    assertTrue(
        r.console()
            .contains("event=stage.account_numbers account_numbers=NO_MARKER decoded=0 locked=2"),
        r.console());
  }

  @Test
  void institutionsAreStagedWithStandInAndRenamedNames() throws Exception {
    assertEquals(
        List.of(
            row(1, SyntheticMoney.INSTITUTION, null, 0),
            row(2, SyntheticMoney.INSTITUTION.toLowerCase() + " (2)", null, 0),
            row(3, "Institution 3", SyntheticMoney.MEMO + "_FI", 1)),
        rows("SELECT id, name, notes, is_hidden FROM institution ORDER BY id"));
  }

  @Test
  void accountInstitutionFavouriteLimitsAndNotesAreStaged() throws Exception {
    assertEquals(
        List.of(
            row(1, 1, 1, null, null, SyntheticMoney.MEMO + "_ACCT"),
            row(2, null, 0, 8642000, -8642000, null),
            row(3, null, 0, null, null, null),
            row(4, null, 0, null, 25000, null), // dangling institution 99; limit on a cash account
            row(6, null, 0, null, null, null),
            row(7, null, 0, null, null, null),
            row(8, null, 0, null, null, null)),
        rows(
            "SELECT id, institution_id, is_favourite, credit_limit_cents, src_limit_cents, notes"
                + " FROM account ORDER BY id"));
  }

  private static final String CARDS =
      "SELECT id, is_paid_in_full, statement_day, last_statement_on, src_cpm FROM account"
          + " WHERE kind = 'credit_card' ORDER BY id";

  @Test
  void howACardIsPaidIsStagedAndCountedPerCode() throws Exception {
    assertEquals(List.of(row(2, 1, 15, "2026-03-15", 1)), rows(CARDS));
    assertTrue(
        good.console()
            .contains(
                "event=stage.card_payment src_type=1 count=1 with_spending=0"
                    + " with_statement_day=1"),
        good.console());
  }

  @Test
  void aFileWithoutTheCardColumnsStagesCardsWithNoSetting() throws Exception {
    Path[] d =
        alteredRaw(
            "no_card_cols",
            "ALTER TABLE ACCT RENAME COLUMN cpm TO x1",
            "ALTER TABLE ACCT RENAME COLUMN dtOpenRec TO x2",
            "ALTER TABLE ACCT RENAME COLUMN dtEndRec TO x3",
            "UPDATE _raw_column SET name = 'x' || column_no WHERE table_no = "
                + SyntheticMoney.ACCT_TABLE_NO
                + " AND name IN ('cpm', 'dtOpenRec', 'dtEndRec')");
    TestRun.Result r = stage(d[0], d[1]);
    assertEquals(Main.EXIT_PASS, r.exit(), r.console());
    assertTrue(
        r.console()
            .contains(
                "event=stage.card_payment src_type=-1 count=1 with_spending=0"
                    + " with_statement_day=0"),
        r.console());
  }

  @Test
  void missingInstitutionColumnStopsTheStage() throws Exception {
    Path[] d =
        alteredRaw(
            "missing_fi_col",
            "ALTER TABLE FI RENAME COLUMN szFull TO szGone",
            "UPDATE _raw_column SET name = 'szGone' WHERE name = 'szFull'"
                + " AND table_no = "
                + SyntheticMoney.FI_TABLE_NO);
    byte[] before = sha256(d[0].resolve("staging.sqlite"));
    TestRun.Result r = stage(d[0], d[1]);
    assertEquals(Main.EXIT_FAILURE, r.exit(), r.console());
    assertTrue(
        r.console()
            .contains(
                "event=stage.column_missing table=FI table_no="
                    + SyntheticMoney.FI_TABLE_NO
                    + " column=szFull"),
        r.console());
    assertTrue(r.console().contains("event=run.failed step=READ_RAW reason=MISSING_COLUMN"));
    assertArrayEquals(before, sha256(d[0].resolve("staging.sqlite")));
  }

  @Test
  void fractionalAccountLimitStopsWithTheMoneyId() throws Exception {
    Path[] d = alteredRaw("fraction_limit", "UPDATE ACCT SET amtLimit = '1.2345' WHERE hacct = 2");
    TestRun.Result r = stage(d[0], d[1]);
    assertEquals(Main.EXIT_FAILURE, r.exit());
    assertTrue(
        r.console().contains("step=TRANSFORM reason=AMOUNT_NOT_WHOLE_CENTS id=2"), r.console());
  }

  @Test
  void categoriesFormATreeWithLeafNames() throws Exception {
    assertEquals(
        List.of(
            row(1, null, SyntheticMoney.CAT_INCOME, "income"),
            row(2, null, SyntheticMoney.CAT_EXPENSE, "expense"),
            row(3, 2, SyntheticMoney.CAT_FOOD, "expense"),
            row(4, 3, SyntheticMoney.CAT_FOOD + "_SUB", "expense"),
            row(5, 1, SyntheticMoney.CAT_INCOME + "_SALARY", "income"),
            row(6, 2, SyntheticMoney.CAT_FOOD.toLowerCase() + " (2)", "expense"),
            row(7, null, SyntheticMoney.CAT_EXPENSE + "_ORPHAN", "expense"),
            row(8, 1, SyntheticMoney.CAT_INCOME + "_ODD", "expense"),
            row(9, null, SyntheticMoney.CAT_EXPENSE + "_LOOP_A", "expense"),
            row(10, 9, SyntheticMoney.CAT_EXPENSE + "_LOOP_B", "expense"),
            row(11, 2, "Category 11", "expense")),
        rows("SELECT id, parent_id, name, kind FROM category ORDER BY id"));
  }

  @Test
  void categoriesKeepMoneysTaxHiddenAndExpenseTypeSettings() throws Exception {
    // id, tax-related, hidden, expense type, lType
    assertEquals(
        List.of(
            row(1, 0, 0, null, 2),
            row(2, 0, 0, "necessary", 0),
            row(3, 1, 0, "discretionary", 1),
            row(4, 1, 1, null, null),
            row(5, 1, 0, null, 3),
            row(6, 0, 0, "necessary", 0)),
        rows(
            "SELECT id, is_tax_related, is_hidden, expense_type, src_ltype FROM category"
                + " WHERE id <= 6 ORDER BY id"));
  }

  @Test
  void payeesAndMeta() throws Exception {
    assertEquals(
        List.of(
            row(1, SyntheticMoney.PAYEE, -1, 0),
            row(2, "Payee 2", -1, 0),
            row(3, SyntheticMoney.PAYEE + "_PADDED", -1, 0),
            row(4, SyntheticMoney.PAYEE, -1, 0),
            row(5, SyntheticMoney.PAYEE + "_ALIAS", 1, 1),
            row(6, SyntheticMoney.PAYEE + "_ALIAS_ORPHAN", -1, 1)),
        rows("SELECT id, name, COALESCE(parent_id, -1), is_hidden FROM payee ORDER BY id"),
        "name variations keep their parent; a parent that names no payee is dropped");
    List<List<Object>> meta = rows("SELECT key, value FROM meta ORDER BY key");
    assertEquals(
        List.of(
            "extracted_at",
            "extractor_version",
            "schema_version",
            "source_identity",
            "source_mtime",
            "source_size_bytes"),
        meta.stream().map(r -> r.get(0)).toList());
    assertTrue(meta.contains(row("schema_version", "18")));
    String identity =
        (String)
            meta.stream().filter(r -> r.get(0).equals("source_identity")).findFirst().get().get(1);
    assertTrue(identity.matches("[0-9a-f]{64}"), "the identity is a SHA-256 in hex");
    byte[] salt = Arrays.copyOfRange(Files.readAllBytes(money), 0x72, 0x76);
    // assertTrue, not assertEquals: a failure must not print an identity.
    assertTrue(
        HexFormat.of()
            .formatHex(MessageDigest.getInstance("SHA-256").digest(salt))
            .equals(identity),
        "the identity is the SHA-256 of the four bytes at 0x72");
    assertTrue(meta.contains(row("source_size_bytes", Long.toString(Files.size(money)))));
  }

  @Test
  void privateReportListsAccountsAndCategories() throws Exception {
    String report = Files.readString(goodOut.resolve("private").resolve("report.txt"));
    assertTrue(report.contains("PRIVATE"));
    assertTrue(report.contains("ACCOUNTS (7"));
    assertTrue(report.contains(SyntheticMoney.ACCOUNT + "_CASH"));
    assertTrue(report.contains("98,765.43"));
    assertTrue(report.contains("open_date_moved_to_first_txn"));
    assertTrue(report.contains("CATEGORIES (11"));
    assertTrue(report.contains("        " + SyntheticMoney.CAT_FOOD + "_SUB [h]"), report);
    assertFalse(good.console().contains("report.txt"));
  }

  @Test
  void stageAloneRebuildsFromRaw() throws Exception {
    Path out = Files.createDirectories(tmp.resolve("stage_only"));
    TestRun.Result r = stage(out, goodOut.resolve("raw.sqlite"));
    assertEquals(Main.EXIT_PASS, r.exit(), r.console());
    assertArrayEquals(
        Files.readAllBytes(goodOut.resolve("raw.sqlite")),
        Files.readAllBytes(goodOut.resolve("raw.sqlite")));
    assertTrue(Files.isRegularFile(out.resolve("staging.sqlite")));
    assertFalse(r.console().contains("event=raw."));
  }

  @Test
  void missingColumnListsTheRealColumnsAndKeepsPreviousStaging() throws Exception {
    Path[] d =
        alteredRaw(
            "missing_col",
            "ALTER TABLE ACCT RENAME COLUMN fClosed TO fShut",
            "UPDATE _raw_column SET name = 'fShut' WHERE name = 'fClosed'");
    byte[] before = sha256(d[0].resolve("staging.sqlite"));
    TestRun.Result r = stage(d[0], d[1]);
    assertEquals(Main.EXIT_FAILURE, r.exit(), r.console());
    assertTrue(
        r.console().contains("event=stage.column_missing table=ACCT table_no=1 column=fClosed"),
        r.console());
    assertTrue(
        r.console()
            .contains(
                "event=stage.column_available table=ACCT table_no=1 column=fShut"
                    + " column_no=5 access_type=BOOLEAN"),
        r.console());
    assertTrue(r.console().contains("event=run.failed step=READ_RAW reason=MISSING_COLUMN"));
    assertArrayEquals(before, sha256(d[0].resolve("staging.sqlite")));
    assertFalse(Files.exists(d[0].resolve("staging.sqlite.tmp")));
  }

  @Test
  void wrongColumnTypeIsReported() throws Exception {
    Path[] d =
        alteredRaw(
            "wrong_type", "UPDATE _raw_column SET access_type = 'TEXT' WHERE name = 'dtOpen'");
    TestRun.Result r = stage(d[0], d[1]);
    assertEquals(Main.EXIT_FAILURE, r.exit());
    assertTrue(
        r.console()
            .contains(
                "event=stage.column_missing table=ACCT table_no=1 column=dtOpen"
                    + " access_type=TEXT"),
        r.console());
  }

  @Test
  void unknownAccountTypeStops() throws Exception {
    Path[] d = alteredRaw("unknown_type", "UPDATE ACCT SET at = 42 WHERE hacct = 1");
    byte[] before = sha256(d[0].resolve("staging.sqlite"));
    TestRun.Result r = stage(d[0], d[1]);
    assertEquals(Main.EXIT_FAILURE, r.exit());
    assertTrue(
        r.console().contains("event=stage.unknown_account_type src_type=42 count=1"), r.console());
    assertTrue(r.console().contains("step=TRANSFORM reason=UNKNOWN_ACCOUNT_TYPE"));
    assertArrayEquals(before, sha256(d[0].resolve("staging.sqlite")));
  }

  @Test
  void unknownAndMissingSecurityTypesStageAsOtherAndAreCountedWithTheirCode() throws Exception {
    Path[] d =
        alteredRaw(
            "unknown_security_type",
            "UPDATE SEC SET sct = 6 WHERE hsec = 8",
            "UPDATE SEC SET sct = NULL WHERE hsec = 9");
    TestRun.Result r = stage(d[0], d[1]);
    assertEquals(Main.EXIT_PASS, r.exit(), r.console());
    for (String e :
        List.of(
            "event=stage.adjusted entity=HOLDING adjustment=SECURITY_TYPE_UNKNOWN count=2",
            "event=stage.code_count entity=SECURITY column=sct src_type=6 count=1",
            "event=stage.code_count entity=SECURITY column=sct src_type=-1 count=1")) {
      assertTrue(r.console().contains(e), "missing: " + e + "\n" + r.console());
    }
    List<List<Object>> kinds = new ArrayList<>();
    try (Connection c =
            DriverManager.getConnection("jdbc:sqlite:" + d[0].resolve("staging.sqlite"));
        Statement st = c.createStatement();
        ResultSet rs = st.executeQuery("SELECT id, kind, src_type FROM security ORDER BY id")) {
      while (rs.next()) {
        kinds.add(row(rs.getObject(1), rs.getObject(2), rs.getObject(3)));
      }
    }
    assertEquals(List.of(row(7, "share", 1), row(8, "other", 6), row(9, "other", null)), kinds);
  }

  @Test
  void fractionalCentsStopWithTheMoneyId() throws Exception {
    Path[] d = alteredRaw("fraction", "UPDATE ACCT SET amtOpen = '1.2345' WHERE hacct = 7");
    TestRun.Result r = stage(d[0], d[1]);
    assertEquals(Main.EXIT_FAILURE, r.exit());
    assertTrue(
        r.console().contains("step=TRANSFORM reason=AMOUNT_NOT_WHOLE_CENTS id=7"), r.console());
  }

  @Test
  void oldRawFormatIsRefused() throws Exception {
    Path[] d =
        alteredRaw("old_format", "UPDATE _raw_meta SET value = '1' WHERE key = 'format_version'");
    TestRun.Result r = stage(d[0], d[1]);
    assertEquals(Main.EXIT_FAILURE, r.exit());
    assertTrue(r.console().contains("step=READ_RAW reason=RAW_FORMAT_UNSUPPORTED"), r.console());
  }

  @Test
  void rawWithoutAnIdentityIsRefusedAndStagingIsKept() throws Exception {
    Path[] d = alteredRaw("no_identity", "DELETE FROM _raw_meta WHERE key = 'source_identity'");
    byte[] before = sha256(d[0].resolve("staging.sqlite"));
    TestRun.Result r = stage(d[0], d[1]);
    assertEquals(Main.EXIT_FAILURE, r.exit());
    assertTrue(r.console().contains("step=READ_RAW reason=RAW_IDENTITY_MISSING"), r.console());
    assertArrayEquals(before, sha256(d[0].resolve("staging.sqlite")));
  }

  @Test
  void theFilesOwnIdIsHashedInUpperCaseOrLeftOut() throws Exception {
    String id = "{0A1B2C3D-0000-4000-8000-00000000000A}";
    String hash =
        HexFormat.of()
            .formatHex(
                MessageDigest.getInstance("SHA-256")
                    .digest(id.getBytes(StandardCharsets.US_ASCII)));
    assertEquals(List.of(hash), fileIds("file_id", id));
    assertEquals(List.of(hash), fileIds("file_id_lower", id.toLowerCase(java.util.Locale.ROOT)));
    assertEquals(List.of(), fileIds("file_id_none"));
    assertEquals(List.of(), fileIds("file_id_two", id, id.replace('A', 'B')));
    assertEquals(List.of(), fileIds("file_id_odd", "CANARY_ID"));
    assertEquals(List.of(), fileIds("file_id_zero", "{00000000-0000-0000-0000-000000000000}"));
  }

  /** What staging has as {@code source_file_id} when Money's DHD rows hold these ids. */
  private static List<String> fileIds(String name, String... ids) throws Exception {
    List<String> sql =
        new ArrayList<>(
            List.of(
                "CREATE TABLE DHD (mguidFile TEXT)",
                "INSERT INTO _raw_table VALUES (9999, 'DHD', 1, 0, 0)",
                "INSERT INTO _raw_column VALUES (9999, 1, 'mguidFile', 'GUID', 'TEXT', 16, NULL, NULL)"));
    for (String id : ids) {
      sql.add("INSERT INTO DHD VALUES ('" + id + "')");
    }
    Path[] d = alteredRaw(name, sql.toArray(String[]::new));
    TestRun.Result r = stage(d[0], d[1]);
    assertEquals(Main.EXIT_PASS, r.exit(), r.console());
    List<String> out = new ArrayList<>();
    try (Connection c =
            DriverManager.getConnection("jdbc:sqlite:" + d[0].resolve("staging.sqlite"));
        Statement st = c.createStatement();
        ResultSet rs = st.executeQuery("SELECT value FROM meta WHERE key = 'source_file_id'")) {
      while (rs.next()) {
        out.add(rs.getString(1));
      }
    }
    String logged = r.all().toUpperCase(java.util.Locale.ROOT);
    for (String id : ids) {
      assertFalse(logged.contains(id.toUpperCase(java.util.Locale.ROOT)), "no id is logged");
    }
    for (String hash : out) {
      assertFalse(r.all().contains(hash), "no id's hash is logged");
    }
    return out;
  }

  @Test
  void missingRawIsRefused() throws Exception {
    Path out = Files.createDirectories(tmp.resolve("no_raw"));
    TestRun.Result r = stage(out, out.resolve("raw.sqlite"));
    assertEquals(Main.EXIT_FAILURE, r.exit());
    assertTrue(r.console().contains("step=READ_RAW reason=RAW_NOT_A_FILE"), r.console());
  }

  @Test
  void rawArchiveIsNotModifiedByStaging() throws Exception {
    Path out = Files.createDirectories(tmp.resolve("ro"));
    Path raw = out.resolve("raw.sqlite");
    Files.copy(goodOut.resolve("raw.sqlite"), raw);
    byte[] before = sha256(raw);
    assertEquals(Main.EXIT_PASS, stage(out, raw).exit());
    assertArrayEquals(before, sha256(raw));
    assertEquals(
        List.of("raw.sqlite", "staging.sqlite"),
        Arrays.stream(out.toFile().list())
            .filter(n -> n.endsWith(".sqlite") || n.endsWith(".tmp") || n.endsWith("-journal"))
            .sorted()
            .toList());
  }

  static byte[] sha256(Path p) throws Exception {
    return MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(p));
  }

  @Test
  void sharedPrivateDirectoryStopsTheRunBeforeAnyWork() throws Exception {
    Path out = Files.createDirectories(tmp.resolve("shared-private"));
    Path priv = Files.createDirectories(out.resolve("private"));
    assumeTrue(Posix.supported(priv), "needs POSIX permissions");
    Files.setPosixFilePermissions(priv, PosixFilePermissions.fromString("rwxrwxrwx"));
    TestRun.Result r = stage(out, goodOut.resolve("raw.sqlite"));
    assertEquals(Main.EXIT_FAILURE, r.exit(), r.console());
    assertTrue(r.console().contains("reason=PRIVATE_DIR_PERMISSIONS"), r.console());
    assertFalse(Files.exists(out.resolve("staging.sqlite")), "nothing staged");
    assertFalse(Files.exists(priv.resolve("report.txt")), "no report written");
  }

  /** A file is no private directory on any system, so this runs on Windows too. */
  @Test
  void extractWithAnUnusablePrivateDirectoryKeepsTheEarlierRaw() throws Exception {
    Path out = Files.createDirectories(tmp.resolve("extract-unusable-private"));
    Files.createFile(out.resolve("private"));
    byte[] earlier = {1, 2, 3};
    Files.write(out.resolve("raw.sqlite"), earlier);
    TestRun.Result r = extract(out);
    assertEquals(Main.EXIT_FAILURE, r.exit(), r.console());
    assertTrue(r.console().contains("reason=PRIVATE_DIR_PERMISSIONS"), r.console());
    assertArrayEquals(earlier, Files.readAllBytes(out.resolve("raw.sqlite")));
    assertFalse(Files.exists(out.resolve("staging.sqlite")), "nothing staged");
  }

  @Test
  void readablePrivateDirectoryStopsTheRunBeforeAnyWork() throws Exception {
    Path out = Files.createDirectories(tmp.resolve("readable-private"));
    Path priv = Files.createDirectories(out.resolve("private"));
    assumeTrue(Posix.supported(priv), "needs POSIX permissions");
    Files.setPosixFilePermissions(priv, PosixFilePermissions.fromString("rwxr-xr-x"));
    TestRun.Result r = stage(out, goodOut.resolve("raw.sqlite"));
    assertEquals(Main.EXIT_FAILURE, r.exit(), r.console());
    assertTrue(r.console().contains("reason=PRIVATE_DIR_PERMISSIONS"), r.console());
    assertFalse(Files.exists(out.resolve("staging.sqlite")), "nothing staged");
    assertFalse(Files.exists(priv.resolve("report.txt")), "no report written");
  }

  /** Windows: the folder's ACL lets someone else in beside its owner. */
  @Test
  void privateDirectoryWithASharedAclStopsTheRunBeforeAnyWork() throws Exception {
    Path out = Files.createDirectories(tmp.resolve("shared-acl"));
    Path priv = Files.createDirectories(out.resolve("private"));
    assumeTrue(!Posix.supported(priv), "needs ACLs");
    // Private but for the one entry added, so that only that entry can be what is refused.
    OwnerOnly.restrict(priv);
    AclFileAttributeView view = Files.getFileAttributeView(priv, AclFileAttributeView.class);
    List<AclEntry> widened = new ArrayList<>(view.getAcl());
    widened.add(
        AclEntry.newBuilder()
            .setType(AclEntryType.ALLOW)
            .setPrincipal(
                priv.getFileSystem()
                    .getUserPrincipalLookupService()
                    .lookupPrincipalByName("Everyone"))
            .setPermissions(AclEntryPermission.READ_DATA)
            .build());
    view.setAcl(widened);
    TestRun.Result r = stage(out, goodOut.resolve("raw.sqlite"));
    assertEquals(Main.EXIT_FAILURE, r.exit(), r.console());
    assertTrue(r.console().contains("reason=PRIVATE_DIR_PERMISSIONS"), r.console());
    assertFalse(Files.exists(out.resolve("staging.sqlite")), "nothing staged");
    assertFalse(Files.exists(priv.resolve("report.txt")), "no report written");
  }

  @Test
  void reportIsOwnerOnlyInAnOwnerOnlyDirectory() throws Exception {
    Path report = goodOut.resolve("private").resolve("report.txt");
    assumeTrue(Posix.supported(report), "needs POSIX permissions");
    assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(report)));
    assertEquals(
        "rwx------",
        PosixFilePermissions.toString(Files.getPosixFilePermissions(goodOut.resolve("private"))));
  }
}
