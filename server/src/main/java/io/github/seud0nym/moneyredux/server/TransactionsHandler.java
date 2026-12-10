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
 * transaction, so a refused or failed request writes nothing. The rules, transfers and versions
 * included, are in {@link TxnStore}. {@code PUT} and {@code DELETE} take the version the editor
 * read ({@link TxnDetail#version()}) in the {@code version} query parameter, and refuse a stale
 * one. {@code POST} may carry the new transaction's uid, made by the client, so that a retry after
 * a lost response writes nothing new and gets the same answer ({@link TxnInput#uid()}).
 */
final class TransactionsHandler {

  static final String CREATE_PATH = "/api/accounts/{uid}/transactions";
  static final String ITEM_PATH = "/api/transactions/{uid}";
  static final String VERSION = "version";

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
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "415",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void create(Context ctx) {
    TxnInput in = TxnInputParser.parse(ctx, true);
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
      queryParams = {
        @OpenApiParam(
            name = VERSION,
            type = Long.class,
            required = true,
            description = "The version read; a stale one is refused with STALE")
      },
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
    // The body's media type and shape are checked first, as on POST.
    TxnInput in = TxnInputParser.parse(ctx, false);
    long version = version(ctx);
    String uid = ctx.pathParam("uid");
    ctx.json(
        ctx.appData(ServerApp.DSL)
            .transactionResult(tx -> new TxnStore(tx.dsl()).update(uid, version, in)));
  }

  @OpenApi(
      path = ITEM_PATH,
      methods = HttpMethod.DELETE,
      operationId = "deleteTransaction",
      summary = "Delete a transaction and the other side of each of its transfers",
      tags = {"Transactions"},
      pathParams = {@OpenApiParam(name = "uid", required = true)},
      queryParams = {
        @OpenApiParam(
            name = VERSION,
            type = Long.class,
            required = true,
            description = "The version read; a stale one is refused with STALE")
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
    long version = version(ctx);
    String uid = ctx.pathParam("uid");
    ctx.appData(ServerApp.DSL).transaction(tx -> new TxnStore(tx.dsl()).delete(uid, version));
    ctx.status(204);
  }

  /** The required {@code version} query parameter: a whole number. */
  private static long version(Context ctx) {
    String v = ctx.queryParam(VERSION);
    if (v != null) {
      try {
        return Long.parseLong(v);
      } catch (NumberFormatException e) {
        // falls through to the error below
      }
    }
    throw RequestBody.badRequest(VERSION);
  }
}
