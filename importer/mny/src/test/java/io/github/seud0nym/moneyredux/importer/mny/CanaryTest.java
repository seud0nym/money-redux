package io.github.seud0nym.moneyredux.importer.mny;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.seud0nym.moneyredux.common.log.Exceptions;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.importer.mny.fixtures.SyntheticMoney;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;

/**
 * The canary test from docs/privacy-and-logging.md: run the whole pipeline, including a
 * deliberately triggered failure of every kind, and fail if any canary appears in console output,
 * stray System.out/err output, log files or exception text. Fault exceptions carry canaries in
 * their messages, as library and SQL errors would carry real values.
 */
class CanaryTest {

  static final String EX_MSG =
      SyntheticMoney.PAYEE + " " + SyntheticMoney.AMOUNT + " " + SyntheticMoney.FILE;
  static final Map<String, String> ENV = Map.of(Main.PASSWORD_ENV, SyntheticMoney.PASSWORD);

  @TempDir static Path tmp;
  static Path money;
  static final AtomicInteger seq = new AtomicInteger();

  @BeforeAll
  static void fixture() throws Exception {
    Log.silenceLibraryLogging();
    money = SyntheticMoney.create(tmp);
  }

  /** A fresh pair of output and log directories, both with canary names. */
  static Path[] dirs() throws IOException {
    Path base =
        Files.createDirectories(tmp.resolve(SyntheticMoney.DIR + "_run" + seq.incrementAndGet()));
    return new Path[] {Files.createDirectories(base.resolve("out")), base.resolve("logs")};
  }

  /**
   * The log with its timestamps and durations blanked. A duration is not data, but its digits can
   * coincide with a canary's (a slow run lasting {@code ms=1987} ms matched the canary digits
   * "1987"), so leak checks must not search them.
   */
  static String withoutTimings(String log) {
    // Only real log fields: ts= opens a log line, and ms= is a whole space-separated field, so
    // path text such as ".../ts=work/..." (where a leak would show) is left alone.
    return log.replaceAll("(?m)^ts=\\S+", "ts=").replaceAll("(?<=\\s)ms=\\d+(?=\\s|$)", "ms=");
  }

  static void assertNoCanary(String rawText) {
    String text = withoutTimings(rawText);
    for (String c : SyntheticMoney.CANARIES) {
      assertFalse(text.contains(c), "leaked canary fragment " + c + ":\n" + text);
    }
    assertFalse(text.contains(tmp.toString()), "leaked a path:\n" + text);
  }

  static TestRun.Result runRaw(Faults faults) throws Exception {
    Path[] d = dirs();
    return TestRun.run(
        ENV,
        faults,
        d[1],
        "raw",
        "--money",
        money.toString(),
        "--out",
        d[0].toString(),
        "--logs",
        d[1].toString());
  }

  record Scenario(String name, int exit, String expect, ThrowingSupplier run) {}

  interface ThrowingSupplier {
    TestRun.Result get() throws Exception;
  }

  static Faults throwAt(Faults.Point point, Throwable t) {
    return new Faults() {
      @Override
      public void at(Point p, int tableNo, long row) throws Exception {
        boolean rowPoint = p == Point.READ_ROW || p == Point.WRITE_ROW;
        if (p == point && (!rowPoint || (tableNo == SyntheticMoney.TRN_TABLE_NO && row == 1234))) {
          if (t instanceof Exception e) {
            throw e;
          }
          throw (Error) t;
        }
      }
    };
  }

  static Step stepFor(Faults.Point p) {
    return switch (p) {
      case AFTER_COPY -> Step.COPY;
      case AFTER_OPEN -> Step.OPEN;
      case READ_ROW -> Step.READ_TABLE;
      case WRITE_ROW -> Step.WRITE_RAW;
      case BEFORE_VERIFY -> Step.VERIFY;
      case BEFORE_PUBLISH -> Step.PUBLISH;
    };
  }

