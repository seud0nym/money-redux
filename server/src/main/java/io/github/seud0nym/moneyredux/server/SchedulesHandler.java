package io.github.seud0nym.moneyredux.server;

import io.javalin.http.Context;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiContent;
import io.javalin.openapi.OpenApiParam;
import io.javalin.openapi.OpenApiRequestBody;
import io.javalin.openapi.OpenApiResponse;
import java.time.LocalDate;

/**
 * Scheduled bills, deposits and transfers: {@code POST /api/schedules} creates one; {@code GET},
 * {@code PUT} and {@code DELETE} on {@code /api/schedules/{uid}} read, replace and delete one;
 * {@code POST /api/schedules/{uid}/end} ends one; {@code PUT} and {@code DELETE} on {@code
 * /api/schedules/{uid}/exceptions/{occurrenceOn}} change one occurrence and undo that. Each request
 * is one database transaction, so a refused or failed request writes nothing; the rules are in
 * {@link ScheduleWriter}. Every write to an existing schedule takes the version its editor read
 * ({@link ScheduleDetail#version()}) in the {@code version} query parameter, and refuses a stale
 * one. A write that changes the schedule tells every window ({@link ChangeMessage}).
 */
final class SchedulesHandler {

  static final String LIST_PATH = "/api/schedules";
  static final String ITEM_PATH = "/api/schedules/{uid}";
  static final String END_PATH = "/api/schedules/{uid}/end";
  static final String EXCEPTION_PATH = "/api/schedules/{uid}/exceptions/{occurrenceOn}";

  private static final String VERSION_DESCRIPTION =
      "The version read; a stale one is refused with STALE";

  private SchedulesHandler() {}

