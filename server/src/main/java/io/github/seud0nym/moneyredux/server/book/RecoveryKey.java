package io.github.seud0nym.moneyredux.server.book;

import java.util.Arrays;

/**
 * The recovery key's text forms (docs/schema-design.md D18.3). The recovery key is the book's data
 * key itself: 32 bytes.
 *
 * <p>The form the user keeps is Crockford base32 (digits and capitals without I, L, O and U): the
 * 256 bits, padded with 4 zero bits, as 52 characters, then a 4-character checksum, shown as 14
 * groups of four joined by {@code -}. The checksum is a CRC over the 260 data bits with the
 * degree-20 polynomial x<sup>20</sup> + x<sup>3</sup> + 1, so it catches every error confined to 20
 * consecutive bits of the 280: every mistyped character and every swap of two neighbouring ones,
 * anywhere in the 56, before an unlock is tried. Reading is forgiving in Crockford's way: any case,
 * spaces and hyphens anywhere, I and L read as 1, O as 0.
 *
 * <p>The hex form, 64 lowercase digits, is for SQLCipher's CLI and DB Browser for SQLite ({@code
 * PRAGMA key = "x'<hex>'"}).
 *
 * <p>Forms are returned as {@code char[]} and keys as {@code byte[]}, each new and the caller's to
 * zero; nothing passes through a {@code String}. No exception carries any part of the text.
 */
public final class RecoveryKey {

  /** Crockford's base32 alphabet. */
  static final char[] ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ".toCharArray();

  static final int KEY_BYTES = ConnectionFactory.DATA_KEY_BYTES;

  /** Base32 characters for the key: 256 bits and 4 zero pad bits. */
  static final int DATA_CHARS = 52;

  static final int CHECK_CHARS = 4;
  static final int CHARS = DATA_CHARS + CHECK_CHARS;
  static final int GROUP = 4;

  private static final int DATA_BITS = DATA_CHARS * 5;
  private static final int CRC_BITS = CHECK_CHARS * 5;
  private static final int CRC_MASK = (1 << CRC_BITS) - 1;

  /** x^20 + x^3 + 1 without its x^20 term: a primitive trinomial, constant term 1. */
  private static final int CRC_POLY = 0b1001;

  private static final char[] HEX = "0123456789abcdef".toCharArray();

  private RecoveryKey() {}

  /** The key as the user keeps it: 14 groups of four characters joined by {@code -}. */
  public static char[] format(byte[] dataKey) {
    requireKey(dataKey);
    int[] symbols = new int[CHARS];
    try {
      toSymbols(dataKey, symbols);
      int crc = crc(symbols);
      for (int i = 0; i < CHECK_CHARS; i++) {
        symbols[DATA_CHARS + i] = (crc >>> (5 * (CHECK_CHARS - 1 - i))) & 31;
      }
      char[] out = new char[CHARS + CHARS / GROUP - 1];
      int o = 0;
      for (int i = 0; i < CHARS; i++) {
        if (i > 0 && i % GROUP == 0) {
          out[o++] = '-';
        }
        out[o++] = ALPHABET[symbols[i]];
      }
      return out;
    } finally {
      Arrays.fill(symbols, 0);
    }
  }

  /** The key as 64 lowercase hex digits, for programs that open the book without the app. */
  public static char[] hex(byte[] dataKey) {
    requireKey(dataKey);
    char[] out = new char[KEY_BYTES * 2];
    for (int i = 0; i < KEY_BYTES; i++) {
      out[2 * i] = HEX[(dataKey[i] >> 4) & 0xF];
      out[2 * i + 1] = HEX[dataKey[i] & 0xF];
    }
    return out;
  }

  /**
   * The data key from a typed recovery key in the base32 form.
   *
   * @throws BookKeyException {@code RECOVERY_KEY_INVALID} for a wrong length, a character outside
   *     the alphabet, non-zero pad bits or a checksum that does not match
   */
  public static byte[] parse(CharSequence text) {
    int[] symbols = new int[CHARS];
    int n = 0;
    try {
      for (int i = 0; i < text.length(); i++) {
        char c = text.charAt(i);
        if (c == '-' || Character.isWhitespace(c)) {
          continue;
        }
        int v = value(c);
        if (v < 0 || n == CHARS) {
          throw invalid();
        }
        symbols[n++] = v;
      }
      if (n != CHARS) {
        throw invalid();
      }
      // The last data character carries one key bit and the 4 pad bits, which must be zero.
      if ((symbols[DATA_CHARS - 1] & 0xF) != 0) {
        throw invalid();
      }
      int expected = 0;
      for (int i = 0; i < CHECK_CHARS; i++) {
        expected = (expected << 5) | symbols[DATA_CHARS + i];
      }
      if (crc(symbols) != expected) {
        throw invalid();
      }
      return fromSymbols(symbols);
    } finally {
      Arrays.fill(symbols, 0);
    }
  }

  /** A character's value, or -1 if it is not one Crockford's base32 reads. */
  private static int value(char c) {
    char u = Character.toUpperCase(c);
    switch (u) {
      case 'I', 'L' -> u = '1';
      case 'O' -> u = '0';
      default -> {}
    }
    for (int v = 0; v < ALPHABET.length; v++) {
      if (ALPHABET[v] == u) {
        return v;
      }
    }
    return -1;
  }

  /** The 256 key bits, then 4 zero bits, as 52 five-bit symbols. */
  private static void toSymbols(byte[] key, int[] symbols) {
    for (int s = 0; s < DATA_CHARS; s++) {
      int v = 0;
      for (int b = 0; b < 5; b++) {
        v = (v << 1) | bit(key, s * 5 + b);
      }
      symbols[s] = v;
    }
  }

  private static byte[] fromSymbols(int[] symbols) {
    byte[] key = new byte[KEY_BYTES];
    for (int i = 0; i < KEY_BYTES * 8; i++) {
      int bit = (symbols[i / 5] >>> (4 - i % 5)) & 1;
      key[i / 8] |= (byte) (bit << (7 - i % 8));
    }
    return key;
  }

  private static int bit(byte[] key, int i) {
    return i < KEY_BYTES * 8 ? (key[i / 8] >>> (7 - i % 8)) & 1 : 0;
  }

  /** The CRC of the 52 data symbols' 260 bits, most significant bit first, from zero. */
  private static int crc(int[] symbols) {
    int reg = 0;
    for (int i = 0; i < DATA_BITS; i++) {
      int in = (symbols[i / 5] >>> (4 - i % 5)) & 1;
      int feedback = ((reg >>> (CRC_BITS - 1)) & 1) ^ in;
      reg = (reg << 1) & CRC_MASK;
      if (feedback != 0) {
        reg ^= CRC_POLY;
      }
    }
    return reg;
  }

  private static void requireKey(byte[] dataKey) {
    if (dataKey.length != KEY_BYTES) {
      throw new IllegalArgumentException("data key must be " + KEY_BYTES + " bytes");
    }
  }

  private static BookKeyException invalid() {
    return new BookKeyException(BookKeyException.Reason.RECOVERY_KEY_INVALID);
  }
}
