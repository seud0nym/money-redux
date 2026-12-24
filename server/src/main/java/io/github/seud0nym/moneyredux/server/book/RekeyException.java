package io.github.seud0nym.moneyredux.server.book;

import io.github.seud0nym.moneyredux.common.log.FailureWrapper;

/**
 * Encrypting a book, removing its encryption or rotating its data key failed (docs/schema-design.md
 * D18.6). Carries a reason and, for logging, the class names of the underlying exception: never a
 * message, a path, or any key material. The re-key SQL holds the key, so a driver's message is
 * never kept.
 *
 * <p>Up to the book's rename the old book and key file are unchanged ({@link #bookReplaced()} is
 * false). The copy may remain as a marker if rollback could not finish. After it, the change has
 * happened, whatever the reason says.
 */
public final class RekeyException extends RuntimeException implements FailureWrapper {

  private static final long serialVersionUID = 1L;

  public enum Reason {
    /** The copy could not be made. The old book is unchanged. */
    COPY_FAILED,
    /**
     * The copy failed its check: {@code integrity_check}, a table's row count, a {@code v_chk_*}
     * view, the schema, or {@code book_key_wrap}; or it left a {@code -wal}. The old book is
     * unchanged.
     */
    VERIFY_FAILED,
    /**
     * The old book holds D11's account-number wraps, which this build cannot wrap again (D18.2).
     * The old book is unchanged.
     */
    ACCOUNT_KEY_UNSUPPORTED,
    /**
     * A step of the swap before the book's rename failed: the old book's write-ahead log was not
     * empty, the new key file could not be written, the old book could not be kept beside the one a
     * restore puts in its place, or the rename itself failed. The old book is unchanged.
     */
    SWAP_FAILED,
    /**
     * A restore into an empty place found a book there after all: made or copied there while the
     * backup was checked. It is left as it is, and nothing is restored.
     */
    BOOK_EXISTS,
    /**
     * The book was replaced, but its key file was not, because that step failed or because the
     * folder's fsync after the book's rename did, so that a power cut may still bring the old book
     * back: {@code <book>.keys.new} is left for the next start to finish (or, removing encryption,
     * the old key file to set aside). The new data key opens the book meanwhile.
     */
    KEY_FILE_PENDING,
    /**
     * Every step was done, but a folder's fsync failed: the one after the key file's rename or
     * deletion, or one after which there was no key file to change. A power cut may undo what it
     * was to make durable; a start then still leaves a book that opens.
     */
    SYNC_FAILED
  }

  private final Reason reason;
  private final transient Throwable original;

  RekeyException(Reason reason, Throwable original) {
    super(null, null, false, false);
    this.reason = reason;
    this.original = original;
  }

  RekeyException(Reason reason) {
    this(reason, null);
  }

  public Reason reason() {
    return reason;
  }

  /** Whether the book file was replaced: the change has happened, and the new key opens it. */
  public boolean bookReplaced() {
    return reason == Reason.KEY_FILE_PENDING || reason == Reason.SYNC_FAILED;
  }

  @Override
  public Throwable original() {
    return original;
  }
}
