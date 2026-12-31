package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT;
import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT_GROUP;
import static io.github.seud0nym.moneyredux.server.db.Tables.INSTITUTION;
import static io.github.seud0nym.moneyredux.server.db.Tables.LOYALTY_PROGRAM;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN_SPLIT;
import static io.github.seud0nym.moneyredux.server.db.Tables.V_ACCOUNT_BALANCE;

import io.javalin.http.Context;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiContent;
import io.javalin.openapi.OpenApiParam;
import io.javalin.openapi.OpenApiRequestBody;
import io.javalin.openapi.OpenApiResponse;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.Select;

/**
 * {@code GET /api/accounts}, {@code GET /api/accounts/{uid}}, {@code GET
 * /api/accounts/{uid}/transfer-targets}, {@code POST /api/accounts} and {@code PUT
 * /api/accounts/{uid}}. A {@code PUT} sends the {@code version} read ({@link
 * AccountDetail#version()}) and a different one is refused with {@code STALE}; closing an account
 * is setting {@code closedOn}, reopening is clearing it. Rules: {@link AccountStore}. Balances come
 * from the {@code v_account_balance} view: sums of integer cents in SQL. That is what is available;
 * the balance as at today (the server's clock) leaves out what is dated after it ({@link
 * FutureCash}). An investment account's value follows the rule of {@code GET /api/investments}
 * ({@link InvestmentValues}).
 */
final class AccountsHandler {

  static final String LIST_PATH = "/api/accounts";
  static final String ITEM_PATH = "/api/accounts/{uid}";
  static final String TRANSFER_TARGETS_PATH = "/api/accounts/{uid}/transfer-targets";

  private AccountsHandler() {}

