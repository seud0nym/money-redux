package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.server.schedule.Frequency;
import io.github.seud0nym.moneyredux.server.schedule.Recurrence;
import io.javalin.http.Context;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiContent;
import io.javalin.openapi.OpenApiParam;
import io.javalin.openapi.OpenApiResponse;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * {@code GET /api/schedule-dates}: the dates a rule gives, for the bill editor's preview of a rule
 * not yet saved. It reads nothing from the book; the rule is {@link Recurrence}'s, so the preview
 * agrees with what saving the schedule does. One-off changes and the end of a schedule are not
 * applied.
 */
final class ScheduleDatesHandler {

  static final String PATH = "/api/schedule-dates";

  static final int DEFAULT_COUNT = 5;
  static final int MAX_COUNT = 24;

  private ScheduleDatesHandler() {}

  @OpenApi(
      path = PATH,
      methods = HttpMethod.GET,
      operationId = "scheduleDates",
      summary = "The coming dates of a schedule rule, for a preview",
      tags = {"Schedules"},
      queryParams = {
        @OpenApiParam(name = "frequency", required = true),
        @OpenApiParam(name = "intervalCount", type = Long.class),
        @OpenApiParam(name = "monthDay", type = Integer.class),
        @OpenApiParam(name = "monthDay2", type = Integer.class),
        @OpenApiParam(name = "startOn", required = true, description = "YYYY-MM-DD"),
        @OpenApiParam(
            name = "nextDueOn",
            description = "The first date, as stored; otherwise the rule's first from `from`"),
        @OpenApiParam(name = "from", description = "Default startOn"),
        @OpenApiParam(name = "count", type = Integer.class, description = "1 to 24, default 5")
      },
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = ScheduleDates.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void get(Context ctx) {
    Frequency frequency;
    try {
      frequency = Frequency.of(required(ctx, "frequency"));
    } catch (IllegalArgumentException e) {
      throw RequestBody.badRequest("frequency");
    }
    Long interval = number(ctx, "intervalCount", 1, Long.MAX_VALUE);
    Long monthDay = day(ctx, "monthDay");
    Long monthDay2 = day(ctx, "monthDay2");
    LocalDate startOn = date(ctx, "startOn");
    if (startOn == null) {
      throw RequestBody.badRequest("startOn");
    }
    LocalDate nextDueOn = date(ctx, "nextDueOn");
    LocalDate from = date(ctx, "from");
    Long count = number(ctx, "count", 1, MAX_COUNT);

    Recurrence rule =
        new Recurrence(
            frequency,
            ScheduleStore.ruleInterval(frequency, interval == null ? 1 : interval),
            monthDay == null ? null : monthDay.intValue(),
            monthDay2 == null ? null : monthDay2.intValue(),
            startOn);
    if (rule.hasDuplicateSemiMonthlyDays()) {
      throw RequestBody.badRequest("monthDay2");
    }
    long wanted = count == null ? DEFAULT_COUNT : count;
    List<String> dates = new ArrayList<>();
    LocalDate on =
        nextDueOn != null ? nextDueOn : rule.firstOnOrAfter(from == null ? startOn : from);
    while (on != null && dates.size() < wanted) {
      dates.add(on.toString());
      on = rule.next(on);
    }
    ctx.json(new ScheduleDates(dates));
  }

  private static String required(Context ctx, String name) {
    String v = ctx.queryParam(name);
    if (v == null) {
      throw RequestBody.badRequest(name);
    }
    return v;
  }

  private static LocalDate date(Context ctx, String name) {
    String v = ctx.queryParam(name);
    if (v == null) {
      return null;
    }
    if (!RegisterHandler.isDate(v)) {
      throw RequestBody.badRequest(name);
    }
    return LocalDate.parse(v);
  }

  /** A whole number within bounds, or null when absent. */
  private static Long number(Context ctx, String name, long min, long max) {
    String v = ctx.queryParam(name);
    if (v == null) {
      return null;
    }
    long n;
    try {
      n = Long.parseLong(v);
    } catch (NumberFormatException e) {
      throw RequestBody.badRequest(name);
    }
    if (n < min || n > max) {
      throw RequestBody.badRequest(name);
    }
    return n;
  }

  /** A day of the month: 1 to 31, or -1 for the last day. */
  private static Long day(Context ctx, String name) {
    Long v = number(ctx, name, Recurrence.LAST_DAY, 31);
    if (v != null && v == 0) {
      throw RequestBody.badRequest(name);
    }
    return v;
  }
}
