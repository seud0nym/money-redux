package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;
import java.util.List;

/**
 * One occurrence of a scheduled bill, deposit or transfer in {@code GET /api/bills}. Amounts are
 * minor units of {@code currency}, signed from the account's point of view.
 *
 * @param occurrenceOn the date the schedule's rule gives, {@code YYYY-MM-DD}: pass it to enter or
 *     skip this occurrence
 * @param dueOn the date it is due: the rule date, or the date this occurrence was moved to
 * @param overdue due before today
 * @param accountUid the pay-from account, or null for a reminder with no account
 * @param currency that account's currency, or the book's base currency with no account
 * @param amountMethod {@code fixed}, {@code average}, {@code card_spending} or {@code loan}
 * @param frequency {@code once}, {@code daily}, {@code weekly}, {@code semi_monthly}, {@code
 *     monthly} or {@code yearly}, every {@code intervalCount}
 * @param linesMatch the lines add up to {@code amountCents}; when false the occurrence cannot be
 *     entered until its amount or lines are corrected
 * @param version what entering this occurrence would write, as a number that changes when any of it
 *     does (the date due, account, payee, number, memo, amount or a line): pass it to enter or skip
 *     it
 * @param lines the split lines for this occurrence; a loan payment's principal and interest are
 *     worked out for it
 */
public record Bill(
    String scheduleUid,
    String occurrenceOn,
    String dueOn,
    boolean overdue,
    @OpenApiNullable String accountUid,
    @OpenApiNullable String accountName,
    String currency,
    @OpenApiNullable String payeeUid,
    @OpenApiNullable String payeeName,
    @OpenApiNullable String memo,
    @OpenApiNullable String number,
    long amountCents,
    String amountMethod,
    String frequency,
    long intervalCount,
    boolean autoEnter,
    boolean linesMatch,
    long version,
    List<BillLine> lines) {}
