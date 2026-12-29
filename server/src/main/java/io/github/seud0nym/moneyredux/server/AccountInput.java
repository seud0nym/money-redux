package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;
import io.javalin.openapi.OpenApiRequired;

/**
 * The body of {@code POST /api/accounts} and {@code PUT /api/accounts/{uid}}. A {@code PUT}
 * replaces every editable field: a nullable field left out is cleared. {@code kind} and {@code
 * currencyCode} are required so that a change can be refused; neither can change once they are set
 * ({@code kind}), or on an account imported from Money or one a transaction or a schedule refers to
 * ({@code currencyCode}). The full account number is not editable here; another {@code
 * accountNumberLast4} removes the one the book has, as it is no longer the account's.
 *
 * @param relatedAccountUid an investment account's linked cash account. Linking a bank or cash
 *     account sets that account's {@code includeInForecast} to false; later saves leave it alone
 * @param statementDay the day a credit card's statement closes: 1 to 31, or -1 for the last day
 * @param paymentRule what a bill that pays the credit card pays: {@code statement_balance} (needs
 *     {@code statementDay}), or null for the amount on the bill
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
    @OpenApiNullable Long statementDay,
    @OpenApiNullable String paymentRule,
    @OpenApiNullable Long annualRateE6,
    @OpenApiNullable String loyaltyProgramUid,
    @OpenApiNullable String notes) {
  /** Never prints the name, notes or number: a logged request must not leak them. */
  @Override
  public String toString() {
    return "AccountInput";
  }
}
