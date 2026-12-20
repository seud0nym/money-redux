package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;
import io.javalin.openapi.OpenApiRequired;

/**
 * The body of {@code POST /api/securities} and {@code PUT /api/securities/{uid}}. A {@code PUT}
 * replaces every editable field: a nullable field left out is cleared (a flag left out is false).
 * {@code currencyCode} is required so that a change can be refused once the security has a price or
 * a transaction.
 */
record SecurityInput(
    @OpenApiRequired String name,
    @OpenApiNullable String symbol,
    @OpenApiNullable String exchange,
    @OpenApiRequired String kind,
    @OpenApiRequired String currencyCode,
    @OpenApiNullable Boolean hidden,
    @OpenApiNullable Boolean closed,
    @OpenApiNullable Boolean taxExempt,
    @OpenApiNullable String maturityOn,
    @OpenApiNullable String notes) {
  /** Never prints the name, symbol or notes: a logged request must not leak them. */
  @Override
  public String toString() {
    return "SecurityInput";
  }
}
