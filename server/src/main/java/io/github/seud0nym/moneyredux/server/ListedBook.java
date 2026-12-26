package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;

/**
 * A book in the list of books.
 *
 * @param id the app's own random id for it
 * @param name null until it is known: an encrypted book's is read when it is first opened
 */
public record ListedBook(String id, @OpenApiNullable String name, ListedBookState state) {}
