package io.github.seud0nym.moneyredux.server;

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
 * The write side of the register: {@code POST /api/accounts/{uid}/transactions} and {@code GET},
 * {@code PUT} and {@code DELETE} on {@code /api/transactions/{uid}}, and {@code POST
 * /api/transactions/{uid}/move}. Each request is one database transaction, so a refused or failed
 * request writes nothing. The rules, transfers and versions included, are in {@link TxnStore}.
 * {@code PUT}, {@code DELETE} and a move take the version the editor read ({@link
 * TxnDetail#version()}) in the {@code version} query parameter, and refuse a stale one. {@code
 * POST} may carry the new transaction's uid, made by the client, so that a retry after a lost
 * response writes nothing new and gets the same answer ({@link TxnInput#uid()}). A {@code PUT},
 * {@code DELETE} or move that would change a reconciled transaction is refused with {@link
 * ErrorCode#TXN_RECONCILED} until {@code confirmReconciled} confirms it.
 */
final class TransactionsHandler {

  static final String CREATE_PATH = "/api/accounts/{uid}/transactions";
  static final String ITEM_PATH = "/api/transactions/{uid}";
  static final String MOVE_PATH = "/api/transactions/{uid}/move";
  static final String VERSION = "version";
  private static final String COPY = "copy";
  static final String CONFIRM_RECONCILED = "confirmReconciled";

  static final String CONFIRM_DESCRIPTION =
      "The user confirmed changing reconciled transactions: the confirm parameter that"
          + " TXN_RECONCILED gave. It is refused again when what would change is no longer the same";

  private TransactionsHandler() {}

  @OpenApi(
      path = CREATE_PATH,
      methods = HttpMethod.POST,
      operationId = "createTransaction",
      summary = "Create a transaction, with its splits and the other side of each transfer",
      tags = {"Transactions"},
      pathParams = {@OpenApiParam(name = "uid", required = true, description = "The account")},
      queryParams = {
        @OpenApiParam(
            name = COPY,
            type = Boolean.class,
            description =
                "The new transaction is a copy of one: it is refused for a closed account, an"
                    + " investment account and an account kept by valuation")
      },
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
    boolean copy = copy(ctx);
    String accountUid = ctx.pathParam("uid");
    AtomicBoolean wrote = new AtomicBoolean();
    TxnDetail out =
        ServerApp.dsl(ctx)
            .transactionResult(
                tx -> {
                  TxnStore store = new TxnStore(tx.dsl());
                  TxnDetail t = store.create(accountUid, in, copy);
                  wrote.set(!store.wroteNothing());
                  return t;
                });
    if (wrote.get()) {
      changed(ctx, out.uid(), ChangeMessage.CREATED);
    }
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
    ctx.json(ServerApp.dsl(ctx).transactionResult(tx -> new TxnStore(tx.dsl()).get(uid)));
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
            description = "The version read; a stale one is refused with STALE"),
        @OpenApiParam(
            name = CONFIRM_RECONCILED,
            type = Long.class,
            description = CONFIRM_DESCRIPTION)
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
    Long confirmed = confirmReconciled(ctx);
    String uid = ctx.pathParam("uid");
    Set<String> unfinished = new LinkedHashSet<>();
    AtomicBoolean wrote = new AtomicBoolean();
    TxnDetail out =
        ServerApp.dsl(ctx)
            .transactionResult(
                tx -> {
                  TxnStore store = new TxnStore(tx.dsl());
                  TxnDetail t = store.update(uid, version, in, confirmed);
                  unfinished.addAll(store.madeUnfinished());
                  wrote.set(!store.wroteNothing());
                  return t;
                });
    if (wrote.get()) {
      changed(ctx, uid, ChangeMessage.UPDATED);
    }
    madeUnfinished(ctx, unfinished);
    ctx.json(out);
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
            description = "The version read; a stale one is refused with STALE"),
        @OpenApiParam(
            name = CONFIRM_RECONCILED,
            type = Long.class,
            description = CONFIRM_DESCRIPTION)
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
    Long confirmed = confirmReconciled(ctx);
    String uid = ctx.pathParam("uid");
    Set<String> unfinished = new LinkedHashSet<>();
    ServerApp.dsl(ctx)
        .transaction(
            tx -> {
              TxnStore store = new TxnStore(tx.dsl());
              store.delete(uid, version, confirmed);
              unfinished.addAll(store.madeUnfinished());
            });
    changed(ctx, uid, ChangeMessage.DELETED);
    madeUnfinished(ctx, unfinished);
    ctx.status(204);
  }

  @OpenApi(
      path = MOVE_PATH,
      methods = HttpMethod.POST,
      operationId = "moveTransaction",
      summary = "Move a transaction to another open account, keeping its lines and transfers",
      tags = {"Transactions"},
      pathParams = {@OpenApiParam(name = "uid", required = true)},
      queryParams = {
        @OpenApiParam(
            name = VERSION,
            type = Long.class,
            required = true,
            description =
                "The version read; a stale one is refused with STALE, unless the transaction is in"
                    + " that account already"),
        @OpenApiParam(
            name = CONFIRM_RECONCILED,
            type = Long.class,
            description = CONFIRM_DESCRIPTION)
      },
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = TxnMoveInput.class)}),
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
  static void move(Context ctx) {
    String accountUid = RequestBody.read(ctx, TxnMoveInput.FIELDS).requiredString("accountUid");
    long version = version(ctx);
    Long confirmed = confirmReconciled(ctx);
    String uid = ctx.pathParam("uid");
    Set<String> unfinished = new LinkedHashSet<>();
    AtomicBoolean wrote = new AtomicBoolean();
    TxnDetail out =
        ServerApp.dsl(ctx)
            .transactionResult(
                tx -> {
                  TxnStore store = new TxnStore(tx.dsl());
                  TxnDetail t = store.move(uid, version, accountUid, confirmed);
                  unfinished.addAll(store.madeUnfinished());
                  wrote.set(!store.wroteNothing());
                  return t;
                });
    if (wrote.get()) {
      changed(ctx, uid, ChangeMessage.UPDATED);
    }
    madeUnfinished(ctx, unfinished);
    ctx.json(out);
  }

  /** Tells the windows of a committed write of a transaction. */
  static void changed(Context ctx, String uid, String action) {
    ServerApp.changed(ctx, ChangeMessage.TRANSACTION, uid, action);
  }

  /** Tells the windows of the statements a committed write made unfinished. */
  static void madeUnfinished(Context ctx, Set<String> statementUids) {
    for (String uid : statementUids) {
      ServerApp.changed(ctx, ChangeMessage.STATEMENT, uid, ChangeMessage.UPDATED);
    }
  }

  /** The optional {@code copy} query parameter. */
  private static boolean copy(Context ctx) {
    String v = ctx.queryParam(COPY);
    if (v != null && !v.equals("true") && !v.equals("false")) {
      throw RequestBody.badRequest(COPY);
    }
    return "true".equals(v);
  }

  /** The required {@code version} query parameter: a whole number. */
  static long version(Context ctx) {
    Long v = wholeNumber(ctx, VERSION);
    if (v == null) {
      throw RequestBody.badRequest(VERSION);
    }
    return v;
  }

  /** The optional {@code confirmReconciled} query parameter, or null. */
  static Long confirmReconciled(Context ctx) {
    return wholeNumber(ctx, CONFIRM_RECONCILED);
  }

  private static Long wholeNumber(Context ctx, String name) {
    String v = ctx.queryParam(name);
    if (v == null) {
      return null;
    }
    try {
      return Long.valueOf(v);
    } catch (NumberFormatException e) {
      throw RequestBody.badRequest(name);
    }
  }
}
