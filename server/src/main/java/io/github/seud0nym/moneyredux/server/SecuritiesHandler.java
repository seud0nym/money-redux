package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.db.Tables.SECURITY;

import io.javalin.http.Context;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiContent;
import io.javalin.openapi.OpenApiParam;
import io.javalin.openapi.OpenApiRequestBody;
import io.javalin.openapi.OpenApiResponse;
import java.util.List;
import java.util.Map;
import org.jooq.DSLContext;
import org.jooq.Record;

/**
 * {@code GET}, {@code POST} on {@code /api/securities} and {@code GET}, {@code PUT}, {@code DELETE}
 * on {@code /api/securities/{uid}}. A {@code PUT} or {@code DELETE} sends the {@code version} read
 * ({@link SecurityDetail#version()}) and a different one is refused with {@code STALE}. History
 * refers to securities, so they are hidden or closed rather than deleted; only one with no history
 * can be deleted. Rules: {@link SecurityStore}. Prices are entered at {@code POST
 * /api/securities/{uid}/prices} ({@link InvestmentsHandler}).
 */
final class SecuritiesHandler {

  static final String LIST_PATH = "/api/securities";
  static final String ITEM_PATH = "/api/securities/{uid}";

  private SecuritiesHandler() {}

  @OpenApi(
      path = LIST_PATH,
      methods = HttpMethod.GET,
      operationId = "listSecurities",
      summary = "Every security, hidden and closed included, by name",
      tags = {"Investments"},
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = SecurityList.class)})
      })
  static void list(Context ctx) {
    ctx.json(
        ServerApp.dsl(ctx)
            .transactionResult(
                tx -> {
                  DSLContext dsl = tx.dsl();
                  List<SecurityDetail> all =
                      dsl.select()
                          .from(SECURITY)
                          .orderBy(SECURITY.NAME, SECURITY.ID)
                          .fetch(r -> detail(dsl, r));
                  return new SecurityList(all);
                }));
  }

  @OpenApi(
      path = ITEM_PATH,
      methods = HttpMethod.GET,
      operationId = "getSecurity",
      summary = "One security",
      tags = {"Investments"},
      pathParams = {@OpenApiParam(name = "uid", required = true)},
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = SecurityDetail.class)}),
        @OpenApiResponse(
            status = "404",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void get(Context ctx) {
    ctx.json(detail(ServerApp.dsl(ctx), ctx.pathParam("uid")));
  }

  @OpenApi(
      path = LIST_PATH,
      methods = HttpMethod.POST,
      operationId = "createSecurity",
      summary = "Create a security",
      tags = {"Investments"},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = SecurityInput.class)}),
      responses = {
        @OpenApiResponse(
            status = "201",
            content = {@OpenApiContent(from = SecurityDetail.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "415",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void create(Context ctx) {
    SecurityInput in = SecurityStore.parse(ctx);
    SecurityDetail out =
        ServerApp.dsl(ctx)
            .transactionResult(tx -> detail(tx.dsl(), new SecurityStore(tx.dsl()).create(in)));
    ServerApp.changed(ctx, ChangeMessage.SECURITY, out.uid(), ChangeMessage.CREATED);
    ctx.status(201).json(out);
  }

  @OpenApi(
      path = ITEM_PATH,
      methods = HttpMethod.PUT,
      operationId = "updateSecurity",
      summary = "Replace a security's editable fields; hide or close it with the flags",
      tags = {"Investments"},
      pathParams = {@OpenApiParam(name = "uid", required = true)},
      queryParams = {
        @OpenApiParam(
            name = TransactionsHandler.VERSION,
            type = Long.class,
            required = true,
            description = "The version read; a stale one is refused with STALE")
      },
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = SecurityInput.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = SecurityDetail.class)}),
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
    SecurityInput in = SecurityStore.parse(ctx);
    long version = TransactionsHandler.version(ctx);
    String uid = ctx.pathParam("uid");
    SecurityDetail out =
        ServerApp.dsl(ctx)
            .transactionResult(
                tx -> {
                  new SecurityStore(tx.dsl()).update(uid, version, in);
                  return detail(tx.dsl(), uid);
                });
    ServerApp.changed(ctx, ChangeMessage.SECURITY, uid, ChangeMessage.UPDATED);
    ctx.json(out);
  }

  @OpenApi(
      path = ITEM_PATH,
      methods = HttpMethod.DELETE,
      operationId = "deleteSecurity",
      summary = "Delete a security that has no price, split, transaction or lot",
      tags = {"Investments"},
      pathParams = {@OpenApiParam(name = "uid", required = true)},
      queryParams = {
        @OpenApiParam(
            name = TransactionsHandler.VERSION,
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
    long version = TransactionsHandler.version(ctx);
    String uid = ctx.pathParam("uid");
    ServerApp.dsl(ctx).transaction(tx -> new SecurityStore(tx.dsl()).delete(uid, version));
    ServerApp.changed(ctx, ChangeMessage.SECURITY, uid, ChangeMessage.DELETED);
    ctx.status(204);
  }

  private static SecurityDetail detail(DSLContext dsl, String uid) {
    Record r = dsl.select().from(SECURITY).where(SECURITY.UID.eq(uid)).fetchOne();
    if (r == null) {
      throw new ApiException(404, ErrorCode.NOT_FOUND, Map.of());
    }
    return detail(dsl, r);
  }

  private static SecurityDetail detail(DSLContext dsl, Record r) {
    long id = r.get(SECURITY.ID);
    boolean locked = SecurityStore.currencyLocked(dsl, id);
    return new SecurityDetail(
        r.get(SECURITY.UID),
        r.get(SECURITY.NAME),
        r.get(SECURITY.SYMBOL),
        r.get(SECURITY.EXCHANGE),
        r.get(SECURITY.KIND),
        r.get(SECURITY.CURRENCY_CODE),
        r.get(SECURITY.IS_HIDDEN) == 1,
        r.get(SECURITY.IS_CLOSED) == 1,
        r.get(SECURITY.IS_TAX_EXEMPT) == 1,
        r.get(SECURITY.MATURITY_ON),
        r.get(SECURITY.NOTES),
        r.get(SECURITY.UPDATED_AT_MS),
        locked,
        locked || SecurityStore.hasHistory(dsl, id));
  }
}
