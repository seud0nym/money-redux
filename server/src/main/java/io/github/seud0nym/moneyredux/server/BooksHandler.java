package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.BookException;
import io.javalin.http.Context;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiContent;
import io.javalin.openapi.OpenApiResponse;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * {@code GET /api/books}: the list of books (docs/architecture.md, Several books), in whatever
 * state the open one is. Never a path or a file name.
 */
final class BooksHandler {

  static final String PATH = "/api/books";

  private BooksHandler() {}

  @OpenApi(
      path = PATH,
      methods = HttpMethod.GET,
      operationId = "listBooks",
      summary = "Every book in the list, with its name if it is known and whether it is open",
      tags = {"Book"},
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = ListedBooks.class)})
      })
  static void list(Context ctx) {
    BookHolder holder = ctx.appData(ServerApp.BOOKS);
    BookList.Snapshot list = holder.list().snapshot();
    BookState served = holder.status().state();
    List<ListedBook> out =
        list.books().stream()
            .map(
                b ->
                    new ListedBook(
                        b.id(),
                        b.name(),
                        b.id().equals(list.servedId()) ? stateOf(served) : onDisk(b.file())))
            .toList();
    ctx.json(new ListedBooks(out));
  }

  private static ListedBookState stateOf(BookState served) {
    return switch (served) {
      case NO_BOOK -> ListedBookState.MISSING;
      case LOCKED -> ListedBookState.LOCKED;
      case DAMAGED -> ListedBookState.DAMAGED;
      case UNLOCKED -> ListedBookState.OPEN;
      case REKEYING -> ListedBookState.REKEYING;
    };
  }

  /** What a book the app does not have open looks like from its first bytes. */
  private static ListedBookState onDisk(Path file) {
    try {
      if (Book.encryptedOnDisk(file)) {
        return ListedBookState.LOCKED;
      }
      return Book.tooShortToTell(file) ? ListedBookState.DAMAGED : ListedBookState.CLOSED;
    } catch (IOException e) {
      return ListedBookState.UNREADABLE;
    } catch (BookException e) {
      if (e.reason() == BookException.Reason.NOT_FOUND) {
        // Also for something that is no file, such as a folder.
        return Files.exists(file) ? ListedBookState.UNREADABLE : ListedBookState.MISSING;
      }
      return Book.damaged(file, e) ? ListedBookState.DAMAGED : ListedBookState.UNREADABLE;
    }
  }
}
