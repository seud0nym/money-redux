package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;

/**
 * One statement an account is or was reconciled against, with its figures. Amounts are minor units
 * of the account's currency, signed from the account's point of view: what is owed on a card is
 * negative.
 *
 * @param statementOn the statement's date, {@code YYYY-MM-DD}
 * @param status {@code open} (unfinished) or {@code done}
 * @param finishedAtMs when it was finished; null while it is unfinished
 * @param tickedCount how many transactions are ticked for it, void ones not counted
 * @param tickedCents the sum of their amounts
 * @param differenceCents closing balance - (opening balance + ticked transactions); it can be
 *     finished when this is 0
 * @param version changes whenever the statement, what is ticked for it, or a transaction it entered
 *     changes. Every write to the statement takes the version read and refuses a stale one. Only
 *     compare it for equality
 */
public record StatementSummary(
    String uid,
    String accountUid,
    String statementOn,
    long openingBalanceCents,
    long closingBalanceCents,
    @OpenApiNullable Long minimumPaymentCents,
    @OpenApiNullable String paymentDueOn,
    String status,
    @OpenApiNullable Long finishedAtMs,
    long tickedCount,
    long tickedCents,
    long differenceCents,
    long version) {}
