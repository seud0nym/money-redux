package io.github.seud0nym.moneyredux.server;

/**
 * Error codes the API returns. The web UI turns a code and its parameters into text through
 * react-i18next; the server never sends an English sentence.
 */
public enum ErrorCode {
  BAD_REQUEST,
  /** Standalone: the request did not carry this launch's token cookie. */
  UNAUTHORIZED,
  /** Standalone: the {@code Host} header is not this server's loopback address and port. */
  HOST_NOT_ALLOWED,
  /** Standalone: the launch code is unknown, already used or expired. */
  LAUNCH_CODE_INVALID,
  /** Standalone: the server is shutting down and cannot take another window; launch again. */
  SHUTTING_DOWN,
  NOT_FOUND,
  /** Bills: the schedule has no occurrence left to enter or skip. */
  BILL_ENDED,
  /** Bills: the occurrence named is not the schedule's next one (already entered or skipped). */
  BILL_NOT_DUE,
  /** Bills: the schedule has no account to enter the transaction in; it can only be skipped. */
  BILL_NO_ACCOUNT,
  /** Bills: the occurrence's split lines do not add up to its amount. */
  BILL_SPLITS_MISMATCH,
  /** Bills: a transfer line goes to an account in another currency. */
  BILL_TRANSFER_CURRENCY,
  INTERNAL_ERROR
}
