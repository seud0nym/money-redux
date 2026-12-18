package io.github.seud0nym.moneyredux.server;

/**
 * The body of {@code POST /api/accounts} and {@code PUT /api/accounts/{uid}}. A {@code PUT}
 * replaces every editable field: a nullable field left out is cleared. {@code kind} and {@code
 * currencyCode} are required so that a change can be refused; neither can change once they are set
 * ({@code kind}) or the account has a transaction ({@code currencyCode}). The full account number
 * is not editable here.
 *
 * @param groupSet whether {@code groupUid} was sent: a new account without it takes its kind's
 *     default group, one with {@code null} has none
 */
record AccountInput(
    String name,
    String kind,
    String currencyCode,
    String groupUid,
    boolean groupSet,
    String institutionUid,
    String openedOn,
    String closedOn,
    String relatedAccountUid,
    Boolean favourite,
    Boolean includeInForecast,
    Long sortOrder,
    String accountNumberLast4,
    Long creditLimitCents,
    Long minimumPaymentCents,
    Long paymentDueDay,
    Long annualRateE6,
    String loyaltyProgramUid,
    String notes) {
  /** Never prints the name, notes or number: a logged request must not leak them. */
  @Override
  public String toString() {
    return "AccountInput";
  }
}
