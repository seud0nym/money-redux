package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.db.Tables.CATEGORY;
import static io.github.seud0nym.moneyredux.server.db.Tables.PAYEE;
import static io.github.seud0nym.moneyredux.server.db.Tables.PAYEE_ALIAS;

import io.github.seud0nym.moneyredux.server.book.Uid;
import io.javalin.http.Context;
import io.javalin.http.HttpStatus;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiContent;
import io.javalin.openapi.OpenApiParam;
import io.javalin.openapi.OpenApiRequestBody;
import io.javalin.openapi.OpenApiResponse;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.OrderField;
import org.jooq.Record;
import org.jooq.impl.DSL;

/**
 * {@code GET /api/payees} (list and search), {@code POST /api/payees} (create inline from entry)
 * and {@code GET /api/payees/{uid}/last} (the latest transaction to copy on entry). A search
 * matches the payee's name or any of its aliases' patterns, as text anywhere in them; regex aliases
 * are matched as text, never run. Names starting with the search come first.
 */
final class PayeesHandler {

  private static final Set<String> NEW_PAYEE_FIELDS = Set.of("name", "defaultCategoryUid");

  static final String PATH = "/api/payees";
  static final String LAST_PATH = "/api/payees/{uid}/last";

  private PayeesHandler() {}

  @OpenApi(
      path = PATH,
      methods = HttpMethod.GET,
      operationId = "listPayees",
      summary = "List or search payees, matching names and aliases",
      tags = {"Payees"},
      queryParams = {
        @OpenApiParam(name = "q", description = "Text to find in a name or alias"),
        @OpenApiParam(name = "limit", type = Integer.class, description = "1 to 200, default 50"),
        @OpenApiParam(
            name = "includeHidden",
            type = Boolean.class,
            description = "Include hidden payees, default false")
      },
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = PayeeList.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void list(Context ctx) {
    DSLContext dsl = ctx.appData(ServerApp.DSL);
    String q = Lists.query(ctx);
    int limit = Lists.limit(ctx);
    boolean includeHidden = Lists.includeHidden(ctx);

    Condition where = DSL.trueCondition();
    if (!includeHidden) {
      where = where.and(PAYEE.IS_HIDDEN.eq(0L));
    }
    List<OrderField<?>> order = new ArrayList<>();
    if (q != null) {
      where =
          where.and(
              PAYEE
                  .NAME
                  .containsIgnoreCase(q)
                  .or(
                      DSL.exists(
                          DSL.selectOne()
                              .from(PAYEE_ALIAS)
                              .where(PAYEE_ALIAS.PAYEE_ID.eq(PAYEE.ID))
                              .and(PAYEE_ALIAS.PATTERN.containsIgnoreCase(q)))));
      order.add(DSL.when(PAYEE.NAME.startsWithIgnoreCase(q), 0).otherwise(1));
    }
    order.add(PAYEE.NAME);
    order.add(PAYEE.ID);

    List<Record> rows =
        dsl.select(
                PAYEE.ID, PAYEE.UID, PAYEE.NAME, PAYEE.IS_HIDDEN, CATEGORY.UID.as("category_uid"))
            .from(PAYEE)
            .leftJoin(CATEGORY)
            .on(CATEGORY.ID.eq(PAYEE.DEFAULT_CATEGORY_ID))
            .where(where)
            .orderBy(order)
            .limit(limit)
            .fetch()
            .map(r -> (Record) r);

    // For a payee found through an alias and not its name, say which alias: the one with the
    // lowest priority number, then the longest pattern.
    Map<Long, String> aliases = new HashMap<>();
    if (q != null && !rows.isEmpty()) {
      dsl.select(PAYEE_ALIAS.PAYEE_ID, PAYEE_ALIAS.PATTERN)
          .from(PAYEE_ALIAS)
          .where(PAYEE_ALIAS.PAYEE_ID.in(rows.stream().map(r -> r.get(PAYEE.ID)).toList()))
          .and(PAYEE_ALIAS.PATTERN.containsIgnoreCase(q))
          .orderBy(PAYEE_ALIAS.PRIORITY, DSL.length(PAYEE_ALIAS.PATTERN).desc(), PAYEE_ALIAS.ID)
          .forEach(
              r -> aliases.putIfAbsent(r.get(PAYEE_ALIAS.PAYEE_ID), r.get(PAYEE_ALIAS.PATTERN)));
    }
    String needle = q == null ? null : q.toLowerCase(Locale.ROOT);
    List<PayeeItem> items = new ArrayList<>();
    for (Record r : rows) {
      String name = r.get(PAYEE.NAME);
      boolean byName = needle == null || name.toLowerCase(Locale.ROOT).contains(needle);
      items.add(
          new PayeeItem(
              r.get(PAYEE.UID),
              name,
              r.get(PAYEE.IS_HIDDEN) == 1,
              r.get("category_uid", String.class),
              byName ? null : aliases.get(r.get(PAYEE.ID))));
    }
    ctx.json(new PayeeList(items));
  }

  @OpenApi(
      path = LAST_PATH,
      methods = HttpMethod.GET,
      operationId = "lastPayeeTransaction",
      summary =
          "The payee's latest transaction in an account, for entry to copy its category and amount",
      tags = {"Payees"},
      pathParams = {@OpenApiParam(name = "uid", required = true, description = "The payee")},
      queryParams = {
        @OpenApiParam(name = "account", required = true, description = "The account to look in")
      },
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = PayeeLast.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "404",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void last(Context ctx) {
    String account = ctx.queryParam("account");
    if (account == null || account.isBlank()) {
      throw Lists.badRequest("account");
    }
    String uid = ctx.pathParam("uid");
    ctx.json(
        new PayeeLast(
            ctx.appData(ServerApp.DSL)
                .transactionResult(tx -> new TxnStore(tx.dsl()).lastForPayee(uid, account))));
  }

  @OpenApi(
      path = PATH,
      methods = HttpMethod.POST,
      operationId = "createPayee",
      summary = "Create a payee, for inline entry. Names need not be unique",
      tags = {"Payees"},
      requestBody = @OpenApiRequestBody(content = {@OpenApiContent(from = NewPayee.class)}),
      responses = {
        @OpenApiResponse(
            status = "201",
            content = {@OpenApiContent(from = PayeeItem.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "415",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void create(Context ctx) {
    DSLContext dsl = ctx.appData(ServerApp.DSL);
    RequestBody body = RequestBody.read(ctx, NEW_PAYEE_FIELDS);
    NewPayee in =
        new NewPayee(body.optionalString("name"), body.optionalString("defaultCategoryUid"));
    String name = Lists.name(in.name());
    Long categoryId = null;
    if (in.defaultCategoryUid() != null) {
      categoryId =
          dsl.select(CATEGORY.ID)
              .from(CATEGORY)
              .where(CATEGORY.UID.eq(in.defaultCategoryUid()))
              .fetchOne(CATEGORY.ID);
      if (categoryId == null) {
        throw Lists.badRequest("defaultCategoryUid");
      }
    }
    String uid = Uid.next();
    dsl.insertInto(PAYEE)
        .set(PAYEE.UID, uid)
        .set(PAYEE.NAME, name)
        .set(PAYEE.IS_HIDDEN, 0L)
        .set(PAYEE.DEFAULT_CATEGORY_ID, categoryId)
        .execute();
    ctx.status(HttpStatus.CREATED)
        .json(new PayeeItem(uid, name, false, in.defaultCategoryUid(), null));
  }
}