  static List<Scenario> scenarios() throws Exception {
    List<Scenario> s = new ArrayList<>();
    s.add(
        new Scenario(
            "success", Main.EXIT_PASS, "event=run.done result=PASS", () -> runRaw(Faults.NONE)));

    s.add(
        new Scenario(
            "no args",
            Main.EXIT_USAGE,
            "reason=NO_COMMAND",
            () -> TestRun.run(ENV, Faults.NONE, null)));
    s.add(
        new Scenario(
            "unknown command",
            Main.EXIT_USAGE,
            "reason=UNKNOWN_COMMAND",
            () -> TestRun.run(ENV, Faults.NONE, null, SyntheticMoney.PAYEE)));
    s.add(
        new Scenario(
            "unknown option",
            Main.EXIT_USAGE,
            "reason=UNKNOWN_OPTION",
            () ->
                TestRun.run(
                    ENV,
                    Faults.NONE,
                    null,
                    "raw",
                    "--" + SyntheticMoney.MEMO,
                    SyntheticMoney.FILE)));
    s.add(
        new Scenario(
            "missing value",
            Main.EXIT_USAGE,
            "reason=MISSING_VALUE",
            () -> TestRun.run(ENV, Faults.NONE, null, "raw", "--money")));
    s.add(
        new Scenario(
            "duplicate option",
            Main.EXIT_USAGE,
            "reason=DUPLICATE_OPTION",
            () ->
                TestRun.run(
                    ENV,
                    Faults.NONE,
                    null,
                    "raw",
                    "--money",
                    SyntheticMoney.FILE,
                    "--money",
                    SyntheticMoney.FILE)));
    s.add(
        new Scenario(
            "missing option",
            Main.EXIT_USAGE,
            "reason=MISSING_OPTION",
            () -> TestRun.run(ENV, Faults.NONE, null, "raw", "--money", money.toString())));

    s.add(
        new Scenario(
            "missing money file",
            Main.EXIT_FAILURE,
            "step=COPY reason=SOURCE_NOT_A_FILE",
            () -> {
              Path[] d = dirs();
              return TestRun.run(
                  ENV,
                  Faults.NONE,
                  d[1],
                  "raw",
                  "--money",
                  money.resolveSibling("x_" + money.getFileName()).toString(),
                  "--out",
                  d[0].toString(),
                  "--logs",
                  d[1].toString());
            }));
    s.add(
        new Scenario(
            "corrupt money file",
            Main.EXIT_FAILURE,
            "step=OPEN reason=EXCEPTION exception=",
            () -> {
              Path[] d = dirs();
              Path bad = d[0].resolveSibling(SyntheticMoney.FILE);
              Files.writeString(bad, EX_MSG.repeat(400), StandardCharsets.UTF_8);
              return TestRun.run(
                  ENV,
                  Faults.NONE,
                  d[1],
                  "raw",
                  "--money",
                  bad.toString(),
                  "--out",
                  d[0].toString(),
                  "--logs",
                  d[1].toString());
            }));
    s.add(
        new Scenario(
            "out dir missing",
            Main.EXIT_FAILURE,
            "step=ARGS reason=OUT_DIR_NOT_A_DIRECTORY",
            () -> {
              Path[] d = dirs();
              return TestRun.run(
                  ENV,
                  Faults.NONE,
                  d[1],
                  "raw",
                  "--money",
                  money.toString(),
                  "--out",
                  d[0].resolve(SyntheticMoney.DIR).toString(),
                  "--logs",
                  d[1].toString());
            }));
    s.add(
        new Scenario(
            "logs path is a file",
            Main.EXIT_FAILURE,
            "step=LOG_SETUP reason=EXCEPTION",
            () -> {
              Path[] d = dirs();
              Files.writeString(d[1], EX_MSG);
              return TestRun.run(
                  ENV,
                  Faults.NONE,
                  null,
                  "raw",
                  "--money",
                  money.toString(),
                  "--out",
                  d[0].toString(),
                  "--logs",
                  d[1].toString());
            }));

    for (Faults.Point p : Faults.Point.values()) {
      for (Throwable t :
          List.of(
              new IOException(EX_MSG),
              new IllegalStateException(EX_MSG, new java.sql.SQLException(EX_MSG)),
              new OutOfMemoryError(EX_MSG))) {
        s.add(
            new Scenario(
                "fault " + p + " " + t.getClass().getSimpleName(),
                t instanceof OutOfMemoryError ? Main.EXIT_OUT_OF_MEMORY : Main.EXIT_FAILURE,
                "event=run.failed step="
                    + stepFor(p)
                    + " reason=EXCEPTION exception="
                    + t.getClass().getName(),
                () -> runRaw(throwAt(p, t))));
      }
    }

    s.add(
        new Scenario(
            "extract success",
            Main.EXIT_PASS,
            "event=stage.verified mismatches=0 checks_failed=0" + " result=PASS",
            () -> {
              Path[] d = dirs();
              return TestRun.run(
                  ENV,
                  Faults.NONE,
                  d[1],
                  "extract",
                  "--money",
                  money.toString(),
                  "--out",
                  d[0].toString(),
                  "--logs",
                  d[1].toString(),
                  "--private",
                  d[0].resolve("p").toString());
            }));
    s.add(
        new Scenario(
            "stage: missing column",
            Main.EXIT_FAILURE,
            "reason=MISSING_COLUMN",
            () ->
                stageAltered(
                    "ALTER TABLE PAY RENAME COLUMN szFull TO szOther",
                    "UPDATE _raw_column SET name = 'szOther' WHERE name = 'szFull'"
                        + " AND table_no = (SELECT table_no FROM _raw_table WHERE name = 'PAY')")));
    s.add(
        new Scenario(
            "stage: unknown account type",
            Main.EXIT_FAILURE,
            "reason=UNKNOWN_ACCOUNT_TYPE",
            () -> stageAltered("UPDATE ACCT SET at = 42 WHERE hacct = 1")));
    s.add(
        new Scenario(
            "stage: fractional cents",
            Main.EXIT_FAILURE,
            "reason=AMOUNT_NOT_WHOLE_CENTS",
            () -> stageAltered("UPDATE ACCT SET amtOpen = '98765.4321' WHERE hacct = 1")));
    s.add(
        new Scenario(
            "stage: duplicate id",
            Main.EXIT_FAILURE,
            "reason=DUPLICATE_ID",
            () ->
                stageAltered(
                    "INSERT INTO PAY (hpay, szFull) VALUES (1, '" + SyntheticMoney.PAYEE + "')")));
    s.add(
        new Scenario(
            "stage: unparseable amount",
            Main.EXIT_FAILURE,
            "reason=AMOUNT_NOT_WHOLE_CENTS",
            () ->
                stageAltered(
                    "UPDATE ACCT SET amtOpen = '" + SyntheticMoney.MEMO + "' WHERE hacct = 1")));
    s.add(
        new Scenario(
            "stage: old raw format",
            Main.EXIT_FAILURE,
            "reason=RAW_FORMAT_UNSUPPORTED",
            () -> stageAltered("UPDATE _raw_meta SET value = '1' WHERE key = 'format_version'")));
    s.add(
        new Scenario(
            "stage: corrupt raw",
            Main.EXIT_FAILURE,
            "step=READ_RAW reason=EXCEPTION",
            () -> {
              Path[] d = dirs();
              Path raw = d[0].resolve(SyntheticMoney.FILE + ".sqlite");
              Files.writeString(raw, EX_MSG.repeat(200));
              return TestRun.run(
                  ENV,
                  Faults.NONE,
                  d[1],
                  "stage",
                  "--raw",
                  raw.toString(),
                  "--out",
                  d[0].toString(),
                  "--logs",
                  d[1].toString(),
                  "--private",
                  d[0].resolve("p").toString());
            }));

    s.add(
        new Scenario(
            "columns: unknown table",
            Main.EXIT_FAILURE,
            "reason=UNKNOWN_TABLE",
            () -> {
              Path[] d = dirs();
              TestRun.Result raw =
                  TestRun.run(
                      ENV,
                      Faults.NONE,
                      null,
                      "raw",
                      "--money",
                      money.toString(),
                      "--out",
                      d[0].toString(),
                      "--logs",
                      d[0].resolve("rawlogs").toString());
              assertEquals(Main.EXIT_PASS, raw.exit());
              return TestRun.run(
                  ENV,
                  Faults.NONE,
                  d[1],
                  "columns",
                  "--raw",
                  d[0].resolve("raw.sqlite").toString(),
                  "--tables",
                  "TRN," + SyntheticMoney.PAYEE,
                  "--logs",
                  d[1].toString());
            }));
    s.add(
        new Scenario(
            "columns: all fixture tables",
            Main.EXIT_PASS,
            "event=columns.column",
            () -> {
              Path[] d = dirs();
              TestRun.Result raw =
                  TestRun.run(
                      ENV,
                      Faults.NONE,
                      null,
                      "raw",
                      "--money",
                      money.toString(),
                      "--out",
                      d[0].toString(),
                      "--logs",
                      d[0].resolve("rawlogs").toString());
              assertEquals(Main.EXIT_PASS, raw.exit());
              return TestRun.run(
                  ENV,
                  Faults.NONE,
                  d[1],
                  "columns",
                  "--raw",
                  d[0].resolve("raw.sqlite").toString(),
                  "--tables",
                  "ACCT,CAT,PAY,TRN,TRN_SPLIT,TRN_XFER,EMPTY_TBL,CT,PGM,AWD",
                  "--logs",
                  d[1].toString());
            }));
    s.add(
        new Scenario(
            "balances with canary input",
            Main.EXIT_PASS,
            "event=stage.balance_summary",
            () -> {
              Path[] d = dirs();
              Path priv = ownerOnlyDir(d[0].resolve("p"));
              Files.writeString(
                  priv.resolve("money-balances.csv"),
                  "1,98765.43\n"
                      + SyntheticMoney.ACCOUNT
                      + ",-98765.43\n"
                      + SyntheticMoney.PAYEE
                      + ",1.00\n2,"
                      + SyntheticMoney.MEMO
                      + "\n");
              return TestRun.run(
                  ENV,
                  Faults.NONE,
                  d[1],
                  "extract",
                  "--money",
                  money.toString(),
                  "--out",
                  d[0].toString(),
                  "--logs",
                  d[1].toString(),
                  "--private",
                  priv.toString());
            }));
    s.add(
        new Scenario(
            "values with canary input",
            Main.EXIT_PASS,
            "event=stage.qty_rule",
            () -> {
              Path[] d = dirs();
              Path priv = ownerOnlyDir(d[0].resolve("p"));
              Files.writeString(
                  priv.resolve("money-values.csv"),
                  "6,98765.43\n\""
                      + SyntheticMoney.SECURITY
                      + "\",1.00\n1,"
                      + SyntheticMoney.MEMO
                      + "\n");
              return TestRun.run(
                  ENV,
                  Faults.NONE,
                  d[1],
                  "extract",
                  "--money",
                  money.toString(),
                  "--out",
                  d[0].toString(),
                  "--logs",
                  d[1].toString(),
                  "--private",
                  priv.toString());
            }));
    s.add(
        new Scenario(
            "schedule check with canary input",
            Main.EXIT_PASS,
            "event=stage.schedule_date_rule",
            () -> {
              Path[] d = dirs();
              Path priv = ownerOnlyDir(d[0].resolve("p"));
              Files.writeString(
                  priv.resolve("money-schedules.csv"),
                  "4,15/1/2099,98765.43\n5,"
                      + SyntheticMoney.MEMO
                      + "\n"
                      + SyntheticMoney.PAYEE
                      + ",1/1\n");
              return TestRun.run(
                  ENV,
                  Faults.NONE,
                  d[1],
                  "extract",
                  "--money",
                  money.toString(),
                  "--out",
                  d[0].toString(),
                  "--logs",
                  d[1].toString(),
                  "--private",
                  priv.toString());
            }));
    s.add(
        new Scenario(
            "balances file in Windows-1252 with canary input",
            Main.EXIT_PASS,
            "encoding=WINDOWS_1252",
            () -> {
              Path[] d = dirs();
              Path priv = ownerOnlyDir(d[0].resolve("p"));
              // 0xE9 is "é" in Windows-1252 and malformed UTF-8.
              byte[] head = "1,98765.43\n".getBytes(StandardCharsets.ISO_8859_1);
              byte[] tail =
                  (SyntheticMoney.ACCOUNT + "é,-98765.43\n")
                      .getBytes(java.nio.charset.Charset.forName("windows-1252"));
              byte[] all = new byte[head.length + tail.length];
              System.arraycopy(head, 0, all, 0, head.length);
              System.arraycopy(tail, 0, all, head.length, tail.length);
              Files.write(priv.resolve("money-balances.csv"), all);
              return TestRun.run(
                  ENV,
                  Faults.NONE,
                  d[1],
                  "extract",
                  "--money",
                  money.toString(),
                  "--out",
                  d[0].toString(),
                  "--logs",
                  d[1].toString(),
                  "--private",
                  priv.toString());
            }));
    s.add(
        new Scenario(
            "values file with a byte-order mark and canary input",
            Main.EXIT_PASS,
            "encoding=UTF_8_BOM",
            () -> {
              Path[] d = dirs();
              Path priv = ownerOnlyDir(d[0].resolve("p"));
              Files.writeString(
                  priv.resolve("money-values.csv"),
                  "﻿6,98765.43\n\"" + SyntheticMoney.SECURITY + "\",1.00\n");
              return TestRun.run(
                  ENV,
                  Faults.NONE,
                  d[1],
                  "extract",
                  "--money",
                  money.toString(),
                  "--out",
                  d[0].toString(),
                  "--logs",
                  d[1].toString(),
                  "--private",
                  priv.toString());
            }));
    s.add(
        new Scenario(
            "schedules report with canary payee",
            Main.EXIT_PASS,
            "event=stage.schedule_report ",
            () -> {
              Path[] d = dirs();
              Path priv = ownerOnlyDir(d[0].resolve("p"));
              Files.writeString(
                  priv.resolve("money-schedules.csv"),
                  "Scheduled Bills\n\nDate,Frequency,Payee,Account,Category,Amount\n"
                      + "2099-01-15,Monthly,"
                      + SyntheticMoney.PAYEE
                      + ","
                      + SyntheticMoney.ACCOUNT
                      + ",Bills,-98765.4300\n");
              return TestRun.run(
                  ENV,
                  Faults.NONE,
                  d[1],
                  "extract",
                  "--money",
                  money.toString(),
                  "--out",
                  d[0].toString(),
                  "--logs",
                  d[1].toString(),
                  "--private",
                  priv.toString());
            }));
    s.add(
        new Scenario(
            "stage: broken transfer check",
            Main.EXIT_VERIFY_FAILED,
            "check=v_chk_transfers rows=2",
            () -> stageAltered("UPDATE TRN SET amt = '98765.4300' WHERE htrn = 3011")));

    s.add(
        new Scenario(
            "stage: split mismatch remainder",
            Main.EXIT_PASS,
            "event=stage.split_mismatch",
            () -> stageAltered(TransactionStageTest.SPLIT_MISMATCH_SQL)));

    s.add(
        new Scenario(
            "stage: due schedule explains a balance",
            Main.EXIT_PASS,
            "event=stage.schedule_candidate id=1 schedule_id=5",
            () -> {
              Map<Long, Long> e = TransactionStageTest.expectedBalances();
              return stageAlteredWithBalances(
                  "1,"
                      + java.math.BigDecimal.valueOf(e.get(1L) - 25000, 2)
                      + "\n2,"
                      + java.math.BigDecimal.valueOf(e.get(2L) + 25000, 2)
                      + "\n",
                  "UPDATE BILL SET dt = '"
                      + java.time.LocalDate.now().minusDays(1)
                      + "T00:00:00' WHERE hbill = 5");
            }));

    s.add(
        new Scenario(
            "lost row",
            Main.EXIT_VERIFY_FAILED,
            "event=raw.discarded reason=COUNT_MISMATCH",
            () ->
                runRaw(
                    new Faults() {
                      @Override
                      public boolean dropRow(int tableNo, long row) {
                        return tableNo == 1 && row == 0;
                      }
                    })));
    return s;
  }

