package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.log.Code;
import io.github.seud0nym.moneyredux.server.log.Field;
import java.time.LocalDate;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;

/**
 * Loads the code behind the first screen as the server starts (docs/schema-design.md D18.11, issue
 * #283). In a fresh JVM the first jOOQ query loads jOOQ's query classes and every generated table,
 * about 300 ms: several times what the sidebar's own query takes on a large book, and paid by
 * whoever opened the app. Here the sidebar's and the register's queries are built and rendered to
 * SQL once, on a thread of their own, while the server starts and the window loads.
 *
 * <p>Nothing is run: it has no book and no connection, so it works the same while the book is
 * locked or missing, and reads no data. A request that arrives before it is done waits only for the
 * classes it needs, which it would otherwise have loaded itself.
 */
final class WarmUp {

  static final String THREAD_NAME = "warm-up";

  private WarmUp() {}

  /** Starts the warm-up and returns at once. The thread never keeps the JVM alive. */
  static void start(Log log) {
    Thread.ofPlatform().name(THREAD_NAME).daemon().start(() -> run(log, WarmUp::renderQueries));
  }

  /**
   * A failure is logged, and the server carries on: the first request then loads the same classes
   * and reports its own error.
   */
  static void run(Log log, Runnable work) {
    try {
      work.run();
    } catch (Error | RuntimeException e) {
      log.event(Code.SERVER_WARM_UP_FAILED).with(Field.EXCEPTION, e).emit();
    }
  }

  private static void renderQueries() {
    DSLContext dsl = DSL.using(SQLDialect.SQLITE);
    AccountsHandler.groupsQuery(dsl).getSQL();
    AccountsHandler.accountsQuery(dsl).getSQL();
    FutureCash.query(dsl, LocalDate.EPOCH, DSL.noCondition()).getSQL();
    InvestmentValues.activitiesQuery(dsl, "").getSQL();
    InvestmentValues.securitiesQuery(dsl).getSQL();
    InvestmentValues.latestPricesQuery(dsl, "").getSQL();
    InvestmentValues.splitsQuery(dsl, "").getSQL();
    RegisterHandler.rowsQuery(dsl, DSL.noCondition(), 1, true).getSQL();
    RegisterHandler.totalsQuery(dsl, 0, null, null, RegisterHandler.Before.none()).getSQL();
  }
}
