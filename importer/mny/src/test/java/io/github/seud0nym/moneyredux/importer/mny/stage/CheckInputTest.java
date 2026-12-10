package io.github.seud0nym.moneyredux.importer.mny.stage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.importer.mny.Reason;
import io.github.seud0nym.moneyredux.importer.mny.StepFailure;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * The three check inputs are read tolerantly (#229): a byte-order mark is ignored, a file that is
 * not UTF-8 is read as Windows-1252, and a file that cannot be read fails with a typed code that
 * names the input. Synthetic data with canary strings only.
 */
class CheckInputTest {

  static final String CANARY_NAME = "CANARY_ACCOUNT_a21f";
  static final Charset WIN1252 = Charset.forName("windows-1252");
  static final LocalDate TODAY = LocalDate.of(2026, 12, 1);

  @TempDir Path dir;

  /** A log whose console output is captured. */
  record Captured(Log log, ByteArrayOutputStream out) {
    String text() {
      return out.toString(StandardCharsets.UTF_8);
    }
  }

  static Captured capture() {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    return new Captured(Log.consoleOnly(new PrintStream(out, true, StandardCharsets.UTF_8)), out);
  }

  static String fileName(CheckInput.Which w) {
    return switch (w) {
      case BALANCES -> BalanceCheck.FILE_NAME;
      case VALUES -> ValueCheck.FILE_NAME;
      case SCHEDULES -> ScheduleCheck.FILE_NAME;
    };
  }

  /** Runs the real check for {@code which} on the private dir. */
  Object runCheck(CheckInput.Which w, Log log) {
    if (w == CheckInput.Which.SCHEDULES) {
      return ScheduleCheck.read(dir, TODAY, new ArrayList<>(), log);
    }
    return BalanceCheck.run(
        dir, fileName(w), w, Map.of(1L, 12345L), Map.of(1L, CANARY_NAME + "é"), log);
  }

  @ParameterizedTest
  @EnumSource(CheckInput.Which.class)
  void byteOrderMarkIsIgnored(CheckInput.Which w) throws IOException {
    Files.write(dir.resolve(fileName(w)), ("﻿1,123.45\n").getBytes(StandardCharsets.UTF_8));
    Captured c = capture();
    Object r = runCheck(w, c.log());
    assertTrue(c.text().contains("UTF_8_BOM"), c.text());
    assertTrue(c.text().contains(w.name()), c.text());
    if (r instanceof BalanceCheck.Outcome o) {
      // The BOM is not part of the first field, so line 1 is read as account id 1.
      assertEquals(List.of(), o.badLines());
      assertEquals(12345L, o.byAccount().get(1L).moneyCents());
    }
  }

  @ParameterizedTest
  @EnumSource(CheckInput.Which.class)
  void windows1252FileIsReadAndTheChoiceIsLogged(CheckInput.Which w) throws IOException {
    // 0xE9 alone is malformed UTF-8; the account name below needs the Windows-1252 reading to
    // match the staged name.
    Files.write(
        dir.resolve(fileName(w)), ("1,123.45\n" + CANARY_NAME + "é,67.89\n").getBytes(WIN1252));
    Captured c = capture();
    Object r = runCheck(w, c.log());
    assertTrue(c.text().contains("WINDOWS_1252"), c.text());
    assertFalse(c.text().contains(CANARY_NAME), "no content may be logged");
    if (r instanceof BalanceCheck.Outcome o) {
      assertEquals(List.of(), o.badLines());
      // Line 2 matched the staged name (with its accent) and replaced line 1's amount.
      assertEquals(6789L, o.byAccount().get(1L).moneyCents());
    }
  }

  @ParameterizedTest
  @EnumSource(CheckInput.Which.class)
  void plainUtf8IsReadAsUtf8(CheckInput.Which w) throws IOException {
    Files.writeString(dir.resolve(fileName(w)), "1,123.45\n" + CANARY_NAME + "é,67.89\n");
    Captured c = capture();
    runCheck(w, c.log());
    assertTrue(c.text().contains("encoding=UTF_8"), c.text());
    assertFalse(c.text().contains("UTF_8_BOM"), c.text());
    assertFalse(c.text().contains("WINDOWS_1252"), c.text());
  }

  @ParameterizedTest
  @EnumSource(CheckInput.Which.class)
  void anUnreadableFileFailsWithATypedCodeNamingTheInput(CheckInput.Which w) {
    Path file = dir.resolve(fileName(w));
    StepFailure f =
        assertThrows(
            StepFailure.class,
            () ->
                CheckInput.readLines(
                    file,
                    w,
                    capture().log(),
                    p -> {
                      throw new IOException("boom " + p + " " + CANARY_NAME);
                    }));
    assertEquals(Reason.CHECK_INPUT_UNREADABLE, f.reason());
    Captured c = capture();
    f.log(c.log());
    String text = c.text();
    assertTrue(text.contains("CHECK_INPUT_UNREADABLE"), text);
    assertTrue(text.contains(w.name()), "names which input failed: " + text);
    assertFalse(text.contains(dir.toString()), "no path may be logged: " + text);
    assertFalse(text.contains(CANARY_NAME), "no content may be logged: " + text);
    assertFalse(text.contains("boom"), "no exception message may be logged: " + text);
    assertFalse(f.getMessage().contains(CANARY_NAME));
    assertNull(f.getCause());
  }

  @ParameterizedTest
  @EnumSource(CheckInput.Which.class)
  void aFileThatCannotBeOpenedIsAnUnreadableInput(CheckInput.Which w) {
    Path file = dir.resolve(fileName(w));
    StepFailure f =
        assertThrows(
            StepFailure.class,
            () ->
                CheckInput.readLines(
                    file,
                    w,
                    capture().log(),
                    p -> {
                      throw new AccessDeniedException(p.toString());
                    }));
    assertEquals(Reason.CHECK_INPUT_UNREADABLE, f.reason());
  }
}
