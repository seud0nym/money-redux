package io.github.seud0nym.moneyredux.server;

import io.javalin.http.Context;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiContent;
import io.javalin.openapi.OpenApiParam;
import io.javalin.openapi.OpenApiRequestBody;
import io.javalin.openapi.OpenApiResponse;

/**
 * The write side of the register: {@code POST /api/accounts/{uid}/transactions} and {@code GET},
 * {@code PUT} and {@code DELETE} on {@code /api/transactions/{uid}}. Each request is one database
 * transaction, so a refused or failed request writes nothing. The rules, transfers included, are in
 * {@link TxnStore}.
 */
final class TransactionsHandler {

  static final String CREATE_PATH = "/api/accounts/{uid}/transactions";
  static final String ITEM_PATH = "/api/transactions/{uid}";

  private TransactionsHandler() {}

  @OpenApi(
      path = CREATE_PATH,
      methods = HttpMethod.POST,
      operationId = "createTransaction",
      summary = "Create a transaction, with its splits and the other side of each transfer",
      tags = {"Transactions"},
      pathParams = {@OpenApiParam(name = "uid", required = true, description = "The account")},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = TxnInput.class)}),
      responses = {
        @OpenApiResponse(
            status = "201",
            content = {@OpenApiContent(from = TxnDetail.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "404",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "415",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void create(Context ctx) {
    TxnInput in = TxnInputParser.parse(ctx);
    String accountUid = ctx.pathParam("uid");
    TxnDetail out =
        ctx.appData(ServerApp.DSL)
            .transactionResult(tx -> new TxnStore(tx.dsl()).create(accountUid, in));
    ctx.status(201).json(out);
  }

  @OpenApi(
      path = ITEM_PATH,
      methods = HttpMethod.GET,
      operationId = "getTransaction",
      summary = "A transaction with its splits",
      tags = {"Transactions"},
      pathParams = {@OpenApiParam(name = "uid", required = true)},
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = TxnDetail.class)}),
        @OpenApiResponse(
            status = "404",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void get(Context ctx) {
    String uid = ctx.pathParam("uid");
    ctx.json(ctx.appData(ServerApp.DSL).transactionResult(tx -> new TxnStore(tx.dsl()).get(uid)));
  }

  @OpenApi(
      path = ITEM_PATH,
      methods = HttpMethod.PUT,
      operationId = "updateTransaction",
      summary = "Replace a transaction's fields and splits, keeping transfers' other sides in step",
      tags = {"Transactions"},
      pathParams = {@OpenApiParam(name = "uid", required = true)},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = TxnInput.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = TxnDetail.class)}),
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
    TxnInput in = TxnInputParser.parse(ctx);
    String uid = ctx.pathParam("uid");
    ctx.json(
        ctx.appData(ServerApp.DSL).transactionResult(tx -> new TxnStore(tx.dsl()).update(uid, in)));
  }

  @OpenApi(
      path = ITEM_PATH,
      methods = HttpMethod.DELETE,
      operationId = "deleteTransaction",
      summary = "Delete a transaction and the other side of each of its transfers",
      tags = {"Transactions"},
      pathParams = {@OpenApiParam(name = "uid", required = true)},
      responses = {
        @OpenApiResponse(status = "204"),
        @OpenApiResponse(
            status = "404",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void delete(Context ctx) {
    String uid = ctx.pathParam("uid");
    ctx.appData(ServerApp.DSL).transaction(tx -> new TxnStore(tx.dsl()).delete(uid));
    ctx.status(204);
  }
}
