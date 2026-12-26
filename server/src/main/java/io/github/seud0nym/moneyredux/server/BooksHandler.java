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
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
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
    holder.refreshList();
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
      // Not Files.exists, which takes a file it may not look at for a missing one.
      if (!Files.readAttributes(file, BasicFileAttributes.class).isRegularFile()) {
        return ListedBookState.UNREADABLE;
      }
      if (Book.encryptedOnDisk(file)) {
        return ListedBookState.LOCKED;
      }
      return Book.tooShortToTell(file) ? ListedBookState.DAMAGED : ListedBookState.CLOSED;
    } catch (NoSuchFileException e) {
      return ListedBookState.MISSING;
    } catch (IOException e) {
      return ListedBookState.UNREADABLE;
    } catch (BookException e) {
      // Not Book.damaged, which is for whether a restore may replace the file.
      return switch (e.reason()) {
        case NOT_A_BOOK -> ListedBookState.DAMAGED;
        // Gone since it was looked at above.
        case NOT_FOUND -> ListedBookState.MISSING;
        default -> ListedBookState.UNREADABLE;
      };
    }
  }
}
