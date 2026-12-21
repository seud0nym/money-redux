package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT;
import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT_GROUP;
import static io.github.seud0nym.moneyredux.server.db.Tables.BOOK;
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
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Record;

/**
 * {@code GET /api/forecast?until=} with {@code account=} (repeated), or {@code group=}, or neither:
 * the daily balance of a set of accounts from today to {@code until}, each on its own line, and
 * their total. Each line comes from the account's balance today, its transactions dated after today
 * and the occurrences of schedules: its own, and transfer lines from other accounts' schedules into
 * it. The total adds up the lines of the accounts in the book's base currency, so a transfer
 * between two accounts of the set leaves it unchanged. Computed on every request, never stored
 * (docs/schema-design.md, 3.6). An occurrence already overdue is counted today, as still to be
 * paid. Sums use exact arithmetic.
 */
final class ForecastHandler {

  static final String PATH = "/api/forecast";

  private ForecastHandler() {}

  /** An item and the day it counts on. */
  private record Dated(LocalDate on, int order, ForecastItem item) {}

  /** An account of the set. */
  private record Member(long id, String uid, String currency) {}

  @OpenApi(
      path = PATH,
      methods = HttpMethod.GET,
      operationId = "getForecast",
      summary = "The projected daily balance of a set of accounts and their total",
      tags = {"Bills"},
      queryParams = {
        @OpenApiParam(
            name = "account",
            type = String[].class,
            description =
                "Account uids, repeated. With neither account nor group: every open account"
                    + " included in forecasts"),
        @OpenApiParam(name = "group", description = "An account group's uid: its open accounts"),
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
    List<String> accountUids = ctx.queryParams("account");
    for (String uid : accountUids) {
      if (uid.isEmpty()) {
        throw badRequest("account");
      }
    }
    String groupUid = ctx.queryParam("group");
    if (groupUid != null && (groupUid.isEmpty() || !accountUids.isEmpty())) {
      throw badRequest("group");
    }
    LocalDate until = BillsHandler.untilParam(ctx, today, true);
    if (until.isBefore(today)) {
      throw badRequest("until");
    }
    // One read transaction: one snapshot for the balances, the transactions and the schedules.
    ctx.json(
        ServerApp.dsl(ctx)
            .transactionResult(
                tx -> {
                  DSLContext dsl = tx.dsl();
                  return forecast(dsl, members(dsl, accountUids, groupUid), today, until);
                }));
  }

  private static ApiException badRequest(String field) {
    return new ApiException(400, ErrorCode.BAD_REQUEST, Map.of("field", field));
  }

  /**
   * The accounts asked for: those named, in the order given (closed or not); else a group's open
   * accounts; else every open account included in forecasts. The last two in display order.
   */
  private static List<Member> members(DSLContext dsl, List<String> accountUids, String groupUid) {
    if (!accountUids.isEmpty()) {
      Set<String> uids = new LinkedHashSet<>(accountUids);
      Map<String, Member> found = new HashMap<>();
      dsl.select(ACCOUNT.ID, ACCOUNT.UID, ACCOUNT.CURRENCY_CODE)
          .from(ACCOUNT)
          .where(ACCOUNT.UID.in(uids))
          .fetch()
          .forEach(r -> found.put(r.get(ACCOUNT.UID), member(r)));
      List<Member> out = new ArrayList<>(uids.size());
      for (String uid : uids) {
        Member m = found.get(uid);
        if (m == null) {
          throw new ApiException(404, ErrorCode.NOT_FOUND, Map.of());
        }
        out.add(m);
      }
      return out;
    }
    Condition which;
    if (groupUid != null) {
      Long groupId =
          dsl.select(ACCOUNT_GROUP.ID)
              .from(ACCOUNT_GROUP)
              .where(ACCOUNT_GROUP.UID.eq(groupUid))
              .fetchOne(ACCOUNT_GROUP.ID);
      if (groupId == null) {
        throw new ApiException(404, ErrorCode.NOT_FOUND, Map.of());
      }
      which = ACCOUNT.ACCOUNT_GROUP_ID.eq(groupId);
    } else {
      which = ACCOUNT.INCLUDE_IN_FORECAST.eq(1L);
    }
    return dsl.select(ACCOUNT.ID, ACCOUNT.UID, ACCOUNT.CURRENCY_CODE)
        .from(ACCOUNT)
        .where(which)
        .and(ACCOUNT.CLOSED_ON.isNull())
        .orderBy(ACCOUNT.SORT_ORDER, ACCOUNT.NAME, ACCOUNT.ID)
        .fetch(ForecastHandler::member);
  }

  private static Member member(Record r) {
    return new Member(r.get(ACCOUNT.ID), r.get(ACCOUNT.UID), r.get(ACCOUNT.CURRENCY_CODE));
  }

  private static Forecast forecast(
      DSLContext dsl, List<Member> members, LocalDate today, LocalDate until) {
    String base = dsl.select(BOOK.BASE_CURRENCY_CODE).from(BOOK).fetchOne(BOOK.BASE_CURRENCY_CODE);
    if (base == null) {
      throw new ApiException(404, ErrorCode.NOT_FOUND, Map.of());
    }
    List<ScheduleStore.Loaded> schedules = ScheduleStore.active(dsl);
    // Projected once, together: a loan payment's split counts every schedule's movements into the
    // loan.
    List<List<Occurrences.Occurrence>> projected =
        Occurrences.project(
            ScheduleStore.plans(schedules), until, ScheduleStore.booked(dsl), today);
    Set<Long> unpaidCards = unpaidCards(dsl, schedules);

    List<ForecastAccount> lines = new ArrayList<>(members.size());
    long[] total = new long[Math.toIntExact(ChronoUnit.DAYS.between(today, until) + 1)];
    long start = 0;
    long omittedTransfers = 0;
    long omittedAccounts = 0;
    for (Member m : members) {
      // Without exchange rates in the book, an account in another currency cannot be added in.
      boolean inTotal = m.currency().equals(base);
      ForecastAccount line =
          line(dsl, m, inTotal, unpaidCards.contains(m.id()), schedules, projected, today, until);
      lines.add(line);
      if (!inTotal) {
        omittedAccounts++;
        continue;
      }
      start = Math.addExact(start, line.startBalanceCents());
      omittedTransfers = Math.addExact(omittedTransfers, line.omittedTransfers());
      for (int i = 0; i < total.length; i++) {
        total[i] = Math.addExact(total[i], line.days().get(i).balanceCents());
      }
    }
    List<ForecastBalance> days = new ArrayList<>(total.length);
    for (int i = 0; i < total.length; i++) {
      days.add(new ForecastBalance(today.plusDays(i).toString(), total[i]));
    }
    return new Forecast(
        base,
        today.toString(),
        until.toString(),
        start,
        total[total.length - 1],
        omittedTransfers,
        omittedAccounts,
        days,
        lowPoints(days),
        lines);
  }

  /** The cards to be paid their statement balance that no active schedule pays. */
  private static Set<Long> unpaidCards(DSLContext dsl, List<ScheduleStore.Loaded> schedules) {
    Set<Long> out = new HashSet<>(ScheduleStore.statementBalanceCards(dsl).keySet());
    for (ScheduleStore.Loaded s : schedules) {
      // A schedule whose remaining occurrences are all skipped pays nothing.
      if (!s.plan().cardPayments().isEmpty()
          && Occurrences.advance(s.plan()).occurrenceOn() != null) {
        s.plan().cardPayments().forEach(c -> out.remove(c.accountId()));
      }
    }
    return out;
  }

  /** One account's line, from its transactions and the projected schedules. */
  private static ForecastAccount line(
      DSLContext dsl,
      Member m,
      boolean inTotal,
      boolean paymentMissing,
      List<ScheduleStore.Loaded> schedules,
      List<List<Occurrences.Occurrence>> projected,
      LocalDate today,
      LocalDate until) {
    long accountId = m.id();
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
      boolean convertible = s.accountId() != null && Objects.equals(s.currency(), m.currency());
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
    List<ForecastBalance> balances = new ArrayList<>();
    long balance = start;
    for (LocalDate day = today; !day.isAfter(until); day = day.plusDays(1)) {
      List<ForecastItem> items = byDay.getOrDefault(day, List.of());
      for (ForecastItem item : items) {
        balance = Math.addExact(balance, item.amountCents());
      }
      days.add(new ForecastDay(day.toString(), balance, items));
      balances.add(new ForecastBalance(day.toString(), balance));
    }
    return new ForecastAccount(
        m.uid(),
        m.currency(),
        inTotal,
        start,
        balance,
        omitted,
        paymentMissing,
        days,
        lowPoints(balances));
  }

  /**
   * The days the balance bottoms out on: each day lower than the last different balance before it
   * and lower than the next different balance after it (a flat stretch counts once, on its first
   * day), and the lowest day of all (the first, if several) when it is lower than the first day or
   * there is another low point. {@code days} in date order; the result too. The rule of the web's
   * {@code lowPoints}.
   */
  static List<ForecastBalance> lowPoints(List<ForecastBalance> days) {
    if (days.isEmpty()) {
      return List.of();
    }
    // The first day of each run of equal balances.
    List<ForecastBalance> steps = new ArrayList<>();
    for (int i = 0; i < days.size(); i++) {
      if (i == 0 || days.get(i).balanceCents() != days.get(i - 1).balanceCents()) {
        steps.add(days.get(i));
      }
    }
    Set<ForecastBalance> out = new HashSet<>();
    for (int i = 1; i < steps.size() - 1; i++) {
      long b = steps.get(i).balanceCents();
      if (b < steps.get(i - 1).balanceCents() && b < steps.get(i + 1).balanceCents()) {
        out.add(steps.get(i));
      }
    }
    ForecastBalance lowest = steps.get(0);
    for (ForecastBalance d : steps) {
      if (d.balanceCents() < lowest.balanceCents()) {
        lowest = d;
      }
    }
    // A forecast that never dips has no low point to mark; a flat one has none either.
    if (lowest.balanceCents() < steps.get(0).balanceCents() || !out.isEmpty()) {
      out.add(lowest);
    }
    return days.stream().filter(out::contains).toList();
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
