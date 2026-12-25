package io.github.seud0nym.moneyredux.server.book;

import io.github.seud0nym.moneyredux.common.log.FailureWrapper;

/**
 * A backup could not be made, or could not be read, checked or made ready to restore
 * (docs/schema-design.md D13). Carries a reason and, for logging, the class names of the underlying
 * exception: never a message, a path, a password or a key.
 */
public final class BackupException extends RuntimeException implements FailureWrapper {

  private static final long serialVersionUID = 1L;

  public enum Reason {
    /** The backup password does not open the backup. */
    PASSWORD_WRONG,
    /**
     * Not a backup of ours, or damaged: the container, the manifest, a file's size or its hash, or
     * the rows of an export.
     */
    INVALID,
    /** Made by a later version of the app: its format or its book's schema is unknown here. */
    TOO_NEW,
    /** The backup holds an encrypted book, and neither its password nor its recovery key came. */
    BOOK_SECRET_NEEDED,
    /** The book's password or recovery key does not open the book in the backup. */
    BOOK_SECRET_WRONG,
    /** The typed recovery key is malformed: its length, a character or its checksum. */
    RECOVERY_KEY_INVALID,
    /** The password opens the backup's key file, but the key in it does not open its book. */
    KEY_FILE_INVALID,
    /** The backup made is larger than a restore accepts; it is deleted. */
    TOO_LARGE,
    /**
     * The book fails {@code integrity_check}, or (when restoring) its id, schema version or {@code
     * v_chk_*} views do not agree with the manifest; or its schema refuses the rows of an export.
     */
    CHECK_FAILED,
    /** The book in the backup could not be brought up to the current schema. */
    MIGRATION_FAILED,
    /**
     * A file could not be made or written, for example because the disk is full, or the backup's
     * own file could not be read.
     */
    WRITE_FAILED
  }

  private final Reason reason;
  private final transient Throwable original;

  BackupException(Reason reason, Throwable original) {
    super(null, null, false, false);
    this.reason = reason;
    this.original = original;
  }

  BackupException(Reason reason) {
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
