package io.github.seud0nym.moneyredux.importer.mny;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.importer.mny.fixtures.SyntheticMoney;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code --no-report}: no private report is written, and the private directory is neither made nor
 * read (docs/schema-design.md D18.7). The default private directory is relative to the working
 * directory, so those runs are made in a child process started in a temporary folder.
 */
class NoReportTest {

  @TempDir static Path shared;
  static Path money;

  @TempDir Path tmp;

  record Run(int exit, String console) {}

  @BeforeAll
  static void fixture() throws Exception {
    Log.silenceLibraryLogging();
    money = SyntheticMoney.create(shared);
  }

  /** Runs {@link Main#main} with {@code cwd} as its working directory. */
  static Run fork(Path cwd, String... args) throws Exception {
    List<String> command = new ArrayList<>();
    command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
    command.add("--enable-native-access=ALL-UNNAMED");
    command.add("-cp");
    List<String> classpath = new ArrayList<>();
    for (String entry : System.getProperty("java.class.path").split(File.pathSeparator)) {
      classpath.add(Path.of(entry).toAbsolutePath().toString());
    }
    command.add(String.join(File.pathSeparator, classpath));
    command.add(Main.class.getName());
    command.addAll(List.of(args));
    Path output = Files.createTempFile(shared, "console", ".txt");
    ProcessBuilder pb =
        new ProcessBuilder(command)
            .directory(cwd.toFile())
            .redirectErrorStream(true)
            .redirectOutput(output.toFile());
    pb.environment().remove(Main.PASSWORD_ENV);
    Process p = pb.start();
    if (!p.waitFor(120, TimeUnit.SECONDS)) {
      p.destroyForcibly();
      throw new AssertionError("the importer did not finish");
    }
    return new Run(p.exitValue(), Files.readString(output, StandardCharsets.UTF_8));
  }

  Path out() throws Exception {
    return Files.createDirectories(tmp.resolve("out"));
  }

  static void assertNoReportFile(Path root) throws Exception {
    try (Stream<Path> s = Files.walk(root)) {
      assertTrue(s.noneMatch(p -> p.getFileName().toString().equals("report.txt")), "report.txt");
    }
  }

  static void assertPublishedWithoutReport(Run r, Path out) {
    assertEquals(Main.EXIT_PASS, r.exit(), r.console());
    assertTrue(Files.isRegularFile(out.resolve("staging.sqlite")), r.console());
    assertFalse(r.console().contains("event=report.written"), r.console());
    assertNoCanary(r.console());
  }

  /** As {@link CanaryTest#assertNoCanary}, for this class's temporary folder. */
  static void assertNoCanary(String raw) {
    String text = CanaryTest.withoutTimings(raw);
    for (String c : SyntheticMoney.CANARIES) {
      assertFalse(text.contains(c), "leaked canary fragment " + c + ":\n" + text);
    }
    assertFalse(text.contains(shared.toString()), "leaked a path:\n" + text);
  }

  @Test
  void extractWithNoReportMakesNoPrivateDirectoryOrReport() throws Exception {
    Path out = out();
    Run r =
        fork(tmp, "extract", "--no-report", "--money", money.toString(), "--out", out.toString());

    assertPublishedWithoutReport(r, out);
    assertFalse(Files.exists(tmp.resolve("private")), "the private directory was made");
    assertNoReportFile(tmp);
  }

  @Test
  void stageWithNoReportMakesNoPrivateDirectoryOrReport() throws Exception {
    Path out = out();
    Run raw = fork(tmp, "raw", "--money", money.toString(), "--out", out.toString());
    assertEquals(Main.EXIT_PASS, raw.exit(), raw.console());

    Run r = fork(tmp, "stage", "--out", out.toString(), "--no-report");

    assertPublishedWithoutReport(r, out);
    assertFalse(Files.exists(tmp.resolve("private")), "the private directory was made");
    assertNoReportFile(tmp);
  }

  private Path plantBalances() throws Exception {
    Path priv = CanaryTest.ownerOnlyDir(tmp.resolve("private"));
    Files.writeString(priv.resolve("money-balances.csv"), "1,98765.43\n2,-98765.43\n");
    return priv;
  }

  @Test
  void plantedBalancesFileIsReadWithoutTheFlag() throws Exception {
    plantBalances();

    Run r = fork(tmp, "extract", "--money", money.toString(), "--out", out().toString());

    assertTrue(r.console().contains("event=stage.balance_summary"), r.console());
    assertTrue(Files.isRegularFile(tmp.resolve("private").resolve("report.txt")), r.console());
  }

  @Test
  void plantedBalancesFileIsNotConsultedWithNoReport() throws Exception {
    Path priv = plantBalances();
    Path out = out();

    Run r =
        fork(tmp, "extract", "--money", money.toString(), "--out", out.toString(), "--no-report");

    assertPublishedWithoutReport(r, out);
    assertFalse(r.console().contains("event=stage.balance_summary"), r.console());
    assertFalse(r.console().contains("event=stage.balance "), r.console());
    assertFalse(r.console().contains("event=stage.check_input_encoding"), r.console());
    try (Stream<Path> s = Files.list(priv)) {
      assertEquals(List.of("money-balances.csv"), s.map(p -> p.getFileName().toString()).toList());
    }
  }

  private void assertUsageError(String reason, String... args) throws Exception {
    TestRun.Result r = TestRun.run(java.util.Map.of(), Faults.NONE, null, args);
    assertEquals(Main.EXIT_USAGE, r.exit(), r.console());
    assertTrue(r.console().contains("reason=" + reason), r.console());
    assertEquals("", r.stray(), "nothing may bypass the logger");
    assertNoCanary(r.all());
  }

  @Test
  void noReportWithPrivateIsAUsageErrorForExtract() throws Exception {
    String out = out().toString();
    String priv = tmp.resolve("p").toString();

    assertUsageError(
        "CONFLICTING_OPTIONS",
        "extract",
        "--money",
        money.toString(),
        "--out",
        out,
        "--private",
        priv,
        "--no-report");
    assertUsageError(
        "CONFLICTING_OPTIONS",
        "extract",
        "--no-report",
        "--money",
        money.toString(),
        "--out",
        out,
        "--private",
        priv);

    assertFalse(Files.exists(tmp.resolve("p")));
    assertFalse(Files.exists(Path.of(out).resolve("raw.sqlite")), "nothing ran");
  }

  @Test
  void noReportWithPrivateIsAUsageErrorForStage() throws Exception {
    assertUsageError(
        "CONFLICTING_OPTIONS",
        "stage",
        "--out",
        out().toString(),
        "--no-report",
        "--private",
        tmp.resolve("p").toString());
  }

  @Test
  void noReportIsAnUnknownOptionForRaw() throws Exception {
    assertUsageError(
        "UNKNOWN_OPTION",
        "raw",
        "--money",
        money.toString(),
        "--out",
        out().toString(),
        "--no-report");
  }

  @Test
  void noReportIsAnUnknownOptionForColumns() throws Exception {
    assertUsageError(
        "UNKNOWN_OPTION",
        "columns",
        "--raw",
        SyntheticMoney.FILE,
        "--tables",
        "TRN",
        "--no-report");
  }
}
