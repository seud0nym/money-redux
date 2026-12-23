package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT;
import static io.github.seud0nym.moneyredux.server.db.Tables.BOOK;
import static io.github.seud0nym.moneyredux.server.db.Tables.CATEGORY;
import static io.github.seud0nym.moneyredux.server.db.Tables.INVESTMENT_TXN;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN_SPLIT;

import io.javalin.http.Context;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiContent;
import io.javalin.openapi.OpenApiParam;
import io.javalin.openapi.OpenApiResponse;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.Record4;
import org.jooq.Select;
import org.jooq.impl.DSL;
import org.jooq.impl.SQLDataType;

/**
 * {@code GET /api/spending?from=&to=}: spending by top-level category. SQLite adds up each
 * account's lines by category (its {@code sum} of integers is exact and fails on overflow); the
 * categories and accounts are then added together here with exact arithmetic.
 */
final class SpendingHandler {

  static final String PATH = "/api/spending";

  /** The days of the period when {@code from} is not given. */
  private static final int DEFAULT_DAYS = 30;

  private static final String ROLE_OTHER_EXPENSE = "investment_other_expense";

  private static final Field<Long> TOTAL =
      DSL.field("sum({0})", SQLDataType.BIGINT, TXN_SPLIT.AMOUNT_CENTS);

  private SpendingHandler() {}

  /** A category's place in the tree. */
  private record Node(String uid, String name, Long parentId, String kind, String role) {}

  @OpenApi(
      path = PATH,
      methods = HttpMethod.GET,
      operationId = "getSpending",
      summary = "What was spent in each top-level category between two dates",
      description =
          "Counts the lines of non-void transactions, in open and closed accounts, whose category is"
              + " an expense category, with subcategories added into their top-level category. A"
              + " refund to an expense category lowers it, so an amount can be negative. Also counts,"
              + " as one entry with no uid, uncategorised lines that take money out (not those that"
              + " bring it in), and the cash leg of an investment other_expense activity, under the"
              + " activity's category or else the investment_other_expense role category. Does not"
              + " count transfers, opening balances, valuation adjustments, other investment cash"
              + " legs or income categories. Accounts in a currency other than the base currency are"
              + " left out and counted in omittedAccounts if they had counted lines in the period.",
      tags = {"Reports"},
      queryParams = {
        @OpenApiParam(
            name = "from",
            description = "First day, YYYY-MM-DD. Default: 29 days before the last day"),
        @OpenApiParam(name = "to", description = "Last day, YYYY-MM-DD. Default: today")
      },
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = Spending.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void get(Context ctx) {
    LocalDate to = date(ctx, "to", LocalDate.now(ctx.appData(ServerApp.CLOCK)));
    LocalDate from = date(ctx, "from", to.minusDays(DEFAULT_DAYS - 1));
    if (from.isAfter(to)) {
      throw badRequest("from");
    }
    // One read transaction: one snapshot for the categories and both sums.
    ctx.json(
        ServerApp.dsl(ctx)
            .transactionResult(tx -> spending(tx.dsl(), from.toString(), to.toString())));
  }

  private static LocalDate date(Context ctx, String param, LocalDate otherwise) {
    String v = ctx.queryParam(param);
    if (v == null) {
      return otherwise;
    }
    if (!RegisterHandler.isDate(v)) {
      throw badRequest(param);
    }
    return LocalDate.parse(v);
  }

  private static ApiException badRequest(String field) {
    return new ApiException(400, ErrorCode.BAD_REQUEST, Map.of("field", field));
  }

  private static Spending spending(DSLContext dsl, String from, String to) {
    String base = dsl.select(BOOK.BASE_CURRENCY_CODE).from(BOOK).fetchOne(BOOK.BASE_CURRENCY_CODE);
    if (base == null) {
      throw new ApiException(409, ErrorCode.NO_BASE_CURRENCY, Map.of());
    }
    Map<Long, Node> categories = new HashMap<>();
    Long otherExpense = null;
    for (var r :
        dsl.select(
                CATEGORY.ID,
                CATEGORY.UID,
                CATEGORY.NAME,
                CATEGORY.PARENT_ID,
                CATEGORY.KIND,
                CATEGORY.ROLE)
            .from(CATEGORY)
            .fetch()) {
      categories.put(
          r.value1(), new Node(r.value2(), r.value3(), r.value4(), r.value5(), r.value6()));
      if (ROLE_OTHER_EXPENSE.equals(r.value6())) {
        otherExpense = r.value1();
      }
    }

    // Net amounts (money out negative) by top-level category; the null key is uncategorised.
    Map<Long, Long> totals = new HashMap<>();
    Set<Long> omitted = new HashSet<>();
    Condition inPeriod = TXN.IS_VOID.eq(0L).and(TXN.POSTED_ON.between(from, to));

    // Ordinary lines.
    linesQuery(dsl, from, to)
        .fetch()
        .forEach(
            r ->
                add(
                    totals,
                    omitted,
                    base.equals(r.value2()),
                    r.value1(),
                    top(categories, r.value3()),
                    r.value4()));

    // The cash legs of investment expenses (D3).
    Long roleCategory = otherExpense;
    dsl.select(ACCOUNT.ID, ACCOUNT.CURRENCY_CODE, INVESTMENT_TXN.CATEGORY_ID, TOTAL)
        .from(ACCOUNT)
        .join(TXN)
        .on(TXN.ACCOUNT_ID.eq(ACCOUNT.ID))
        .join(TXN_SPLIT)
        .on(TXN_SPLIT.TXN_ID.eq(TXN.ID))
        .join(INVESTMENT_TXN)
        .on(INVESTMENT_TXN.TXN_ID.eq(TXN_SPLIT.INVESTMENT_TXN_ID))
        .where(inPeriod(from, to))
        .and(INVESTMENT_TXN.ACTIVITY.eq("other_expense"))
        .groupBy(ACCOUNT.ID, INVESTMENT_TXN.CATEGORY_ID)
        .forEach(
            r -> {
              Long category = r.value3() != null ? r.value3() : roleCategory;
              if (category != null && !"expense".equals(categories.get(category).kind())) {
                return;
              }
              add(
                  totals,
                  omitted,
                  base.equals(r.value2()),
                  r.value1(),
                  top(categories, category),
                  r.value4());
            });

    List<SpendingCategory> out = new ArrayList<>(totals.size());
    totals.forEach(
        (id, net) -> {
          if (net != 0) {
            Node n = id == null ? null : categories.get(id);
            out.add(
                new SpendingCategory(
                    n == null ? null : n.uid(),
                    n == null ? null : n.name(),
                    Math.negateExact(net)));
          }
        });
    out.sort(
        Comparator.comparingLong(SpendingCategory::spentCents)
            .reversed()
            .thenComparing(
                SpendingCategory::name, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER))
            .thenComparing(SpendingCategory::uid, Comparator.nullsLast(Comparator.naturalOrder())));
    return new Spending(base, from, to, out, omitted.size());
  }

