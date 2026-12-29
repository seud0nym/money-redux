package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT;
import static io.github.seud0nym.moneyredux.server.db.Tables.INVESTMENT_TXN;
import static io.github.seud0nym.moneyredux.server.db.Tables.SECURITY;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN;

import io.github.seud0nym.moneyredux.server.RegisterHandler.Before;
import io.github.seud0nym.moneyredux.server.RegisterHandler.Cursors;
import io.github.seud0nym.moneyredux.server.RegisterHandler.Direction;
import io.github.seud0nym.moneyredux.server.RegisterHandler.Key;
import io.github.seud0nym.moneyredux.server.RegisterHandler.PageRows;
import io.github.seud0nym.moneyredux.server.db.tables.Account;
import io.github.seud0nym.moneyredux.server.db.tables.Txn;
import io.javalin.http.Context;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiContent;
import io.javalin.openapi.OpenApiParam;
import io.javalin.openapi.OpenApiResponse;
import java.math.BigInteger;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.SortField;
import org.jooq.impl.DSL;

/**
 * {@code GET /api/accounts/{uid}/investment-transactions}: an investment account's activities with
 * their security, quantity, price and total, in the register's order and paged as it is ({@link
 * RegisterHandler}). What was recorded before a stock split is put in today's units by {@link
 * Holdings.Units}, with exact arithmetic.
 */
final class InvestmentTxnsHandler {

  static final String PATH = "/api/accounts/{uid}/investment-transactions";

  /** Activities that move units and no money: Money shows no price or total for them. */
  private static final Set<String> WITHOUT_AMOUNT =
      Set.of(
          "remove_shares",
          "transfer_in",
          "transfer_out",
          "transfer_in_short",
          "transfer_out_short");

  private static final Txn OTHER_TXN = TXN.as("other_txn");
  private static final Account OTHER_ACCOUNT = ACCOUNT.as("other_account");

  private InvestmentTxnsHandler() {}