  @OpenApi(
      path = LIST_PATH,
      methods = HttpMethod.GET,
      operationId = "listAccounts",
      summary =
          "Account groups and accounts with balances as at today and available, and each"
              + " investment account's value",
      tags = {"Accounts"},
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = AccountList.class)})
      })
  static void list(Context ctx) {
    // One read transaction: in WAL mode it reads one snapshot, so values and balances agree.
    LocalDate today = today(ctx);
    ctx.json(ServerApp.dsl(ctx).transactionResult(tx -> read(tx.dsl(), today)));
  }

  private static LocalDate today(Context ctx) {
    return LocalDate.now(ctx.appData(ServerApp.CLOCK));
  }

  /** The list as at {@code today}. Call it in a transaction, so that its parts agree. */
  static AccountList read(DSLContext dsl, LocalDate today) {
    List<AccountGroupItem> groups =
        groupsQuery(dsl)
            .fetch(
                r ->
                    new AccountGroupItem(
                        r.get(ACCOUNT_GROUP.UID),
                        r.get(ACCOUNT_GROUP.NAME),
                        r.get(ACCOUNT_GROUP.SORT_ORDER)));
    List<? extends Record> rows = accountsQuery(dsl).fetch();

    // Every account's cash as an investment account may count it, in list order.
    Map<Long, LinkedCash> cash = new LinkedHashMap<>();
    Map<Long, LinkedCash> availableCash = new HashMap<>();
    Map<Long, Long> future = FutureCash.sums(dsl, today);
    Map<Long, String> kinds = new HashMap<>();
    Map<Long, Long> related = new HashMap<>();
    Map<Long, String> investing = new HashMap<>();
    for (Record r : rows) {
      long id = r.get(ACCOUNT.ID);
      String currency = r.get(ACCOUNT.CURRENCY_CODE);
      long all = r.get(V_ACCOUNT_BALANCE.BALANCE_CENTS);
      cash.put(
          id,
          new LinkedCash(
              r.get(ACCOUNT.UID),
              r.get(ACCOUNT.NAME),
              currency,
              FutureCash.asAtToday(all, future, id),
              r.get(ACCOUNT.CLOSED_ON) != null));
      availableCash.put(
          id,
          new LinkedCash(
              r.get(ACCOUNT.UID),
              r.get(ACCOUNT.NAME),
              currency,
              all,
              r.get(ACCOUNT.CLOSED_ON) != null));
      kinds.put(id, r.get(ACCOUNT.KIND));
      if (r.get(ACCOUNT.RELATED_ACCOUNT_ID) != null) {
        related.put(id, r.get(ACCOUNT.RELATED_ACCOUNT_ID));
      }
      if (invests(r)) {
        investing.put(id, currency);
      }
    }
    Map<Long, Set<Long>> linked = Holdings.linkedCash(kinds, related);
    Map<Long, List<String>> linkedCashOf = new HashMap<>();
    for (Record r : rows) {
      for (long cashId : linked.getOrDefault(r.get(ACCOUNT.ID), Set.of())) {
        Holdings.add(linkedCashOf, cashId, r.get(ACCOUNT.UID));
      }
    }
    Map<Long, Long> marketValues =
        investing.isEmpty()
            ? Map.of()
            : InvestmentValues.marketValues(dsl, today.toString(), investing);

    List<AccountSummary> accounts = new ArrayList<>();
    for (Record r : rows) {
      long id = r.get(ACCOUNT.ID);
      boolean valueOnly = r.get(ACCOUNT.IS_VALUE_ONLY) == 1;
      long available = r.get(V_ACCOUNT_BALANCE.BALANCE_CENTS);
      long balance = FutureCash.asAtToday(available, future, id);
      Long value = null;
      Long availableValue = null;
      if (invests(r)) {
        String currency = r.get(ACCOUNT.CURRENCY_CODE);
        // No holdings ever: securities worth nothing, which is not unknown.
        Long market = marketValues.containsKey(id) ? marketValues.get(id) : Long.valueOf(0);
        Set<Long> cashIds = linked.getOrDefault(id, Set.of());
        value =
            InvestmentValues.value(
                valueOnly, currency, balance, market, cashIds.stream().map(cash::get).toList());
        availableValue =
            InvestmentValues.value(
                valueOnly,
                currency,
                available,
                market,
                cashIds.stream().map(availableCash::get).toList());
      }
      accounts.add(
          new AccountSummary(
              r.get(ACCOUNT.UID),
              r.get(ACCOUNT.NAME),
              r.get(ACCOUNT.KIND),
              r.get(ACCOUNT_GROUP.UID),
              r.get(ACCOUNT.CURRENCY_CODE),
              balance,
              available,
              r.get(V_ACCOUNT_BALANCE.CLEARED_BALANCE_CENTS),
              r.get(ACCOUNT.CLOSED_ON) != null,
              r.get(ACCOUNT.CLOSED_ON),
              r.get(ACCOUNT.IS_FAVOURITE) == 1,
              valueOnly,
              value,
              availableValue,
              linkedCashOf.getOrDefault(id, List.of())));
    }
    return new AccountList(groups, accounts);
  }

  private static boolean invests(Record r) {
    return "investment".equals(r.get(ACCOUNT.KIND));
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
            ACCOUNT.ID,
            ACCOUNT.UID,
            ACCOUNT.NAME,
            ACCOUNT.KIND,
            ACCOUNT_GROUP.UID,
            ACCOUNT.CURRENCY_CODE,
            V_ACCOUNT_BALANCE.BALANCE_CENTS,
            V_ACCOUNT_BALANCE.CLEARED_BALANCE_CENTS,
            ACCOUNT.CLOSED_ON,
            ACCOUNT.IS_FAVOURITE,
            ACCOUNT.IS_VALUE_ONLY,
            ACCOUNT.RELATED_ACCOUNT_ID)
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
    LocalDate today = today(ctx);
    String uid = ctx.pathParam("uid");
    ctx.json(ServerApp.dsl(ctx).transactionResult(tx -> detail(tx.dsl(), uid, today)));
  }

  @OpenApi(
      path = TRANSFER_TARGETS_PATH,
      methods = HttpMethod.GET,
      operationId = "getTransferTargets",
      summary = "The accounts this one has transferred money to, the latest first",
      tags = {"Accounts"},
      pathParams = {@OpenApiParam(name = "uid", required = true)},
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = TransferTargets.class)}),
        @OpenApiResponse(
            status = "404",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void transferTargets(Context ctx) {
    String uid = ctx.pathParam("uid");
    ctx.json(ServerApp.dsl(ctx).transactionResult(tx -> targets(tx.dsl(), uid)));
  }

  private static TransferTargets targets(DSLContext dsl, String uid) {
    Long id = dsl.select(ACCOUNT.ID).from(ACCOUNT).where(ACCOUNT.UID.eq(uid)).fetchOne(ACCOUNT.ID);
    if (id == null) {
      throw new ApiException(404, ErrorCode.NOT_FOUND, Map.of());
    }
    var own = TXN_SPLIT.as("own");
    var other = TXN_SPLIT.as("other");
    var otherTxn = TXN.as("other_txn");
    // Money out of this account (its own side says which way), the latest transaction first. An
    // account comes in the place of its latest one: only its first row is kept.
    List<String> latestFirst =
        dsl.select(ACCOUNT.UID)
            .from(TXN)
            .join(own)
            .on(own.TXN_ID.eq(TXN.ID))
            .join(other)
            .on(other.ID.eq(own.TRANSFER_SPLIT_ID))
            .join(otherTxn)
            .on(otherTxn.ID.eq(other.TXN_ID))
            .join(ACCOUNT)
            .on(ACCOUNT.ID.eq(otherTxn.ACCOUNT_ID))
            .where(TXN.ACCOUNT_ID.eq(id), TXN.IS_VOID.eq(0L), own.AMOUNT_CENTS.lt(0L))
            .orderBy(TXN.POSTED_ON.desc(), TXN.ID.desc())
            .fetch(ACCOUNT.UID);
    return new TransferTargets(latestFirst.stream().distinct().toList());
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
    LocalDate today = today(ctx);
    Saved saved =
        ServerApp.dsl(ctx)
            .transactionResult(
                tx -> {
                  AccountStore store = new AccountStore(tx.dsl());
                  String uid = store.create(in.input(), in.groupSet());
                  return new Saved(detail(tx.dsl(), uid, today), store.leftOutOfForecast());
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
    LocalDate today = today(ctx);
    Saved saved =
        ServerApp.dsl(ctx)
            .transactionResult(
                tx -> {
                  AccountStore store = new AccountStore(tx.dsl());
                  store.update(uid, version, in);
                  return new Saved(detail(tx.dsl(), uid, today), store.leftOutOfForecast());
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
  static AccountDetail detail(DSLContext dsl, String uid, LocalDate today) {
    var related = ACCOUNT.as("related");
    // Of the secret number, only whether there is one.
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
                AccountNumbersHandler.KEPT,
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
    long available = r.get(V_ACCOUNT_BALANCE.BALANCE_CENTS);
    long id = r.get(ACCOUNT.ID);
    return new AccountDetail(
        r.get(ACCOUNT.UID),
        r.get(ACCOUNT.NAME),
        r.get(ACCOUNT.KIND),
        r.get(ACCOUNT_GROUP.UID),
        r.get(ACCOUNT.CURRENCY_CODE),
        AccountStore.currencyLocked(dsl, r.get(ACCOUNT.ID)),
        FutureCash.asAtToday(available, FutureCash.sum(dsl, today, id), id),
        available,
        r.get(V_ACCOUNT_BALANCE.CLEARED_BALANCE_CENTS),
        r.get(V_ACCOUNT_BALANCE.RECONCILED_BALANCE_CENTS),
        r.get(ACCOUNT.CLOSED_ON) != null,
        r.get(ACCOUNT.CLOSED_ON),
        r.get(ACCOUNT.OPENED_ON),
        r.get(ACCOUNT.IS_FAVOURITE) == 1,
        r.get(INSTITUTION.UID),
        r.get(INSTITUTION.NAME),
        r.get(ACCOUNT.ACCOUNT_NUMBER_LAST4),
        r.get(AccountNumbersHandler.KEPT),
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
