package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT;
import static io.github.seud0nym.moneyredux.server.db.Tables.CATEGORY;
import static io.github.seud0nym.moneyredux.server.db.Tables.PAYEE;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN_SPLIT;

import io.github.seud0nym.moneyredux.server.db.tables.Account;
import io.github.seud0nym.moneyredux.server.db.tables.Category;
import io.github.seud0nym.moneyredux.server.db.tables.Txn;
import io.github.seud0nym.moneyredux.server.db.tables.TxnSplit;
import io.javalin.http.Context;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiContent;
import io.javalin.openapi.OpenApiParam;
import io.javalin.openapi.OpenApiResponse;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.Record3;
import org.jooq.Select;
import org.jooq.SortField;
import org.jooq.impl.DSL;

/**
 * {@code GET /api/accounts/{uid}/register}: one account's transactions in register order, a page at
 * a time, each with the running balance after it.
 *
 * <p>Register order is {@code (posted_on, id)}: the importer inserts in Money's id order, so rows
 * of one date keep Money's order. Paging is by key, not offset: the cursor holds a row's date and
 * id, so a page costs the same anywhere in the register. A page reads forward from a cursor (the
 * rows just after it) or backward (the rows just before it; with no cursor, the newest rows of the
 * range), and either way gives its rows in register order. The balance before a page is a sum over
 * the rows before it, read fresh for every page, so an edit between two pages never leaves a stale
 * balance, and a page has the same balances whichever way it was reached. It is read with the
 * page's two row counts in one pass over the {@code txn_register} index ({@link #totalsQuery}): on
 * an encrypted book each page read is a decryption. Running balances are added up in Java with
 * exact arithmetic.
 *
 * <p>A text filter ({@code q}) keeps the rows that {@link RegisterSearch} finds. They keep their
 * balances in the full register, so the rows left out between two of a page's are summed and added
 * too.
 */
final class RegisterHandler {

  static final String PATH = "/api/accounts/{uid}/register";

  static final int DEFAULT_LIMIT = 100;
  static final int MAX_LIMIT = 500;

