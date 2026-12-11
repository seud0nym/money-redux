package io.github.seud0nym.moneyredux.importer.mny.stage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.seud0nym.moneyredux.common.log.Log;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The check inputs accept Money's exported reports as well as the simple layouts (#231). Synthetic
 * data with canary strings only; the real exported layouts are shown by the committed synthetic
 * samples, which {@code SyntheticSampleTest} runs end to end.
 */
class CheckReportTest {

  static final LocalDate TODAY = LocalDate.of(2026, 12, 1);
  static final Log LOG = Log.consoleOnly(new PrintStream(PrintStream.nullOutputStream()));

  @TempDir Path dir;

  Path write(String name, String text) throws IOException {
    Files.writeString(dir.resolve(name), text, StandardCharsets.UTF_8);
    return dir;
  }

  static final String BALANCES_REPORT =
      "Account Balances with Details\r\n\r\n\r\n"
          + ",,,Account,Opening,Current\r\n"
          + "Account,Bank Name,Account Number,Limit,Balance,Balance\r\n"
          + "CANARY_A,CANARY_BANK,123,,10.0000,-240.0000\r\n"
          + "\"CANARY_B, joint\",,,-1000.0000,-500.0000,114006.7800\r\n"
          + "CANARY_C,,,,,25000.0000\r\n"
          + "CANARY_UNKNOWN,,,,1.0000,2.0000\r\n"
          + "\u0000\r\n";

  @Test
  void balancesReportUsesTheCurrentBalanceColumnAndMatchesByName() throws IOException {
    write(BalanceCheck.FILE_NAME, BALANCES_REPORT);
    Map<Long, Long> staged = new LinkedHashMap<>();
    staged.put(1L, -24000L);
    staged.put(2L, 11400678L);
    staged.put(3L, 2500000L);
    staged.put(4L, 0L);
    Map<Long, String> names =
        Map.of(1L, "CANARY_A", 2L, "CANARY_B, joint", 3L, "canary_c", 4L, "CANARY_NOT_LISTED");
    BalanceCheck.Outcome o = BalanceCheck.run(dir, staged, names, LOG);
    assertTrue(o.inputPresent());
    assertEquals(List.of(), o.badLines(), "title, blank, header and NUL lines are skipped");
    assertEquals(3, o.compared());
    assertEquals(0, o.mismatches(), "Current Balance, not Opening; names match without case");
    assertEquals(1, o.notInInput());
    assertEquals(List.of(9), o.unmatchedLineNumbers(), "the unknown name, by line number");
    assertEquals(1, o.unmatchedLines());
  }

  @Test
  void aNameThatFitsTwoStagedAccountsIsReportedNotGuessed() throws IOException {
    write(
        BalanceCheck.FILE_NAME,
        BALANCES_REPORT.replace("CANARY_UNKNOWN", "canary_dup")
            + "CANARY_EXACT,,,,1.0000,5.0000\r\n");
    Map<Long, Long> staged = new LinkedHashMap<>();
    staged.put(1L, -24000L);
    staged.put(5L, 1L);
    staged.put(6L, 2L);
    staged.put(7L, 500L);
    staged.put(8L, 600L);
    Map<Long, String> names =
        Map.of(
            1L, "CANARY_A",
            5L, "CANARY_DUP",
            6L, "Canary_Dup",
            // Exact beats case-folded: two accounts differ only in case, and the line matches one
            // of them exactly.
            7L, "CANARY_EXACT",
            8L, "canary_exact");
    BalanceCheck.Outcome o = BalanceCheck.run(dir, staged, names, LOG);
    assertEquals(List.of(9), o.ambiguousLineNumbers());
    assertEquals(List.of(), o.unmatchedLineNumbers().stream().filter(n -> n == 9).toList());
    assertNull(o.byAccount().get(5L).moneyCents());
    assertNull(o.byAccount().get(6L).moneyCents());
    assertEquals(500L, o.byAccount().get(7L).moneyCents());
    assertNull(o.byAccount().get(8L).moneyCents(), "the exact name only");
  }

  static Accounts.Account account(long id, String name, List<Adjustment> notes) {
    return new Accounts.Account(
        id, name, AccountKind.BANK, 1, null, null, 0, null, notes, null, false, null, null, null);
  }

