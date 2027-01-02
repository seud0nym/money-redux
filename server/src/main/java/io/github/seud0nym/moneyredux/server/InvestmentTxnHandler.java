package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.server.book.Uid;
import io.javalin.http.Context;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiContent;
import io.javalin.openapi.OpenApiParam;
import io.javalin.openapi.OpenApiRequestBody;
import io.javalin.openapi.OpenApiResponse;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Entering investment transactions: {@code POST /api/accounts/{uid}/investment-transactions}, and
 * {@code GET}, {@code PUT} and {@code DELETE} on {@code /api/investment-transactions/{uid}}. The
 * rules are in {@link InvestmentTxnStore}. Versions, a client's uid and reconciled transactions are
 * as in {@link TransactionsHandler}. {@link InvestmentTxnsHandler} lists them.
 */
final class InvestmentTxnHandler {

  static final String ITEM_PATH = "/api/investment-transactions/{uid}";

  private static final String RULES =
      " The activity says which figures it has. buy, sell and the reinvest activities need"
          + " securityUid, quantityE8, priceE10 and totalCents, and may have commissionCents."
          + " add_shares needs securityUid, quantityE8 and totalCents (0 for units that cost"
          + " nothing), and may have priceE10. remove_shares needs only securityUid and quantityE8."
          + " return_of_capital needs securityUid and totalCents. dividend, interest, other_income,"
          + " other_expense and the cap_gain activities need totalCents and may have securityUid."
          + " Any other figure is refused unless it is 0. Short sales and transfers of shares cannot"
          + " be entered. The total is quantity x price, plus the commission, or less it for sell:"
          + " INVESTMENT_TOTAL_MISMATCH unless one of quantity, price and that product is what the"
          + " other two give, rounded half-up. That is not checked when the security is in another"
          + " currency than the account. The cash moves in the same write. A change that would leave"
          + " less than nothing held at the end of a day is refused with HOLDING_TOO_SMALL.";

  private static final Set<String> FIELDS =
      Set.of(
          "uid",
          "postedOn",
          "activity",
          "securityUid",
          "quantityE8",
          "priceE10",
          "priceCurrencyCode",
          "commissionCents",
          "totalCents",
          "currencyCode",
          "cashAccountUid",
          "memo",
          "clearedState",
          "voided");

  private InvestmentTxnHandler() {}

