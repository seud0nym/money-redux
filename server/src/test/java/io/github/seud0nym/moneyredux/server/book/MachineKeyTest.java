package io.github.seud0nym.moneyredux.server.book;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.seud0nym.moneyredux.common.log.Log;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The machine key's text form and file (issue #273). Synthetic keys only. */
class MachineKeyTest {

  private static final String CANARY_DIR = "CANARY_MK_DIR_2f8b";

  @TempDir Path tmp;

  private final ByteArrayOutputStream logBuffer = new ByteArrayOutputStream();
  private final Log log = Log.consoleOnly(new PrintStream(logBuffer, true, StandardCharsets.UTF_8));

  private static byte[] key() {
    byte[] k = new byte[32];
    for (int i = 0; i < k.length; i++) {
      k[i] = (byte) (0x30 + i);
    }
    return k;
  }

  private static String text(byte[] key) {
    return new String(MachineKey.format(key));
  }

  private Path file(String content) throws Exception {
    Path dir = Files.createDirectories(tmp.resolve(CANARY_DIR));
    Path f = dir.resolve("book.key");
    Files.write(f, content.getBytes(StandardCharsets.UTF_8));
    return f;
  }

  private static void assertZero(byte[] a) {
    for (byte b : a) {
      assertEquals(0, b);
    }
  }

  private String logged() {
    return logBuffer.toString(StandardCharsets.UTF_8);
  }

  @Test
  void aNewMachineKeyIs32BytesAndDiffersEachTime() {
    byte[] a = MachineKey.create();
    byte[] b = MachineKey.create();
    assertEquals(32, a.length);
    assertEquals(32, b.length);
    assertFalse(Arrays.equals(a, b));
  }

  @Test
  void theTextFormIs14GroupsOfFourAndReadsBackToTheKey() {
    String t = text(key());
    assertTrue(t.matches("([0-9A-HJKMNP-TV-Z]{4}-){13}[0-9A-HJKMNP-TV-Z]{4}"), t);
    byte[] text = t.getBytes(StandardCharsets.US_ASCII);
    assertArrayEquals(key(), MachineKey.parseAndZero(text, text.length));
  }

  @Test
  void parseAndZeroZeroesItsInputAfterAValidParse() {
    byte[] text = text(key()).getBytes(StandardCharsets.US_ASCII);
    byte[] parsed = MachineKey.parseAndZero(text, text.length);
    assertArrayEquals(key(), parsed);
    assertZero(text);
  }

  @Test
  void parseAndZeroZeroesItsInputAfterAnInvalidParse() {
    byte[] text = text(key()).getBytes(StandardCharsets.US_ASCII);
    text[text.length - 1] = (byte) (text[text.length - 1] == 'A' ? 'B' : 'A');
    BookKeyException e =
        assertThrows(BookKeyException.class, () -> MachineKey.parseAndZero(text, text.length));
    assertEquals(BookKeyException.Reason.MACHINE_KEY_INVALID, e.reason());
    assertZero(text);
  }

  @Test
  void parseAndZeroZeroesItsInputWhenACharacterIsNotAscii() {
    byte[] text = ("CANARY\u00e9" + text(key())).getBytes(StandardCharsets.UTF_8);
    assertThrows(BookKeyException.class, () -> MachineKey.parseAndZero(text, text.length));
    assertZero(text);
  }

  @Test
  void parseAndZeroZeroesTheWholeArrayEvenBeyondTheLengthItIsGiven() {
    byte[] text = new byte[200];
    Arrays.fill(text, (byte) 'Z');
    byte[] shown = text(key()).getBytes(StandardCharsets.US_ASCII);
    System.arraycopy(shown, 0, text, 0, shown.length);
    assertArrayEquals(key(), MachineKey.parseAndZero(text, shown.length));
    assertZero(text);
  }

