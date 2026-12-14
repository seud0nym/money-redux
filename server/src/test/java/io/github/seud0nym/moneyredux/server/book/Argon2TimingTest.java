package io.github.seud0nym.moneyredux.server.book;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.seud0nym.moneyredux.common.log.Log;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class Argon2TimingTest {

  /** Cheap parameters, so the tests do not spend the default's 64 MiB per run. */
  private static final PasswordKey.Params CHEAP = new PasswordKey.Params(64, 1, 1);

  private ByteArrayOutputStream out;
  private Log log;

  @BeforeEach
  void setUp() {
    out = new ByteArrayOutputStream();
    log = Log.consoleOnly(new PrintStream(out, true, UTF_8));
  }

  private String logged() {
    return out.toString(UTF_8);
  }

  private static long count(String text, String code) {
    return text.lines().filter(l -> l.contains(code)).count();
  }

  @Test
  void timesTheGivenNumberOfRunsAndReportsColdWarmAndAVerdict() {
    assertEquals(0, Argon2Timing.run(new String[] {"3"}, log, CHEAP));
    String text = logged();
    assertEquals(1, count(text, "book.argon2_timing_started"));
    assertEquals(3, count(text, "book.argon2_timed"));
    assertEquals(1, count(text, "book.argon2_timing_result"));
    String started =
        text.lines()
            .filter(l -> l.contains("book.argon2_timing_started"))
            .findFirst()
            .orElseThrow();
    assertTrue(started.contains("memory_kib=64 "), started);
    assertTrue(started.contains("count=3"), started);
    String result =
        text.lines().filter(l -> l.contains("book.argon2_timing_result")).findFirst().orElseThrow();
    assertTrue(result.contains("cold_ms"), result);
    assertTrue(result.contains("warm_ms"), result);
    // 64 KiB with one pass takes well under the bar.
    assertTrue(result.contains("timing_verdict=UNDER_ONE_SECOND"), result);
  }

  @Test
  void aRunLogsOnlyItsOwnEventsWithNumberAndEnumFields() {
    assertEquals(0, Argon2Timing.run(new String[] {"2"}, log, CHEAP));
    List<String> lines = logged().lines().toList();
    assertEquals(4, lines.size(), logged());
    Pattern line =
        Pattern.compile(
            "ts=\\S+ level=INFO event=book\\.argon2_[a-z_]+( [a-z_]+=([0-9]+|[A-Z_]+))+");
    for (String l : lines) {
      assertTrue(line.matcher(l).matches(), l);
    }
  }

  @Test
  void withNoArgumentItTimesTheDefaultNumberOfRuns() {
    assertEquals(0, Argon2Timing.run(new String[0], log, CHEAP));
    assertEquals(Argon2Timing.DEFAULT_RUNS, count(logged(), "book.argon2_timed"));
  }

  @Test
  void oneRunHasNoWarmTime() {
    assertEquals(0, Argon2Timing.run(new String[] {"1"}, log, CHEAP));
    String result =
        logged()
            .lines()
            .filter(l -> l.contains("book.argon2_timing_result"))
            .findFirst()
            .orElseThrow();
    assertFalse(result.contains("warm_ms"), result);
  }

  @Test
  void aBadArgumentTimesNothingAndExitsWithTwo() {
    for (String[] args :
        new String[][] {
          {"0"}, {"51"}, {"-1"}, {"x"}, {"2.5"}, {"1", "2"}, {"9999"}, {"CANARY_ARG_4b1d"}
        }) {
      setUp();
      assertEquals(2, Argon2Timing.run(args, log, CHEAP), String.join(" ", args));
      String text = logged();
      assertEquals(1, count(text, "book.argon2_timing_usage"), text);
      assertEquals(0, count(text, "book.argon2_timed"), text);
      assertFalse(text.contains("CANARY_ARG_4b1d"), text);
    }
  }

  @Test
  void theVerdictIsOnTheFirstRunAgainstOneSecond() {
    assertEquals(Argon2Timing.Verdict.UNDER_ONE_SECOND, Argon2Timing.verdict(1000));
    assertEquals(Argon2Timing.Verdict.OVER_ONE_SECOND, Argon2Timing.verdict(1001));
  }

  @Test
  void theMedianTakesTheLowerMiddleForAnEvenCount() {
    assertEquals(5, Argon2Timing.median(new long[] {9, 5, 1}));
    assertEquals(2, Argon2Timing.median(new long[] {4, 2, 3, 1}));
    assertEquals(7, Argon2Timing.median(new long[] {7}));
  }
}
