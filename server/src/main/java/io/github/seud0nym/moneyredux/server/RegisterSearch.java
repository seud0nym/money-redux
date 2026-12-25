package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT;
import static io.github.seud0nym.moneyredux.server.db.Tables.CATEGORY;
import static io.github.seud0nym.moneyredux.server.db.Tables.PAYEE;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN_SPLIT;

import io.github.seud0nym.moneyredux.server.RegisterHandler.Key;
import io.github.seud0nym.moneyredux.server.db.tables.Txn;
import io.github.seud0nym.moneyredux.server.db.tables.TxnSplit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.Record;
import org.jooq.Record2;
import org.jooq.impl.DSL;

/**
 * The text filter of an account's register: which rows match, and what the rows between them add to
 * the balance.
 *
 * <p>Java decides every match, because SQLite folds the case of ASCII letters only (decision D12).
 * Payees, categories and accounts are few, so their names are matched first and the transactions
 * found by id. Numbers and memos are one to a transaction, and reading them all into Java costs
 * several times what the search does, so SQL leaves out those that cannot match.
 */
final class RegisterSearch {

  private RegisterSearch() {}

  /**
   * The rows that hold {@code q}, in register order: in the payee, number or memo, in a category
   * name on the path of any line, or in the name of the account on the other side of any line.
   *
   * @param inRange the account's rows to look in
   */
  static List<Key> matches(DSLContext dsl, long accountId, Condition inRange, String q) {
    String needle = fold(q);
    Set<Long> payees = payees(dsl, needle);
    TreeSet<Key> found = new TreeSet<>();
    dsl.select(TXN.ID, TXN.POSTED_ON, TXN.PAYEE_ID, TXN.NUMBER, TXN.MEMO)
        .from(TXN)
        .where(inRange)
        .and(TXN.PAYEE_ID.in(payees).or(mayHold(TXN.NUMBER, needle)).or(mayHold(TXN.MEMO, needle)))
        .forEach(
            r -> {
              if (payees.contains(r.value3())
                  || holds(r.value4(), needle)
                  || holds(r.value5(), needle)) {
                found.add(new Key(r.value2(), r.value1()));
              }
            });

    Set<Long> categories = categories(dsl, needle);
    Set<Long> accounts = accounts(dsl, accountId, needle);
    if (!categories.isEmpty() || !accounts.isEmpty()) {
      addByLine(dsl, inRange, categories, accounts, found);
    }
    if (!accounts.isEmpty()) {
      addByCashLeg(dsl, inRange, accounts, found);
    }
    return new ArrayList<>(found);
  }

  /**
   * Adds the rows with a line in one of the categories, or whose other side (a transfer's, or the
   * investment a cash leg belongs to) is in one of the accounts. The cross join fixes SQLite's join
   * order, from the account's rows to their lines: started from the categories, a search for a
   * common one reads the lines of the whole book.
   */
  private static void addByLine(
      DSLContext dsl, Condition inRange, Set<Long> categories, Set<Long> accounts, Set<Key> found) {
    TxnSplit line = TXN_SPLIT.as("line");
    TxnSplit other = TXN_SPLIT.as("other");
    Txn otherTxn = TXN.as("other_txn");
    Txn invTxn = TXN.as("inv_txn");
    dsl.select(TXN.ID, TXN.POSTED_ON)
        .from(TXN)
        .crossJoin(line)
        .leftJoin(other)
        .on(other.ID.eq(line.TRANSFER_SPLIT_ID))
        .leftJoin(otherTxn)
        .on(otherTxn.ID.eq(other.TXN_ID))
        .leftJoin(invTxn)
        .on(invTxn.ID.eq(line.INVESTMENT_TXN_ID))
        .where(inRange)
        .and(line.TXN_ID.eq(TXN.ID))
        .and(
            line.CATEGORY_ID
                .in(categories)
                .or(otherTxn.ACCOUNT_ID.in(accounts))
                .or(invTxn.ACCOUNT_ID.in(accounts)))
        .forEach(r -> found.add(new Key(r.value2(), r.value1())));
  }

  /** Adds the investment rows whose cash leg is a line of a row in one of the accounts. */
  private static void addByCashLeg(
      DSLContext dsl, Condition inRange, Set<Long> accounts, Set<Key> found) {
    TxnSplit leg = TXN_SPLIT.as("leg");
    Txn legTxn = TXN.as("leg_txn");
    dsl.select(TXN.ID, TXN.POSTED_ON)
        .from(TXN)
        .crossJoin(leg)
        .crossJoin(legTxn)
        .where(inRange)
        .and(leg.INVESTMENT_TXN_ID.eq(TXN.ID))
        .and(legTxn.ID.eq(leg.TXN_ID))
        .and(legTxn.ACCOUNT_ID.in(accounts))
        .forEach(r -> found.add(new Key(r.value2(), r.value1())));
  }

