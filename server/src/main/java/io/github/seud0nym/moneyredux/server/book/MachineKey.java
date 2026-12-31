package io.github.seud0nym.moneyredux.server.book;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.log.Code;
import io.github.seud0nym.moneyredux.server.log.Field;
import java.io.IOException;
import java.io.InputStream;
import java.nio.CharBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The machine key (docs/schema-design.md D18.5): 32 random bytes with their own {@link
 * KeyFile#MACHINE} wrap, kept by the operator in a file that the server reads at start ({@code
 * book-key-file}) to unlock a book without anyone typing a password. It is never anyone's password,
 * and never in a flag or the environment.
 *
 * <p>Its text form is the recovery key's ({@link RecoveryKey}): Crockford base32 with a checksum,
 * in groups of four, so a damaged file is caught before an unlock is tried. The file holds either
 * one key, with whitespace anywhere around and between its characters, or a key for each of several
 * books, one on each line.
 *
 * <p>Every byte array returned is the caller's to zero; every copy made on the way is zeroed here.
 * Nothing logs or throws a key, its text or the file's path.
 */
public final class MachineKey {

  /** The largest machine key file read: a key's text is 69 characters. */
  static final int MAX_FILE_BYTES = 64 * 1024;

  private MachineKey() {}

  /** A new machine key: 32 bytes from {@code SecureRandom}, the caller's to zero. */
  public static byte[] create() {
    return BookUnlock.newDataKey();
  }

  /** The key as the operator keeps it in the file: 14 groups of four joined by {@code -}. */
  public static char[] format(byte[] machineKey) {
    return RecoveryKey.format(machineKey);
  }

  /** The keys in a file, and how many of its lines, blank ones apart, hold none. */
  record Parsed(List<byte[]> keys, int linesWithout) {}

  /**
   * Reads the machine keys from their file, following links (a container secret is often one).
   * Lines that hold no key are counted in the log ({@code server.book_key_file_lines_invalid}), and
   * the keys on the others are returned.
   *
   * @return at least one key, in the file's order
   * @throws BookKeyException {@code MACHINE_KEY_INVALID}, logged as {@code book.unlock_failed}, if
   *     the file cannot be read, is over {@value #MAX_FILE_BYTES} bytes, or holds no machine key
   */
  public static List<byte[]> readAll(Path file, Log log) {
    byte[] text = new byte[MAX_FILE_BYTES + 1];
    int n = 0;
    try (InputStream in = Files.newInputStream(file)) {
      int r;
      while (n < text.length && (r = in.read(text, n, text.length - n)) > 0) {
        n += r;
      }
    } catch (IOException | RuntimeException e) {
      Arrays.fill(text, (byte) 0);
      throw fail(log, new BookKeyException(BookKeyException.Reason.MACHINE_KEY_INVALID, e));
    }
    if (n > MAX_FILE_BYTES) {
      Arrays.fill(text, (byte) 0);
      throw fail(log, new BookKeyException(BookKeyException.Reason.MACHINE_KEY_INVALID));
    }
    Parsed parsed = parseAndZero(text, n);
    if (parsed.linesWithout() > 0) {
      log.event(Code.SERVER_BOOK_KEY_FILE_LINES_INVALID)
          .with(Field.BOOK_KEY_REASON, BookKeyException.Reason.MACHINE_KEY_INVALID)
          .with(Field.COUNT, parsed.linesWithout())
          .emit();
    }
    if (parsed.keys().isEmpty()) {
      throw fail(log, new BookKeyException(BookKeyException.Reason.MACHINE_KEY_INVALID));
    }
    return parsed.keys();
  }

  /** Zeroes each key. */
  public static void zero(List<byte[]> machineKeys) {
    machineKeys.forEach(k -> Arrays.fill(k, (byte) 0));
  }

  /**
   * The machine keys in the first {@code length} bytes of {@code text}, which is zeroed whatever
   * happens, as is every copy made on the way. Read as one key first, wherever its lines break: two
   * keys are too long for that. Otherwise each line that is not blank is a key or is counted.
   */
  static Parsed parseAndZero(byte[] text, int length) {
    try {
      byte[] only = parse(text, 0, length);
      if (only != null) {
        return new Parsed(List.of(only), 0);
      }
      List<byte[]> keys = new ArrayList<>();
      int without = 0;
      int start = 0;
      for (int i = 0; i <= length; i++) {
        if (i < length && text[i] != '\n' && text[i] != '\r') {
          continue;
        }
        if (!isBlank(text, start, i)) {
          byte[] key = parse(text, start, i);
          if (key == null) {
            without++;
          } else {
            keys.add(key);
          }
        }
        start = i + 1;
      }
      return new Parsed(keys, without);
    } finally {
      Arrays.fill(text, (byte) 0);
    }
  }

  /**
   * The one key in this part of the text, or null if that is not what it holds. Only ASCII is
   * accepted; spaces, tabs, carriage returns and line feeds are skipped, and the rest is read as
   * {@link RecoveryKey#parse} reads.
   */
  private static byte[] parse(byte[] text, int from, int to) {
    char[] chars = new char[to - from];
    int c = 0;
    try {
      for (int i = from; i < to; i++) {
        int b = text[i] & 0xFF;
        if (isBlank(b)) {
          continue;
        }
        if (b < 0x21 || b > 0x7E) {
          return null;
        }
        chars[c++] = (char) b;
      }
      return RecoveryKey.parse(CharBuffer.wrap(chars, 0, c));
    } catch (BookKeyException e) {
      return null;
    } finally {
      Arrays.fill(chars, '\0');
    }
  }

  private static boolean isBlank(byte[] text, int from, int to) {
    for (int i = from; i < to; i++) {
      if (!isBlank(text[i])) {
        return false;
      }
    }
    return true;
  }

  private static boolean isBlank(int b) {
    return b == ' ' || b == '\t' || b == '\r' || b == '\n';
  }

  private static BookKeyException fail(Log log, BookKeyException e) {
    log.event(Code.BOOK_UNLOCK_FAILED)
        .with(Field.BOOK_KEY_REASON, e.reason())
        .with(Field.EXCEPTION, e)
        .emit();
    return e;
  }
}
