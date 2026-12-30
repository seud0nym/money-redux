package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT;
import static io.github.seud0nym.moneyredux.server.db.Tables.LOAN;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.github.seud0nym.moneyredux.server.book.Book;
import java.nio.file.Path;
import java.util.List;
import org.jooq.Record;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The loans of the committed synthetic sample beside what Money's own loan page shows. */
class SampleLoansTest {

  /** Money's page for the Car Loan (2026-12-26): Payment, Principal and what is still owed. */
  private static final List<List<Long>> CAR_LOAN =
      List.of(
          List.of(22_452L, 14_077L, 1_485_923L),
          List.of(22_452L, 14_156L, 1_471_767L),
          List.of(22_452L, 14_235L, 1_457_532L),
          List.of(22_452L, 14_314L, 1_443_218L),
          List.of(22_452L, 14_394L, 1_428_824L),
          List.of(22_452L, 14_474L, 1_414_350L),
          List.of(22_452L, 14_555L, 1_399_795L),
          List.of(22_452L, 14_636L, 1_385_159L),
          List.of(22_452L, 14_718L, 1_370_441L),
          List.of(22_452L, 14_800L, 1_355_641L),
          List.of(22_452L, 14_883L, 1_340_758L),
          List.of(22_452L, 14_966L, 1_325_792L));

  @TempDir static Path tmp;

  private static Book book;

  @BeforeAll
  static void importTheSample() throws Exception {
    book = SampleBook.create(tmp);
  }

  @AfterAll
  static void close() {
    if (book != null) {
      book.close();
    }
  }

  private static List<RegisterRow> register(long accountId) {
    List<? extends Record> txns =
        RegisterHandler.rowsQuery(
                book.dsl(), TXN.ACCOUNT_ID.eq(accountId), RegisterHandler.MAX_LIMIT, false)
            .fetch();
    return RegisterHandler.rowsOf(book.dsl(), txns, true, 0);
  }

  @Test
  void theCarLoanHasThePaymentsOfMoneysPage() {
    long id =
        book.dsl()
            .select(ACCOUNT.ID)
            .from(ACCOUNT)
            .where(ACCOUNT.NAME.eq("Car Loan"))
            .fetchSingle()
            .value1();

    List<RegisterRow> rows = register(id);

    assertEquals("opening", rows.getFirst().kind());
    assertNull(rows.getFirst().paymentCents());
    assertEquals(
        CAR_LOAN,
        rows.stream()
            .skip(1)
            .map(r -> List.of(r.paymentCents(), r.amountCents(), -r.runningBalanceCents()))
            .toList());
  }

  @Test
  void everyPaymentOfEveryLoanIsItsRegularOne() {
    int payments = 0;
    for (var loan : book.dsl().select(LOAN.ACCOUNT_ID, LOAN.PAYMENT_CENTS).from(LOAN).fetch()) {
      for (RegisterRow r : register(loan.value1())) {
        if (!"opening".equals(r.kind())) {
          assertEquals(loan.value2(), r.paymentCents());
          payments++;
        }
      }
    }
    assertEquals(53, payments);
  }
}
