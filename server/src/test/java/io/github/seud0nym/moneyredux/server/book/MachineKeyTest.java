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
import java.util.List;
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

  private static byte[] only(MachineKey.Parsed parsed) {
    assertEquals(1, parsed.keys().size());
    assertEquals(0, parsed.linesWithout());
    return parsed.keys().getFirst();
  }

  private static void assertNoKey(int linesWithout, MachineKey.Parsed parsed) {
    assertEquals(0, parsed.keys().size());
    assertEquals(linesWithout, parsed.linesWithout());
  }

  private byte[] onlyKeyIn(Path file) {
    List<byte[]> keys = MachineKey.readAll(file, log);
    assertEquals(1, keys.size());
    return keys.getFirst();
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
    assertArrayEquals(key(), only(MachineKey.parseAndZero(text, text.length)));
  }

  @Test
  void parseAndZeroZeroesItsInputAfterAValidParse() {
    byte[] text = text(key()).getBytes(StandardCharsets.US_ASCII);
    byte[] parsed = only(MachineKey.parseAndZero(text, text.length));
    assertArrayEquals(key(), parsed);
    assertZero(text);
  }

  @Test
  void parseAndZeroZeroesItsInputAfterAnInvalidParse() {
    byte[] text = text(key()).getBytes(StandardCharsets.US_ASCII);
    text[text.length - 1] = (byte) (text[text.length - 1] == 'A' ? 'B' : 'A');
    assertNoKey(1, MachineKey.parseAndZero(text, text.length));
    assertZero(text);
  }

  @Test
  void parseAndZeroZeroesItsInputWhenACharacterIsNotAscii() {
    byte[] text = ("CANARY\u00e9" + text(key())).getBytes(StandardCharsets.UTF_8);
    assertNoKey(1, MachineKey.parseAndZero(text, text.length));
    assertZero(text);
  }

  @Test
  void parseAndZeroZeroesTheWholeArrayEvenBeyondTheLengthItIsGiven() {
    byte[] text = new byte[200];
    Arrays.fill(text, (byte) 'Z');
    byte[] shown = text(key()).getBytes(StandardCharsets.US_ASCII);
    System.arraycopy(shown, 0, text, 0, shown.length);
    assertArrayEquals(key(), only(MachineKey.parseAndZero(text, shown.length)));
    assertZero(text);
  }

  @Test
  void parseAndZeroOfNothingGivesNoKeyAndZeroesNothingToHarm() {
    byte[] empty = new byte[0];
    assertNoKey(0, MachineKey.parseAndZero(empty, 0));
    byte[] blanks = " \r\n\t".getBytes(StandardCharsets.US_ASCII);
    assertNoKey(0, MachineKey.parseAndZero(blanks, blanks.length));
    assertZero(blanks);
  }

  @Test
  void readTakesAValidFile() throws Exception {
    assertArrayEquals(key(), onlyKeyIn(file(text(key()))));
    assertEquals("", logged());
  }

  @Test
  void readAcceptsATrailingNewlineAndSurroundingWhitespace() throws Exception {
    assertArrayEquals(key(), onlyKeyIn(file(text(key()) + "\n")));
    assertArrayEquals(key(), onlyKeyIn(file(text(key()) + "\r\n")));
    assertArrayEquals(key(), onlyKeyIn(file("  \n" + text(key()) + " \t\n\n")));
  }

  @Test
  void readAcceptsAKeyWithoutItsDashes() throws Exception {
    assertArrayEquals(key(), onlyKeyIn(file(text(key()).replace("-", ""))));
  }

  @Test
  void readFollowsASymlinkToTheFile() throws Exception {
    Path real = file(text(key()));
    Path link = tmp.resolve("link.key");
    Files.createSymbolicLink(link, real);
    assertArrayEquals(key(), onlyKeyIn(link));
  }

  private void assertInvalidFile(String content) throws Exception {
    Path f = file(content);
    BookKeyException e = assertThrows(BookKeyException.class, () -> MachineKey.readAll(f, log));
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
        key(), onlyKeyIn(file(t + " ".repeat(MachineKey.MAX_FILE_BYTES - t.length()))));
  }

  @Test
  void readOfAMissingFileIsMachineKeyInvalidNotAnIoException() {
    BookKeyException e =
        assertThrows(
            BookKeyException.class, () -> MachineKey.readAll(tmp.resolve("missing.key"), log));
    assertEquals(BookKeyException.Reason.MACHINE_KEY_INVALID, e.reason());
    assertFalse(logged().contains(tmp.toString()));
  }

  @Test
  void readOfAFolderIsMachineKeyInvalid() {
    assertThrows(BookKeyException.class, () -> MachineKey.readAll(tmp, log));
  }

  @Test
  void twoMachineKeysDoNotShareTheirText() {
    assertNotEquals(text(MachineKey.create()), text(MachineKey.create()));
  }

  /** Another key than {@link #key()}. */
  private static byte[] secondKey() {
    byte[] k = key();
    k[0] ^= 1;
    return k;
  }

  @Test
  void readTakesAKeyBrokenOverLinesWhereverTheyBreak() throws Exception {
    String t = text(key());
    assertArrayEquals(key(), onlyKeyIn(file(t.replace("-", "\n"))));
    assertArrayEquals(key(), onlyKeyIn(file(t.substring(0, 7) + "\r\n\r\n \t" + t.substring(7))));
    assertEquals("", logged());
  }

  @Test
  void readTakesAKeyFromEachLineInTheFilesOrder() throws Exception {
    for (String end : List.of("\n", "\r\n", "\r", "\n\n \t\n")) {
      List<byte[]> keys =
          MachineKey.readAll(file(" " + text(secondKey()) + "\t" + end + text(key())), log);
      assertEquals(2, keys.size());
      assertArrayEquals(secondKey(), keys.get(0));
      assertArrayEquals(key(), keys.get(1));
    }
    assertEquals("", logged());
  }

  @Test
  void twoKeysOnOneLineAreNoKey() throws Exception {
    assertInvalidFile(text(key()) + " " + text(secondKey()));
    assertTrue(logged().contains("count=1"), logged());
  }

  @Test
  void linesWithoutAKeyAreCountedAndTheOthersReadWhateverBytesTheyHold() throws Exception {
    String t = text(key());
    byte[] text =
        ("CANARY\u00e9\n" + t + "\n\n# CANARY_NOTE\n" + text(secondKey()) + "\n" + t + "-AAAA")
            .getBytes(StandardCharsets.UTF_8);
    MachineKey.Parsed parsed = MachineKey.parseAndZero(text, text.length);
    assertEquals(3, parsed.linesWithout());
    assertEquals(2, parsed.keys().size());
    assertArrayEquals(key(), parsed.keys().get(0));
    assertArrayEquals(secondKey(), parsed.keys().get(1));
    assertZero(text);
  }
}
