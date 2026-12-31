package io.github.seud0nym.moneyredux.server.standalone;

/**
 * The body of {@code POST /api/book-check}: whether a window opened now would show a book other
 * than the one the launch named.
 */
public record BookCheck(boolean otherBook) {}
