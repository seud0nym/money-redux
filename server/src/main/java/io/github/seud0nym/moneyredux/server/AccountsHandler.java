package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT;
import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT_GROUP;
import static io.github.seud0nym.moneyredux.server.db.Tables.INSTITUTION;
import static io.github.seud0nym.moneyredux.server.db.Tables.V_ACCOUNT_BALANCE;

import io.javalin.http.Context;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiContent;
import io.javalin.openapi.OpenApiParam;
import io.javalin.openapi.OpenApiResponse;
import java.util.List;
import java.util.Map;
import org.jooq.DSLContext;
import org.jooq.Record;

/**
 * {@code GET /api/accounts} and {@code GET /api/accounts/{uid}}. Balances come from the {@code
 * v_account_balance} view: sums of integer cents in SQL, no arithmetic here.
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
    DSLContext dsl = ctx.appData(ServerApp.DSL);
    List<AccountGroupItem> groups =
        dsl.select(ACCOUNT_GROUP.UID, ACCOUNT_GROUP.NAME, ACCOUNT_GROUP.SORT_ORDER)
            .from(ACCOUNT_GROUP)
            .orderBy(ACCOUNT_GROUP.SORT_ORDER, ACCOUNT_GROUP.NAME, ACCOUNT_GROUP.ID)
            .fetch(
                r ->
                    new AccountGroupItem(
                        r.get(ACCOUNT_GROUP.UID),
                        r.get(ACCOUNT_GROUP.NAME),
                        r.get(ACCOUNT_GROUP.SORT_ORDER)));
    List<AccountSummary> accounts =
        dsl.select(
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
            .orderBy(ACCOUNT.SORT_ORDER, ACCOUNT.NAME, ACCOUNT.ID)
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
    DSLContext dsl = ctx.appData(ServerApp.DSL);
    // The secret number column is never selected.
    Record r =
        dsl.select(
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
                ACCOUNT.NOTES)
            .from(ACCOUNT)
            .join(V_ACCOUNT_BALANCE)
            .on(V_ACCOUNT_BALANCE.ACCOUNT_ID.eq(ACCOUNT.ID))
            .leftJoin(ACCOUNT_GROUP)
            .on(ACCOUNT_GROUP.ID.eq(ACCOUNT.ACCOUNT_GROUP_ID))
            .leftJoin(INSTITUTION)
            .on(INSTITUTION.ID.eq(ACCOUNT.INSTITUTION_ID))
            .where(ACCOUNT.UID.eq(ctx.pathParam("uid")))
            .fetchOne();
    if (r == null) {
      throw new ApiException(404, ErrorCode.NOT_FOUND, Map.of());
    }
    ctx.json(
        new AccountDetail(
            r.get(ACCOUNT.UID),
            r.get(ACCOUNT.NAME),
            r.get(ACCOUNT.KIND),
            r.get(ACCOUNT_GROUP.UID),
            r.get(ACCOUNT.CURRENCY_CODE),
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
            r.get(ACCOUNT.NOTES)));
  }
}
