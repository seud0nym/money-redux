package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;

/**
 * Body of {@code GET /api/accounts/{uid}}. Only the last characters of the number are ever
 * returned, and whether the book has the whole number, which {@code GET /api/accounts/{uid}/number}
 * reveals.
 *
 * @param balanceCents the balance as at today (the server's date), void transactions excluded
 * @param availableCents the balance with every recorded transaction, future ones included
 * @param currencyLocked the account came from Money, or a transaction, a statement or a schedule
 *     refers to it, so its currency cannot change ({@code ACCOUNT_CURRENCY_LOCKED})
 * @param institutionUid the institution, or null
 * @param institutionName its name, or null
 * @param accountNumberLast4 last characters as the institution shows them (at most 4), or null
 * @param fullNumberKept the book has the account's whole number
 * @param reconciledBalanceCents balance of reconciled transactions only
 * @param creditLimitCents credit cards only, else null
 * @param minimumPaymentCents credit cards only, else null
 * @param paymentDueDay 1 to 31 or -1 for the last day; credit cards only, else null
 * @param statementDay the day the statement closes, 1 to 31 or -1 for the last day; credit cards
 *     only, else null
 * @param paymentRule {@code statement_balance}: a bill that pays the card pays its statement
 *     balance; null: the amount on the bill
 * @param version the account's version for optimistic concurrency: send it as {@code ?version=} on
 *     {@code PUT}; a different one is refused with {@code STALE}
 * @param relatedAccountUid an investment account's linked cash account, or null
 * @param annualRateE6 informational rate (millionths of a percent), or null
 * @param loyaltyProgramUid the program a card earns into, or null
 */
public record AccountDetail(
    String uid,
    String name,
    String kind,
    @OpenApiNullable String groupUid,
    String currency,
    boolean currencyLocked,
    long balanceCents,
    long availableCents,
    long clearedBalanceCents,
    long reconciledBalanceCents,
    boolean closed,
    @OpenApiNullable String closedOn,
    String openedOn,
    boolean favourite,
    @OpenApiNullable String institutionUid,
    @OpenApiNullable String institutionName,
    @OpenApiNullable String accountNumberLast4,
    boolean fullNumberKept,
    @OpenApiNullable Long creditLimitCents,
    @OpenApiNullable Long minimumPaymentCents,
    @OpenApiNullable Long paymentDueDay,
    @OpenApiNullable Long statementDay,
    @OpenApiNullable String paymentRule,
    @OpenApiNullable String notes,
    long version,
    @OpenApiNullable String relatedAccountUid,
    boolean includeInForecast,
    long sortOrder,
    @OpenApiNullable Long annualRateE6,
    @OpenApiNullable String loyaltyProgramUid) {}
