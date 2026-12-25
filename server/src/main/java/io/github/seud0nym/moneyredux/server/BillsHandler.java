package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT;
import static io.github.seud0nym.moneyredux.server.db.Tables.BOOK;
import static io.github.seud0nym.moneyredux.server.db.Tables.SCHEDULE;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN_SPLIT;

import io.github.seud0nym.moneyredux.server.book.Uid;
import io.github.seud0nym.moneyredux.server.schedule.Occurrences;
import io.javalin.http.Context;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiContent;
import io.javalin.openapi.OpenApiParam;
import io.javalin.openapi.OpenApiRequestBody;
import io.javalin.openapi.OpenApiResponse;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;

/**
 * {@code GET /api/bills}: the coming occurrences of active schedules. {@code POST
 * /api/bills/{uid}/enter} enters the next occurrence as a transaction and advances the schedule;
 * {@code POST /api/bills/{uid}/skip} advances it without a transaction.
 *
 * <p>Occurrences come from {@link Occurrences}: rule dates from the stored {@code next_due_on},
 * one-off exceptions, and a loan payment's principal and interest worked out for each payment.
 * Entering or skipping names the occurrence, and must name the schedule's next one: a request
 * repeated after it succeeded is refused, so an occurrence is never entered twice. Both also name
 * the version of the bill the user reviewed ({@link #version}): one that has changed since, as a
 * re-import or an edit can change it, is refused.
 */
final class BillsHandler {

  static final String LIST_PATH = "/api/bills";
  static final String ENTER_PATH = "/api/bills/{uid}/enter";
  static final String SKIP_PATH = "/api/bills/{uid}/skip";

  /** The properties of a {@link BillRequest}: any other is refused. */
  private static final Set<String> FIELDS =
      Set.of("occurrenceOn", "version", "postedOn", "cardAccountUid", "cardAmountCents");

  /** How far ahead {@code until} may reach: about ten years. */
  static final int MAX_DAYS_AHEAD = 3660;

  private BillsHandler() {}

