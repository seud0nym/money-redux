package io.github.seud0nym.moneyredux.importer.mny.stage;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.importer.mny.Reason;
import io.github.seud0nym.moneyredux.importer.mny.Step;
import io.github.seud0nym.moneyredux.importer.mny.StepFailure;
import io.github.seud0nym.moneyredux.importer.mny.log.Code;
import io.github.seud0nym.moneyredux.importer.mny.log.Field;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Reads one of the private check input files (money-balances.csv, money-values.csv,
 * money-schedules.csv) as text. Files saved on Windows are often not plain UTF-8, so the reading is
 * tolerant: a UTF-8 byte-order mark is ignored, and a file that is not valid UTF-8 is read as
 * Windows-1252. The encoding chosen is logged (its name only). NUL characters, which some report
 * exports end with, are dropped.
 */
public final class CheckInput {

  /** Which check input a file is, for logging; never a name or path. */
  public enum Which {
    BALANCES,
    VALUES,
    SCHEDULES
  }

  /** The encoding a file was read as. */
  public enum Encoding {
    UTF_8,
    UTF_8_BOM,
    WINDOWS_1252
  }

  /** Reads the bytes of a file; a seam so a read failure can be tested. */
  @FunctionalInterface
  interface Bytes {
    byte[] read(Path file) throws IOException;
  }

  private CheckInput() {}

  static List<String> readLines(Path file, Which which, Log log) {
    return readLines(file, which, log, Files::readAllBytes);
  }

  /**
   * The lines of {@code file}. Fails with {@link Reason#CHECK_INPUT_UNREADABLE}, naming only which
   * input, if the file cannot be read.
   */
  static List<String> readLines(Path file, Which which, Log log, Bytes bytes) {
    byte[] data;
    try {
      data = bytes.read(file);
    } catch (IOException | RuntimeException e) {
      // Not wrapped: an IOException message can hold the path.
      throw StepFailure.of(Step.CHECK, Reason.CHECK_INPUT_UNREADABLE).checkInput(which);
    }
    Encoding enc = Encoding.UTF_8;
    int skip = 0;
    if (data.length >= 3
        && (data[0] & 0xFF) == 0xEF
        && (data[1] & 0xFF) == 0xBB
        && (data[2] & 0xFF) == 0xBF) {
      enc = Encoding.UTF_8_BOM;
      skip = 3;
    }
    String text;
    try {
      text =
          StandardCharsets.UTF_8
              .newDecoder()
              .onMalformedInput(CodingErrorAction.REPORT)
              .onUnmappableCharacter(CodingErrorAction.REPORT)
              .decode(ByteBuffer.wrap(data, skip, data.length - skip))
              .toString();
    } catch (CharacterCodingException e) {
      enc = Encoding.WINDOWS_1252;
      // The five bytes Windows-1252 leaves undefined become U+FFFD rather than failing the run.
      text =
          new String(
              data, skip, data.length - skip, java.nio.charset.Charset.forName("windows-1252"));
    }
    log.event(Code.STAGE_CHECK_INPUT_ENCODING)
        .with(Field.CHECK_INPUT, which)
        .with(Field.ENCODING, enc)
        .emit();
    return text.replace("\u0000", "").lines().toList();
  }
}