  @OpenApi(
      path = InvestmentTxnsHandler.PATH,
      methods = HttpMethod.POST,
      operationId = "createInvestmentTransaction",
      summary = "Create an investment transaction, with its cash",
      description = "Enters an activity in an investment account." + RULES,
      tags = {"Investments"},
      pathParams = {@OpenApiParam(name = "uid", required = true, description = "The account")},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = InvestmentTxnInput.class)}),
      responses = {
        @OpenApiResponse(
            status = "201",
            content = {@OpenApiContent(from = InvestmentTxnDetail.class)}),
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
  static void create(Context ctx) {
    InvestmentTxnInput in = parse(ctx, true);
    String accountUid = ctx.pathParam("uid");
    AtomicBoolean wrote = new AtomicBoolean();
    InvestmentTxnDetail out =
        ServerApp.dsl(ctx)
            .transactionResult(
                tx -> {
                  InvestmentTxnStore store = new InvestmentTxnStore(tx.dsl());
                  InvestmentTxnDetail t = store.create(accountUid, in);
                  wrote.set(!store.wroteNothing());
                  return t;
                });
    if (wrote.get()) {
      TransactionsHandler.changed(ctx, out.uid(), ChangeMessage.CREATED);
    }
    ctx.status(201).json(out);
  }

  @OpenApi(
      path = ITEM_PATH,
      methods = HttpMethod.GET,
      operationId = "getInvestmentTransaction",
      summary = "An investment transaction as recorded",
      tags = {"Investments"},
      pathParams = {@OpenApiParam(name = "uid", required = true)},
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = InvestmentTxnDetail.class)}),
        @OpenApiResponse(
            status = "404",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void get(Context ctx) {
    String uid = ctx.pathParam("uid");
    ctx.json(ServerApp.dsl(ctx).transactionResult(tx -> new InvestmentTxnStore(tx.dsl()).get(uid)));
  }

  @OpenApi(
      path = ITEM_PATH,
      methods = HttpMethod.PUT,
      operationId = "updateInvestmentTransaction",
      summary = "Replace an investment transaction's fields, keeping its cash in step",
      description =
          "The cash follows its amount and void flag, and its date and memo while they are the"
              + " same. Figures left as they are are not checked again."
              + RULES,
      tags = {"Investments"},
      pathParams = {@OpenApiParam(name = "uid", required = true)},
      queryParams = {
        @OpenApiParam(
            name = TransactionsHandler.VERSION,
            type = Long.class,
            required = true,
            description = "The version read; a stale one is refused with STALE"),
        @OpenApiParam(
            name = TransactionsHandler.CONFIRM_RECONCILED,
            type = Long.class,
            description = TransactionsHandler.CONFIRM_DESCRIPTION)
      },
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = InvestmentTxnInput.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = InvestmentTxnDetail.class)}),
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
    InvestmentTxnInput in = parse(ctx, false);
    long version = TransactionsHandler.version(ctx);
    Long confirmed = TransactionsHandler.confirmReconciled(ctx);
    String uid = ctx.pathParam("uid");
    Set<String> unfinished = new LinkedHashSet<>();
    AtomicBoolean wrote = new AtomicBoolean();
    InvestmentTxnDetail out =
        ServerApp.dsl(ctx)
            .transactionResult(
                tx -> {
                  InvestmentTxnStore store = new InvestmentTxnStore(tx.dsl());
                  InvestmentTxnDetail t = store.update(uid, version, in, confirmed);
                  unfinished.addAll(store.madeUnfinished());
                  wrote.set(!store.wroteNothing());
                  return t;
                });
    if (wrote.get()) {
      TransactionsHandler.changed(ctx, uid, ChangeMessage.UPDATED);
    }
    TransactionsHandler.madeUnfinished(ctx, unfinished);
    ctx.json(out);
  }

  @OpenApi(
      path = ITEM_PATH,
      methods = HttpMethod.DELETE,
      operationId = "deleteInvestmentTransaction",
      summary = "Delete an investment transaction and its cash",
      description =
          "Refused with HOLDING_TOO_SMALL when what it added has been sold or removed since.",
      tags = {"Investments"},
      pathParams = {@OpenApiParam(name = "uid", required = true)},
      queryParams = {
        @OpenApiParam(
            name = TransactionsHandler.VERSION,
            type = Long.class,
            required = true,
            description = "The version read; a stale one is refused with STALE"),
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
            tx -> {
              InvestmentTxnStore store = new InvestmentTxnStore(tx.dsl());
              store.delete(uid, version, confirmed);
              unfinished.addAll(store.madeUnfinished());
            });
    TransactionsHandler.changed(ctx, uid, ChangeMessage.DELETED);
    TransactionsHandler.madeUnfinished(ctx, unfinished);
    ctx.status(204);
  }

  /** The body, checked for shape only: the store checks the figures against the activity. */
  private static InvestmentTxnInput parse(Context ctx, boolean create) {
    RequestBody body = RequestBody.read(ctx, FIELDS);
    String uid = body.optionalString("uid");
    if (uid != null && (!create || !Uid.isValid(uid))) {
      throw RequestBody.badRequest("uid");
    }
    String activity = body.requiredString("activity");
    if (InvestmentActivity.of(activity) == null) {
      throw RequestBody.badRequest("activity");
    }
    String clearedState = body.optionalString("clearedState");
    if (clearedState != null
        && (!TxnInputParser.CLEARED_STATES.contains(clearedState)
            || (create && TxnStore.RECONCILED.equals(clearedState)))) {
      throw RequestBody.badRequest("clearedState");
    }
    return new InvestmentTxnInput(
        uid,
        body.requiredDate("postedOn"),
        activity,
        body.optionalString("securityUid"),
        unsigned("quantityE8", body.optionalScaled("quantityE8")),
        unsigned("priceE10", body.optionalScaled("priceE10")),
        body.optionalString("priceCurrencyCode"),
        unsigned("commissionCents", body.optionalLong("commissionCents")),
        unsigned("totalCents", body.optionalLong("totalCents")),
        body.requiredString("currencyCode"),
        body.optionalString("cashAccountUid"),
        body.optionalString("memo"),
        clearedState,
        Boolean.TRUE.equals(body.optionalBoolean("voided")));
  }

  private static Long unsigned(String field, Long v) {
    if (v != null && v < 0) {
      throw RequestBody.badRequest(field);
    }
    return v;
  }
}
