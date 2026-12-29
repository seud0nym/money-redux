package io.github.seud0nym.moneyredux.server.book;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/** Flyway V15: {@code book.keep_full_account_numbers}, off until the user turns it on (D11). */
class SchemaV15Test extends SchemaV1Support {

  @Test
  void wholeAccountNumbersAreNotKeptUnlessChosen() throws Exception {
    currency("XTE");
    exec("delete from book");
    exec(
        "insert into book(id, uid, name, base_currency_code) values (1, ?, 'CANARY_BOOK', 'XTE')",
        uid());
    assertEquals(0, scalarLong("select keep_full_account_numbers from book"));

    exec("update book set keep_full_account_numbers = 1");
    assertEquals(1, scalarLong("select keep_full_account_numbers from book"));
    assertRejected("update book set keep_full_account_numbers = 2");
    assertRejected("update book set keep_full_account_numbers = null");
  }
}