  @Test
  void repeatedMoneyNamesStayRepeatedSoTheyAreReportedAmbiguous() throws IOException {
    // Staging renames the second "CANARY_SAVINGS" to "CANARY_SAVINGS (2)"; the export has the
    // original name on both rows, so matching must use the original.
    List<Accounts.Account> accounts =
        List.of(
            account(1, "CANARY_SAVINGS", List.of()),
            account(2, "CANARY_SAVINGS (2)", List.of(Adjustment.NAME_DUPLICATE_RENAMED)),
            account(3, "CANARY_REAL (2)", List.of()));
    Map<Long, String> names = new LinkedHashMap<>();
    accounts.forEach(a -> names.put(a.id(), Stager.sourceName(a)));
    assertEquals("CANARY_SAVINGS", names.get(2L));
    assertEquals("CANARY_REAL (2)", names.get(3L), "a real name ending (2) is left alone");
    write(
        BalanceCheck.FILE_NAME,
        ",,,Account,Opening,Current\nAccount,Bank,No,Limit,Balance,Balance\n"
            + "CANARY_SAVINGS,,,,1.0000,5.0000\nCANARY_SAVINGS,,,,1.0000,6.0000\n"
            + "CANARY_REAL (2),,,,0.0000,7.0000\n");
    BalanceCheck.Outcome o =
        BalanceCheck.run(dir, Map.of(1L, 500L, 2L, 600L, 3L, 700L), names, LOG);
    assertEquals(List.of(3, 4), o.ambiguousLineNumbers());
    assertNull(o.byAccount().get(1L).moneyCents());
    assertNull(o.byAccount().get(2L).moneyCents());
    assertEquals(700L, o.byAccount().get(3L).moneyCents());
  }

  @Test
  void simpleLinesStillUseTheUniqueStagedNames() throws IOException {
    write(BalanceCheck.FILE_NAME, "CANARY_SAVINGS (2),6.00\nCANARY_SAVINGS,5.00\n");
    Map<Long, String> money = Map.of(1L, "CANARY_SAVINGS", 2L, "CANARY_SAVINGS");
    Map<Long, String> stagedNames = Map.of(1L, "CANARY_SAVINGS", 2L, "CANARY_SAVINGS (2)");
    BalanceCheck.Outcome o =
        BalanceCheck.run(dir, Map.of(1L, 500L, 2L, 600L), money, stagedNames, LOG);
    assertEquals(List.of(), o.ambiguousLineNumbers());
    assertEquals(500L, o.byAccount().get(1L).moneyCents());
    assertEquals(600L, o.byAccount().get(2L).moneyCents());
  }

  @Test
  void anIdIsReadWithLeadingZerosAndOnlyAnIdTooLargeForALongIsNotOne() {
    assertEquals(7L, BalanceCheck.idOf("007"));
    assertEquals(7L, BalanceCheck.idOf("0000000000000000000007"));
    assertEquals(-1L, BalanceCheck.idOf("-1"));
    assertEquals(0L, BalanceCheck.idOf("-000"));
    assertEquals(999_999_999_999_999_999L, BalanceCheck.idOf("999999999999999999"));
    // PR 236 review: every value that fits in a long is an id, including both limits.
    assertEquals(1_000_000_000_000_000_000L, BalanceCheck.idOf("1000000000000000000"));
    assertEquals(Long.MAX_VALUE, BalanceCheck.idOf("9223372036854775807"));
    assertEquals(Long.MIN_VALUE, BalanceCheck.idOf("-9223372036854775808"));
    assertEquals(Long.MAX_VALUE, BalanceCheck.idOf("0009223372036854775807"));
    assertNull(BalanceCheck.idOf("9223372036854775808"));
    assertNull(BalanceCheck.idOf("-9223372036854775809"));
    assertNull(BalanceCheck.idOf("12345678901234567890"));
    assertNull(BalanceCheck.idOf("CANARY_7"));
    assertNull(BalanceCheck.idOf(""));
  }

  @Test
  void aZeroPaddedIdNamesItsAccount() throws IOException {
    write(BalanceCheck.FILE_NAME, "0000000000000000000001,5.00\n");
    BalanceCheck.Outcome o = BalanceCheck.run(dir, Map.of(1L, 500L), Map.of(1L, "CANARY_A"), LOG);
    assertEquals(500L, o.byAccount().get(1L).moneyCents());
    assertTrue(o.inputClean());
  }

