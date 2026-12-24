package io.github.seud0nym.moneyredux.server;

/**
 * Body of {@code GET /api/book/state} and of the requests that change it: what the web needs to
 * choose its screen, and no more than that screen shows (docs/schema-design.md D18.8).
 *
 * @param encrypted whether the book file is encrypted; false while there is no book
 * @param recoveryKeyPending an open book that an import made, whose recovery key the user has not
 *     yet confirmed they saved (D18.10); false in every other state
 * @param replacements how many times a restore has replaced the open book with another since the
 *     server started: a window that sees it change drops what it shows of the book before, even if
 *     it missed every state in between (D13)
 * @param stateNumber increased by one on every change of {@code state}, and greater after a restart
 *     than before it: a window that sees an open book under another number than the one it knew
 *     missed the book closing, and drops what it holds of it (D18.4)
 * @param passwordChanges how many times the book password has been changed since the server
 *     started: a window that noted the old password was kept drops its notice when this moves
 * @param newBook an open book with no {@code book} row yet, so no name, base currency or starter
 *     data: setup made it, and it has been neither named ({@link NewBookHandler}) nor filled by an
 *     import; false in every other state
 * @param plainCopyLeft an encrypted book with an unencrypted copy still beside it, which a failed
 *     change of its encryption left and which could not be deleted (D18.6)
 */
public record BookStatus(
    BookState state,
    boolean encrypted,
    boolean recoveryKeyPending,
    int replacements,
    long stateNumber,
    int passwordChanges,
    boolean newBook,
    boolean plainCopyLeft) {

  /** The same state of a book that has its {@code book} row now. */
  BookStatus named() {
    return new BookStatus(
        state,
        encrypted,
        recoveryKeyPending,
        replacements,
        stateNumber,
        passwordChanges,
        false,
        plainCopyLeft);
  }
}