  @Test
  void parseAndZeroOfNothingIsInvalidAndZeroesNothingToHarm() {
    byte[] empty = new byte[0];
    assertThrows(BookKeyException.class, () -> MachineKey.parseAndZero(empty, 0));
    byte[] blanks = " \r\n\t".getBytes(StandardCharsets.US_ASCII);
    BookKeyException e =
        assertThrows(BookKeyException.class, () -> MachineKey.parseAndZero(blanks, blanks.length));
    assertEquals(BookKeyException.Reason.MACHINE_KEY_INVALID, e.reason());
    assertZero(blanks);
  }

  @Test
  void readTakesAValidFile() throws Exception {
    assertArrayEquals(key(), MachineKey.read(file(text(key())), log));
    assertEquals("", logged());
  }

  @Test
  void readAcceptsATrailingNewlineAndSurroundingWhitespace() throws Exception {
    assertArrayEquals(key(), MachineKey.read(file(text(key()) + "\n"), log));
    assertArrayEquals(key(), MachineKey.read(file(text(key()) + "\r\n"), log));
    assertArrayEquals(key(), MachineKey.read(file("  \n" + text(key()) + " \t\n\n"), log));
  }

  @Test
  void readAcceptsAKeyWithoutItsDashes() throws Exception {
    assertArrayEquals(key(), MachineKey.read(file(text(key()).replace("-", "")), log));
  }

  @Test
  void readFollowsASymlinkToTheFile() throws Exception {
    Path real = file(text(key()));
    Path link = tmp.resolve("link.key");
    Files.createSymbolicLink(link, real);
    assertArrayEquals(key(), MachineKey.read(link, log));
  }

  private void assertInvalidFile(String content) throws Exception {
    Path f = file(content);
    BookKeyException e = assertThrows(BookKeyException.class, () -> MachineKey.read(f, log));
    assertEquals(BookKeyException.Reason.MACHINE_KEY_INVALID, e.reason());
  }

  @Test
  void readOfGarbageIsMachineKeyInvalidAndLogsUnlockFailedWithoutTheContentOrPath()
      throws Exception {
    assertInvalidFile("CANARY_GARBAGE_NOT_A_KEY");
    assertTrue(logged().contains("book.unlock_failed"), logged());
    assertFalse(logged().contains("CANARY_GARBAGE"));
    assertFalse(logged().contains(CANARY_DIR));
  }

  @Test
  void readOfAnEmptyFileIsMachineKeyInvalid() throws Exception {
    assertInvalidFile("");
  }

  @Test
  void readOfAKeyWithABadChecksumIsMachineKeyInvalid() throws Exception {
    String t = text(key());
    char last = t.charAt(t.length() - 1);
    assertInvalidFile(t.substring(0, t.length() - 1) + (last == 'A' ? 'B' : 'A'));
  }

  @Test
  void readOfAKeyFollowedByExtraCharactersIsMachineKeyInvalid() throws Exception {
    assertInvalidFile(text(key()) + "-AAAA");
  }

  @Test
  void readOfAnOversizedFileIsMachineKeyInvalid() throws Exception {
    assertInvalidFile(text(key()) + " ".repeat(MachineKey.MAX_FILE_BYTES));
  }

  @Test
  void readOfAFileOfExactlyTheMaximumSizeIsStillRead() throws Exception {
    String t = text(key());
    assertArrayEquals(
        key(), MachineKey.read(file(t + " ".repeat(MachineKey.MAX_FILE_BYTES - t.length())), log));
  }

  @Test
  void readOfAMissingFileIsMachineKeyInvalidNotAnIoException() {
    BookKeyException e =
        assertThrows(
            BookKeyException.class, () -> MachineKey.read(tmp.resolve("missing.key"), log));
    assertEquals(BookKeyException.Reason.MACHINE_KEY_INVALID, e.reason());
    assertFalse(logged().contains(tmp.toString()));
  }

  @Test
  void readOfAFolderIsMachineKeyInvalid() {
    assertThrows(BookKeyException.class, () -> MachineKey.read(tmp, log));
  }

  @Test
  void twoMachineKeysDoNotShareTheirText() {
    assertNotEquals(text(MachineKey.create()), text(MachineKey.create()));
  }
}