  @OpenApi(
      path = PATH,
      methods = HttpMethod.GET,
      operationId = "getInvestmentTransactions",
      summary = "A page of an account's investment transactions",
      description =
          "The account's investment activities in register order, void ones included and marked. Its"
              + " other transactions, such as cash and valuations, are only in the register."
              + " totalCents is unsigned, in the account's currency and with the commission counted"
              + " in, and the activity gives its direction. Money goes out for buy, cover_short and"
              + " other_expense. It comes in for sell, short_sell, dividend, interest,"
              + " other_income, return_of_capital and the cap_gain activities. It is worth without"
              + " cash for add_shares and the reinvest activities. remove_shares and the transfer"
              + " activities have no total or price: null unless one was recorded. quantityE8 is"
              + " unsigned too. A transaction dated before a stock split has its quantity and price"
              + " in today's units, with splitAdjusted true; its total is as recorded.",
      tags = {"Accounts"},
      pathParams = {@OpenApiParam(name = "uid", required = true)},
      queryParams = {
        @OpenApiParam(name = "from", description = "First date, YYYY-MM-DD, inclusive"),
        @OpenApiParam(name = "to", description = "Last date, YYYY-MM-DD, inclusive"),
        @OpenApiParam(
            name = "cursor",
            description =
                "A previous page's nextCursor (to read forward) or prevCursor (backward)"),
        @OpenApiParam(
            name = "direction",
            description =
                "forward (the default): the rows after the cursor, or the first rows of the"
                    + " range; backward: the rows before the cursor, or the newest rows of the"
                    + " range. Rows are in register order either way"),
        @OpenApiParam(name = "limit", type = Integer.class, description = "Rows, 1 to 500")
      },
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = InvestmentTxnPage.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "404",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void get(Context ctx) {
    String from = RegisterHandler.date(ctx, "from");
    String to = RegisterHandler.date(ctx, "to");
    Key cursor = RegisterHandler.decodeCursor(ctx.queryParam("cursor"));
    Direction direction = RegisterHandler.direction(ctx.queryParam("direction"));
    int limit = RegisterHandler.limit(ctx.queryParam("limit"));
    String uid = ctx.pathParam("uid");
    String today = LocalDate.now(ctx.appData(ServerApp.CLOCK)).toString();

    // One read transaction: one snapshot for the rows, their counts and the splits.
    ctx.json(
        ServerApp.dsl(ctx)
            .transactionResult(
                tx -> read(tx.dsl(), uid, today, from, to, cursor, direction, limit)));
  }

  static InvestmentTxnPage read(
      DSLContext dsl,
      String uid,
      String today,
      String from,
      String to,
      Key cursor,
      Direction direction,
      int limit) {
    Record account =
        dsl.select(ACCOUNT.ID, ACCOUNT.UID, ACCOUNT.CURRENCY_CODE)
            .from(ACCOUNT)
            .where(ACCOUNT.UID.eq(uid))
            .fetchOne();
    if (account == null) {
      throw new ApiException(404, ErrorCode.NOT_FOUND, Map.of());
    }
    Condition inRange = RegisterHandler.inRange(account.get(ACCOUNT.ID), from, to);
    PageRows page =
        RegisterHandler.pageRows(
            inRange,
            from,
            cursor,
            direction,
            limit,
            (condition, n, newest) -> rows(dsl, condition, n, newest));
    List<? extends Record> txns = page.txns();
    Counts counts = counts(dsl, inRange, page.before());
    Cursors cursors = RegisterHandler.cursors(txns, counts.before(), counts.all());

    Map<Long, List<Holdings.Split>> splits = InvestmentValues.splits(dsl, today);
    Map<Long, RegisterTransfer> cash =
        RegisterHandler.cashLegsOf(dsl, txns.stream().map(r -> r.get(TXN.ID)).toList());
    return new InvestmentTxnPage(
        account.get(ACCOUNT.UID),
        account.get(ACCOUNT.CURRENCY_CODE),
        counts.all(),
        counts.before(),
        txns.stream()
            .map(
                r ->
                    row(
                        r,
                        splits.getOrDefault(r.get(INVESTMENT_TXN.SECURITY_ID), List.of()),
                        cash.get(r.get(TXN.ID))))
            .toList(),
        cursors.prev(),
        cursors.next());
  }

  /** The range's investment transactions, and how many of them come before the page. */
  private record Counts(long before, long all) {}

  private static Counts counts(DSLContext dsl, Condition inRange, Before before) {
    var r =
        dsl.select(DSL.count().filterWhere(before.rows()), DSL.count())
            .from(TXN)
            .crossJoin(INVESTMENT_TXN)
            .where(inRange)
            .and(INVESTMENT_TXN.TXN_ID.eq(TXN.ID))
            .fetchSingle();
    return new Counts(r.value1(), r.value2());
  }

  /**
   * Up to {@code limit} rows that meet the condition, as {@link RegisterHandler#rowsQuery}. The
   * cross join fixes SQLite's join order, from the account's rows in the order of the index {@code
   * txn_register}, so that it stops at the limit.
   */
  private static List<? extends Record> rows(
      DSLContext dsl, Condition condition, int limit, boolean newest) {
    List<SortField<?>> order =
        newest
            ? List.of(TXN.POSTED_ON.desc(), TXN.ID.desc())
            : List.of(TXN.POSTED_ON.asc(), TXN.ID.asc());
    return dsl.select(
            TXN.ID,
            TXN.UID,
            TXN.POSTED_ON,
            TXN.MEMO,
            TXN.CLEARED_STATE,
            TXN.IS_VOID,
            TXN.REVISION,
            INVESTMENT_TXN.SECURITY_ID,
            INVESTMENT_TXN.ACTIVITY,
            INVESTMENT_TXN.QUANTITY_E8,
            INVESTMENT_TXN.PRICE_E10,
            INVESTMENT_TXN.COMMISSION_CENTS,
            INVESTMENT_TXN.TOTAL_CENTS,
            SECURITY.UID,
            SECURITY.NAME,
            SECURITY.SYMBOL,
            SECURITY.CURRENCY_CODE,
            OTHER_TXN.UID,
            OTHER_ACCOUNT.UID,
            OTHER_ACCOUNT.NAME)
        .from(TXN)
        .crossJoin(INVESTMENT_TXN)
        .leftJoin(SECURITY)
        .on(SECURITY.ID.eq(INVESTMENT_TXN.SECURITY_ID))
        .leftJoin(OTHER_TXN)
        .on(OTHER_TXN.ID.eq(INVESTMENT_TXN.TRANSFER_TXN_ID))
        .leftJoin(OTHER_ACCOUNT)
        .on(OTHER_ACCOUNT.ID.eq(OTHER_TXN.ACCOUNT_ID))
        .where(condition)
        .and(INVESTMENT_TXN.TXN_ID.eq(TXN.ID))
        .orderBy(order)
        .limit(limit)
        .fetch();
  }

  /**
   * One row as the API gives it.
   *
   * @param splits the security's splits in effect today
   */
  private static InvestmentTxnRow row(
      Record r, List<Holdings.Split> splits, RegisterTransfer cash) {
    String postedOn = r.get(TXN.POSTED_ON);
    String activity = r.get(INVESTMENT_TXN.ACTIVITY);
    Long quantity = r.get(INVESTMENT_TXN.QUANTITY_E8);
    Long price = amount(activity, r.get(INVESTMENT_TXN.PRICE_E10));
    Holdings.Units units = new Holdings.Units(splits);
    boolean adjusted = (quantity != null || price != null) && units.adjusts(postedOn);
    if (adjusted && quantity != null) {
      quantity = Holdings.divideOrNull(units.scaled(quantity, postedOn), units.denominator());
    }
    if (adjusted && price != null) {
      BigInteger[] inTodaysUnits = units.price(price, postedOn);
      price = Holdings.divideOrNull(inTodaysUnits[0], inTodaysUnits[1]);
    }
    return new InvestmentTxnRow(
        r.get(TXN.UID),
        postedOn,
        activity,
        r.get(SECURITY.UID),
        r.get(SECURITY.NAME),
        r.get(SECURITY.SYMBOL),
        r.get(SECURITY.CURRENCY_CODE),
        r.get(TXN.CLEARED_STATE),
        r.get(TXN.IS_VOID) == 1,
        quantity,
        price,
        r.get(INVESTMENT_TXN.COMMISSION_CENTS),
        amount(activity, r.get(INVESTMENT_TXN.TOTAL_CENTS)),
        adjusted,
        r.get(TXN.MEMO),
        r.get(OTHER_TXN.UID) == null
            ? null
            : new RegisterTransfer(
                r.get(OTHER_ACCOUNT.UID), r.get(OTHER_ACCOUNT.NAME), r.get(OTHER_TXN.UID)),
        cash,
        r.get(TXN.REVISION));
  }

  /** A price or total: 0 is stored where Money, or the app, has none for the activity. */
  static Long amount(String activity, Long stored) {
    return stored != null && stored == 0 && WITHOUT_AMOUNT.contains(activity) ? null : stored;
  }
}