  /**
   * The ordinary lines' totals by account and category. The query gives SQLite its join order:
   * accounts, then each account's days through the {@code txn_register} index, then each
   * transaction's lines. The unary {@code +} keeps it from looking lines up by a column that is
   * null on almost all of them. Left to choose, it reads every line in the book.
   */
  static Select<Record4<Long, String, Long, Long>> linesQuery(
      DSLContext dsl, String from, String to) {
    return dsl.select(ACCOUNT.ID, ACCOUNT.CURRENCY_CODE, TXN_SPLIT.CATEGORY_ID, TOTAL)
        .from(ACCOUNT)
        .crossJoin(TXN)
        .crossJoin(TXN_SPLIT)
        .leftJoin(CATEGORY)
        .on(CATEGORY.ID.eq(TXN_SPLIT.CATEGORY_ID))
        .where(TXN.ACCOUNT_ID.eq(ACCOUNT.ID))
        .and(TXN_SPLIT.TXN_ID.eq(TXN.ID))
        .and(inPeriod(from, to))
        .and(TXN.KIND.notIn("opening", "valuation"))
        .and(unindexed(TXN_SPLIT.TRANSFER_SPLIT_ID).isNull())
        .and(unindexed(TXN_SPLIT.INVESTMENT_TXN_ID).isNull())
        .and(
            CATEGORY
                .KIND
                .eq("expense")
                .or(TXN_SPLIT.CATEGORY_ID.isNull().and(TXN_SPLIT.AMOUNT_CENTS.lt(0L))))
        .groupBy(ACCOUNT.ID, TXN_SPLIT.CATEGORY_ID);
  }

  private static Condition inPeriod(String from, String to) {
    return TXN.IS_VOID.eq(0L).and(TXN.POSTED_ON.between(from, to));
  }

  /** The column as a term SQLite does not use an index for. */
  private static Field<Long> unindexed(Field<Long> column) {
    return DSL.field("+{0}", SQLDataType.BIGINT, column);
  }

  /** The top-level category above one, or itself; null stays null. */
  private static Long top(Map<Long, Node> categories, Long id) {
    Long at = id;
    while (at != null && categories.get(at).parentId() != null) {
      at = categories.get(at).parentId();
    }
    return at;
  }

  private static void add(
      Map<Long, Long> totals,
      Set<Long> omitted,
      boolean inBase,
      Long accountId,
      Long category,
      Long cents) {
    if (!inBase) {
      omitted.add(accountId);
      return;
    }
    // HashMap.merge refuses a null value but takes the null key of uncategorised.
    totals.merge(category, cents, Math::addExact);
  }
}
