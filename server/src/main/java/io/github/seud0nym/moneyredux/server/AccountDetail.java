package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;

/**
 * Body of {@code GET /api/accounts/{uid}}. Only the last characters of the number are ever
 * returned; the full number is never read by this endpoint.
 *
 * @param institutionUid the institution, or null
 * @param institutionName its name, or null
 * @param accountNumberLast4 last characters as the institution shows them (at most 4), or null
 * @param reconciledBalanceCents balance of reconciled transactions only
 * @param creditLimitCents credit cards only, else null
 * @param minimumPaymentCents credit cards only, else null
 * @param paymentDueDay 1 to 31 or -1 for the last day; credit cards only, else null
 */
public record AccountDetail(
    String uid,
    String name,
    String kind,
    @OpenApiNullable String groupUid,
    String currency,
    long balanceCents,
    long clearedBalanceCents,
    long reconciledBalanceCents,
    boolean closed,
    @OpenApiNullable String closedOn,
    String openedOn,
    boolean favourite,
    @OpenApiNullable String institutionUid,
    @OpenApiNullable String institutionName,
    @OpenApiNullable String accountNumberLast4,
    @OpenApiNullable Long creditLimitCents,
    @OpenApiNullable Long minimumPaymentCents,
    @OpenApiNullable Long paymentDueDay,
    @OpenApiNullable String notes) {}
