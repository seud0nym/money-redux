package io.github.seud0nym.moneyredux.server.imports;

import io.github.seud0nym.moneyredux.common.log.FailureWrapper;

/**
 * An import stopped; the book is unchanged. Carries a reason and, for logging, the class names of
 * an underlying library exception, never a message: library and SQL messages can echo values.
 */
public final class ImportException extends RuntimeException implements FailureWrapper {

  private static final long serialVersionUID = 1L;

  public enum Reason {
    /** The staging file does not exist. */
    STAGING_NOT_FOUND,
    /** The staging file cannot be opened or read as a staging database. */
    STAGING_UNREADABLE,
    /** The staging file is not the schema version this build reads. */
    STAGING_VERSION,
    /** The book has no {@code book} row, so no base currency. */
    NO_BOOK,
    /**
     * A first import was to make the book, but the book has its {@code book} row already (another
     * import made it since the request was checked).
     */
    BOOK_EXISTS,
    /** The new book's name is blank or its base currency is not a known, current currency. */
    NEW_BOOK_INVALID,
    /** A first import into a book that already has a Money import (a re-import is made instead). */
    ALREADY_IMPORTED,
    /**
     * The staging file does not name the Money file it came from ({@code meta.source_identity}).
     */
    SOURCE_IDENTITY_MISSING,
    /**
     * A re-import into a book that cannot tell whether the file is its own, since it has not
     * recorded Money's id for the file; the user can confirm that it is.
     */
    BOOK_IDENTITY_MISSING,
    /** A re-import from another Money file than the one the book was imported from. */
    DIFFERENT_FILE,
    /**
     * The staging file does not say when its Money file was saved or when it was extracted ({@code
     * meta.source_mtime}, {@code meta.extracted_at}), or not as a time that can be read.
     */
    SOURCE_TIME_MISSING,
    /** The Money file was saved later than it was extracted: a clock was ahead (design D15b). */
    SOURCE_TIME_FUTURE,
    /**
     * A re-import of a snapshot saved earlier than the last Money import's, which the user has not
     * confirmed (design D15b).
     */
    SOURCE_OLDER,
    /**
     * A re-import would remove entries made in the app, and the user has not confirmed that many
     * (design D15). {@link ImportException#removal()} says what.
     */
    APP_ENTRIES_NOT_CONFIRMED,
    /**
     * A re-import would delete a row gone from Money that rows made in the app still use, and the
     * row cannot be hidden instead (only payees, categories, securities and classification values
     * can).
     */
    DELETED_ROW_IN_USE,
    /**
     * A row gone from Money that rows made in the app still use would be hidden, but a row Money
     * added has taken its name.
     */
    HIDDEN_NAME_TAKEN,
    /**
     * A change Money made to an imported row would change a row made in the app: a category whose
     * kind changes over a subcategory made in the app.
     */
    APP_ROW_CONFLICT,
    /** After a re-import, the book's imported rows differ from what Money holds. */
    REIMPORT_MISMATCH,
    /**
     * The book already has accounts, categories, payees, institutions, classifications,
     * transactions, securities, schedules, budget lines or savings goals.
     */
    BOOK_NOT_EMPTY,
    /** The book's base currency does not have two decimal places, as staging's amounts do. */
    BASE_CURRENCY_NOT_CENTS,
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
    /** An investment activity names no staged security, or none where its activity needs one. */
    SECURITY_MISSING,
    /** An investment activity with no activity code, or one not known. */
    INVESTMENT_ACTIVITY_UNKNOWN,
    /** An investment activity with a negative quantity, price or commission. */
    INVESTMENT_NEGATIVE,
    /** An investment activity whose amount has the sign of the opposite cash movement. */
    INVESTMENT_AMOUNT_SIGN,
    /**
     * An investment activity's cash transaction is not one uncategorised line that is not a
     * transfer, or is the cash of another activity too.
     */
    INVESTMENT_CASH_LEG,
    /** A transfer of shares whose other side does not point back. */
    INVESTMENT_TRANSFER_UNPAIRED,
    /** A lot with a negative quantity, or no date that can be told. */
    LOT_UNUSABLE,
    /** After the import, a holding differs from staging's. */
    HOLDING_MISMATCH,
    /** After the import, an investment account's value differs from staging's. */
    ACCOUNT_VALUE_MISMATCH,
    /** A schedule with a negative count of occurrences done. */
    SCHEDULE_OCCURRENCES_NEGATIVE,
    /**
     * A scheduled transfer whose lines have not exactly one uncategorised line to carry it, or a
     * line with both a transfer account and a category.
     */
    SCHEDULE_TRANSFER_LINE,
    /** After the import, a schedule's next date, amount or lines differ from staging's. */
    SCHEDULE_MISMATCH,
    /** A budget group of a kind the app does not have. */
    BUDGET_GROUP_OTHER,
    /** A budget line that is not custom but has no amount, frequency or interval. */
    BUDGET_LINE_INCOMPLETE,
    /** A budget, budget line or savings goal date that is not a real date. */
    BUDGET_DATE_INVALID,
    /** A live budget line whose group is not one of the live budget's groups. */
    BUDGET_LINE_GROUP_MISSING,
    /** After the import, a budget line's monthly figure differs from staging's. */
    BUDGET_MONTHLY_MISMATCH,
    /** A write to the book failed. */
    WRITE_FAILED,
    /** The import needed more memory than the app has. */
    OUT_OF_MEMORY
  }

  private final Reason reason;
  private final transient Throwable original;
  private final Long mnyId;
  private final transient AppRemoval removal;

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
    this(reason, original, mnyId, null);
  }

  /** {@link Reason#APP_ENTRIES_NOT_CONFIRMED}, with what is to be confirmed. */
  ImportException(AppRemoval removal) {
    this(Reason.APP_ENTRIES_NOT_CONFIRMED, null, null, removal);
  }

  private ImportException(Reason reason, Throwable original, Long mnyId, AppRemoval removal) {
    super(null, null, false, false);
    this.reason = reason;
    this.original = original;
    this.mnyId = mnyId;
    this.removal = removal;
  }

  public Reason reason() {
    return reason;
  }

  /** The Money id of the staged row that stopped the import, or null. */
  public Long mnyId() {
    return mnyId;
  }

  /** What the user is to confirm, for {@link Reason#APP_ENTRIES_NOT_CONFIRMED}; else null. */
  public AppRemoval removal() {
    return removal;
  }

  @Override
  public Throwable original() {
    return original;
  }
}
