package io.github.seud0nym.moneyredux.server;

/**
 * Error codes the API returns. The web UI turns a code and its parameters into text through
 * react-i18next; the server never sends an English sentence.
 */
public enum ErrorCode {
  BAD_REQUEST,
  NOT_FOUND,
  INTERNAL_ERROR
}
