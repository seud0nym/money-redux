package io.github.seud0nym.moneyredux.server.imports;

import io.github.seud0nym.moneyredux.common.log.FailureWrapper;

/**
 * An import stopped; the book is unchanged. Carries a reason and, for logging, the class names of
 * an underlying library exception, never a message: library and SQL messages can echo values.
 */
public final class ImportException extends RuntimeException implements FailureWrapper {

  public enum Reason {
    /** The staging file does not exist. */
    STAGING_NOT_FOUND,
    /** The staging file cannot be opened or read as a staging database. */
    STAGING_UNREADABLE,
    /** The staging file is not the schema version this build reads. */
    STAGING_VERSION,
    /** The book has no {@code book} row, so no base currency. */
    NO_BOOK,
    /** The book already has a Money import (re-import is a separate feature). */
    ALREADY_IMPORTED,
    /**
     * The book already has accounts, categories, payees, institutions, classifications or
     * transactions.
     */
    BOOK_NOT_EMPTY,
    /** A payee with a parent (Money's name variation) that is not hidden. */
    PAYEE_ALIAS_NOT_HIDDEN,
    /** A name variation of a name variation. */
    PAYEE_ALIAS_NESTED,
    /** A transaction names a name variation as its payee. */
    PAYEE_ALIAS_IN_USE,
    /** The same name variation under two payees. */
    PAYEE_ALIAS_DUPLICATE,
    /** A category deeper than the app's three levels (or a parent loop). */
    CATEGORY_TOO_DEEP,
    /** A split uses a category that was not imported. */
    CATEGORY_SKIPPED_IN_USE,
    /** A classification value belongs to a classification with no slot. */
    CLASSIFICATION_NO_SLOT,
    /**
     * A classification value whose classification cannot be told, or that is used in a slot of
     * another one.
     */
    CLASSIFICATION_VALUE_UNRESOLVED,
    /** A transfer whose other side does not point back. */
    TRANSFER_UNPAIRED,
    /** A transfer transaction with split lines of its own. */
    TRANSFER_HAS_SPLITS,
    /** A split line that is a transfer also has a category. */
    SPLIT_TRANSFER_CATEGORISED,
    /**
     * The other side of a split-line transfer is not one uncategorised line for the whole amount.
     */
    SPLIT_TRANSFER_TARGET,
    /** After the import, an account balance differs from staging's. */
    BALANCE_MISMATCH,
    /** After the import, a table's row count differs from what was staged. */
    COUNT_MISMATCH,
    /** After the import, a check view of the app schema returns rows. */
    CHECK_FAILED,
    /** A write to the book failed. */
    WRITE_FAILED
  }

  private final Reason reason;
  private final transient Throwable original;
  private final Long mnyId;

  ImportException(Reason reason) {
    this(reason, null, null);
  }

  ImportException(Reason reason, Throwable original) {
    this(reason, original, null);
  }

  /**
   * @param mnyId the Money id of the staged row that stopped the import, or null
   */
  ImportException(Reason reason, Throwable original, Long mnyId) {
    super(null, null, false, false);
    this.reason = reason;
    this.original = original;
    this.mnyId = mnyId;
  }

  public Reason reason() {
    return reason;
  }

  /** The Money id of the staged row that stopped the import, or null. */
  public Long mnyId() {
    return mnyId;
  }

  @Override
  public Throwable original() {
    return original;
  }
}
