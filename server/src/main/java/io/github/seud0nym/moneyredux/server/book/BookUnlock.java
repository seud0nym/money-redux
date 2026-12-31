package io.github.seud0nym.moneyredux.server.book;

import io.github.seud0nym.moneyredux.common.log.FailureWrapper;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.log.Code;
import io.github.seud0nym.moneyredux.server.log.Field;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.List;
import java.util.function.Function;

/**
 * Opens an encrypted book with its key file and a password or machine key, or with the recovery key
 * (docs/schema-design.md D18.2, D18.3). The data key is unwrapped, handed to {@link Book#open},
 * which copies it, and zeroed here.
 *
 * <p>Callers own the byte arrays they pass in and zero them. Every failure is logged as {@code
 * book.unlock_failed} with its reason, and nothing else.
 */
public final class BookUnlock {

  /** SQLite's result codes for a file the key does not open: not a database, or damaged. */
  private static final int SQLITE_CORRUPT = 11;

  private static final int SQLITE_NOTADB = 26;

  private static final SecureRandom RANDOM = new SecureRandom();

  private BookUnlock() {}

  /** A new data key: 32 bytes from {@link SecureRandom}, the caller's to zero. */
  public static byte[] newDataKey() {
    byte[] key = new byte[ConnectionFactory.DATA_KEY_BYTES];
    RANDOM.nextBytes(key);
    return key;
  }

  /**
   * Opens the book with the book password ({@link KeyFile#PASSWORD}'s wrap).
   *
   * @param password as {@link PasswordKey#utf8Nfc}; not changed
   * @throws BookKeyException as {@link #withSecret}
   * @throws BookException as {@link Book#open(Path, byte[], Log)}, for any other failure to open
   */
  public static Book withPassword(Path bookFile, byte[] password, Log log) {
    return withSecret(bookFile, KeyFile.PASSWORD, password, log);
  }

  /**
   * Opens the book with a holder's secret: a password for {@link KeyFile#PASSWORD} or a user's
   * holder, the machine key for {@link KeyFile#MACHINE}.
   *
   * @throws BookKeyException {@code BOOK_KEY_FILE_NOT_FOUND} or {@code BOOK_KEY_FILE_INVALID} for
   *     the key file itself; {@code UNLOCK_FAILED} if the secret does not unwrap the data key; and
   *     {@code BOOK_KEY_FILE_INVALID} if the book refuses the key that was unwrapped (the key file
   *     of another book, or a damaged book)
   * @throws BookException as {@link Book#open(Path, byte[], Log)}, for any other failure to open
   */
  public static Book withSecret(Path bookFile, String holder, byte[] secret, Log log) {
    return withKeyFile(bookFile, keys -> keys.unwrap(holder, secret), log);
  }

  /**
   * Opens the book with whichever of the server's machine keys is its own ({@link
   * KeyFile#ownMachineKey}). That the others are not is no failure, and is not logged.
   *
   * @throws BookKeyException as {@link #withSecret}, {@code UNLOCK_FAILED} if none is
   * @throws BookException as {@link #withSecret}
   */
  public static Book withMachineKey(Path bookFile, List<byte[]> machineKeys, Log log) {
    return withKeyFile(
        bookFile, keys -> keys.unwrap(KeyFile.MACHINE, keys.ownMachineKey(machineKeys)), log);
  }

  private static Book withKeyFile(Path bookFile, Function<KeyFile, byte[]> unwrap, Log log) {
    KeyFile keys = KeyFile.read(bookFile, log);
    byte[] dataKey;
    try {
      dataKey = unwrap.apply(keys);
    } catch (BookKeyException e) {
      throw fail(log, e);
    }
    try {
      return open(bookFile, dataKey, BookKeyException.Reason.BOOK_KEY_FILE_INVALID, log);
    } finally {
      Arrays.fill(dataKey, (byte) 0);
    }
  }

  /**
   * Opens the book with the recovery key, typed in its base32 form ({@link RecoveryKey}), without
   * the key file.
   *
   * @param recoveryKey only read; pass a {@code CharBuffer} over a {@code char[]} the caller then
   *     zeroes, rather than a {@code String}, which cannot be zeroed
   * @throws BookKeyException {@code RECOVERY_KEY_INVALID} if it is malformed; {@code UNLOCK_FAILED}
   *     if the book refuses it
   * @throws BookException as {@link Book#open(Path, byte[], Log)}, for any other failure to open
   */
  public static Book withRecoveryKey(Path bookFile, CharSequence recoveryKey, Log log) {
    byte[] dataKey;
    try {
      dataKey = RecoveryKey.parse(recoveryKey);
    } catch (BookKeyException e) {
      throw fail(log, e);
    }
    try {
      return open(bookFile, dataKey, BookKeyException.Reason.UNLOCK_FAILED, log);
    } finally {
      Arrays.fill(dataKey, (byte) 0);
    }
  }

  /**
   * {@link Book#open}, with a key the book refuses reported as {@code refused}. SQLite cannot tell
   * a wrong key from a damaged file: both fail its check of the first page.
   */
  private static Book open(
      Path bookFile, byte[] dataKey, BookKeyException.Reason refused, Log log) {
    try {
      return Book.open(bookFile, dataKey, log);
    } catch (BookException e) {
      if (e.reason() == BookException.Reason.OPEN_FAILED && keyRefused(e.original())) {
        throw fail(log, new BookKeyException(refused, e));
      }
      throw e;
    }
  }

  /** Whether the failure is the cipher's: an encrypted connection refused at open. */
  static boolean keyRefused(Throwable t) {
    for (int depth = 0; t != null && depth < 16; depth++) {
      if (t instanceof ConnectionFactory.KeyedOpenException k) {
        int code = k.getErrorCode();
        return code == SQLITE_NOTADB || code == SQLITE_CORRUPT;
      }
      t = t instanceof FailureWrapper w ? w.original() : t.getCause();
    }
    return false;
  }

  private static BookKeyException fail(Log log, BookKeyException e) {
    log.event(Code.BOOK_UNLOCK_FAILED)
        .with(Field.BOOK_KEY_REASON, e.reason())
        .with(Field.EXCEPTION, e)
        .emit();
    return e;
  }
}
