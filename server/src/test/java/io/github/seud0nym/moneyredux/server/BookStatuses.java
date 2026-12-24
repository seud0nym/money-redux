package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Compares a {@link BookStatus} without its state number, which starts at the time, or whether it
 * is new.
 */
final class BookStatuses {

  private BookStatuses() {}

  /**
   * The state given, with no recovery key to confirm and no plain copy left, of a book no restore
   * has replaced.
   */
  static void assertStatus(BookState state, boolean encrypted, BookStatus actual) {
    assertEquals(
        new BookStatus(
            state, encrypted, false, 0, actual.stateNumber(), 0, actual.newBook(), false),
        actual);
  }
}
