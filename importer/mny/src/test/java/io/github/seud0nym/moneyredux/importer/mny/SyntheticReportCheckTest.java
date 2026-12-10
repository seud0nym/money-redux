package io.github.seud0nym.moneyredux.importer.mny;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.seud0nym.moneyredux.common.fs.OwnerOnly;
import io.github.seud0nym.moneyredux.common.log.Log;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #231: the stage checks read Money's exported reports directly. Runs {@code extract} on the
 * synthetic {@code sample.mny} with the exported report files of that sample dropped in the private
 * directory, and expects every account, every investment account and all 15 scheduled bills to
 * match. Made-up data only.
 */
class SyntheticReportCheckTest {

  @TempDir static Path tmp;

  @BeforeAll
  static void quiet() {
    Log.silenceLibraryLogging();
  }

  static Path sample(String name) throws URISyntaxException {
    return Path.of(SyntheticReportCheckTest.class.getResource("/synthetic/" + name).toURI());
  }

  static String logs;

  @BeforeAll
  static void extract() throws Exception {
    Path out = Files.createDirectories(tmp.resolve("run"));
    Path priv = Files.createDirectories(out.resolve("private"));
    OwnerOnly.restrict(priv);
    Files.copy(sample("sample-account_balances.csv"), priv.resolve("money-balances.csv"));
    // The by-account report: its values do not change with the Telstra split.
    Files.copy(sample("sample-investments.csv"), priv.resolve("money-values.csv"));
    Files.copy(sample("sample-scheduled_bills.csv"), priv.resolve("money-schedules.csv"));
    Path logDir = out.resolve("logs");
    TestRun.Result r =
        TestRun.run(
            java.util.Map.of(),
            Faults.NONE,
            logDir,
            "extract",
            "--money",
            sample("sample.mny").toString(),
            "--out",
            out.toString(),
            "--logs",
            logDir.toString(),
            "--private",
            priv.toString());
    assertEquals(0, r.exit(), "extract failed:\n" + r.console());
    // The log files only: the console shows each event too.
    logs = r.logFiles();
  }

  static String event(String code) {
    List<String> lines = logs.lines().filter(l -> l.contains("event=" + code + " ")).toList();
    assertEquals(1, lines.size(), code + " expected once");
    return lines.get(0);
  }

  static int field(String line, String name) {
    Matcher m = Pattern.compile("\\b" + name + "=(-?\\d+)").matcher(line);
    assertTrue(m.find(), name + " in " + line);
    return Integer.parseInt(m.group(1));
  }

  @Test
  void balancesReportMatchesEveryStagedAccount() {
    String summary = event("stage.balance_summary");
    assertEquals(0, field(summary, "input_unmatched"), summary);
    assertEquals(33, field(summary, "compared"), summary);
    // The four investment accounts match too: Money's balance of an investment account is its own
    // cash plus its holdings at the latest price (its linked cash account is listed separately).
    // One staged account has no row in the report.
    assertEquals(0, field(summary, "mismatches"), summary);
    assertTrue(
        logs.lines().filter(l -> l.contains("kind=INVESTMENT match=true")).count() >= 4, logs);
    assertFalse(logs.contains("kind=INVESTMENT match=false"), logs);
    assertEquals(1, field(summary, "not_in_input"), summary);
    assertFalse(logs.contains("event=stage.balance_input_bad"), "no line rejected");
    assertFalse(logs.contains("event=stage.balance_input_unmatched"));
    assertFalse(logs.contains("event=stage.balance_input_ambiguous"));
  }

  @Test
  void portfolioReportMatchesTheInvestmentAccounts() {
    String summary = event("stage.value_summary");
    assertEquals(0, field(summary, "input_unmatched"), summary);
    assertTrue(field(summary, "compared") >= 4, "the four investment accounts: " + summary);
    assertEquals(0, field(summary, "mismatches"), summary);
  }

  @Test
  void allFifteenScheduledBillsMatch() {
    String summary = event("stage.schedule_report");
    assertEquals(15, field(summary, "compared"), summary);
    assertEquals(15, field(summary, "explained"), summary);
    assertEquals(0, field(summary, "differing"), summary);
    assertFalse(logs.contains("event=stage.schedule_report_line"));
  }

  @Test
  void theInputsAreReadAsUtf8() {
    assertEquals(
        3L,
        logs.lines().filter(l -> l.contains("event=stage.check_input_encoding")).count(),
        "one encoding event per check input");
    assertFalse(logs.contains("WINDOWS_1252"));
  }
}
