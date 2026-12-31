package io.github.seud0nym.moneyredux.server;

import io.javalin.openapi.OpenApiNullable;

/**
 * A book in the list of books.
 *
 * @param id the app's own random id for it
 * @param name null until it is known: an encrypted book's is read when it is first opened
 * @param folder standalone: the folder of its file if that is outside the app's data folder, to
 *     show it to the user; else null
 */
public record ListedBook(
    String id,
    @OpenApiNullable String name,
    ListedBookState state,
    @OpenApiNullable String folder) {

  @Override
  public String toString() {
    // The name and the folder are the user's: never in a log or an error, even by accident.
    return "ListedBook[]";
  }
}