  /** Archives the fixture, alters the raw copy with SQL, then runs stage on it. */
  static TestRun.Result stageAltered(String... sql) throws Exception {
    return stageAlteredWithBalances(null, sql);
  }

  /** As {@link #stageAltered}, with {@code balances} (if not null) as money-balances.csv. */
  static TestRun.Result stageAlteredWithBalances(String balances, String... sql) throws Exception {
    Path[] d = dirs();
    if (balances != null) {
      Files.writeString(ownerOnlyDir(d[0].resolve("p")).resolve("money-balances.csv"), balances);
    }
    TestRun.Result r =
        TestRun.run(
            ENV,
            Faults.NONE,
            null,
            "raw",
            "--money",
            money.toString(),
            "--out",
            d[0].toString(),
            "--logs",
            d[0].resolve("rawlogs").toString());
    assertEquals(Main.EXIT_PASS, r.exit(), r.console());
    Path raw = d[0].resolve("raw.sqlite");
    try (java.sql.Connection c = java.sql.DriverManager.getConnection("jdbc:sqlite:" + raw);
        java.sql.Statement st = c.createStatement()) {
      for (String q : sql) {
        st.execute(q);
      }
    }
    return TestRun.run(
        ENV,
        Faults.NONE,
        d[1],
        "stage",
        "--raw",
        raw.toString(),
        "--out",
        d[0].toString(),
        "--logs",
        d[1].toString(),
        "--private",
        d[0].resolve("p").toString());
  }