  @OpenApi(
      path = LIST_PATH,
      methods = HttpMethod.POST,
      operationId = "createSchedule",
      summary = "Create a scheduled bill, deposit or transfer",
      tags = {"Schedules"},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = ScheduleInput.class)}),
      responses = {
        @OpenApiResponse(
            status = "201",
            content = {@OpenApiContent(from = ScheduleDetail.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "415",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void create(Context ctx) {
    ScheduleInput in = ScheduleInputParser.parse(ctx, true);
    ScheduleDetail out =
        ServerApp.dsl(ctx).transactionResult(tx -> new ScheduleWriter(tx.dsl()).create(in));
    ServerApp.changed(ctx, ChangeMessage.SCHEDULE, out.uid(), ChangeMessage.CREATED);
    ctx.status(201).json(out);
  }

  @OpenApi(
      path = ITEM_PATH,
      methods = HttpMethod.GET,
      operationId = "getSchedule",
      summary = "A schedule with its lines and one-off changes, active or ended",
      tags = {"Schedules"},
      pathParams = {@OpenApiParam(name = "uid", required = true)},
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = ScheduleDetail.class)}),
        @OpenApiResponse(
            status = "404",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void get(Context ctx) {
    String uid = ctx.pathParam("uid");
    ctx.json(ServerApp.dsl(ctx).transactionResult(tx -> new ScheduleWriter(tx.dsl()).get(uid)));
  }

  @OpenApi(
      path = ITEM_PATH,
      methods = HttpMethod.PUT,
      operationId = "updateSchedule",
      summary = "Replace a schedule's fields and lines",
      tags = {"Schedules"},
      pathParams = {@OpenApiParam(name = "uid", required = true)},
      queryParams = {
        @OpenApiParam(
            name = TransactionsHandler.VERSION,
            type = Long.class,
            required = true,
            description = VERSION_DESCRIPTION)
      },
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = ScheduleInput.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = ScheduleDetail.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "404",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "415",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void update(Context ctx) {
    // The body's media type and shape are checked first, as on POST.
    ScheduleInput in = ScheduleInputParser.parse(ctx, false);
    long version = TransactionsHandler.version(ctx);
    String uid = ctx.pathParam("uid");
    ScheduleDetail out =
        ServerApp.dsl(ctx)
            .transactionResult(tx -> new ScheduleWriter(tx.dsl()).update(uid, version, in));
    updated(ctx, version, out);
    ctx.json(out);
  }

  @OpenApi(
      path = END_PATH,
      methods = HttpMethod.POST,
      operationId = "endSchedule",
      summary = "End a schedule: no more occurrences, kept for history",
      tags = {"Schedules"},
      pathParams = {@OpenApiParam(name = "uid", required = true)},
      queryParams = {
        @OpenApiParam(
            name = TransactionsHandler.VERSION,
            type = Long.class,
            required = true,
            description = VERSION_DESCRIPTION)
      },
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = ScheduleDetail.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "404",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void end(Context ctx) {
    long version = TransactionsHandler.version(ctx);
    String uid = ctx.pathParam("uid");
    ScheduleDetail out =
        ServerApp.dsl(ctx).transactionResult(tx -> new ScheduleWriter(tx.dsl()).end(uid, version));
    ServerApp.changed(ctx, ChangeMessage.SCHEDULE, uid, ChangeMessage.UPDATED);
    ctx.json(out);
  }

  @OpenApi(
      path = ITEM_PATH,
      methods = HttpMethod.DELETE,
      operationId = "deleteSchedule",
      summary = "Delete a schedule no transaction was entered from, with its lines and changes",
      tags = {"Schedules"},
      pathParams = {@OpenApiParam(name = "uid", required = true)},
      queryParams = {
        @OpenApiParam(
            name = TransactionsHandler.VERSION,
            type = Long.class,
            required = true,
            description = VERSION_DESCRIPTION)
      },
      responses = {
        @OpenApiResponse(status = "204"),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "404",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void delete(Context ctx) {
    long version = TransactionsHandler.version(ctx);
    String uid = ctx.pathParam("uid");
    ServerApp.dsl(ctx).transaction(tx -> new ScheduleWriter(tx.dsl()).delete(uid, version));
    ServerApp.changed(ctx, ChangeMessage.SCHEDULE, uid, ChangeMessage.DELETED);
    ctx.status(204);
  }

  @OpenApi(
      path = EXCEPTION_PATH,
      methods = HttpMethod.PUT,
      operationId = "putScheduleException",
      summary = "Skip one occurrence, or move it or change its amount, without changing the series",
      tags = {"Schedules"},
      pathParams = {
        @OpenApiParam(name = "uid", required = true),
        @OpenApiParam(
            name = "occurrenceOn",
            required = true,
            description = "The date the schedule's rule gives, YYYY-MM-DD")
      },
      queryParams = {
        @OpenApiParam(
            name = TransactionsHandler.VERSION,
            type = Long.class,
            required = true,
            description = VERSION_DESCRIPTION)
      },
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = ScheduleExceptionInput.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = ScheduleDetail.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "404",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "415",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void putException(Context ctx) {
    LocalDate on = occurrenceOn(ctx);
    ScheduleExceptionInput in = ScheduleInputParser.parseException(ctx);
    long version = TransactionsHandler.version(ctx);
    String uid = ctx.pathParam("uid");
    ScheduleDetail out =
        ServerApp.dsl(ctx)
            .transactionResult(
                tx -> new ScheduleWriter(tx.dsl()).putException(uid, version, on, in));
    updated(ctx, version, out);
    ctx.json(out);
  }

  @OpenApi(
      path = EXCEPTION_PATH,
      methods = HttpMethod.DELETE,
      operationId = "deleteScheduleException",
      summary = "Undo the change made to one occurrence",
      tags = {"Schedules"},
      pathParams = {
        @OpenApiParam(name = "uid", required = true),
        @OpenApiParam(name = "occurrenceOn", required = true, description = "YYYY-MM-DD")
      },
      queryParams = {
        @OpenApiParam(
            name = TransactionsHandler.VERSION,
            type = Long.class,
            required = true,
            description = VERSION_DESCRIPTION)
      },
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = ScheduleDetail.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "404",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            description =
                "STALE, SCHEDULE_ENDED, or SCHEDULE_OCCURRENCE_PASSED: the date is before the next"
                    + " due date or already entered",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void deleteException(Context ctx) {
    LocalDate on = occurrenceOn(ctx);
    long version = TransactionsHandler.version(ctx);
    String uid = ctx.pathParam("uid");
    ScheduleDetail out =
        ServerApp.dsl(ctx)
            .transactionResult(
                tx -> new ScheduleWriter(tx.dsl()).deleteException(uid, version, on));
    ServerApp.changed(ctx, ChangeMessage.SCHEDULE, uid, ChangeMessage.UPDATED);
    ctx.json(out);
  }

  /** Tells the windows of an update, unless it changed nothing (the version did not move). */
  private static void updated(Context ctx, long versionRead, ScheduleDetail out) {
    if (out.version() != versionRead) {
      ServerApp.changed(ctx, ChangeMessage.SCHEDULE, out.uid(), ChangeMessage.UPDATED);
    }
  }

  /** The {@code occurrenceOn} path parameter: a {@code YYYY-MM-DD} date. */
  private static LocalDate occurrenceOn(Context ctx) {
    String v = ctx.pathParam("occurrenceOn");
    if (!RegisterHandler.isDate(v)) {
      throw RequestBody.badRequest("occurrenceOn");
    }
    return LocalDate.parse(v);
  }
}
