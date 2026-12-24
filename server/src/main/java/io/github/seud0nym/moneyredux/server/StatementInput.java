package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;
import io.javalin.openapi.OpenApiRequired;

/**
 * The body of {@code POST /api/accounts/{uid}/statements} and {@code PUT /api/statements/{uid}}. A
 * {@code PUT} replaces every field listed here, so fees or interest left out are deleted.
 *
 * <p>Amounts are minor units of the account's currency, signed from the account's point of view:
 * what is owed on a card is negative, however the statement prints it.
 *
 * @param statementOn the statement's date, {@code YYYY-MM-DD}; an account has one statement for a
 *     date
 * @param currencyCode the account's currency as the amounts were entered in it; refused with {@link
 *     ErrorCode#ACCOUNT_CURRENCY_CHANGED} when the account's currency is now another
 * @param minimumPaymentCents on a credit card only: the least the statement asks to be paid, 0 or
 *     more
 * @param paymentDueOn on a credit card only: when it asks to be paid, {@code YYYY-MM-DD}
 * @param fee the fees on the statement: entered as a transaction, ticked, the first time, and that
 *     transaction is changed after that
 * @param interest the interest on the statement, entered as the fees are
 */
public record StatementInput(
    @OpenApiRequired String statementOn,
    long openingBalanceCents,
    long closingBalanceCents,
    @OpenApiRequired String currencyCode,
    @OpenApiNullable Long minimumPaymentCents,
    @OpenApiNullable String paymentDueOn,
    @OpenApiNullable StatementEntryInput fee,
    @OpenApiNullable StatementEntryInput interest) {}
