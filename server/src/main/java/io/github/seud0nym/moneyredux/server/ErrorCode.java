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
  /** The change would duplicate something that must be unique, such as a category name. */
  CONFLICT,
  INTERNAL_ERROR
}