  /**
   * PR 236 review: a key that is one account's id and another account's name is reported as
   * ambiguous, whether or not the account with that id could be compared.
   */
  @Test
  void aKeyThatIsOneAccountsIdAndAnothersNameIsReportedNotGuessed() throws IOException {
    // Line 1: account 1's id and account 4's name. Line 2: the id of account 3, which is known but
    // not compared (an unpriced holding), and account 2's name.
    write(BalanceCheck.FILE_NAME, "1,5.00\n3,6.00\n");
    Map<Long, String> names = Map.of(1L, "CANARY_A", 2L, "3", 3L, "CANARY_UNPRICED", 4L, "1");
    BalanceCheck.Outcome o =
        BalanceCheck.run(dir, Map.of(1L, 500L, 2L, 600L, 4L, 700L), names, LOG);
    assertEquals(List.of(1, 2), o.ambiguousLineNumbers());
    assertEquals(List.of(), o.uncomparedLineNumbers());
    assertNull(o.byAccount().get(1L).moneyCents());
    assertNull(o.byAccount().get(2L).moneyCents());
    assertNull(o.byAccount().get(4L).moneyCents());
    assertFalse(o.inputClean());
  }

  @Test
  void anAccountNamedWithItsOwnIdIsNotAmbiguous() throws IOException {
    write(BalanceCheck.FILE_NAME, "4,5.00\n");
    BalanceCheck.Outcome o = BalanceCheck.run(dir, Map.of(4L, 500L), Map.of(4L, "4"), LOG);
    assertEquals(List.of(), o.ambiguousLineNumbers());
    assertEquals(500L, o.byAccount().get(4L).moneyCents());
  }

  @Test
  void aTruncatedTotalRowIsRejectedNotSkipped() throws IOException {
    write(
        ValueCheck.FILE_NAME,
        ",,,,Avg Cost,Unrealised,\nInvestment,Quantity,Latest Price,Cost Basis,Per Share,Gain / Loss,Value\n"
            + "CANARY_SEC,1\nTotal CANARY_ACCT,,,\nTotal CANARY_OK,,,,,,1.0000\n");
    BalanceCheck.Outcome o =
        BalanceCheck.run(
            dir,
            ValueCheck.FILE_NAME,
            CheckInput.Which.VALUES,
            Map.of(1L, 100L, 2L, 100L),
            Map.of(1L, "CANARY_ACCT", 2L, "CANARY_OK"),
            LOG);
    assertEquals(List.of(4), o.badLines(), "only the truncated Total row; securities are skipped");
    assertEquals(1, o.compared());
  }

  @Test
  void anAccountNamedTotalHasAHeadingThatIsNotATruncatedTotal() throws IOException {
    write(
        ValueCheck.FILE_NAME,
        ",,,,Avg Cost,Unrealised,\nInvestment,Quantity,Latest Price,Cost Basis,Per Share,Gain / Loss,Value\n"
            + "Total CANARY_FUND\nCANARY_SEC,1,2,3,4,5,6.0000\n"
            + "Total Total CANARY_FUND,,,,,,1.0000\n");
    BalanceCheck.Outcome o =
        BalanceCheck.run(
            dir,
            ValueCheck.FILE_NAME,
            CheckInput.Which.VALUES,
            Map.of(1L, 100L),
            Map.of(1L, "Total CANARY_FUND"),
            LOG);
    assertEquals(List.of(), o.badLines());
    assertEquals(1, o.compared());
  }

  @Test
  void aScheduleWithoutAPayeeMatchesABillWithABlankPayee() throws IOException {
    write(
        ScheduleCheck.FILE_NAME,
        "Date,Frequency,Payee,Account,Category,Amount\n2026-12-06,Monthly,,,CANARY_CAT,-2.0000\n");
    List<ScheduleCheck.Expected> expected =
        ScheduleCheck.read(
            dir,
            TODAY,
            new ArrayList<>(),
            LOG,
            List.of(
                new ScheduleCheck.Staged(20, LocalDate.of(2026, 12, 6), "monthly", 1, null, -200)),
            new ScheduleCheck.ReportMatch());
    assertEquals(List.of(20L), expected.stream().map(ScheduleCheck.Expected::id).toList());
  }

  @Test
  void theSimpleLayoutStillWorks() throws IOException {
    write(
        BalanceCheck.FILE_NAME,
        "# comment\n12,-1234.56\nCANARY_A,\"1,234.56\"\n\"CANARY_B, joint\",$7.00\nbad line\n");
    Map<Long, Long> staged = Map.of(12L, -123456L, 1L, 123456L, 2L, 700L);
    Map<Long, String> names = Map.of(12L, "x", 1L, "CANARY_A", 2L, "CANARY_B, joint");
    BalanceCheck.Outcome o = BalanceCheck.run(dir, staged, names, LOG);
    assertEquals(3, o.compared());
    assertEquals(0, o.mismatches());
    assertEquals(List.of(5), o.badLines());
  }

