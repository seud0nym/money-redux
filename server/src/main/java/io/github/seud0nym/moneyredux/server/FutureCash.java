package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN;

import java.time.LocalDate;
import java.util.Map;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Record2;
import org.jooq.Select;
import org.jooq.impl.DSL;

/**
 * The non-void transactions dated after today: what an account's available balance (every recorded
 * transaction) holds that its balance as at today does not. Few rows, so it costs little to take
 * them from the whole-book sum.
 */
final class FutureCash {

  private FutureCash() {}

  /** The sum for each account that has any, by account id. */
  static Map<Long, Long> sums(DSLContext dsl, LocalDate today) {
    return query(dsl, today, DSL.noCondition()).fetchMap(r -> r.value1(), r -> r.value2());
  }

  /** As {@link #sums}, for one account. */
  static Map<Long, Long> sum(DSLContext dsl, LocalDate today, long accountId) {
    return query(dsl, today, ACCOUNT.ID.eq(accountId)).fetchMap(r -> r.value1(), r -> r.value2());
  }

  /** The balance as at today, from the sum of every transaction. */
  static long asAtToday(long all, Map<Long, Long> future, long accountId) {
    return Math.subtractExact(all, future.getOrDefault(accountId, 0L));
  }

  /**
   * The cross join takes each account in turn to the end of its own range of the covering index
   * {@code txn_register}, so the past is not read.
   */
  static Select<Record2<Long, Long>> query(DSLContext dsl, LocalDate today, Condition accounts) {
    return dsl.select(ACCOUNT.ID, DSL.sum(TXN.AMOUNT_CENTS).coerce(Long.class))
        .from(ACCOUNT)
        .crossJoin(TXN)
        .where(TXN.ACCOUNT_ID.eq(ACCOUNT.ID))
        .and(TXN.POSTED_ON.gt(today.toString()))
        .and(TXN.IS_VOID.eq(0L))
        .and(accounts)
        .groupBy(ACCOUNT.ID);
  }
}
