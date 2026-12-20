package io.github.seud0nym.moneyredux.server.book;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.log.Code;
import io.github.seud0nym.moneyredux.server.log.Field;
import java.io.IOException;
import java.io.InputStream;
import java.nio.CharBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/**
 * The machine key (docs/schema-design.md D18.5): 32 random bytes with their own {@link
 * KeyFile#MACHINE} wrap, kept by the operator in a file that the server reads at start ({@code
 * book-key-file}) to unlock the book without anyone typing a password. It is never anyone's
 * password, and never in a flag or the environment.
 *
 * <p>Its text form is the recovery key's ({@link RecoveryKey}): Crockford base32 with a checksum,
 * in groups of four, so a damaged file is caught before an unlock is tried. The file may hold
 * whitespace around and between the characters (a trailing newline, say).
 *
 * <p>Every byte array returned is the caller's to zero; every copy made on the way is zeroed here.
 * Nothing logs or throws the key, its text or the file's path.
 */
public final class MachineKey {

  /** The largest machine key file read: the key's text is 69 characters. */
  static final int MAX_FILE_BYTES = 1024;

  private MachineKey() {}

  /** A new machine key: 32 bytes from {@code SecureRandom}, the caller's to zero. */
  public static byte[] create() {
    return BookUnlock.newDataKey();
  }

  /** The key as the operator keeps it in the file: 14 groups of four joined by {@code -}. */
  public static char[] format(byte[] machineKey) {
    return RecoveryKey.format(machineKey);
  }

  /**
   * Reads the machine key from its file, following links (a container secret is often one).
   *
   * @throws BookKeyException {@code MACHINE_KEY_INVALID}, logged as {@code book.unlock_failed}, if
   *     the file cannot be read, is over {@value #MAX_FILE_BYTES} bytes, or holds no machine key
   */
  public static byte[] read(Path file, Log log) {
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
    try {
      return parseAndZero(text, n);
    } catch (BookKeyException e) {
      throw fail(log, e);
    }
  }

  /**
   * The machine key in the first {@code length} bytes of {@code text}, which is zeroed whatever
   * happens, as is every copy made on the way. Only ASCII is accepted; spaces, tabs, carriage
   * returns and line feeds are skipped, and the rest is read as {@link RecoveryKey#parse} reads.
   *
   * @throws BookKeyException {@code MACHINE_KEY_INVALID}, not logged
   */
  static byte[] parseAndZero(byte[] text, int length) {
    char[] chars = new char[length];
    int c = 0;
    try {
      for (int i = 0; i < length; i++) {
        int b = text[i] & 0xFF;
        if (b == ' ' || b == '\t' || b == '\r' || b == '\n') {
          continue;
        }
        if (b < 0x21 || b > 0x7E) {
          throw new BookKeyException(BookKeyException.Reason.MACHINE_KEY_INVALID);
        }
        chars[c++] = (char) b;
      }
      try {
        return RecoveryKey.parse(CharBuffer.wrap(chars, 0, c));
      } catch (BookKeyException e) {
        throw new BookKeyException(BookKeyException.Reason.MACHINE_KEY_INVALID);
      }
    } finally {
      Arrays.fill(text, (byte) 0);
      Arrays.fill(chars, '\0');
    }
  }

  private static BookKeyException fail(Log log, BookKeyException e) {
    log.event(Code.BOOK_UNLOCK_FAILED)
        .with(Field.BOOK_KEY_REASON, e.reason())
        .with(Field.EXCEPTION, e)
        .emit();
    return e;
  }
}