  static final String PORTFOLIO_REPORT =
      "Portfolio Value by Investment Account\r\nAll Investment Accounts\r\n\r\nAs of 6/12/2026\r\n\r\n\r\n"
          + ",,,,Avg Cost,Unrealised,\r\n"
          + "Investment,Quantity,Latest Price,Cost Basis,Per Share,Gain / Loss,Value\r\n\r\n"
          + "CANARY_FUND_ACCT\r\n"
          + "CANARY_SEC,\"1,000.000\",AU$100.000,100050.0000,100.050,-50.0000,100000.0000\r\n"
          + "CANARY_FUND_ACCT (Cash),,,,,,500.0000\r\n"
          + "Total CANARY_FUND_ACCT,,,100050.0000,,-50.0000,100500.0000\r\n\r\n"
          + "Total CANARY_OTHER,,,0.0000,,0.0000,0.0000\r\n\r\n"
          + "Grand Total,,,100050.0000,,-50.0000,100500.0000\r\n";

  @Test
  void portfolioReportUsesTheTotalRowsOfEachAccount() throws IOException {
    write(ValueCheck.FILE_NAME, PORTFOLIO_REPORT);
    Map<Long, Long> staged = Map.of(1L, 10050000L, 2L, 0L);
    Map<Long, String> names = Map.of(1L, "CANARY_FUND_ACCT", 2L, "CANARY_OTHER");
    BalanceCheck.Outcome o =
        BalanceCheck.run(dir, ValueCheck.FILE_NAME, CheckInput.Which.VALUES, staged, names, LOG);
    assertEquals(List.of(), o.badLines(), "securities, headings and the grand total are skipped");
    assertEquals(2, o.compared());
    assertEquals(0, o.mismatches());
    assertEquals(0, o.unmatchedLines());
  }

  static List<ScheduleCheck.Staged> staged() {
    return List.of(
        new ScheduleCheck.Staged(
            10, LocalDate.of(2026, 12, 6), "monthly", 1, "CANARY_PAYEE", -200000),
        new ScheduleCheck.Staged(
            11, LocalDate.of(2026, 12, 7), "semi_monthly", 1, "CANARY_PAYEE", -10540),
        new ScheduleCheck.Staged(
            12, LocalDate.of(2026, 12, 10), "weekly", 2, "CANARY_PAYEE", -12850),
        // Two schedules identical on all four fields.
        new ScheduleCheck.Staged(13, LocalDate.of(2027, 1, 2), "monthly", 1, "CANARY_TWIN", -2200),
        new ScheduleCheck.Staged(14, LocalDate.of(2027, 1, 2), "monthly", 1, "canary_twin", -2200));
  }

  static final String BILLS_REPORT =
      "Scheduled Bills\r\n\r\n\r\n\r\n"
          + "Date,Frequency,Payee,Account,Category,Amount\r\n"
          + "2026-12-06,Monthly,CANARY_PAYEE,,CANARY_CAT : Sub,-2000.0000\r\n"
          + "2026-12-07,Twice a month,canary_payee,CANARY_ACCT,CANARY_CAT,-105.4000\r\n"
          + "2026-12-10,Every other week,CANARY_PAYEE,,CANARY_CAT,-128.5000\r\n"
          + "2026-12-11,Monthly,CANARY_PAYEE,,CANARY_CAT,-1.0000\r\n"
          + "2026-12-06,Weekly,CANARY_PAYEE,,CANARY_CAT,-2000.0000\r\n"
          + "2026-12-06,Monthly,CANARY_NOBODY,,CANARY_CAT,-2000.0000\r\n"
          + "2026-12-06,Monthly,CANARY_PAYEE,,CANARY_CAT,-2001.0000\r\n"
          + "2027-01-02,Monthly,CANARY_TWIN,,CANARY_CAT,-22.0000\r\n";

