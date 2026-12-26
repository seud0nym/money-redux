package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.server.book.Uid;
import io.github.seud0nym.moneyredux.server.schedule.Frequency;
import io.github.seud0nym.moneyredux.server.schedule.Recurrence;
import io.javalin.http.Context;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * The shape of the schedule request bodies, read with {@link RequestBody}, and the rules that need
 * nothing from the book (docs/schema-design.md, section 3.6): enums, the estimate count, the
 * interval, the days of the month, dates and the maximum. References, sums and the rules that need
 * the stored schedule are checked by {@link ScheduleWriter}.
 */
final class ScheduleInputParser {

  static final int MAX_LINES = 1000;

  static final String FIXED = "fixed";
  static final String AVERAGE = "average";
  static final String CARD_SPENDING = "card_spending";
  static final String LOAN = "loan";
  static final Set<String> AMOUNT_METHODS = Set.of(FIXED, AVERAGE, CARD_SPENDING, LOAN);

  static final String SKIP = "skip";
  static final String CHANGE = "change";

  private static final Set<String> SCHEDULE_FIELDS =
      Set.of(
          "uid",
          "accountUid",
          "payeeUid",
          "newPayeeName",
          "memo",
          "number",
          "amountCents",
          "currencyCode",
          "amountMethod",
          "estimateCount",
          "frequency",
          "intervalCount",
          "monthDay",
          "monthDay2",
          "startOn",
          "nextDueOn",
          "endOn",
          "maxOccurrences",
          "autoEnter",
          "autoEnterDays",
          "lines");
  private static final Set<String> LINE_FIELDS =
      Set.of("uid", "amountCents", "categoryUid", "transferAccountUid", "memo");
  private static final Set<String> EXCEPTION_FIELDS = Set.of("action", "movedToOn", "amountCents");

  private ScheduleInputParser() {}

