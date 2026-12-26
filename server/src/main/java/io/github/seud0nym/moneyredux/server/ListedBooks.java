package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;
import java.util.List;

/**
 * Body of {@code GET /api/books}.
 *
 * @param current the id of the book a new window shows: in standalone the open one, on a server the
 *     one this person used last. Null if there is none: the window shows the list
 * @param oneAtATime standalone: only one book is open at a time, and is opened and closed by
 *     request. A server has every book it can open open
 */
public record ListedBooks(
    List<ListedBook> books, @OpenApiNullable String current, boolean oneAtATime) {}