  @Test
  void scheduledBillsReportIsMatchedByDateFrequencyPayeeAndAmount() throws IOException {
    write(ScheduleCheck.FILE_NAME, BILLS_REPORT);
    List<Integer> bad = new ArrayList<>();
    ScheduleCheck.ReportMatch match = new ScheduleCheck.ReportMatch();
    List<ScheduleCheck.Expected> expected =
        ScheduleCheck.read(dir, TODAY, bad, LOG, staged(), match);
    assertEquals(List.of(), bad);
    assertTrue(match.report());
    assertEquals(8, match.bills());
    assertEquals(
        List.of(10L, 11L, 12L), expected.stream().map(ScheduleCheck.Expected::id).toList());
    assertEquals(
        Map.of(
            9, ScheduleCheck.Miss.DATE,
            10, ScheduleCheck.Miss.FREQUENCY,
            11, ScheduleCheck.Miss.PAYEE,
            12, ScheduleCheck.Miss.AMOUNT,
            13, ScheduleCheck.Miss.AMBIGUOUS),
        match.misses());
    assertEquals(3, match.matched());
    assertEquals(-200000L, expected.get(0).cents());
  }

  /**
   * Issue 235: Money lists two identical bills as two identical lines. With exactly as many
   * identical schedules they are paired one to one; with more lines than schedules they stay
   * ambiguous.
   */
  @Test
  void identicalBillLinesArePairedWithAsManyIdenticalSchedules() throws IOException {
    String twin = "2027-01-02,Monthly,CANARY_TWIN,CANARY_ACCT,CANARY_CAT,-22.0000\r\n";
    String head = "Scheduled Bills\r\n\r\nDate,Frequency,Payee,Account,Category,Amount\r\n";
    write(ScheduleCheck.FILE_NAME, head + twin + twin);
    ScheduleCheck.ReportMatch match = new ScheduleCheck.ReportMatch();
    List<ScheduleCheck.Expected> expected =
        ScheduleCheck.read(dir, TODAY, new ArrayList<>(), LOG, staged(), match);
    assertEquals(Map.of(), match.misses());
    assertEquals(2, match.matched());
    assertEquals(2, match.paired());
    assertEquals(List.of(13L, 14L), expected.stream().map(ScheduleCheck.Expected::id).toList());
    assertEquals(LocalDate.of(2027, 1, 2), expected.get(1).date());
    assertEquals(-2200L, expected.get(1).cents());

    write(ScheduleCheck.FILE_NAME, head + twin + twin + twin);
    match = new ScheduleCheck.ReportMatch();
    expected = ScheduleCheck.read(dir, TODAY, new ArrayList<>(), LOG, staged(), match);
    assertEquals(List.of(), expected);
    assertEquals(0, match.paired());
    assertEquals(
        Map.of(
            4, ScheduleCheck.Miss.AMBIGUOUS,
            5, ScheduleCheck.Miss.AMBIGUOUS,
            6, ScheduleCheck.Miss.AMBIGUOUS),
        match.misses());
  }

  @Test
  void theSimpleScheduleLayoutStillWorks() throws IOException {
    write(ScheduleCheck.FILE_NAME, "# c\n10,6/12/2026,-2000.00\n11,2026-12-07\n");
    List<Integer> bad = new ArrayList<>();
    ScheduleCheck.ReportMatch match = new ScheduleCheck.ReportMatch();
    List<ScheduleCheck.Expected> expected =
        ScheduleCheck.read(dir, TODAY, bad, LOG, staged(), match);
    assertEquals(2, expected.size());
    assertEquals(false, match.report());
    assertEquals(List.of(), bad);
    assertEquals(LocalDate.of(2026, 12, 6), expected.get(0).date());
    assertNull(expected.get(1).cents());
  }

  @Test
  void moneysFrequencyWordsMapToStagingFrequencies() {
    Map<String, String> want =
        Map.ofEntries(
            Map.entry("Monthly", "monthly|1"),
            Map.entry("Twice a month", "semi_monthly|1"),
            Map.entry("Weekly", "weekly|1"),
            Map.entry("Every other week", "weekly|2"),
            Map.entry("Every three months", "monthly|3"),
            Map.entry("Every four months", "monthly|4"),
            Map.entry("Yearly", "yearly|1"),
            Map.entry("Every other year", "yearly|2"),
            Map.entry("Every 6 weeks", "weekly|6"),
            Map.entry("Daily", "daily|1"),
            Map.entry("Once", "once|1"));
    want.forEach(
        (text, expect) -> {
          ScheduleRules.Frequency f = ScheduleCheck.reportFrequency(text);
          assertEquals(expect, f.frequency() + "|" + f.intervalCount(), text);
        });
    assertNull(ScheduleCheck.reportFrequency("Whenever"));
  }
}
