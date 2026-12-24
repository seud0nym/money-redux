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
import org.jooq.Field;
import org.jooq.OrderField;
import org.jooq.Record;
import org.jooq.impl.DSL;

/**
 * {@code GET /api/payees} (list and search), {@code POST /api/payees} (create inline from entry),
 * {@code GET} and {@code PUT /api/payees/{uid}} and {@code POST /api/payees/{uid}/merge} (rules:
 * {@link PayeeStore}) and {@code GET /api/payees/{uid}/last} (the latest transaction to copy on
 * entry). A search matches the payee's name or any of its aliases' patterns, as text anywhere in
 * them; regex aliases are matched as text, never run. Names starting with the search come first.
 * {@code GET /api/payees/letters} says where each initial starts in the unsearched list.
 */
final class PayeesHandler {

  private static final Set<String> NEW_PAYEE_FIELDS = Set.of("name", "defaultCategoryUid");

  static final String PATH = "/api/payees";
  static final String LETTERS_PATH = "/api/payees/letters";
  static final String ITEM_PATH = "/api/payees/{uid}";
  static final String MERGE_PATH = "/api/payees/{uid}/merge";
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
            name = "offset",
            type = Integer.class,
            description = "Matches to skip, default 0"),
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
    DSLContext dsl = ServerApp.dsl(ctx);
    String q = Lists.query(ctx);
    int limit = Lists.limit(ctx);
    boolean includeHidden = Lists.includeHidden(ctx);
    int offset = Lists.offset(ctx);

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
            .offset(offset)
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
      path = LETTERS_PATH,
      methods = HttpMethod.GET,
      operationId = "payeeLetters",
      summary =
          "Where each initial starts in the unsearched payee list: # for names before A, then A to"
              + " Z, then ~ for names after Z, which is where accented letters sort",
      tags = {"Payees"},
      queryParams = {
        @OpenApiParam(
            name = "includeHidden",
            type = Boolean.class,
            description = "Count hidden payees, default false")
      },
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = PayeeLetters.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void letters(Context ctx) {
    Condition where = Lists.includeHidden(ctx) ? DSL.trueCondition() : PAYEE.IS_HIDDEN.eq(0L);
    // lower() folds only A to Z, as the NOCASE collation that orders the list does, so each
    // group below is one unbroken run of that order.
    Field<String> initial = DSL.lower(DSL.substring(PAYEE.NAME, 1, 1));
    int[] counts = new int[28];
    ServerApp.dsl(ctx)
        .select(initial, DSL.count())
        .from(PAYEE)
        .where(where)
        .groupBy(initial)
        .forEach(r -> counts[group(r.value1())] += r.value2());
    List<PayeeLetter> letters = new ArrayList<>();
    int offset = 0;
    for (int i = 0; i < counts.length; i++) {
      String letter = i == 0 ? "#" : i == 27 ? "~" : String.valueOf((char) ('A' + i - 1));
      letters.add(new PayeeLetter(letter, offset, counts[i]));
      offset += counts[i];
    }
    ctx.json(new PayeeLetters(letters));
  }

  /** 0 for an initial that sorts before a, 1 to 26 for a to z, 27 for one that sorts after. */
  private static int group(String initial) {
    if (initial == null || initial.isEmpty() || initial.charAt(0) < 'a') {
      return 0;
    }
    return initial.charAt(0) > 'z' ? 27 : initial.charAt(0) - 'a' + 1;
  }

  @OpenApi(
      path = LAST_PATH,
      methods = HttpMethod.GET,
      operationId = "lastPayeeTransaction",
      summary =
          "What entry fills in for a payee: the lines and amount of its latest transaction in the"
              + " account or another one, or only a category",
      tags = {"Payees"},
      pathParams = {@OpenApiParam(name = "uid", required = true, description = "The payee")},
      queryParams = {
        @OpenApiParam(
            name = "account",
            required = true,
            description = "The account entered in, looked in first")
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
        ServerApp.dsl(ctx)
            .transactionResult(tx -> new TxnStore(tx.dsl()).lastForPayee(uid, account)));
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
    DSLContext dsl = ServerApp.dsl(ctx);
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

  @OpenApi(
      path = ITEM_PATH,
      methods = HttpMethod.GET,
      operationId = "getPayee",
      summary = "One payee, with the version an edit or merge sends back",
      tags = {"Payees"},
      pathParams = {@OpenApiParam(name = "uid", required = true)},
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = PayeeDetail.class)}),
        @OpenApiResponse(
            status = "404",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void get(Context ctx) {
    String uid = ctx.pathParam("uid");
    ctx.json(ServerApp.dsl(ctx).transactionResult(tx -> new PayeeStore(tx.dsl()).detail(uid)));
  }

  @OpenApi(
      path = ITEM_PATH,
      methods = HttpMethod.PUT,
      operationId = "updatePayee",
      summary = "Replace a payee's editable fields and aliases; hide it with the flag",
      tags = {"Payees"},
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
              content = {@OpenApiContent(from = PayeeInput.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = PayeeDetail.class)}),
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
    PayeeInput in = PayeeStore.parse(ctx);
    long version = TransactionsHandler.version(ctx);
    String uid = ctx.pathParam("uid");
    PayeeDetail out =
        ServerApp.dsl(ctx)
            .transactionResult(
                tx -> {
                  PayeeStore store = new PayeeStore(tx.dsl());
                  store.update(uid, version, in);
                  return store.detail(uid);
                });
    ServerApp.changed(ctx, ChangeMessage.PAYEE, uid, ChangeMessage.UPDATED);
    ctx.json(out);
  }

  @OpenApi(
      path = MERGE_PATH,
      methods = HttpMethod.POST,
      operationId = "mergePayee",
      summary = "Merge this payee into another: its references move, then it is deleted",
      tags = {"Payees"},
      pathParams = {@OpenApiParam(name = "uid", required = true)},
      queryParams = {
        @OpenApiParam(
            name = TransactionsHandler.VERSION,
            type = Long.class,
            required = true,
            description = "The version read of the payee merged away")
      },
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = MergeInput.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = PayeeDetail.class)}),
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
  static void merge(Context ctx) {
    String intoUid = RequestBody.read(ctx, MergeInput.FIELDS).requiredString("intoUid");
    long version = TransactionsHandler.version(ctx);
    String uid = ctx.pathParam("uid");
    PayeeDetail out =
        ServerApp.dsl(ctx)
            .transactionResult(
                tx -> {
                  PayeeStore store = new PayeeStore(tx.dsl());
                  store.merge(uid, version, intoUid);
                  return store.detail(intoUid);
                });
    ServerApp.changed(ctx, ChangeMessage.PAYEE, uid, ChangeMessage.DELETED);
    ServerApp.changed(ctx, ChangeMessage.PAYEE, intoUid, ChangeMessage.UPDATED);
    ctx.json(out);
  }
}
