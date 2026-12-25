package io.github.seud0nym.moneyredux.server;

import java.util.List;

/** Body of {@code GET /api/books}. */
public record ListedBooks(List<ListedBook> books) {}
