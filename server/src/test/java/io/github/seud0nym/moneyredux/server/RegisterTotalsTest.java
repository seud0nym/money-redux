package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.RegisterHandler.Before;
import io.github.seud0nym.moneyredux.server.RegisterHandler.Key;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.BookSetup;
import io.github.seud0nym.moneyredux.server.book.Uid;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import org.jooq.conf.ParamType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The one query behind a register page's opening balance and counts (issue #285): its values, and
 * that it reads {@code txn_register} alone. Synthetic data only.
 */
class RegisterTotalsTest {

  private static final long ACCOUNT = 1;

  @TempDir Path tmp;

  private Book book;

  @BeforeEach
  void openBook() throws Exception {
    Log log =
        Log.consoleOnly(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
    book = Book.create(tmp.resolve("x.db"), log);
    BookSetup.create(book.dsl(), "CANARY_TOTALS_BOOK", "AUD", "en-AU");
    book.dsl()
        .execute(
            "insert into account(id, uid, name, kind, currency_code, opened_on, is_value_only,"
                + " is_favourite, include_in_forecast, sort_order)"
                + " values (1, ?, 'CANARY_TOTALS', 'bank', 'AUD', '2020-01-01', 0, 0, 1, 0)",
            Uid.next());
    txn(1, "2020-01-01", 100, 0);
    txn(2, "2020-02-01", 20, 0);
    txn(3, "2020-02-01", 7, 1);
    txn(4, "2020-03-01", 3, 0);
    txn(5, "2020-04-01", 1_000, 0);
  }

  @AfterEach
  void closeBook() {
    book.close();
  }

  private void txn(long id, String postedOn, long cents, int voided) {
    book.dsl()
        .execute(
            "insert into txn(id, uid, account_id, posted_on, kind, amount_cents, cleared_state,"
                + " is_void) values (?, ?, 1, ?, 'standard', ?, 'cleared', ?)",
            id,
            Uid.next(),
            postedOn,
            cents,
            voided);
  }

  private List<Long> totals(String from, String to, Before before) {
    var r = RegisterHandler.totalsQuery(book.dsl(), ACCOUNT, from, to, before).fetchSingle();
    return List.of(r.value1(), (long) r.value2(), (long) r.value3());
  }

  @Test
  void givesTheOpeningBalanceFirstIndexAndTotalRows() {
    // {opening balance, firstIndex, totalRows}
    assertEquals(List.of(0L, 0L, 5L), totals(null, null, Before.none()));
    assertEquals(
        List.of(100L, 0L, 3L), totals("2020-02-01", "2020-03-01", Before.date("2020-02-01")));
    assertEquals(
        List.of(120L, 2L, 3L),
        totals("2020-02-01", "2020-03-01", Before.upTo(new Key("2020-02-01", 3))));
    assertEquals(
        List.of(120L, 1L, 3L),
        totals("2020-02-01", "2020-03-01", Before.row(new Key("2020-02-01", 3))));
  }

  @Test
  void countsRowsBeforeThePageThatLieAfterTheRange() {
    // A cursor dated after `to`: the opening balance takes every row up to it, the counts do not.
    assertEquals(
        List.of(1_123L, 3L, 3L),
        totals("2020-02-01", "2020-03-01", Before.upTo(new Key("2020-04-01", 5))));
    // A range that ends before it starts is empty, but still has the balance before `from`.
    assertEquals(
        List.of(123L, 0L, 0L), totals("2020-04-01", "2020-01-01", Before.date("2020-04-01")));
  }

  @Test
  void readsTheCoveringIndexAlone() {
    Key key = new Key("2020-02-01", 3);
    for (Before before :
        List.of(Before.none(), Before.date("2020-02-01"), Before.upTo(key), Before.row(key))) {
      for (String to : new String[] {null, "2020-03-01"}) {
        String sql =
            RegisterHandler.totalsQuery(book.dsl(), ACCOUNT, "2020-02-01", to, before)
                .getSQL(ParamType.INLINED);
        List<String> plan =
            book.dsl().fetch("explain query plan " + sql).map(r -> r.get("detail", String.class));
        assertEquals(1, plan.size(), plan.toString());
        assertTrue(
            plan.get(0).startsWith("SEARCH txn USING COVERING INDEX txn_register (account_id=?"),
            plan.toString());
      }
    }
  }
}
