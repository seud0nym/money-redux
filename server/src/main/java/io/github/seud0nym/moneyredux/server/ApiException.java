package io.github.seud0nym.moneyredux.server;

import java.util.Map;

/**
 * Thrown by a handler to return an error response: an HTTP status, a code and parameters.
 *
 * <p>Parameters are for the web UI to fill into its translated text, so they may carry only
 * structural values: a field name, an id, a limit or a count, and the date of a statement ({@link
 * ErrorCode#TXN_RECONCILED}). Never a payee, memo, amount, account name or any other user content.
 * They are never logged.
 */
public final class ApiException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  private final int status;
  private final ErrorCode code;
  private final transient Map<String, String> params;

  public ApiException(int status, ErrorCode code, Map<String, String> params) {
    super(null, null, false, false);
    this.status = status;
    this.code = code;
    this.params = Map.copyOf(params);
  }

  public int status() {
    return status;
  }

  public ErrorCode code() {
    return code;
  }

  public Map<String, String> params() {
    return params;
  }
}
