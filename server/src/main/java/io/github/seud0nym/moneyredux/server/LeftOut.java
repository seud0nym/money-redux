package io.github.seud0nym.moneyredux.server;

/** Why an entry of the {@link Portfolio} is not in its total and has no share of it. */
public enum LeftOut {
  /** The security is priced, or the cash is held, in a currency other than the base currency. */
  OTHER_CURRENCY,
  /** More units are owed than held, or the cash is overdrawn: less than nothing is no share. */
  NEGATIVE,
  /** The security has no price up to today. */
  NO_PRICE,
  /** The market value does not fit in 64 bits. */
  VALUE_UNKNOWN
}