  /**
   * For each of the given rows but the first, by id: the sum of the account's non-void rows between
   * the one before it and itself, neither included. One query, which reads each row between the
   * first and the last once, from the covering index {@code txn_register}. The sums are of integer
   * cents with no multiplication, so they cannot overflow to a float.
   *
   * @param ids the rows of a page, at most {@link RegisterHandler#MAX_LIMIT}
   */
  static Map<Long, Long> sumsBetween(DSLContext dsl, long accountId, List<Long> ids) {
    if (ids.size() < 2) {
      return Map.of();
    }
    Txn row = TXN.as("page_row");
    var page =
        dsl.select(
                row.ID,
                row.POSTED_ON,
                DSL.lag(row.POSTED_ON).over().orderBy(row.POSTED_ON, row.ID).as("prev_on"),
                DSL.lag(row.ID).over().orderBy(row.POSTED_ON, row.ID).as("prev_id"))
            .from(row)
            .where(row.ID.in(ids))
            .asTable("page");
    Field<Long> id = page.field(row.ID);
    Field<String> on = page.field(row.POSTED_ON);
    Field<String> prevOn = page.field("prev_on", String.class);
    Field<Long> prevId = page.field("prev_id", Long.class);
    Field<Long> sum =
        DSL.field(
            DSL.select(DSL.coalesce(DSL.sum(TXN.AMOUNT_CENTS).coerce(Long.class), 0L))
                .from(TXN)
                .where(TXN.ACCOUNT_ID.eq(accountId))
                .and(TXN.IS_VOID.eq(0L))
                .and(DSL.row(TXN.POSTED_ON, TXN.ID).gt(prevOn, prevId))
                .and(DSL.row(TXN.POSTED_ON, TXN.ID).lt(on, id)));
    return dsl.select(id, sum)
        .from(page)
        .where(prevId.isNotNull())
        .fetchMap(Record2::value1, Record2::value2);
  }

  private static Set<Long> payees(DSLContext dsl, String needle) {
    Set<Long> out = new HashSet<>();
    dsl.select(PAYEE.ID, PAYEE.NAME)
        .from(PAYEE)
        .forEach(
            r -> {
              if (holds(r.value2(), needle)) {
                out.add(r.value1());
              }
            });
    return out;
  }

  /** The categories with the text in their own name or an ancestor's. */
  private static Set<Long> categories(DSLContext dsl, String needle) {
    Map<Long, Record> byId = new HashMap<>();
    dsl.select(CATEGORY.ID, CATEGORY.PARENT_ID, CATEGORY.NAME)
        .from(CATEGORY)
        .forEach(r -> byId.put(r.value1(), r));
    Set<Long> out = new HashSet<>();
    for (Long id : byId.keySet()) {
      for (Record c = byId.get(id); c != null; c = byId.get(c.get(CATEGORY.PARENT_ID))) {
        if (holds(c.get(CATEGORY.NAME), needle)) {
          out.add(id);
          break;
        }
      }
    }
    return out;
  }

  /** The other accounts with the text in their name: an account's own rows never show its name. */
  private static Set<Long> accounts(DSLContext dsl, long accountId, String needle) {
    Set<Long> out = new HashSet<>();
    dsl.select(ACCOUNT.ID, ACCOUNT.NAME)
        .from(ACCOUNT)
        .where(ACCOUNT.ID.ne(accountId))
        .forEach(
            r -> {
              if (holds(r.value2(), needle)) {
                out.add(r.value1());
              }
            });
    return out;
  }

  private static String fold(String text) {
    return text.toLowerCase(Locale.ROOT);
  }

  private static boolean holds(String text, String needle) {
    return text != null && fold(text).contains(needle);
  }

  /**
   * Meets every text that {@link #holds} the needle: exact for ASCII text, and any other text (more
   * bytes than characters) is left for Java to decide. Written out because jOOQ gives SQLite the
   * length in characters for {@code octetLength} too.
   */
  private static Condition mayHold(Field<String> text, String needle) {
    return text.containsIgnoreCase(needle)
        .or(DSL.condition("length(cast({0} as blob)) > length({0})", text));
  }
}
