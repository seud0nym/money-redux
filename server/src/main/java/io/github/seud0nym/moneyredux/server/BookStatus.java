package io.github.seud0nym.moneyredux.server;

/**
 * Body of {@code GET /api/book/state} and of the requests that change it: what the web needs to
 * choose its screen, and no more than that screen shows (docs/schema-design.md D18.8).
 *
 * @param encrypted whether the book file is encrypted; false while there is no book
 * @param recoveryKeyPending an open book that an import made, whose recovery key the user has not
 *     yet confirmed they saved (D18.10); false in every other state
 */
public record BookStatus(BookState state, boolean encrypted, boolean recoveryKeyPending) {

  /** A status with no recovery key to confirm. */
  public BookStatus(BookState state, boolean encrypted) {
    this(state, encrypted, false);
  }
}
