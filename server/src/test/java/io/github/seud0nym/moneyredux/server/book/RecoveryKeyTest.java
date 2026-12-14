package io.github.seud0nym.moneyredux.server.book;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * The recovery key: the 32-byte data key in Crockford base32 with a 4-character checksum, and its
 * hex form (docs/schema-design.md D18.2). Synthetic keys only.
 */
class RecoveryKeyTest {

  private static final String ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";

  /** A synthetic data key: bytes 0xA0 + i. */
  private static byte[] key() {
    byte[] k = new byte[32];
    for (int i = 0; i < k.length; i++) {
      k[i] = (byte) (0xA0 + i);
    }
    return k;
  }

  private static String formatted(byte[] k) {
    return new String(RecoveryKey.format(k));
  }

  private static String bare(byte[] k) {
    return formatted(k).replace("-", "");
  }

  private static void assertInvalid(String text) {
    BookKeyException e = assertThrows(BookKeyException.class, () -> RecoveryKey.parse(text));
    assertEquals(BookKeyException.Reason.RECOVERY_KEY_INVALID, e.reason());
  }

  @Test
  void theFormIs14GroupsOfFourUppercaseCrockfordCharactersJoinedByDashes() {
    String text = formatted(key());
    String[] groups = text.split("-", -1);
    assertEquals(14, groups.length);
    for (String g : groups) {
      assertEquals(4, g.length());
    }
    assertEquals(56, text.replace("-", "").length());
    for (char c : text.replace("-", "").toCharArray()) {
      assertTrue(ALPHABET.indexOf(c) >= 0, "character " + c + " is in the Crockford alphabet");
    }
  }

  @Test
  void allOnesBytesEncodeAs51ZsThenGBecauseOfTheFourZeroPadBits() {
    byte[] ones = new byte[32];
    Arrays.fill(ones, (byte) 0xFF);
    // 256 bits = 51 groups of 5 (all 1) + 1 bit, padded with 4 zero bits: 10000 = G.
    assertEquals("ZZZZ".repeat(12) + "ZZZG", bare(ones).substring(0, 52));
  }

  @Test
  void allZeroBytesEncodeAs52ZeroCharacters() {
    assertEquals("0".repeat(52), bare(new byte[32]).substring(0, 52));
  }

  @Test
  void aKeyParsesBackToTheSameBytes() {
    assertArrayEquals(key(), RecoveryKey.parse(formatted(key())));
    byte[] zeros = new byte[32];
    assertArrayEquals(zeros, RecoveryKey.parse(formatted(zeros)));
    byte[] ones = new byte[32];
    Arrays.fill(ones, (byte) 0xFF);
    assertArrayEquals(ones, RecoveryKey.parse(formatted(ones)));
  }

  @Test
  void parseIgnoresCaseSpacesAndDashes() {
    String text = formatted(key());
    assertArrayEquals(key(), RecoveryKey.parse(text.toLowerCase()));
    assertArrayEquals(key(), RecoveryKey.parse(text.replace('-', ' ')));
    assertArrayEquals(key(), RecoveryKey.parse(text.replace("-", "")));
    assertArrayEquals(key(), RecoveryKey.parse("  " + text.replace("-", " - ") + "\n"));
  }

  @Test
  void parseReadsILAndOAsTheDigitsTheyLookLike() {
    byte[] zeros = new byte[32];
    String zeroText = formatted(zeros);
    assertArrayEquals(zeros, RecoveryKey.parse(zeroText.replace('0', 'O')));
    assertArrayEquals(zeros, RecoveryKey.parse(zeroText.replace('0', 'o')));

    // Bytes 08 42 10 84 21 are eight 5-bit groups of 00001: the characters are 1s.
    byte[] k = key();
    System.arraycopy(new byte[] {0x08, 0x42, 0x10, (byte) 0x84, 0x21}, 0, k, 0, 5);
    String text = formatted(k);
    assertTrue(text.startsWith("1111-1111-"));
    for (char alias : new char[] {'I', 'i', 'L', 'l'}) {
      assertArrayEquals(k, RecoveryKey.parse(text.replace('1', alias)));
    }
  }

  @Test
  void aKeyOfTheWrongLengthIsRefused() {
    String text = bare(key());
    assertInvalid("");
    assertInvalid("   ");
    assertInvalid(text.substring(0, 55));
    assertInvalid(text.substring(0, 52));
    assertInvalid(text + "0");
    assertInvalid(text + text);
  }

  @Test
  void aCharacterOutsideTheAlphabetIsRefused() {
    String text = bare(key());
    assertInvalid("U" + text.substring(1));
    assertInvalid(text.substring(0, 10) + "u" + text.substring(11));
    assertInvalid(text.substring(0, 20) + "!" + text.substring(21));
    assertInvalid(text.substring(0, 55) + "é");
  }

  @Test
  void nonZeroPadBitsAreRefused() {
    String text = bare(key());
    // The 52nd character carries 1 data bit and 4 pad bits: flip the lowest pad bit.
    int index = ALPHABET.indexOf(text.charAt(51));
    char flipped = ALPHABET.charAt(index ^ 1);
    assertInvalid(text.substring(0, 51) + flipped + text.substring(52));
  }

  @Test
  void anyChangedCheckCharacterIsRefused() {
    String text = bare(key());
    for (int i = 52; i < 56; i++) {
      for (char c : ALPHABET.toCharArray()) {
        if (c != text.charAt(i)) {
          assertInvalid(text.substring(0, i) + c + text.substring(i + 1));
        }
      }
    }
  }

  @Test
  void everySingleCharacterTypoAtEveryPositionIsCaught() {
    String text = bare(key());
    for (int i = 0; i < text.length(); i++) {
      for (char c : ALPHABET.toCharArray()) {
        if (c == text.charAt(i)) {
          continue;
        }
        String typo = text.substring(0, i) + c + text.substring(i + 1);
        BookKeyException e = assertThrows(BookKeyException.class, () -> RecoveryKey.parse(typo));
        assertEquals(BookKeyException.Reason.RECOVERY_KEY_INVALID, e.reason(), typo);
      }
    }
  }

  @Test
  void everySwapOfTwoDifferentAdjacentCharactersIsCaught() {
    String text = bare(key());
    int swaps = 0;
    for (int i = 0; i + 1 < text.length(); i++) {
      if (text.charAt(i) == text.charAt(i + 1)) {
        continue;
      }
      String swapped =
          text.substring(0, i) + text.charAt(i + 1) + text.charAt(i) + text.substring(i + 2);
      BookKeyException e = assertThrows(BookKeyException.class, () -> RecoveryKey.parse(swapped));
      assertEquals(BookKeyException.Reason.RECOVERY_KEY_INVALID, e.reason(), swapped);
      swaps++;
    }
    assertTrue(swaps > 40, "the test key has many adjacent pairs that differ");
  }

  @Test
  void aTypoInTheDashedFormIsAlsoCaught() {
    String text = formatted(key());
    char c = text.charAt(7) == 'Z' ? 'Y' : 'Z';
    assertInvalid(text.substring(0, 7) + c + text.substring(8));
  }

  @Test
  void theHexFormIs64LowercaseDigitsOfTheKey() {
    String hex = new String(RecoveryKey.hex(key()));
    assertEquals(64, hex.length());
    assertEquals(HexFormat.of().formatHex(key()), hex);
    assertEquals(hex.toLowerCase(), hex);
  }
}
