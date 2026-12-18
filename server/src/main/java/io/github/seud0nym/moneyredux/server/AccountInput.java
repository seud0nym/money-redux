package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;
import io.javalin.openapi.OpenApiRequired;

/**
 * The body of {@code POST /api/accounts} and {@code PUT /api/accounts/{uid}}. A {@code PUT}
 * replaces every editable field: a nullable field left out is cleared. {@code kind} and {@code
 * currencyCode} are required so that a change can be refused; neither can change once they are set
 * ({@code kind}) or the account has a transaction ({@code currencyCode}). The full account number
 * is not editable here.
 */
record AccountInput(
    @OpenApiRequired String name,
    @OpenApiRequired String kind,
    @OpenApiRequired String currencyCode,
    @OpenApiNullable String groupUid,
    @OpenApiNullable String institutionUid,
    @OpenApiRequired String openedOn,
    @OpenApiNullable String closedOn,
    @OpenApiNullable String relatedAccountUid,
    @OpenApiNullable Boolean favourite,
    @OpenApiNullable Boolean includeInForecast,
    @OpenApiNullable Long sortOrder,
    @OpenApiNullable String accountNumberLast4,
    @OpenApiNullable Long creditLimitCents,
    @OpenApiNullable Long minimumPaymentCents,
    @OpenApiNullable Long paymentDueDay,
    @OpenApiNullable Long annualRateE6,
    @OpenApiNullable String loyaltyProgramUid,
    @OpenApiNullable String notes) {
  /** Never prints the name, notes or number: a logged request must not leak them. */
  @Override
  public String toString() {
    return "AccountInput";
  }
}