  @OpenApi(
      path = LIST_PATH,
      methods = HttpMethod.GET,
      operationId = "listBills",
      summary = "Coming occurrences of scheduled bills, deposits and transfers",
      tags = {"Bills"},
      queryParams = {
        @OpenApiParam(
            name = "until",
            description =
                "Last due date, YYYY-MM-DD, at most 3660 days ahead: every occurrence due by then."
                    + " Without it, each active schedule's next occurrence")
      },
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = BillList.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void list(Context ctx) {
    LocalDate today = LocalDate.now(ctx.appData(ServerApp.CLOCK));
    LocalDate until = untilParam(ctx, today, false);
    DSLContext dsl = ServerApp.dsl(ctx);
    ctx.json(dsl.transactionResult(tx -> list(tx.dsl(), today, until)));
  }

  private static BillList list(DSLContext dsl, LocalDate today, LocalDate until) {
    record Entry(LocalDate due, long scheduleId, LocalDate on, Bill bill) {}
    List<Entry> entries = new ArrayList<>();
    List<ScheduleStore.Loaded> schedules = ScheduleStore.active(dsl);
    List<List<Occurrences.Occurrence>> projected =
        Occurrences.project(
            ScheduleStore.plans(schedules), until, ScheduleStore.booked(dsl), today);
    // What the amounts of a reminder with no account are in: nothing else says.
    String base = dsl.select(BOOK.BASE_CURRENCY_CODE).from(BOOK).fetchOne(BOOK.BASE_CURRENCY_CODE);
    for (int i = 0; i < schedules.size(); i++) {
      ScheduleStore.Loaded s = schedules.get(i);
      for (Occurrences.Occurrence o : projected.get(i)) {
        entries.add(new Entry(o.dueOn(), s.id(), o.occurrenceOn(), bill(s, o, today, base)));
      }
    }
    entries.sort(
        Comparator.comparing(Entry::due)
            .thenComparingLong(Entry::scheduleId)
            .thenComparing(Entry::on));
    return new BillList(entries.stream().map(Entry::bill).toList());
  }

  /**
   * The next occurrence of the schedule that pays {@code card} ({@link ScheduleStore#payingLine}),
   * as {@code GET /api/bills} gives it: the one due first, then the older schedule. Null when no
   * schedule pays it.
   */
  static Bill cardBill(DSLContext dsl, long card, LocalDate today) {
    List<ScheduleStore.Loaded> schedules = ScheduleStore.active(dsl);
    List<List<Occurrences.Occurrence>> next =
        Occurrences.project(ScheduleStore.plans(schedules), null, ScheduleStore.booked(dsl), today);
    String base = dsl.select(BOOK.BASE_CURRENCY_CODE).from(BOOK).fetchOne(BOOK.BASE_CURRENCY_CODE);
    ScheduleStore.Loaded pays = null;
    Occurrences.Occurrence first = null;
    // In id order, so the older of two due the same day stays.
    for (int i = 0; i < schedules.size(); i++) {
      if (ScheduleStore.payingLine(schedules.get(i), card) < 0 || next.get(i).isEmpty()) {
        continue;
      }
      Occurrences.Occurrence o = next.get(i).get(0);
      if (first == null || o.dueOn().isBefore(first.dueOn())) {
        pays = schedules.get(i);
        first = o;
      }
    }
    return pays == null ? null : bill(pays, first, today, base);
  }

  private static Bill bill(
      ScheduleStore.Loaded s, Occurrences.Occurrence o, LocalDate today, String base) {
    List<BillLine> lines = new ArrayList<>(s.lines().size());
    for (int i = 0; i < s.lines().size(); i++) {
      ScheduleStore.LineInfo l = s.lines().get(i);
      lines.add(
          new BillLine(
              l.lineNo(),
              o.lineAmounts().get(i),
              l.categoryUid(),
              l.categoryPath(),
              l.transferAccountUid(),
              l.transferAccountName(),
              l.loanPart(),
              l.memo()));
    }
    return new Bill(
        s.uid(),
        o.occurrenceOn().toString(),
        o.dueOn().toString(),
        o.dueOn().isBefore(today),
        s.accountUid(),
        s.accountName(),
        s.currency() != null ? s.currency() : base,
        s.payeeUid(),
        s.payeeName(),
        s.memo(),
        s.number(),
        o.amountCents(),
        s.amountMethod(),
        s.frequency(),
        s.intervalCount(),
        s.autoEnter(),
        o.linesMatch(),
        version(s, o),
        lines);
  }

  /**
   * The version of a listed occurrence: a digest of all that entering it would write, so it moves
   * when any of that changes, by any writer, and an amount worked out from other data (a loan or a
   * card payment) included. What entering does not write, such as a name or how often the bill
   * repeats, does not move it. As a digest of data values, it is never logged.
   */
  private static long version(ScheduleStore.Loaded s, Occurrences.Occurrence o) {
    MessageDigest md = ScheduleWriter.sha256();
    ScheduleWriter.digestValues(
        md,
        'b',
        o.occurrenceOn(),
        o.dueOn(),
        s.accountUid(),
        s.currency(),
        s.payeeUid(),
        s.number(),
        s.memo(),
        o.amountCents());
    for (int i = 0; i < s.lines().size(); i++) {
      ScheduleStore.LineInfo l = s.lines().get(i);
      ScheduleWriter.digestValues(
          md, 'l', o.lineAmounts().get(i), l.categoryUid(), l.transferAccountUid(), l.memo());
    }
    return ScheduleWriter.version(md);
  }

  /**
   * The version of the schedule's next occurrence as {@code GET /api/bills} gives it now. Every
   * schedule is read, as there: another bill can change what a loan or a card payment comes to.
   */
  private static long listedVersion(DSLContext dsl, long scheduleId, LocalDate today) {
    List<ScheduleStore.Loaded> schedules = ScheduleStore.active(dsl);
    List<List<Occurrences.Occurrence>> next =
        Occurrences.project(ScheduleStore.plans(schedules), null, ScheduleStore.booked(dsl), today);
    for (int i = 0; i < schedules.size(); i++) {
      if (schedules.get(i).id() == scheduleId) {
        return version(schedules.get(i), next.get(i).get(0));
      }
    }
    throw new IllegalStateException("a schedule with a next occurrence is not listed");
  }

  @OpenApi(
      path = ENTER_PATH,
      methods = HttpMethod.POST,
      operationId = "enterBill",
      summary = "Enter a schedule's next occurrence as a transaction and advance the schedule",
      tags = {"Bills"},
      pathParams = {@OpenApiParam(name = "uid", required = true, description = "Schedule uid")},
      requestBody = @OpenApiRequestBody(content = {@OpenApiContent(from = BillRequest.class)}),
      responses = {
        @OpenApiResponse(
            status = "201",
            content = {@OpenApiContent(from = BillResult.class)}),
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
  static void enter(Context ctx) {
    RequestBody body = RequestBody.read(ctx, FIELDS);
    LocalDate occurrenceOn = LocalDate.parse(body.requiredDate("occurrenceOn"));
    String posted = body.optionalString("postedOn");
    LocalDate postedOn = posted == null ? null : LocalDate.parse(body.requiredDate("postedOn"));
    long version = body.requiredLong("version");
    CardAmount card = cardAmount(body);
    String uid = ctx.pathParam("uid");
    LocalDate today = LocalDate.now(ctx.appData(ServerApp.CLOCK));
    BillResult result =
        ServerApp.dsl(ctx)
            .transactionResult(
                tx -> advance(tx.dsl(), uid, occurrenceOn, version, true, postedOn, card, today));
    ServerApp.changed(ctx, ChangeMessage.SCHEDULE, uid, ChangeMessage.UPDATED);
    ctx.status(201).json(result);
  }

  @OpenApi(
      path = SKIP_PATH,
      methods = HttpMethod.POST,
      operationId = "skipBill",
      summary = "Skip a schedule's next occurrence",
      tags = {"Bills"},
      pathParams = {@OpenApiParam(name = "uid", required = true, description = "Schedule uid")},
      requestBody = @OpenApiRequestBody(content = {@OpenApiContent(from = BillRequest.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = BillResult.class)}),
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
  static void skip(Context ctx) {
    RequestBody body = RequestBody.read(ctx, FIELDS);
    LocalDate occurrenceOn = LocalDate.parse(body.requiredDate("occurrenceOn"));
    if (body.optionalString("postedOn") != null) {
      // Not used by a skip, but held to the same form as on enter.
      body.requiredDate("postedOn");
    }
    for (String field : List.of("cardAccountUid", "cardAmountCents")) {
      // A skip writes no transaction, so there is nothing to pay.
      if (body.given(field)) {
        throw badRequest(field);
      }
    }
    long version = body.requiredLong("version");
    String uid = ctx.pathParam("uid");
    LocalDate today = LocalDate.now(ctx.appData(ServerApp.CLOCK));
    BillResult result =
        ServerApp.dsl(ctx)
            .transactionResult(
                tx -> advance(tx.dsl(), uid, occurrenceOn, version, false, null, null, today));
    ServerApp.changed(ctx, ChangeMessage.SCHEDULE, uid, ChangeMessage.UPDATED);
    ctx.json(result);
  }

  /** What the user reviewed to pay a card with the bill, in place of its line's amount. */
  private record CardAmount(String accountUid, long cents) {}

  /** {@code cardAccountUid} and {@code cardAmountCents}: both or neither. */
  private static CardAmount cardAmount(RequestBody body) {
    if (!body.given("cardAccountUid") && !body.given("cardAmountCents")) {
      return null;
    }
    String uid = body.requiredString("cardAccountUid");
    long cents = body.requiredLong("cardAmountCents");
    if (cents <= 0 || cents > StatementsHandler.MAX_CENTS) {
      throw badRequest("cardAmountCents");
    }
    return new CardAmount(uid, cents);
  }

  /**
   * The occurrence with the line that pays the card paying {@code card}'s amount: the total moves
   * by the same difference.
   */
  private static Occurrences.Occurrence paying(
      DSLContext dsl, ScheduleStore.Loaded s, Occurrences.Occurrence o, CardAmount card) {
    Long id =
        dsl.select(ACCOUNT.ID)
            .from(ACCOUNT)
            .where(ACCOUNT.UID.eq(card.accountUid()))
            .and(ACCOUNT.KIND.eq("credit_card"))
            .fetchOne(ACCOUNT.ID);
    int line = id == null ? -1 : ScheduleStore.payingLine(s, id);
    if (line < 0) {
      throw badRequest("cardAccountUid");
    }
    // The card's own schedule takes money into itself; any other takes it out of its account.
    long signed = id.equals(s.accountId()) ? card.cents() : -card.cents();
    List<Long> amounts = new ArrayList<>(o.lineAmounts());
    long total = Math.addExact(Math.subtractExact(o.amountCents(), amounts.get(line)), signed);
    amounts.set(line, signed);
    return new Occurrences.Occurrence(
        o.occurrenceOn(), o.dueOn(), total, List.copyOf(amounts), o.linesMatch());
  }

  /**
   * Enters or skips the schedule's next occurrence in one database transaction: every check comes
   * before the first write, so a refused request writes nothing.
   *
   * @param version the version of the bill the user reviewed
   * @param enter true to enter the occurrence, false to skip it
   */
  private static BillResult advance(
      DSLContext dsl,
      String uid,
      LocalDate occurrenceOn,
      long version,
      boolean enter,
      LocalDate postedOn,
      CardAmount card,
      LocalDate today) {
    lockForWrite(dsl);
    ScheduleStore.Loaded s = ScheduleStore.byUid(dsl, uid);
    if (s == null) {
      throw new ApiException(404, ErrorCode.NOT_FOUND, Map.of());
    }
    if (s.plan().nextDueOn() == null) {
      throw conflict(ErrorCode.BILL_ENDED);
    }
    // Dates first: the occurrence is worked out only once it is known to be the one requested.
    Occurrences.Advance a = Occurrences.advance(s.plan());
    if (a.occurrenceOn() == null) {
      throw conflict(ErrorCode.BILL_ENDED);
    }
    if (!a.occurrenceOn().equals(occurrenceOn)) {
      throw conflict(ErrorCode.BILL_NOT_DUE);
    }
    if (listedVersion(dsl, s.id(), today) != version) {
      throw conflict(ErrorCode.BILL_CHANGED);
    }
    return move(dsl, s, a, enter, postedOn, card, today);
  }

  /**
   * Takes the database's write lock before anything is read, as {@link TxnStore} does: a write
   * committed between the reads and this transaction's own would otherwise make it fail.
   */
  static void lockForWrite(DSLContext dsl) {
    dsl.update(SCHEDULE).set(SCHEDULE.ID, SCHEDULE.ID).where(DSL.falseCondition()).execute();
  }

  /**
   * Enters the schedule's next occurrence on its due date, as {@link #enter} does, with no review
   * by the user: for a bill entered automatically. Call it in a transaction, which a refusal rolls
   * back.
   *
   * @throws ApiException 409 when there is no occurrence to come or it cannot be entered
   */
  static void enterNext(DSLContext dsl, String uid, LocalDate today) {
    ScheduleStore.Loaded s = ScheduleStore.byUid(dsl, uid);
    if (s == null || s.plan().nextDueOn() == null) {
      throw conflict(ErrorCode.BILL_ENDED);
    }
    Occurrences.Advance a = Occurrences.advance(s.plan());
    if (a.occurrenceOn() == null) {
      throw conflict(ErrorCode.BILL_ENDED);
    }
    move(dsl, s, a, true, null, null, today);
  }

  /** Enters or skips the occurrence that {@code a} passes, and moves the schedule on. */
  private static BillResult move(
      DSLContext dsl,
      ScheduleStore.Loaded s,
      Occurrences.Advance a,
      boolean enter,
      LocalDate postedOn,
      CardAmount card,
      LocalDate today) {
    String txnUid = null;
    if (enter) {
      if (s.accountId() == null) {
        throw conflict(ErrorCode.BILL_NO_ACCOUNT);
      }
      // An entered loan or card payment is worked out from booked money only.
      Occurrences.Occurrence o =
          Occurrences.entry(s.plan(), a.occurrenceOn(), ScheduleStore.booked(dsl), today);
      if (card != null) {
        o = paying(dsl, s, o, card);
      }
      if (!o.linesMatch()) {
        throw conflict(ErrorCode.BILL_SPLITS_MISMATCH);
      }
      for (int i = 0; i < s.lines().size(); i++) {
        ScheduleStore.LineInfo l = s.lines().get(i);
        if (l.transferAccountId() == null) {
          continue;
        }
        if (o.lineAmounts().get(i) == Long.MIN_VALUE) {
          throw badRequest("lines[" + i + "].amountCents");
        }
        if (l.transferAccountId().equals(s.accountId())) {
          throw conflict(ErrorCode.TRANSFER_SAME_ACCOUNT);
        }
        if (!Objects.equals(l.transferCurrency(), s.currency())) {
          throw conflict(ErrorCode.BILL_TRANSFER_CURRENCY);
        }
      }
      txnUid = write(dsl, s, o, postedOn == null ? o.dueOn() : postedOn);
    }
    LocalDate next = a.nextDueOn();
    dsl.update(SCHEDULE)
        .set(SCHEDULE.NEXT_DUE_ON, next == null ? null : next.toString())
        .set(SCHEDULE.IS_ACTIVE, next == null ? 0L : 1L)
        .set(SCHEDULE.OCCURRENCES_DONE, Math.addExact(s.plan().occurrencesDone(), a.datesPassed()))
        .where(SCHEDULE.ID.eq(s.id()))
        .execute();
    return new BillResult(s.uid(), txnUid, next == null ? null : next.toString(), next != null);
  }

  /**
   * Writes the occurrence as a transaction in the schedule's account, one split per line. A
   * transfer line gets its other side: a one-line transaction in the other account, the two splits
   * pointing at each other (the key is deferred, so both are in place by the commit).
   */
  private static String write(
      DSLContext dsl, ScheduleStore.Loaded s, Occurrences.Occurrence o, LocalDate postedOn) {
    String uid = Uid.next();
    long txnId =
        insertTxn(
            dsl, uid, s.accountId(), postedOn, s, s.memo(), o.amountCents(), o.occurrenceOn());
    for (int i = 0; i < s.lines().size(); i++) {
      ScheduleStore.LineInfo l = s.lines().get(i);
      long amount = o.lineAmounts().get(i);
      Long categoryId = l.transferAccountId() == null ? l.categoryId() : null;
      long splitId = insertSplit(dsl, txnId, i, amount, categoryId, l.memo(), null);
      if (l.transferAccountId() != null) {
        long otherTxnId =
            insertTxn(
                dsl,
                Uid.next(),
                l.transferAccountId(),
                postedOn,
                s,
                l.memo() != null ? l.memo() : s.memo(),
                Math.negateExact(amount),
                o.occurrenceOn());
        long otherSplitId =
            insertSplit(dsl, otherTxnId, 0, Math.negateExact(amount), null, l.memo(), splitId);
        dsl.update(TXN_SPLIT)
            .set(TXN_SPLIT.TRANSFER_SPLIT_ID, otherSplitId)
            .where(TXN_SPLIT.ID.eq(splitId))
            .execute();
      }
    }
    return uid;
  }

  private static long insertTxn(
      DSLContext dsl,
      String uid,
      long accountId,
      LocalDate postedOn,
      ScheduleStore.Loaded s,
      String memo,
      long amountCents,
      LocalDate occurrenceOn) {
    return dsl.insertInto(TXN)
        .set(TXN.UID, uid)
        .set(TXN.ACCOUNT_ID, accountId)
        .set(TXN.POSTED_ON, postedOn.toString())
        .set(TXN.KIND, "standard")
        .set(TXN.NUMBER, s.number())
        .set(TXN.PAYEE_ID, s.payeeId())
        .set(TXN.MEMO, memo)
        .set(TXN.AMOUNT_CENTS, amountCents)
        .set(TXN.CLEARED_STATE, "uncleared")
        .set(TXN.IS_VOID, 0L)
        .set(TXN.SCHEDULE_OCCURRENCE_ON, occurrenceOn.toString())
        .set(TXN.SCHEDULE_ID, s.id())
        .returning(TXN.ID)
        .fetchSingle()
        .get(TXN.ID);
  }

  private static long insertSplit(
      DSLContext dsl,
      long txnId,
      int lineNo,
      long amountCents,
      Long categoryId,
      String memo,
      Long transferSplitId) {
    return dsl.insertInto(TXN_SPLIT)
        .set(TXN_SPLIT.UID, Uid.next())
        .set(TXN_SPLIT.TXN_ID, txnId)
        .set(TXN_SPLIT.LINE_NO, (long) lineNo)
        .set(TXN_SPLIT.AMOUNT_CENTS, amountCents)
        .set(TXN_SPLIT.CATEGORY_ID, categoryId)
        .set(TXN_SPLIT.MEMO, memo)
        .set(TXN_SPLIT.TRANSFER_SPLIT_ID, transferSplitId)
        .returning(TXN_SPLIT.ID)
        .fetchSingle()
        .get(TXN_SPLIT.ID);
  }

  private static ApiException conflict(ErrorCode code) {
    return new ApiException(409, code, Map.of());
  }

  private static ApiException badRequest(String field) {
    return new ApiException(400, ErrorCode.BAD_REQUEST, Map.of("field", field));
  }

  /**
   * The {@code until} parameter: a date no more than {@link #MAX_DAYS_AHEAD} days after today. Null
   * when absent and not required.
   */
  static LocalDate untilParam(Context ctx, LocalDate today, boolean required) {
    String v = ctx.queryParam("until");
    if (v == null) {
      if (required) {
        throw badRequest("until");
      }
      return null;
    }
    if (!RegisterHandler.isDate(v)) {
      throw badRequest("until");
    }
    LocalDate until = LocalDate.parse(v);
    if (until.isAfter(today.plusDays(MAX_DAYS_AHEAD))) {
      throw badRequest("until");
    }
    return until;
  }
}
