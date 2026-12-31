package io.github.seud0nym.moneyredux.server.book;

import io.github.seud0nym.moneyredux.common.log.FailureWrapper;

/**
 * A book's key could not be unwrapped, read or written (docs/schema-design.md D18.2, D18.3).
 * Carries a reason and, for logging, the class names of the underlying exception: never a message,
 * a path, or any key material, salt, nonce or wrap.
 */
public final class BookKeyException extends RuntimeException implements FailureWrapper {

  private static final long serialVersionUID = 1L;

  public enum Reason {
    /**
     * The password, machine key or recovery key does not unlock the book: no wrap for that holder,
     * a wrap whose check fails (a wrong password), or a recovery key the book refuses.
     */
    UNLOCK_FAILED,
    /**
     * The key file is not one this app can read, or it unwrapped a key the book refuses: the key
     * file of another book, or a damaged book. The two cannot be told apart without the right key.
     */
    BOOK_KEY_FILE_INVALID,
    /** There is no key file beside the book. */
    BOOK_KEY_FILE_NOT_FOUND,
    /** A typed recovery key is malformed: its length, a character or its checksum. */
    RECOVERY_KEY_INVALID,
    /** The key file could not be written; the one before it, if any, is unchanged. */
    BOOK_KEY_FILE_WRITE_FAILED,
    /** A first key file was not written: something is already at its name, and is left alone. */
    BOOK_KEY_FILE_EXISTS,
    /**
     * The key file was not replaced: the one in place is missing, cannot be read or has another
     * {@code file_key_id} than the one the change was made from. It is unchanged.
     */
    BOOK_KEY_FILE_CHANGED,
    /**
     * The new key file is in place, but the folder's fsync after the rename failed, so it may not
     * survive a power cut.
     */
    BOOK_KEY_FILE_SYNC_FAILED,
    /**
     * The machine key file ({@code book-key-file}, D18.5), or a line of it, does not hold a machine
     * key: it could not be read, is too large, or its characters or checksum are wrong.
     */
    MACHINE_KEY_INVALID
  }

  private final Reason reason;
  private final transient Throwable original;

  BookKeyException(Reason reason, Throwable original) {
    super(null, null, false, false);
    this.reason = reason;
    this.original = original;
  }

  BookKeyException(Reason reason) {
    this(reason, null);
  }

  public Reason reason() {
    return reason;
  }

  @Override
  public Throwable original() {
    return original;
  }
}
