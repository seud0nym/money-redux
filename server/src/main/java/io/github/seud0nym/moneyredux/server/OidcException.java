package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.common.log.FailureWrapper;

/**
 * A sign-in through the OIDC provider did not succeed. Carries a reason and at most the provider's
 * HTTP status, never what the provider sent: that can name a person or hold a token.
 */
public final class OidcException extends Exception implements FailureWrapper {

  private static final long serialVersionUID = 1L;

  /** Why, for the log. */
  public enum Reason {
    /** The provider did not answer in time, or answered with a server error. */
    PROVIDER_UNREACHABLE,
    /** The provider's description of itself, or its list of keys, cannot be used. */
    DISCOVERY_INVALID,
    /** The provider names itself otherwise than {@code oidc-issuer}: they must be identical. */
    ISSUER_MISMATCH,
    /** The browser that came back began no sign-in, or not this one, or too long ago. */
    STATE_MISMATCH,
    /** The provider sent the browser back without a sign-in, such as when it was cancelled. */
    PROVIDER_REFUSED,
    /** The provider did not take the code: often the client id, its secret or the redirect URL. */
    TOKEN_REFUSED,
    /** The ID token's signature or one of its claims did not pass the checks. */
    TOKEN_INVALID,
    /** The person's {@code sub} is not in {@code oidc-allowed-users}. */
    USER_NOT_ALLOWED
  }

  private final Reason reason;
  private final Integer status;
  private final transient Throwable original;

  OidcException(Reason reason) {
    this(reason, null, null);
  }

  OidcException(Reason reason, Throwable original) {
    this(reason, null, original);
  }

  OidcException(Reason reason, int status) {
    this(reason, status, null);
  }

  private OidcException(Reason reason, Integer status, Throwable original) {
    super(null, null, false, false);
    this.reason = reason;
    this.status = status;
    this.original = original;
  }

  public Reason reason() {
    return reason;
  }

  /** The HTTP status the provider answered with, if that is what failed; else null. */
  Integer status() {
    return status;
  }

  @Override
  public Throwable original() {
    return original;
  }
}