  /**
   * The request's body as a {@link ScheduleInput}, with {@code intervalCount}, {@code autoEnter}
   * and {@code autoEnterDays} defaulted. A line {@code uid} is allowed only on an update ({@code
   * create} false).
   */
  static ScheduleInput parse(Context ctx, boolean create) {
    RequestBody body = RequestBody.read(ctx, SCHEDULE_FIELDS);
    String ownUid = body.optionalString("uid");
    if (ownUid != null && (!create || !Uid.isValid(ownUid))) {
      throw badRequest("uid");
    }
    String accountUid = body.optionalString("accountUid");
    String payeeUid = body.optionalString("payeeUid");
    String newPayeeName = body.optionalString("newPayeeName");
    if (newPayeeName != null) {
      if (payeeUid != null) {
        throw badRequest("newPayeeName");
      }
      newPayeeName = Lists.name(newPayeeName, "newPayeeName");
    }
    String memo = body.optionalString("memo");
    String number = body.optionalString("number");
    long amountCents = body.requiredLong("amountCents");
    String currencyCode = body.optionalString("currencyCode");
    if ((currencyCode != null) != (accountUid != null)) {
      throw badRequest("currencyCode");
    }

    String amountMethod = body.requiredString("amountMethod");
    if (!AMOUNT_METHODS.contains(amountMethod)) {
      throw badRequest("amountMethod");
    }
    Long estimateCount = body.optionalLong("estimateCount");
    if (AVERAGE.equals(amountMethod) != (estimateCount != null)
        || (estimateCount != null && estimateCount < 1)) {
      throw badRequest("estimateCount");
    }

    Frequency frequency;
    try {
      frequency = Frequency.of(body.requiredString("frequency"));
    } catch (IllegalArgumentException e) {
      throw badRequest("frequency");
    }
    Long interval = body.optionalLong("intervalCount");
    if (interval != null && interval < 1) {
      throw badRequest("intervalCount");
    }
    Integer monthDay = monthDay(body, "monthDay");
    Integer monthDay2 = monthDay(body, "monthDay2");
    if (monthDay != null
        && frequency != Frequency.MONTHLY
        && frequency != Frequency.SEMI_MONTHLY
        && frequency != Frequency.YEARLY) {
      throw badRequest("monthDay");
    }
    if (monthDay2 != null && frequency != Frequency.SEMI_MONTHLY) {
      throw badRequest("monthDay2");
    }

    String startOn = body.requiredDate("startOn");
    long intervalCount = interval == null ? 1L : interval;
    if (frequency == Frequency.SEMI_MONTHLY
        && new Recurrence(frequency, intervalCount, monthDay, monthDay2, LocalDate.parse(startOn))
            .hasDuplicateSemiMonthlyDays()) {
      throw badRequest("monthDay2");
    }
    String nextDueOn = optionalDate(body, "nextDueOn");
    String endOn = optionalDate(body, "endOn");
    Long maxOccurrences = body.optionalLong("maxOccurrences");
    if (maxOccurrences != null && maxOccurrences < 1) {
      throw badRequest("maxOccurrences");
    }
    boolean autoEnter = Boolean.TRUE.equals(body.optionalBoolean("autoEnter"));
    Long early = body.optionalLong("autoEnterDays");
    long autoEnterDays = early == null ? 0L : early;
    if (autoEnterDays < 0 || autoEnterDays > (autoEnter ? ScheduleStore.MAX_AUTO_ENTER_DAYS : 0)) {
      throw badRequest("autoEnterDays");
    }

    List<ScheduleLineInput> lines = new ArrayList<>();
    List<RequestBody> given = body.objectList("lines", LINE_FIELDS, MAX_LINES);
    for (int i = 0; i < given.size(); i++) {
      RequestBody l = given.get(i);
      String at = "lines[" + i + "]";
      String uid = l.optionalString("uid");
      if (uid != null && create) {
        throw badRequest(at + ".uid");
      }
      ScheduleLineInput line =
          new ScheduleLineInput(
              uid,
              l.requiredLong("amountCents"),
              l.optionalString("categoryUid"),
              l.optionalString("transferAccountUid"),
              l.optionalString("memo"));
      if (line.categoryUid() != null && line.transferAccountUid() != null) {
        throw badRequest(at);
      }
      lines.add(line);
    }
    return new ScheduleInput(
        ownUid,
        accountUid,
        payeeUid,
        newPayeeName,
        memo,
        number,
        amountCents,
        currencyCode,
        amountMethod,
        estimateCount,
        frequency.dbValue(),
        intervalCount,
        monthDay,
        monthDay2,
        startOn,
        nextDueOn,
        endOn,
        maxOccurrences,
        autoEnter,
        autoEnterDays,
        List.copyOf(lines));
  }

  /**
   * The body of a one-off change: a skip carries nothing else, a change a date, an amount or both.
   */
  static ScheduleExceptionInput parseException(Context ctx) {
    RequestBody body = RequestBody.read(ctx, EXCEPTION_FIELDS);
    String action = body.optionalString("action");
    if (!SKIP.equals(action) && !CHANGE.equals(action)) {
      throw badRequest("action");
    }
    String movedToOn = optionalDate(body, "movedToOn");
    Long amountCents = body.optionalLong("amountCents");
    if (SKIP.equals(action)) {
      if (movedToOn != null) {
        throw badRequest("movedToOn");
      }
      if (amountCents != null) {
        throw badRequest("amountCents");
      }
    } else if (movedToOn == null && amountCents == null) {
      throw badRequest("body");
    }
    return new ScheduleExceptionInput(action, movedToOn, amountCents);
  }

  /** A day of the month: 1 to 31, or -1 for the last day; null when absent. */
  private static Integer monthDay(RequestBody body, String field) {
    Long v = body.optionalLong(field);
    if (v == null) {
      return null;
    }
    if (v != Recurrence.LAST_DAY && (v < 1 || v > 31)) {
      throw badRequest(field);
    }
    return v.intValue();
  }

  /** A {@code YYYY-MM-DD} date, or null when absent or null. */
  private static String optionalDate(RequestBody body, String field) {
    return body.optionalString(field) == null ? null : body.requiredDate(field);
  }

  static ApiException badRequest(String field) {
    return RequestBody.badRequest(field);
  }
}
