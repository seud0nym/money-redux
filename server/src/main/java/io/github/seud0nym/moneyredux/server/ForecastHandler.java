package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT;
import static io.github.seud0nym.moneyredux.server.db.Tables.PAYEE;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN;

import io.github.seud0nym.moneyredux.server.schedule.Occurrences;
import io.javalin.http.Context;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiContent;
import io.javalin.openapi.OpenApiParam;
import io.javalin.openapi.OpenApiResponse;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import org.jooq.DSLContext;
import org.jooq.Record;

/**
 * {@code GET /api/forecast?account=&until=}: one account's daily balance from today to {@code
 * until}, from its balance today, its transactions dated after today and the occurrences of
 * schedules: its own, and transfer lines from other accounts' schedules into it. Computed on every
 * request, never stored (docs/schema-design.md, 3.6). An occurrence already overdue is counted
 * today, as still to be paid. Sums use exact arithmetic.
 */
final class ForecastHandler {

  static final String PATH = "/api/forecast";

  private ForecastHandler() {}

  /** An item and the day it counts on. */
  private record Dated(LocalDate on, int order, ForecastItem item) {}

  @OpenApi(
      path = PATH,
      methods = HttpMethod.GET,
      operationId = "getForecast",
      summary = "An account's projected daily balance from its transactions and schedules",
      tags = {"Bills"},
      queryParams = {
        @OpenApiParam(name = "account", required = true, description = "Account uid"),
        @OpenApiParam(
            name = "until",
            required = true,
            description = "Last day, YYYY-MM-DD, from today to 3660 days ahead")
      },
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = Forecast.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "404",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void get(Context ctx) {
    LocalDate today = LocalDate.now(ctx.appData(ServerApp.CLOCK));
    String accountUid = ctx.queryParam("account");
    if (accountUid == null || accountUid.isEmpty()) {
      throw new ApiException(400, ErrorCode.BAD_REQUEST, Map.of("field", "account"));
    }
    LocalDate until = BillsHandler.untilParam(ctx, today, true);
    if (until.isBefore(today)) {
      throw new ApiException(400, ErrorCode.BAD_REQUEST, Map.of("field", "until"));
    }
    // One read transaction: one snapshot for the balance, the transactions and the schedules.
    ctx.json(
        ctx.appData(ServerApp.DSL)
            .transactionResult(tx -> forecast(tx.dsl(), accountUid, today, until)));
  }

  private static Forecast forecast(
      DSLContext dsl, String accountUid, LocalDate today, LocalDate until) {
    Record account =
        dsl.select(ACCOUNT.ID, ACCOUNT.UID, ACCOUNT.CURRENCY_CODE)
            .from(ACCOUNT)
            .where(ACCOUNT.UID.eq(accountUid))
            .fetchOne();
    if (account == null) {
      throw new ApiException(404, ErrorCode.NOT_FOUND, Map.of());
    }
    long accountId = account.get(ACCOUNT.ID);
    String currency = account.get(ACCOUNT.CURRENCY_CODE);
    long start = ScheduleStore.balanceBefore(dsl, accountId, today.plusDays(1));

    List<Dated> dated = new ArrayList<>();
    dsl.select(TXN.UID, TXN.POSTED_ON, TXN.AMOUNT_CENTS, PAYEE.NAME)
        .from(TXN)
        .leftJoin(PAYEE)
        .on(PAYEE.ID.eq(TXN.PAYEE_ID))
        .where(TXN.ACCOUNT_ID.eq(accountId))
        .and(TXN.IS_VOID.eq(0L))
        .and(TXN.POSTED_ON.gt(today.toString()))
        .and(TXN.POSTED_ON.le(until.toString()))
        .orderBy(TXN.POSTED_ON, TXN.ID)
        .fetch()
        .forEach(
            r ->
                dated.add(
                    new Dated(
                        LocalDate.parse(r.get(TXN.POSTED_ON)),
                        0,
                        new ForecastItem(
                            "transaction",
                            null,
                            r.get(TXN.UID),
                            null,
                            r.get(TXN.POSTED_ON),
                            r.get(PAYEE.NAME),
                            r.get(TXN.AMOUNT_CENTS)))));

    long omitted = 0;
    List<ScheduleStore.Loaded> schedules = ScheduleStore.active(dsl);
    // Projected together: a loan payment's split counts every schedule's movements into the loan.
    List<List<Occurrences.Occurrence>> projected =
        Occurrences.project(ScheduleStore.plans(schedules), until, ScheduleStore.booked(dsl));
    for (int n = 0; n < schedules.size(); n++) {
      ScheduleStore.Loaded s = schedules.get(n);
      boolean own = Objects.equals(s.accountId(), accountId);
      List<Integer> transferLines = new ArrayList<>();
      for (int i = 0; i < s.lines().size(); i++) {
        if (Objects.equals(s.lines().get(i).transferAccountId(), accountId)) {
          transferLines.add(i);
        }
      }
      if (!own && transferLines.isEmpty()) {
        continue;
      }
      // A transfer from a schedule in another currency, or with no account, cannot be counted in
      // this account's currency without a rate.
      boolean convertible = s.accountId() != null && Objects.equals(s.currency(), currency);
      for (Occurrences.Occurrence o : projected.get(n)) {
        LocalDate on = o.dueOn().isBefore(today) ? today : o.dueOn();
        if (own) {
          dated.add(new Dated(on, 1, item(s, o, o.amountCents())));
        }
        for (int i : transferLines) {
          if (convertible) {
            dated.add(new Dated(on, 1, item(s, o, Math.negateExact(o.lineAmounts().get(i)))));
          } else {
            omitted++;
          }
        }
      }
    }
    dated.sort(
        Comparator.comparing(Dated::on)
            .thenComparingInt(Dated::order)
            .thenComparing(d -> d.item().dueOn()));

    TreeMap<LocalDate, List<ForecastItem>> byDay = new TreeMap<>();
    for (Dated d : dated) {
      byDay.computeIfAbsent(d.on(), k -> new ArrayList<>()).add(d.item());
    }
    List<ForecastDay> days = new ArrayList<>();
    long balance = start;
    for (LocalDate day = today; !day.isAfter(until); day = day.plusDays(1)) {
      List<ForecastItem> items = byDay.getOrDefault(day, List.of());
      for (ForecastItem item : items) {
        balance = Math.addExact(balance, item.amountCents());
      }
      days.add(new ForecastDay(day.toString(), balance, items));
    }
    return new Forecast(
        account.get(ACCOUNT.UID),
        currency,
        today.toString(),
        until.toString(),
        start,
        balance,
        omitted,
        days);
  }

  private static ForecastItem item(
      ScheduleStore.Loaded s, Occurrences.Occurrence o, long amountCents) {
    return new ForecastItem(
        "schedule",
        s.uid(),
        null,
        o.occurrenceOn().toString(),
        o.dueOn().toString(),
        s.payeeName(),
        amountCents);
  }
}
