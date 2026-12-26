package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;
import java.util.List;

/**
 * One schedule with its lines and one-off exceptions: the answer of every {@code /api/schedules}
 * route. Amounts are minor units of {@code currency}, signed from the account's point of view.
 *
 * @param version changes whenever the schedule, one of its lines or one of its exceptions changes,
 *     whoever changes it (entering or skipping a bill too); the write routes take the version read
 *     and refuse a stale one. Only compare it for equality. It is below 2^53, so a JavaScript
 *     number holds it exactly
 * @param active false once ended or abandoned: kept for history, no longer changed
 * @param imported whether it came from a Money file; editable all the same (a re-import replaces
 *     the edit with Money's values, schema design D15)
 * @param hasEntries a transaction was entered from it, so it cannot be deleted (end it instead)
 * @param accountUid the pay-from account, or null for a reminder with no account
 * @param currency the pay-from account's currency, or the book's base currency with no account
 * @param nextDueOn the next unpaid occurrence; null once ended
 * @param occurrencesDone occurrences entered or skipped so far
 * @param autoEnterDays how many days before its due date it is entered automatically; 0 when it is
 *     not
 * @param lines the stored lines in display order; none when the schedule has none (one
 *     uncategorised line of the whole amount)
 * @param exceptions one-off changes, by occurrence date
 */
public record ScheduleDetail(
    String uid,
    long version,
    boolean active,
    boolean imported,
    boolean hasEntries,
    @OpenApiNullable String accountUid,
    @OpenApiNullable String accountName,
    String currency,
    @OpenApiNullable String payeeUid,
    @OpenApiNullable String payeeName,
    @OpenApiNullable String memo,
    @OpenApiNullable String number,
    long amountCents,
    String amountMethod,
    @OpenApiNullable Long estimateCount,
    String frequency,
    long intervalCount,
    @OpenApiNullable Integer monthDay,
    @OpenApiNullable Integer monthDay2,
    String startOn,
    @OpenApiNullable String nextDueOn,
    @OpenApiNullable String endOn,
    @OpenApiNullable Long maxOccurrences,
    long occurrencesDone,
    boolean autoEnter,
    long autoEnterDays,
    List<ScheduleLineDetail> lines,
    List<ScheduleExceptionDetail> exceptions) {}