  private static final Pattern DATE_SHAPE = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}");

  private RegisterHandler() {}

  /** Which side of the cursor a page reads. */
  enum Direction {
    FORWARD,
    BACKWARD
  }

  /** The register key of a row: where a page that follows or precedes it starts. */
  record Key(String postedOn, long id) implements Comparable<Key> {

    /** Register order. */
    @Override
    public int compareTo(Key other) {
      int byDate = postedOn.compareTo(other.postedOn);
      return byDate != 0 ? byDate : Long.compare(id, other.id);
    }
  }

  /**
   * The rows of the account that come before a page: the condition they meet, and the latest date
   * one can have, or null when there are none.
   */
  record Before(Condition rows, String latest) {

    static Before none() {
      return new Before(DSL.falseCondition(), null);
    }

    /** The rows dated before {@code from}. */
    static Before date(String from) {
      return new Before(TXN.POSTED_ON.lt(from), from);
    }

    /** The rows up to and including the key's. */
    static Before upTo(Key key) {
      return new Before(
          DSL.row(TXN.POSTED_ON, TXN.ID).le(key.postedOn(), key.id()), key.postedOn());
    }

    /** The rows before the key's. */
    static Before row(Key key) {
      return new Before(
          DSL.row(TXN.POSTED_ON, TXN.ID).lt(key.postedOn(), key.id()), key.postedOn());
    }
  }

  /**
   * A page's rows before they are described.
   *
   * @param start the balance before the first
   * @param between what the rows left out between a row and the one before it add to the balance,
   *     by the row's id
   */
  private record Slice(
      List<? extends Record> txns,
      long start,
      Map<Long, Long> between,
      long firstIndex,
      long totalRows) {}

  /** Reads up to {@code limit} rows that meet a condition: the oldest first, or the newest. */
  interface RowReader {
    List<? extends Record> read(Condition condition, int limit, boolean newest);
  }

  /** The rows of a page, in register order, and those that come before it. */
  record PageRows(List<? extends Record> txns, Before before) {}

  /** The cursors of a page: null where there are no more rows that way. */
  record Cursors(String prev, String next) {}

  /**
   * What a row's splits say about it: how many, whether one is investment cash, of a single one
   * more, and of several the first transfer.
   */
  private record SplitInfo(
      int count,
      boolean investmentCash,
      String categoryUid,
      List<String> path,
      RegisterTransfer to,
      RegisterSplitTransfer firstTransfer) {

    /** This, of several splits, with the first that is a transfer. */
    SplitInfo with(String accountName, long amountCents) {
      return new SplitInfo(
          count,
          investmentCash,
          categoryUid,
          path,
          to,
          new RegisterSplitTransfer(accountName, amountCents));
    }
  }

  @OpenApi(
      path = PATH,
      methods = HttpMethod.GET,
      operationId = "getRegister",
      summary = "A page of an account's register with running balances",
      tags = {"Accounts"},
      pathParams = {@OpenApiParam(name = "uid", required = true)},
      queryParams = {
        @OpenApiParam(name = "from", description = "First date, YYYY-MM-DD, inclusive"),
        @OpenApiParam(name = "to", description = "Last date, YYYY-MM-DD, inclusive"),
        @OpenApiParam(
            name = "q",
            description =
                "Only the rows with this text, in any case, in their payee, memo, number, or the"
                    + " category names or transfer account of any split line"),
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
            content = {@OpenApiContent(from = RegisterPage.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "404",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void get(Context ctx) {
    String from = date(ctx, "from");
    String to = date(ctx, "to");
    Key cursor = decodeCursor(ctx.queryParam("cursor"));
    Direction direction = direction(ctx.queryParam("direction"));
    int limit = limit(ctx.queryParam("limit"));
    String uid = ctx.pathParam("uid");
    String q = Lists.query(ctx);

    // One read transaction: in WAL mode it reads one snapshot, so the start balance and the rows
    // agree even if another request commits in between. Each page still reads afresh.
    ctx.json(
        ServerApp.dsl(ctx)
            .transactionResult(tx -> read(tx.dsl(), uid, from, to, q, cursor, direction, limit)));
  }

  private static RegisterPage read(
      DSLContext dsl,
      String uid,
      String from,
      String to,
      String q,
      Key cursor,
      Direction direction,
      int limit) {
    Record account =
        dsl.select(ACCOUNT.ID, ACCOUNT.UID, ACCOUNT.KIND, ACCOUNT.CURRENCY_CODE)
            .from(ACCOUNT)
            .where(ACCOUNT.UID.eq(uid))
            .fetchOne();
    if (account == null) {
      throw new ApiException(404, ErrorCode.NOT_FOUND, Map.of());
    }
    long accountId = account.get(ACCOUNT.ID);

    Condition inRange = inRange(accountId, from, to);
    Slice page =
        q == null
            ? slice(dsl, accountId, inRange, from, to, cursor, direction, limit)
            : matchingSlice(dsl, accountId, inRange, from, q, cursor, direction, limit);

    List<? extends Record> txns = page.txns();
    boolean loan = LoanPayments.LOAN.equals(account.get(ACCOUNT.KIND));
    List<RegisterRow> rows = rowsOf(dsl, txns, loan, page.start(), page.between());
    Cursors cursors = cursors(txns, page.firstIndex(), page.totalRows());
    return new RegisterPage(
        account.get(ACCOUNT.UID),
        account.get(ACCOUNT.KIND),
        account.get(ACCOUNT.CURRENCY_CODE),
        page.start(),
        page.totalRows(),
        page.firstIndex(),
        rows,
        cursors.prev(),
        cursors.next());
  }

  /** The account's rows from one date to another, either of which may be null. */
  static Condition inRange(long accountId, String from, String to) {
    Condition inRange = TXN.ACCOUNT_ID.eq(accountId);
    if (from != null) {
      inRange = inRange.and(TXN.POSTED_ON.ge(from));
    }
    if (to != null) {
      inRange = inRange.and(TXN.POSTED_ON.le(to));
    }
    return inRange;
  }

  /**
   * The cursors of a page whose rows were counted in the same snapshot as they were read, so that
   * the two agree.
   */
  static Cursors cursors(List<? extends Record> txns, long firstIndex, long totalRows) {
    if (txns.isEmpty()) {
      return new Cursors(null, null);
    }
    return new Cursors(
        firstIndex > 0 ? encodeCursor(keyOf(txns.getFirst())) : null,
        firstIndex + txns.size() < totalRows ? encodeCursor(keyOf(txns.getLast())) : null);
  }

  /** A page of all the range's rows. */
  private static Slice slice(
      DSLContext dsl,
      long accountId,
      Condition inRange,
      String from,
      String to,
      Key cursor,
      Direction direction,
      int limit) {
    PageRows page =
        pageRows(
            inRange,
            from,
            cursor,
            direction,
            limit,
            (condition, n, newest) -> rows(dsl, condition, n, newest));
    var totals = totalsQuery(dsl, accountId, from, to, page.before()).fetchSingle();
    return new Slice(page.txns(), totals.value1(), Map.of(), totals.value2(), totals.value3());
  }

  /** Reads a page of the rows in {@code inRange}, which starts at {@code from} if that is given. */
  static PageRows pageRows(
      Condition inRange,
      String from,
      Key cursor,
      Direction direction,
      int limit,
      RowReader reader) {
    Condition inPage = inRange;
    if (direction == Direction.FORWARD) {
      if (startsAtCursor(cursor, from)) {
        inPage = inPage.and(DSL.row(TXN.POSTED_ON, TXN.ID).gt(cursor.postedOn(), cursor.id()));
      }
      return new PageRows(reader.read(inPage, limit, false), startOfPage(direction, cursor, from));
    }
    // The page ends just before the cursor's row or at `to`, whichever is earlier: a cursor dated
    // after `to` adds nothing. The rows are read newest first, then put in register order.
    if (cursor != null) {
      inPage = inPage.and(DSL.row(TXN.POSTED_ON, TXN.ID).lt(cursor.postedOn(), cursor.id()));
    }
    List<? extends Record> txns = reader.read(inPage, limit, true).reversed();
    return new PageRows(
        txns,
        txns.isEmpty() ? startOfPage(direction, cursor, from) : Before.row(keyOf(txns.getFirst())));
  }

  /**
   * A page of the range's rows that hold the text {@code q}. The keys of all of them are read, for
   * the counts, and then the page's rows and the sums of those between them.
   */
  private static Slice matchingSlice(
      DSLContext dsl,
      long accountId,
      Condition inRange,
      String from,
      String q,
      Key cursor,
      Direction direction,
      int limit) {
    List<Key> matches = RegisterSearch.matches(dsl, accountId, inRange, q);
    int first;
    int end;
    if (direction == Direction.FORWARD) {
      first = cursor == null ? 0 : countBefore(matches, cursor, true);
      end = Math.min(matches.size(), first + limit);
    } else {
      end = cursor == null ? matches.size() : countBefore(matches, cursor, false);
      first = Math.max(0, end - limit);
    }
    List<Long> ids = matches.subList(first, end).stream().map(Key::id).toList();
    Before before =
        ids.isEmpty() ? startOfPage(direction, cursor, from) : Before.row(matches.get(first));
    long start =
        before.latest() == null
            ? 0
            : totalsQuery(dsl, accountId, null, before.latest(), before).fetchSingle().value1();
    return new Slice(
        ids.isEmpty() ? List.of() : rows(dsl, TXN.ID.in(ids), limit, false),
        start,
        RegisterSearch.sumsBetween(dsl, accountId, ids),
        first,
        matches.size());
  }

  /** How many of the keys, in register order, come before the key, itself included or not. */
  private static int countBefore(List<Key> keys, Key key, boolean included) {
    int at = Collections.binarySearch(keys, key);
    if (at < 0) {
      return -at - 1;
    }
    return included ? at + 1 : at;
  }

  /**
   * Whether a forward page starts after the cursor's row, not at {@code from}: the later of the two
   * bounds it. A cursor dated before {@code from} adds nothing.
   */
  private static boolean startsAtCursor(Key cursor, String from) {
    return cursor != null && (from == null || cursor.postedOn().compareTo(from) >= 0);
  }

  /**
   * The rows before where a page starts reading: before all of its rows forward, and before an
   * empty page backward, which has no row that comes before the cursor.
   */
  private static Before startOfPage(Direction direction, Key cursor, String from) {
    if (direction == Direction.FORWARD && startsAtCursor(cursor, from)) {
      return Before.upTo(cursor);
    }
    return from == null ? Before.none() : Before.date(from);
  }

  /**
   * Rows read by {@link #rowsQuery} as the API gives them, each with the balance after it.
   *
   * @param txns at most {@link #MAX_LIMIT} rows of one account, in the order given
   * @param loan whether that is a loan account, whose rows have a payment
   * @param start the balance before the first
   */
  static List<RegisterRow> rowsOf(
      DSLContext dsl, List<? extends Record> txns, boolean loan, long start) {
    return rowsOf(dsl, txns, loan, start, Map.of());
  }

  /** As above, with what the rows left out before each row add to the balance, by its id. */
  private static List<RegisterRow> rowsOf(
      DSLContext dsl,
      List<? extends Record> txns,
      boolean loan,
      long start,
      Map<Long, Long> between) {
    List<Long> ids = txns.stream().map(r -> r.get(TXN.ID)).toList();
    Map<Long, SplitInfo> splits = splits(dsl, ids);
    Map<Long, RegisterTransfer> cashLegs =
        cashLegsOf(
            dsl,
            txns.stream()
                .filter(
                    r -> "investment".equals(r.get(TXN.KIND)) && !splits.containsKey(r.get(TXN.ID)))
                .map(r -> r.get(TXN.ID))
                .toList());
    Map<Long, Long> payments =
        loan
            ? LoanPayments.of(
                dsl,
                txns.stream()
                    .filter(r -> TxnStore.STANDARD.equals(r.get(TXN.KIND)))
                    .map(r -> r.get(TXN.ID))
                    .toList())
            : Map.of();

    List<RegisterRow> rows = new ArrayList<>(txns.size());
    long balance = start;
    for (Record r : txns) {
      long id = r.get(TXN.ID);
      long amount = r.get(TXN.AMOUNT_CENTS);
      boolean voided = r.get(TXN.IS_VOID) == 1;
      balance = Math.addExact(balance, between.getOrDefault(id, 0L));
      if (!voided) {
        balance = Math.addExact(balance, amount);
      }
      SplitInfo s =
          splits.getOrDefault(id, new SplitInfo(0, false, null, List.of(), cashLegs.get(id), null));
      rows.add(
          new RegisterRow(
              r.get(TXN.UID),
              r.get(TXN.POSTED_ON),
              r.get(TXN.KIND),
              r.get(TXN.NUMBER),
              r.get(PAYEE.UID),
              r.get(PAYEE.NAME),
              r.get(TXN.MEMO),
              amount,
              payments.get(id),
              r.get(TXN.CLEARED_STATE),
              voided,
              r.get(TXN.REVISION),
              balance,
              s.count(),
              s.categoryUid(),
              s.path(),
              s.to(),
              s.firstTransfer(),
              "investment".equals(r.get(TXN.KIND)) || s.investmentCash()));
    }
    return rows;
  }

  private static Key keyOf(Record r) {
    return new Key(r.get(TXN.POSTED_ON), r.get(TXN.ID));
  }

  /**
   * One query for a page's three totals: the opening balance (the account's non-void rows before
   * the page, those before {@code from} included), {@code firstIndex} (the range's rows before the
   * page, void rows included) and {@code totalRows} (the range's rows). It reads the account's
   * index entries from the start to the later of {@code to} and the page's start, each once. The
   * sum is of integer cents with no multiplication, so it cannot overflow to a float.
   */
  static Select<Record3<Long, Integer, Integer>> totalsQuery(
      DSLContext dsl, long accountId, String from, String to, Before before) {
    Condition inDates = DSL.noCondition();
    if (from != null) {
      inDates = inDates.and(TXN.POSTED_ON.ge(from));
    }
    Condition read = TXN.ACCOUNT_ID.eq(accountId);
    if (to != null) {
      inDates = inDates.and(TXN.POSTED_ON.le(to));
      // The page's start can lie after `to` (a cursor, or `from`), and its balance with it.
      String last =
          before.latest() != null && before.latest().compareTo(to) > 0 ? before.latest() : to;
      read = read.and(TXN.POSTED_ON.le(last));
    }
    return dsl.select(
            DSL.coalesce(
                DSL.sum(TXN.AMOUNT_CENTS)
                    .filterWhere(TXN.IS_VOID.eq(0L).and(before.rows()))
                    .coerce(Long.class),
                0L),
            DSL.count().filterWhere(before.rows().and(inDates)),
            DSL.count().filterWhere(inDates))
        .from(TXN)
        .where(read);
  }

  /** {@link #rowsQuery}, run. */
  private static List<? extends Record> rows(
      DSLContext dsl, Condition condition, int limit, boolean newest) {
    return rowsQuery(dsl, condition, limit, newest).fetch();
  }

  /**
   * Up to {@code limit} rows that meet the condition: the oldest in register order, or with {@code
   * newest} the newest in reverse register order.
   */
  static Select<? extends Record> rowsQuery(
      DSLContext dsl, Condition condition, int limit, boolean newest) {
    List<SortField<?>> order =
        newest
            ? List.of(TXN.POSTED_ON.desc(), TXN.ID.desc())
            : List.of(TXN.POSTED_ON.asc(), TXN.ID.asc());
    return dsl.select(
            TXN.ID,
            TXN.UID,
            TXN.POSTED_ON,
            TXN.KIND,
            TXN.NUMBER,
            PAYEE.UID,
            PAYEE.NAME,
            TXN.MEMO,
            TXN.AMOUNT_CENTS,
            TXN.CLEARED_STATE,
            TXN.IS_VOID,
            TXN.REVISION)
        .from(TXN)
        .leftJoin(PAYEE)
        .on(PAYEE.ID.eq(TXN.PAYEE_ID))
        .where(condition)
        .orderBy(order)
        .limit(limit);
  }

  /**
   * The splits of the given transactions, summarised: the count, and for a single split its
   * category and path, or the transaction and account on the other side of a transfer or cash leg.
   * Counts come from SQL, so a transaction with many splits costs one row; of those, only the lines
   * that are transfers are read, for the first.
   */
  private static Map<Long, SplitInfo> splits(DSLContext dsl, List<Long> txnIds) {
    Map<Long, SplitInfo> out = new HashMap<>();
    if (txnIds.isEmpty()) {
      return out;
    }
    List<Long> singles = new ArrayList<>();
    dsl.select(TXN_SPLIT.TXN_ID, DSL.count(), DSL.count(TXN_SPLIT.INVESTMENT_TXN_ID))
        .from(TXN_SPLIT)
        .where(TXN_SPLIT.TXN_ID.in(txnIds))
        .groupBy(TXN_SPLIT.TXN_ID)
        .fetch()
        .forEach(
            r -> {
              if (r.value2() == 1) {
                singles.add(r.value1());
              } else {
                out.put(
                    r.value1(),
                    new SplitInfo(r.value2(), r.value3() > 0, null, List.of(), null, null));
              }
            });
    TxnSplit s = TXN_SPLIT.as("s");
    Category c0 = CATEGORY.as("c0");
    Category c1 = CATEGORY.as("c1");
    Category c2 = CATEGORY.as("c2");
    TxnSplit other = TXN_SPLIT.as("other");
    Txn otherTxn = TXN.as("other_txn");
    Account otherAccount = ACCOUNT.as("other_account");
    Txn invTxn = TXN.as("inv_txn");
    Account invAccount = ACCOUNT.as("inv_account");
    dsl.select(
            s.TXN_ID,
            s.AMOUNT_CENTS,
            s.INVESTMENT_TXN_ID,
            c0.UID,
            c0.NAME,
            c1.NAME,
            c2.NAME,
            otherTxn.UID,
            otherAccount.UID,
            otherAccount.NAME,
            invTxn.UID,
            invAccount.UID,
            invAccount.NAME)
        .from(s)
        .leftJoin(c0)
        .on(c0.ID.eq(s.CATEGORY_ID))
        .leftJoin(c1)
        .on(c1.ID.eq(c0.PARENT_ID))
        .leftJoin(c2)
        .on(c2.ID.eq(c1.PARENT_ID))
        .leftJoin(other)
        .on(other.ID.eq(s.TRANSFER_SPLIT_ID))
        .leftJoin(otherTxn)
        .on(otherTxn.ID.eq(other.TXN_ID))
        .leftJoin(otherAccount)
        .on(otherAccount.ID.eq(otherTxn.ACCOUNT_ID))
        .leftJoin(invTxn)
        .on(invTxn.ID.eq(s.INVESTMENT_TXN_ID))
        .leftJoin(invAccount)
        .on(invAccount.ID.eq(invTxn.ACCOUNT_ID))
        .where(s.TXN_ID.in(txnIds))
        .and(
            s.TXN_ID
                .in(singles)
                .or(s.TRANSFER_SPLIT_ID.isNotNull())
                .or(s.INVESTMENT_TXN_ID.isNotNull()))
        .orderBy(s.TXN_ID, s.LINE_NO)
        .fetch()
        .forEach(
            r -> {
              Long txnId = r.get(s.TXN_ID);
              String categoryUid = r.get(c0.UID);
              List<String> path =
                  categoryUid == null
                      ? List.of()
                      : Stream.of(r.get(c2.NAME), r.get(c1.NAME), r.get(c0.NAME))
                          .filter(Objects::nonNull)
                          .toList();
              RegisterTransfer to = null;
              if (r.get(otherTxn.UID) != null) {
                to =
                    new RegisterTransfer(
                        r.get(otherAccount.UID), r.get(otherAccount.NAME), r.get(otherTxn.UID));
              } else if (r.get(invTxn.UID) != null && !txnId.equals(r.get(s.INVESTMENT_TXN_ID))) {
                // A cash leg in the investment account's own row is not another side.
                to =
                    new RegisterTransfer(
                        r.get(invAccount.UID), r.get(invAccount.NAME), r.get(invTxn.UID));
              }
              SplitInfo several = out.get(txnId);
              if (several == null) {
                boolean cash = r.get(s.INVESTMENT_TXN_ID) != null;
                out.put(txnId, new SplitInfo(1, cash, categoryUid, path, to, null));
              } else if (several.firstTransfer() == null && to != null) {
                out.put(txnId, several.with(to.accountName(), r.get(s.AMOUNT_CENTS)));
              }
            });
    return out;
  }

  /** For investment rows: the row, usually in another account, whose split is their cash. */
  static Map<Long, RegisterTransfer> cashLegsOf(DSLContext dsl, List<Long> investmentIds) {
    Map<Long, RegisterTransfer> out = new HashMap<>();
    if (investmentIds.isEmpty()) {
      return out;
    }
    dsl.select(TXN_SPLIT.INVESTMENT_TXN_ID, TXN.UID, ACCOUNT.UID, ACCOUNT.NAME)
        .from(TXN_SPLIT)
        .join(TXN)
        .on(TXN.ID.eq(TXN_SPLIT.TXN_ID))
        .join(ACCOUNT)
        .on(ACCOUNT.ID.eq(TXN.ACCOUNT_ID))
        .where(TXN_SPLIT.INVESTMENT_TXN_ID.in(investmentIds))
        .fetch()
        .forEach(
            r ->
                out.put(
                    r.get(TXN_SPLIT.INVESTMENT_TXN_ID),
                    new RegisterTransfer(r.get(ACCOUNT.UID), r.get(ACCOUNT.NAME), r.get(TXN.UID))));
    return out;
  }

  private static ApiException badRequest(String field) {
    return new ApiException(400, ErrorCode.BAD_REQUEST, Map.of("field", field));
  }

  /** A {@code YYYY-MM-DD} query parameter, or null when absent. */
  static String date(Context ctx, String name) {
    String v = ctx.queryParam(name);
    if (v == null) {
      return null;
    }
    if (!isDate(v)) {
      throw badRequest(name);
    }
    return v;
  }

  /** Whether the text is a real date in the form the database holds, {@code YYYY-MM-DD}. */
  static boolean isDate(String v) {
    // The shape refuses forms the database never holds, such as a signed or 5-digit year.
    if (!DATE_SHAPE.matcher(v).matches()) {
      return false;
    }
    try {
      // The round trip refuses impossible dates, such as 2024-02-30.
      return LocalDate.parse(v).toString().equals(v);
    } catch (DateTimeParseException e) {
      return false;
    }
  }

  static Direction direction(String v) {
    if (v == null || v.equals("forward")) {
      return Direction.FORWARD;
    }
    if (v.equals("backward")) {
      return Direction.BACKWARD;
    }
    throw badRequest("direction");
  }

  static int limit(String v) {
    if (v == null) {
      return DEFAULT_LIMIT;
    }
    int n;
    try {
      n = Integer.parseInt(v);
    } catch (NumberFormatException e) {
      throw badRequest("limit");
    }
    if (n < 1 || n > MAX_LIMIT) {
      throw badRequest("limit");
    }
    return n;
  }

  /** The cursor is the row's date and id, base64url-encoded so clients treat it as opaque. */
  private static String encodeCursor(Key key) {
    return Base64.getUrlEncoder()
        .withoutPadding()
        .encodeToString((key.postedOn() + "." + key.id()).getBytes(StandardCharsets.UTF_8));
  }

  static Key decodeCursor(String v) {
    if (v == null) {
      return null;
    }
    try {
      String s = new String(Base64.getUrlDecoder().decode(v), StandardCharsets.UTF_8);
      int dot = s.indexOf('.');
      if (dot < 0) {
        throw badRequest("cursor");
      }
      String postedOn = s.substring(0, dot);
      String id = s.substring(dot + 1);
      if (!isDate(postedOn) || id.isEmpty() || !id.chars().allMatch(Character::isDigit)) {
        throw badRequest("cursor");
      }
      return new Key(postedOn, Long.parseLong(id));
    } catch (IllegalArgumentException e) {
      // Not base64, or an id beyond a long (NumberFormatException is an IllegalArgumentException).
      throw badRequest("cursor");
    }
  }
}
