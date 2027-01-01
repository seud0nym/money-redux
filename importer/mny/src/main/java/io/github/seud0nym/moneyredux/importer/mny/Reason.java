package io.github.seud0nym.moneyredux.importer.mny;

/** Why something failed or was refused. */
public enum Reason {
  /** An exception was thrown; its class chain is logged alongside. */
  EXCEPTION,
  NO_COMMAND,
  UNKNOWN_COMMAND,
  UNKNOWN_OPTION,
  MISSING_OPTION,
  MISSING_VALUE,
  DUPLICATE_OPTION,
  /** Two options that exclude each other were both given. */
  CONFLICTING_OPTIONS,
  SOURCE_NOT_A_FILE,
  OUT_DIR_NOT_A_DIRECTORY,
  WORK_DIR_NOT_A_DIRECTORY,
  SIZE_MISMATCH,
  /** Two table or column names differ only by case, which SQLite cannot hold apart. */
  NAME_COLLISION,
  /** A Money table name clashes with a name SQLite or the archive reserves. */
  RESERVED_NAME,
  UNSUPPORTED_VALUE_TYPE,
  COUNT_MISMATCH,
  INTEGRITY_CHECK_FAILED,
  /** raw.sqlite was written by a different archive format version; rerun the raw step. */
  RAW_FORMAT_UNSUPPORTED,
  RAW_NOT_A_FILE,
  /**
   * raw.sqlite holds no source_identity: it was written before the identity was recorded; rerun the
   * raw step.
   */
  RAW_IDENTITY_MISSING,
  /** A column the transform needs is missing or has an unexpected type. */
  MISSING_COLUMN,
  /** ACCT.at holds a code with no known account kind. */
  UNKNOWN_ACCOUNT_TYPE,
  /** A Money amount has more precision than whole cents. */
  AMOUNT_NOT_WHOLE_CENTS,
  /** A Money id appears twice where it must be unique. */
  DUPLICATE_ID,
  /** One or more v_chk_* integrity views returned rows. */
  CHECK_FAILED,
  /** A table named on the command line is not in the raw archive (the name is not echoed). */
  UNKNOWN_TABLE,
  /**
   * The private directory is not a directory, gives access to anyone but its owner, is owned by
   * another user, or is on a drive that cannot keep it to its owner.
   */
  PRIVATE_DIR_PERMISSIONS,
  /**
   * An output file could not be limited to its owner (by permissions or an ACL), or was not once
   * that was set, so nothing was written to it: some drives, such as FAT, keep neither.
   */
  OUTPUT_FILE_PERMISSIONS,
  /** A check input file (balances, values or schedules) exists but could not be read. */
  CHECK_INPUT_UNREADABLE
}
