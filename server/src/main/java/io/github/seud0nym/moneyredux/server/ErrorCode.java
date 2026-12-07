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
  /** A request body that is not {@code application/json}. */
  UNSUPPORTED_MEDIA_TYPE,
  /** A valuation adjustment for an account that is not value-only (decision D5). */
  NOT_VALUE_ONLY,
  INTERNAL_ERROR
}
