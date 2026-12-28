package io.github.seud0nym.moneyredux.importer.mny.raw;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.CoderResult;
import java.nio.charset.StandardCharsets;

/**
 * UTF-16LE that keeps every 16-bit unit as it is stored. Money's scrambled columns ({@code
 * ACCT.mNum}, docs/money-notes.md) hold any unit, half of a surrogate pair included; Java's own
 * decoder replaces such a unit, and can swallow the one after it, so what follows can no longer be
 * unscrambled. Text that is valid UTF-16 decodes the same with both.
 */
public final class VerbatimUtf16 extends Charset {

  public static final Charset CHARSET = new VerbatimUtf16();

  private static final char REPLACEMENT = '\uFFFD';

  private VerbatimUtf16() {
    super("x-moneyredux-utf-16le-verbatim", null);
  }

  /**
   * The text as SQLite can store it exactly: the same string when it is valid UTF-16 with no NUL,
   * else a copy, of the same length, with U+FFFD for each unit that is not.
   */
  static String storable(String s) {
    StringBuilder out = null;
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (Character.isHighSurrogate(c)
          && i + 1 < s.length()
          && Character.isLowSurrogate(s.charAt(i + 1))) {
        i++;
      } else if (Character.isSurrogate(c) || c == 0) {
        if (out == null) {
          out = new StringBuilder(s);
        }
        out.setCharAt(i, REPLACEMENT);
      }
    }
    return out == null ? s : out.toString();
  }

  /** The units of {@code s}, two bytes each, low byte first. */
  static byte[] bytes(String s) {
    ByteBuffer b = CHARSET.encode(s);
    byte[] out = new byte[b.remaining()];
    b.get(out);
    return out;
  }

  @Override
  public boolean contains(Charset cs) {
    return StandardCharsets.UTF_16LE.contains(cs);
  }

  @Override
  public CharsetDecoder newDecoder() {
    return new CharsetDecoder(this, 0.5f, 1f) {
      @Override
      protected CoderResult decodeLoop(ByteBuffer in, CharBuffer out) {
        while (in.remaining() >= 2) {
          if (!out.hasRemaining()) {
            return CoderResult.OVERFLOW;
          }
          int low = in.get() & 0xFF;
          out.put((char) ((in.get() & 0xFF) << 8 | low));
        }
        return CoderResult.UNDERFLOW;
      }
    };
  }

  @Override
  public CharsetEncoder newEncoder() {
    return new CharsetEncoder(this, 2f, 2f, new byte[] {'?', 0}) {
      @Override
      protected CoderResult encodeLoop(CharBuffer in, ByteBuffer out) {
        while (in.hasRemaining()) {
          if (out.remaining() < 2) {
            return CoderResult.OVERFLOW;
          }
          char c = in.get();
          out.put((byte) c).put((byte) (c >> 8));
        }
        return CoderResult.UNDERFLOW;
      }
    };
  }
}
