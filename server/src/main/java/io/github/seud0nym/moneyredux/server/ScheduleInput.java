package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;
import io.javalin.openapi.OpenApiRequired;
import java.util.List;

/**
 * The body of {@code POST /api/schedules} and {@code PUT /api/schedules/{uid}}. A {@code PUT}
 * replaces every field listed here; the uid, the occurrences done, whether it is active and its
 * Money id are kept. Rules: docs/schema-design.md, section 3.6 and D6.
 *
 * @param uid on {@code POST} only: the new schedule's uid, made by the client (a lowercase UUIDv7),
 *     so that a retry is safe. A retry that would write the same schedule returns it; any other use
 *     of a uid already used, or used by a schedule since deleted, is refused ({@code UID_IN_USE})
 * @param accountUid the pay-from account; null for a reminder with no account
 * @param newPayeeName a payee to create in the same write as the schedule; refused together with
 *     {@code payeeUid}. A retried {@code POST} matches the payee the first one made by this name
 * @param amountCents the next payment, minor units of the account's currency, signed from the
 *     account's point of view; the lines must sum to it
 * @param currencyCode the account's currency as the amounts were entered in it: given exactly when
 *     {@code accountUid} is; refused with {@link ErrorCode#ACCOUNT_CURRENCY_CHANGED} when the
 *     account's currency is now another
 * @param amountMethod {@code fixed} or {@code average}; {@code card_spending} and {@code loan} are
 *     worked out from other data, so they are kept only on a schedule imported with them ({@code
 *     SCHEDULE_METHOD_NOT_ALLOWED} otherwise), and {@code loan} needs its principal line kept
 * @param estimateCount for {@code average}: how many recent payments the amount averages; given
 *     exactly then, at least 1
 * @param frequency {@code once}, {@code daily}, {@code weekly}, {@code semi_monthly}, {@code
 *     monthly} or {@code yearly}
 * @param intervalCount every n periods, at least 1; default 1
 * @param monthDay day of the month, 1 to 31 or -1 for the last day; only for monthly, semi-monthly
 *     and yearly rules (null: the start's day)
 * @param monthDay2 the second day of a semi-monthly rule, not the same as {@code monthDay}
 * @param startOn the first date, {@code YYYY-MM-DD}
 * @param nextDueOn the next unpaid occurrence. On {@code POST}, default the rule's first date on or
 *     after {@code startOn}. On {@code PUT}, null keeps the stored date while the rule (frequency,
 *     interval, days and start) is unchanged; when it changes, the new rule's first date on or
 *     after the stored one
 * @param endOn no occurrence after it, or null
 * @param maxOccurrences occurrences in all, entered and skipped ones included, or null
 * @param autoEnter default false
 * @param autoEnterDays how many days before its due date it is entered automatically, 0 to 31;
 *     default 0, and only 0 when {@code autoEnter} is false
 * @param lines one or more lines, in display order
 */
public record ScheduleInput(
    @OpenApiNullable String uid,
    @OpenApiNullable String accountUid,
    @OpenApiNullable String payeeUid,
    @OpenApiNullable String newPayeeName,
    @OpenApiNullable String memo,
    @OpenApiNullable String number,
    long amountCents,
    @OpenApiNullable String currencyCode,
    @OpenApiRequired String amountMethod,
    @OpenApiNullable Long estimateCount,
    @OpenApiRequired String frequency,
    @OpenApiNullable Long intervalCount,
    @OpenApiNullable Integer monthDay,
    @OpenApiNullable Integer monthDay2,
    @OpenApiRequired String startOn,
    @OpenApiNullable String nextDueOn,
    @OpenApiNullable String endOn,
    @OpenApiNullable Long maxOccurrences,
    @OpenApiNullable Boolean autoEnter,
    @OpenApiNullable Long autoEnterDays,
    @OpenApiRequired List<ScheduleLineInput> lines) {}
