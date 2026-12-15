package io.github.seud0nym.moneyredux.server;

/**
 * Body of {@code GET /api/book/state} and of the requests that change it: what the web needs to
 * choose its screen, and no more than that screen shows (docs/schema-design.md D18.8).
 *
 * @param encrypted whether the book file is encrypted; false while there is no book
 */
public record BookStatus(BookState state, boolean encrypted) {}