  @TestFactory
  List<DynamicTest> noCanaryInAnyOutput() throws Exception {
    List<DynamicTest> tests = new ArrayList<>();
    for (Scenario sc : scenarios()) {
      tests.add(
          DynamicTest.dynamicTest(
              sc.name(),
              () -> {
                TestRun.Result r = sc.run().get();
                assertNoCanary(r.all());
                assertEquals(sc.exit(), r.exit(), r.console());
                assertTrue(
                    r.console().contains(sc.expect()),
                    "expected '" + sc.expect() + "' in:\n" + r.console());
                assertEquals("", r.stray(), "nothing may bypass the logger");
              }));
    }
    return tests;
  }

  @Test
  void stepFailureTextNeverCarriesTheOriginalMessage() {
    StepFailure f =
        StepFailure.wrap(Step.OPEN, new IllegalStateException(EX_MSG, new IOException(EX_MSG)));
    assertNoCanary(f.getMessage());
    assertNoCanary(f.toString());
    assertNoCanary(String.valueOf(f.getCause()));
    java.io.StringWriter sw = new java.io.StringWriter();
    f.printStackTrace(new java.io.PrintWriter(sw));
    assertNoCanary(sw.toString());
    assertEquals("java.lang.IllegalStateException>java.io.IOException", Exceptions.classChain(f));
  }

  /**
   * The importer refuses a private directory that anyone but the owner can access, so tests create
   * it owner-only (0700, or an owner-only ACL on Windows).
   */
  static Path ownerOnlyDir(Path dir) throws java.io.IOException {
    Path created = Files.createDirectories(dir);
    io.github.seud0nym.moneyredux.common.fs.OwnerOnly.restrict(created);
    return created;
  }
}
