package io.github.seud0nym.moneyredux.server;

import io.javalin.http.Context;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiContent;
import io.javalin.openapi.OpenApiParam;
import io.javalin.openapi.OpenApiRequestBody;
import io.javalin.openapi.OpenApiResponse;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Reconciling an account against a bank or card statement: {@code GET} and {@code POST
 * /api/accounts/{uid}/statements}, {@code GET}, {@code PUT} and {@code DELETE} on {@code
 * /api/statements/{uid}}, and {@code POST} to its {@code ticks}, {@code auto-balance}, {@code
 * adjustment} and {@code finish}. Each request is one database transaction, so a refused request
 * writes nothing. The rules are in {@link StatementStore}. Every write to a statement takes the
 * version read ({@link StatementSummary#version()}) in the {@code version} query parameter, refuses
 * a stale one, and tells every window ({@link ChangeMessage}) when it changes something.
 */
final class StatementsHandler {

  static final String LIST_PATH = "/api/accounts/{uid}/statements";
  static final String ITEM_PATH = "/api/statements/{uid}";
  static final String TICKS_PATH = "/api/statements/{uid}/ticks";
  static final String AUTO_BALANCE_PATH = "/api/statements/{uid}/auto-balance";
  static final String ADJUSTMENT_PATH = "/api/statements/{uid}/adjustment";
  static final String FINISH_PATH = "/api/statements/{uid}/finish";
  static final String PAYMENT_PATH = "/api/statements/{uid}/payment";

  /** The most transactions one request ticks, and the most it unticks. */
  static final int MAX_TICKS = 10_000;

  /** The largest amount accepted, either sign: a JavaScript number holds it exactly. */
  static final long MAX_CENTS = (1L << 53) - 1;

  private static final String VERSION_DESCRIPTION =
      "The statement's version read; a stale one is refused with STALE";

  private static final Set<String> DETAIL_FIELDS =
      Set.of(
          "statementOn",
          "openingBalanceCents",
          "closingBalanceCents",
          "currencyCode",
          "minimumPaymentCents",
          "paymentDueOn",
          "fee",
          "interest");
  private static final Set<String> ENTRY_FIELDS = Set.of("amountCents", "postedOn", "categoryUid");
  private static final Set<String> TICK_FIELDS = Set.of("tick", "untick");
  private static final Set<String> ADJUSTMENT_FIELDS = Set.of("categoryUid");

  private StatementsHandler() {}

  @OpenApi(
      path = LIST_PATH,
      methods = HttpMethod.GET,
      operationId = "listStatements",
      summary = "An account's statements, and the opening balance to offer for the next",
      tags = {"Statements"},
      pathParams = {@OpenApiParam(name = "uid", required = true, description = "The account")},
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = StatementList.class)}),
        @OpenApiResponse(
            status = "404",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void list(Context ctx) {
    String uid = ctx.pathParam("uid");
    ctx.json(ServerApp.dsl(ctx).transactionResult(tx -> new StatementStore(tx.dsl()).list(uid)));
  }

  @OpenApi(
      path = LIST_PATH,
      methods = HttpMethod.POST,
      operationId = "startStatement",
      summary = "Start reconciling an account against a statement",
      tags = {"Statements"},
      pathParams = {@OpenApiParam(name = "uid", required = true, description = "The account")},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = StatementInput.class)}),
      responses = {
        @OpenApiResponse(
            status = "201",
            content = {@OpenApiContent(from = StatementDetail.class)}),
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
  static void start(Context ctx) {
    StatementInput in = details(ctx);
    String accountUid = ctx.pathParam("uid");
    StatementDetail out =
        ServerApp.dsl(ctx)
            .transactionResult(tx -> new StatementStore(tx.dsl()).start(accountUid, in));
    ServerApp.changed(ctx, ChangeMessage.STATEMENT, out.statement().uid(), ChangeMessage.CREATED);
    ctx.status(201).json(out);
  }

  @OpenApi(
      path = ITEM_PATH,
      methods = HttpMethod.GET,
      operationId = "getStatement",
      summary = "A statement with its details, transactions and difference",
      tags = {"Statements"},
      pathParams = {@OpenApiParam(name = "uid", required = true)},
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = StatementDetail.class)}),
        @OpenApiResponse(
            status = "404",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void get(Context ctx) {
    String uid = ctx.pathParam("uid");
    ctx.json(ServerApp.dsl(ctx).transactionResult(tx -> new StatementStore(tx.dsl()).get(uid)));
  }

  @OpenApi(
      path = ITEM_PATH,
      methods = HttpMethod.PUT,
      operationId = "updateStatement",
      summary = "Replace an unfinished statement's details",
      tags = {"Statements"},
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
              content = {@OpenApiContent(from = StatementInput.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = StatementDetail.class)}),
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
    StatementInput in = details(ctx);
    long version = TransactionsHandler.version(ctx);
    String uid = ctx.pathParam("uid");
    StatementDetail out =
        ServerApp.dsl(ctx)
            .transactionResult(tx -> new StatementStore(tx.dsl()).update(uid, version, in));
    updated(ctx, version, out.statement());
    ctx.json(out);
  }

  @OpenApi(
      path = ITEM_PATH,
      methods = HttpMethod.DELETE,
      operationId = "deleteStatement",
      summary = "Discard an unfinished statement, or undo the account's latest finished one",
      tags = {"Statements"},
      pathParams = {@OpenApiParam(name = "uid", required = true)},
      queryParams = {
        @OpenApiParam(
            name = TransactionsHandler.VERSION,
            type = Long.class,
            required = true,
            description = VERSION_DESCRIPTION),
        @OpenApiParam(
            name = TransactionsHandler.CONFIRM_RECONCILED,
            type = Long.class,
            description = TransactionsHandler.CONFIRM_DESCRIPTION)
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
    Long confirmed = TransactionsHandler.confirmReconciled(ctx);
    String uid = ctx.pathParam("uid");
    Set<String> unfinished = new LinkedHashSet<>();
    ServerApp.dsl(ctx)
        .transaction(
            tx -> unfinished.addAll(new StatementStore(tx.dsl()).delete(uid, version, confirmed)));
    ServerApp.changed(ctx, ChangeMessage.STATEMENT, uid, ChangeMessage.DELETED);
    TransactionsHandler.madeUnfinished(ctx, unfinished);
    ctx.status(204);
  }

  @OpenApi(
      path = TICKS_PATH,
      methods = HttpMethod.POST,
      operationId = "tickStatement",
      summary = "Tick transactions that are on an unfinished statement, and untick others",
      tags = {"Statements"},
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
              content = {@OpenApiContent(from = StatementTicksInput.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = StatementTicks.class)}),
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
  static void ticks(Context ctx) {
    RequestBody body = RequestBody.read(ctx, TICK_FIELDS);
    List<String> tick = uids(body, "tick");
    List<String> untick = uids(body, "untick");
    Set<String> ticked = new HashSet<>(tick);
    for (int i = 0; i < untick.size(); i++) {
      if (ticked.contains(untick.get(i))) {
        throw RequestBody.badRequest("untick[" + i + "]");
      }
    }
    long version = TransactionsHandler.version(ctx);
    String uid = ctx.pathParam("uid");
    StatementTicks out =
        ServerApp.dsl(ctx)
            .transactionResult(tx -> new StatementStore(tx.dsl()).tick(uid, version, tick, untick));
    updated(ctx, version, out.statement());
    ctx.json(out);
  }

  @OpenApi(
      path = AUTO_BALANCE_PATH,
      methods = HttpMethod.POST,
      operationId = "autoBalanceStatement",
      summary =
          "Work out which transactions are on an unfinished statement, and tick them when there is"
              + " one answer",
      tags = {"Statements"},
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
            content = {@OpenApiContent(from = StatementAutoBalance.class)}),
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
  static void autoBalance(Context ctx) {
    long version = TransactionsHandler.version(ctx);
    String uid = ctx.pathParam("uid");
    StatementAutoBalance out =
        ServerApp.dsl(ctx)
            .transactionResult(tx -> new StatementStore(tx.dsl()).autoBalance(uid, version));
    updated(ctx, version, out.detail().statement());
    ctx.json(out);
  }

  @OpenApi(
      path = ADJUSTMENT_PATH,
      methods = HttpMethod.POST,
      operationId = "adjustStatement",
      summary =
          "Enter, change or remove the one adjustment that brings an unfinished statement's"
              + " difference to zero",
      tags = {"Statements"},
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
              content = {@OpenApiContent(from = StatementAdjustmentInput.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = StatementDetail.class)}),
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
  static void adjust(Context ctx) {
    String categoryUid = RequestBody.read(ctx, ADJUSTMENT_FIELDS).requiredString("categoryUid");
    long version = TransactionsHandler.version(ctx);
    String uid = ctx.pathParam("uid");
    StatementDetail out =
        ServerApp.dsl(ctx)
            .transactionResult(
                tx -> new StatementStore(tx.dsl()).adjust(uid, version, categoryUid));
    updated(ctx, version, out.statement());
    ctx.json(out);
  }

  @OpenApi(
      path = FINISH_PATH,
      methods = HttpMethod.POST,
      operationId = "finishStatement",
      summary = "Finish a statement whose difference is zero",
      tags = {"Statements"},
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
            content = {@OpenApiContent(from = StatementDetail.class)}),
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
  static void finish(Context ctx) {
    long version = TransactionsHandler.version(ctx);
    String uid = ctx.pathParam("uid");
    long nowMs = ctx.appData(ServerApp.CLOCK).millis();
    StatementDetail out =
        ServerApp.dsl(ctx)
            .transactionResult(tx -> new StatementStore(tx.dsl()).finish(uid, version, nowMs));
    updated(ctx, version, out.statement());
    ctx.json(out);
  }

  @OpenApi(
      path = PAYMENT_PATH,
      methods = HttpMethod.GET,
      operationId = "getCardPayment",
      summary = "What to offer to pay after a credit card's statement is finished",
      tags = {"Statements"},
      pathParams = {@OpenApiParam(name = "uid", required = true)},
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = CardPaymentOffer.class)}),
        @OpenApiResponse(
            status = "404",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void payment(Context ctx) {
    String uid = ctx.pathParam("uid");
    LocalDate today = LocalDate.now(ctx.appData(ServerApp.CLOCK));
    ctx.json(ServerApp.dsl(ctx).transactionResult(tx -> CardPaymentOffer.of(tx.dsl(), uid, today)));
  }

  /** Tells the windows of an update, unless it changed nothing (the version did not move). */
  private static void updated(Context ctx, long versionRead, StatementSummary out) {
    if (out.version() != versionRead) {
      ServerApp.changed(ctx, ChangeMessage.STATEMENT, out.uid(), ChangeMessage.UPDATED);
    }
  }

  /** The shape of a statement's details; the book's own rules are checked when writing. */
  private static StatementInput details(Context ctx) {
    RequestBody body = RequestBody.read(ctx, DETAIL_FIELDS);
    Long minimum = body.optionalLong("minimumPaymentCents");
    if (minimum != null && (minimum < 0 || minimum > MAX_CENTS)) {
      throw RequestBody.badRequest("minimumPaymentCents");
    }
    return new StatementInput(
        body.requiredDate("statementOn"),
        cents(body, "openingBalanceCents", "openingBalanceCents"),
        cents(body, "closingBalanceCents", "closingBalanceCents"),
        body.requiredString("currencyCode"),
        minimum,
        body.given("paymentDueOn") ? body.requiredDate("paymentDueOn") : null,
        entry(body, "fee"),
        entry(body, "interest"));
  }

  private static StatementEntryInput entry(RequestBody body, String field) {
    RequestBody e = body.optionalObject(field, ENTRY_FIELDS);
    if (e == null) {
      return null;
    }
    long amount = cents(e, "amountCents", field + ".amountCents");
    if (amount == 0) {
      // Taking the amount out is leaving the whole entry out.
      throw RequestBody.badRequest(field + ".amountCents");
    }
    return new StatementEntryInput(
        amount, e.requiredDate("postedOn"), e.optionalString("categoryUid"));
  }

  private static long cents(RequestBody body, String field, String at) {
    long v = body.requiredLong(field);
    if (v < -MAX_CENTS || v > MAX_CENTS) {
      throw RequestBody.badRequest(at);
    }
    return v;
  }

  private static List<String> uids(RequestBody body, String field) {
    List<String> v = body.optionalStrings(field, MAX_TICKS);
    return v == null ? List.of() : v;
  }
}
