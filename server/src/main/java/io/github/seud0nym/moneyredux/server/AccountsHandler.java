package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT;
import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT_GROUP;
import static io.github.seud0nym.moneyredux.server.db.Tables.INSTITUTION;
import static io.github.seud0nym.moneyredux.server.db.Tables.LOYALTY_PROGRAM;
import static io.github.seud0nym.moneyredux.server.db.Tables.V_ACCOUNT_BALANCE;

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
import org.jooq.Select;

/**
 * {@code GET /api/accounts}, {@code GET /api/accounts/{uid}}, {@code POST /api/accounts} and {@code
 * PUT /api/accounts/{uid}}. A {@code PUT} sends the {@code version} read ({@link
 * AccountDetail#version()}) and a different one is refused with {@code STALE}; closing an account
 * is setting {@code closedOn}, reopening is clearing it. Rules: {@link AccountStore}. Balances come
 * from the {@code v_account_balance} view: sums of integer cents in SQL, no arithmetic here.
 */
final class AccountsHandler {

  static final String LIST_PATH = "/api/accounts";
  static final String ITEM_PATH = "/api/accounts/{uid}";

  private AccountsHandler() {}

  @OpenApi(
      path = LIST_PATH,
      methods = HttpMethod.GET,
      operationId = "listAccounts",
      summary = "Account groups and accounts with balances",
      tags = {"Accounts"},
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = AccountList.class)})
      })
  static void list(Context ctx) {
    DSLContext dsl = ServerApp.dsl(ctx);
    List<AccountGroupItem> groups =
        groupsQuery(dsl)
            .fetch(
                r ->
                    new AccountGroupItem(
                        r.get(ACCOUNT_GROUP.UID),
                        r.get(ACCOUNT_GROUP.NAME),
                        r.get(ACCOUNT_GROUP.SORT_ORDER)));
    List<AccountSummary> accounts =
        accountsQuery(dsl)
            .fetch(
                r ->
                    new AccountSummary(
                        r.get(ACCOUNT.UID),
                        r.get(ACCOUNT.NAME),
                        r.get(ACCOUNT.KIND),
                        r.get(ACCOUNT_GROUP.UID),
                        r.get(ACCOUNT.CURRENCY_CODE),
                        r.get(V_ACCOUNT_BALANCE.BALANCE_CENTS),
                        r.get(V_ACCOUNT_BALANCE.CLEARED_BALANCE_CENTS),
                        r.get(ACCOUNT.CLOSED_ON) != null,
                        r.get(ACCOUNT.CLOSED_ON),
                        r.get(ACCOUNT.IS_FAVOURITE) == 1));
    ctx.json(new AccountList(groups, accounts));
  }

  /** The sidebar's groups, in their order. */
  static Select<? extends Record> groupsQuery(DSLContext dsl) {
    return dsl.select(ACCOUNT_GROUP.UID, ACCOUNT_GROUP.NAME, ACCOUNT_GROUP.SORT_ORDER)
        .from(ACCOUNT_GROUP)
        .orderBy(ACCOUNT_GROUP.SORT_ORDER, ACCOUNT_GROUP.NAME, ACCOUNT_GROUP.ID);
  }

  /** The sidebar's accounts with their balances, in their order. */
  static Select<? extends Record> accountsQuery(DSLContext dsl) {
    return dsl.select(
            ACCOUNT.UID,
            ACCOUNT.NAME,
            ACCOUNT.KIND,
            ACCOUNT_GROUP.UID,
            ACCOUNT.CURRENCY_CODE,
            V_ACCOUNT_BALANCE.BALANCE_CENTS,
            V_ACCOUNT_BALANCE.CLEARED_BALANCE_CENTS,
            ACCOUNT.CLOSED_ON,
            ACCOUNT.IS_FAVOURITE)
        .from(ACCOUNT)
        .join(V_ACCOUNT_BALANCE)
        .on(V_ACCOUNT_BALANCE.ACCOUNT_ID.eq(ACCOUNT.ID))
        .leftJoin(ACCOUNT_GROUP)
        .on(ACCOUNT_GROUP.ID.eq(ACCOUNT.ACCOUNT_GROUP_ID))
        .orderBy(ACCOUNT.SORT_ORDER, ACCOUNT.NAME, ACCOUNT.ID);
  }

  @OpenApi(
      path = ITEM_PATH,
      methods = HttpMethod.GET,
      operationId = "getAccount",
      summary = "One account's details",
      tags = {"Accounts"},
      pathParams = {@OpenApiParam(name = "uid", required = true)},
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = AccountDetail.class)}),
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
      operationId = "createAccount",
      summary = "Create an account; one without a group takes its kind's default group",
      tags = {"Accounts"},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = AccountInput.class)}),
      responses = {
        @OpenApiResponse(
            status = "201",
            content = {@OpenApiContent(from = AccountDetail.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "415",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void create(Context ctx) {
    AccountStore.Parsed in = AccountStore.parse(ctx);
    Saved saved =
        ServerApp.dsl(ctx)
            .transactionResult(
                tx -> {
                  AccountStore store = new AccountStore(tx.dsl());
                  String uid = store.create(in.input(), in.groupSet());
                  return new Saved(detail(tx.dsl(), uid), store.leftOutOfForecast());
                });
    AccountDetail out = saved.account();
    ServerApp.changed(ctx, ChangeMessage.ACCOUNT, out.uid(), ChangeMessage.CREATED);
    cashChanged(ctx, saved);
    ctx.status(201).json(out);
  }

  @OpenApi(
      path = ITEM_PATH,
      methods = HttpMethod.PUT,
      operationId = "updateAccount",
      summary =
          "Replace an account's editable fields; set closedOn to close it, clear it to reopen",
      tags = {"Accounts"},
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
              content = {@OpenApiContent(from = AccountInput.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = AccountDetail.class)}),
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
    AccountInput in = AccountStore.parse(ctx).input();
    long version = TransactionsHandler.version(ctx);
    String uid = ctx.pathParam("uid");
    Saved saved =
        ServerApp.dsl(ctx)
            .transactionResult(
                tx -> {
                  AccountStore store = new AccountStore(tx.dsl());
                  store.update(uid, version, in);
                  return new Saved(detail(tx.dsl(), uid), store.leftOutOfForecast());
                });
    ServerApp.changed(ctx, ChangeMessage.ACCOUNT, uid, ChangeMessage.UPDATED);
    cashChanged(ctx, saved);
    ctx.json(saved.account());
  }

  /** A saved account, and the cash account the save also changed by linking it, or null. */
  private record Saved(AccountDetail account, String cashUid) {}

  private static void cashChanged(Context ctx, Saved saved) {
    if (saved.cashUid() != null) {
      ServerApp.changed(ctx, ChangeMessage.ACCOUNT, saved.cashUid(), ChangeMessage.UPDATED);
    }
  }

  /** One account's detail; 404 when there is none. */
  static AccountDetail detail(DSLContext dsl, String uid) {
    var related = ACCOUNT.as("related");
    // The secret number column is never selected.
    Record r =
        dsl.select(
                ACCOUNT.ID,
                ACCOUNT.UID,
                ACCOUNT.NAME,
                ACCOUNT.KIND,
                ACCOUNT_GROUP.UID,
                ACCOUNT.CURRENCY_CODE,
                V_ACCOUNT_BALANCE.BALANCE_CENTS,
                V_ACCOUNT_BALANCE.CLEARED_BALANCE_CENTS,
                V_ACCOUNT_BALANCE.RECONCILED_BALANCE_CENTS,
                ACCOUNT.CLOSED_ON,
                ACCOUNT.OPENED_ON,
                ACCOUNT.IS_FAVOURITE,
                INSTITUTION.UID,
                INSTITUTION.NAME,
                ACCOUNT.ACCOUNT_NUMBER_LAST4,
                ACCOUNT.CREDIT_LIMIT_CENTS,
                ACCOUNT.MINIMUM_PAYMENT_CENTS,
                ACCOUNT.PAYMENT_DUE_DAY,
                ACCOUNT.STATEMENT_DAY,
                ACCOUNT.PAYMENT_RULE,
                ACCOUNT.NOTES,
                ACCOUNT.UPDATED_AT_MS,
                related.UID,
                ACCOUNT.INCLUDE_IN_FORECAST,
                ACCOUNT.SORT_ORDER,
                ACCOUNT.ANNUAL_RATE_E6,
                LOYALTY_PROGRAM.UID)
            .from(ACCOUNT)
            .join(V_ACCOUNT_BALANCE)
            .on(V_ACCOUNT_BALANCE.ACCOUNT_ID.eq(ACCOUNT.ID))
            .leftJoin(ACCOUNT_GROUP)
            .on(ACCOUNT_GROUP.ID.eq(ACCOUNT.ACCOUNT_GROUP_ID))
            .leftJoin(INSTITUTION)
            .on(INSTITUTION.ID.eq(ACCOUNT.INSTITUTION_ID))
            .leftJoin(related)
            .on(related.ID.eq(ACCOUNT.RELATED_ACCOUNT_ID))
            .leftJoin(LOYALTY_PROGRAM)
            .on(LOYALTY_PROGRAM.ID.eq(ACCOUNT.LOYALTY_PROGRAM_ID))
            .where(ACCOUNT.UID.eq(uid))
            .fetchOne();
    if (r == null) {
      throw new ApiException(404, ErrorCode.NOT_FOUND, Map.of());
    }
    return new AccountDetail(
        r.get(ACCOUNT.UID),
        r.get(ACCOUNT.NAME),
        r.get(ACCOUNT.KIND),
        r.get(ACCOUNT_GROUP.UID),
        r.get(ACCOUNT.CURRENCY_CODE),
        AccountStore.currencyLocked(dsl, r.get(ACCOUNT.ID)),
        r.get(V_ACCOUNT_BALANCE.BALANCE_CENTS),
        r.get(V_ACCOUNT_BALANCE.CLEARED_BALANCE_CENTS),
        r.get(V_ACCOUNT_BALANCE.RECONCILED_BALANCE_CENTS),
        r.get(ACCOUNT.CLOSED_ON) != null,
        r.get(ACCOUNT.CLOSED_ON),
        r.get(ACCOUNT.OPENED_ON),
        r.get(ACCOUNT.IS_FAVOURITE) == 1,
        r.get(INSTITUTION.UID),
        r.get(INSTITUTION.NAME),
        r.get(ACCOUNT.ACCOUNT_NUMBER_LAST4),
        r.get(ACCOUNT.CREDIT_LIMIT_CENTS),
        r.get(ACCOUNT.MINIMUM_PAYMENT_CENTS),
        r.get(ACCOUNT.PAYMENT_DUE_DAY),
        r.get(ACCOUNT.STATEMENT_DAY),
        r.get(ACCOUNT.PAYMENT_RULE),
        r.get(ACCOUNT.NOTES),
        r.get(ACCOUNT.UPDATED_AT_MS),
        r.get(related.UID),
        r.get(ACCOUNT.INCLUDE_IN_FORECAST) == 1,
        r.get(ACCOUNT.SORT_ORDER),
        r.get(ACCOUNT.ANNUAL_RATE_E6),
        r.get(LOYALTY_PROGRAM.UID));
  }
}
