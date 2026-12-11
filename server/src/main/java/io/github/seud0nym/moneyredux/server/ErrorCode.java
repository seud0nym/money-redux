package io.github.seud0nym.moneyredux.server;

/**
 * Error codes the API returns. The web UI turns a code and its parameters into text through
 * react-i18next; the server never sends an English sentence.
 */
public enum ErrorCode {
  BAD_REQUEST,
  /** Standalone: the request did not carry this launch's token cookie. */
  UNAUTHORIZED,
  /**
   * The {@code Host} header is not one this server answers to: standalone, its loopback address and
   * port; server mode, an IP literal, a local-only name or a listed one.
   */
  HOST_NOT_ALLOWED,
  /** Server mode: the client's address is outside the allowed networks, or cannot be known. */
  CLIENT_NOT_ALLOWED,
  /** Server mode: a forwarded request from a proxy that is not among the trusted proxies. */
  PROXY_NOT_TRUSTED,
  /**
   * Server mode: a request that changes data, or a WebSocket upgrade, sent from a page on another
   * origin.
   */
  ORIGIN_NOT_ALLOWED,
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
  /** The change would duplicate something that must be unique, such as a category name. */
  CONFLICT,
  /** A request body that is not {@code application/json}. */
  UNSUPPORTED_MEDIA_TYPE,
  /** A valuation adjustment for an account that is not value-only (decision D5). */
  NOT_VALUE_ONLY,
  /** A transaction's split lines do not add up to its amount. */
  SPLITS_DO_NOT_SUM,
  /** The uid in {@code field} names no row of the kind the field needs. */
  UNKNOWN_REFERENCE,
  /** A transfer line names its own transaction's account. */
  TRANSFER_SAME_ACCOUNT,
  /**
   * A transfer's other amount is missing (the currencies differ), does not match (the currencies
   * are the same), or has the same sign as the line.
   */
  TRANSFER_AMOUNT,
  /** A transfer line on a transaction that cannot hold one (an opening balance or valuation). */
  TRANSFER_NOT_ALLOWED,
  /**
   * The change would delete, move, void or unpair a transfer whose other side is one line of a
   * split transaction: edit it from that transaction.
   */
  TRANSFER_IN_SPLIT,
  /** An investment activity, or a transaction holding one's cash, cannot be changed here. */
  INVESTMENT_TXN,
  /**
   * The transaction changed after the editor read it: the version sent is not its current version.
   * Nothing was written; read it again.
   */
  STALE,
  /**
   * The uid a new transaction was sent with is already used, by a transaction this request would
   * not write (another request's, or one changed since), or by one since deleted. Nothing was
   * written. A retry of a create whose answer was lost gets this when the first request was saved
   * and the entry has changed since.
   */
  UID_IN_USE,
  /**
   * Import: the details of a new book (base currency, name) were sent, but the book has been made
   * already. Nothing ran.
   */
  BOOK_EXISTS,
  INTERNAL_ERROR
}
