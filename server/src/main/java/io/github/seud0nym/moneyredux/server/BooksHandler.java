package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.BookException;
import io.github.seud0nym.moneyredux.server.book.PasswordKey;
import io.javalin.http.Context;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiContent;
import io.javalin.openapi.OpenApiNullable;
import io.javalin.openapi.OpenApiParam;
import io.javalin.openapi.OpenApiRequestBody;
import io.javalin.openapi.OpenApiResponse;
import java.io.IOException;
import java.nio.CharBuffer;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@code GET /api/books}: the list of books (docs/architecture.md, Several books), in whatever
 * state they are, on a server only those that whoever is signed in may open; beginning another and
 * renaming one; closing one; deleting one; and standalone's opening of one and taking it off the
 * list. Never a path or a file name, but for the folder of a book that the user keeps outside the
 * data folder, in standalone's list ({@link ChosenBooksHandler}).
 */
final class BooksHandler {

  static final String PATH = "/api/books";
  static final String OPEN_PATH = "/api/books/{id}/open";
  static final String CLOSE_PATH = "/api/books/{id}/close";
  static final String CANCEL_PATH = "/api/books/{id}/cancel";
  static final String FORGET_PATH = "/api/books/{id}/forget";
  static final String DELETION_PATH = "/api/books/{id}/deletion";
  static final String DELETE_PATH = "/api/books/{id}/delete";
  static final String NAME_PATH = "/api/book/name";

  private static final String ID = "id";
  private static final String NAME = "name";
  private static final String PASSWORD = "password";

  private BooksHandler() {}

  /**
   * Response of {@code POST /api/books}.
   *
   * @param id what the requests that make the book name it by
   */
  public record AddedBook(String id) {}

  /** Request of {@code PUT /api/book/name}. */
  public record BookName(String name) {
    @Override
    public String toString() {
      // The name is the user's: never in a log or an error, even by accident.
      return "BookName[]";
    }
  }

  /**
   * Request of {@code POST /api/books/{id}/delete}.
   *
   * @param name the book's, typed again; left out if the list has none for it
   * @param password an encrypted book's, or on a server one's own if that unlocks the book
   */
  public record DeleteBook(@OpenApiNullable String name, @OpenApiNullable String password) {
    @Override
    public String toString() {
      return "DeleteBook[]";
    }
  }

  /**
   * @param signIn server mode's; null in standalone
   */
  @OpenApi(
      path = PATH,
      methods = HttpMethod.GET,
      operationId = "listBooks",
      summary = "Every book you may open, and which one a new window shows",
      tags = {"Book"},
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = ListedBooks.class)})
      })
  static void list(Context ctx, SignIn signIn) {
    Books books = ctx.appData(ServerApp.BOOKS);
    String person = SignIn.person(ctx);
    Map<String, ServedBook> unlisted = new LinkedHashMap<>();
    String newBookFolder = null;
    for (ServedBook b : books.all()) {
      if (!books.isOpenTo(b, person)) {
        continue;
      }
      if (b.holderOrNull() instanceof BookHolder open) {
        open.refreshList();
      }
      if (!b.isUnfinished()) {
        unlisted.put(b.id(), b);
      }
      if (books.isStandalone()
          && b.holderOrNull() != null
          && !books.list().isListed(b.id())
          && !books.list().isInDataFolder(b.file())) {
        newBookFolder = b.file().toAbsolutePath().getParent().toString();
      }
    }
    List<ListedBook> out = new ArrayList<>();
    for (BookList.Listed b : books.list().books()) {
      if (person != null && !books.list().mayOpen(b.id(), person)) {
        continue;
      }
      // On a server the folder is the operator's, not to be told to everyone.
      Path folder = books.isStandalone() ? b.folder() : null;
      out.add(
          new ListedBook(
              b.id(),
              b.name(),
              stateOf(unlisted.remove(b.id())),
              folder == null ? null : folder.toString()));
    }
    // What is left has no book yet.
    for (ServedBook b : unlisted.values()) {
      if (!books.isVacant(b)) {
        out.add(new ListedBook(b.id(), null, ListedBookState.NOT_MADE, null));
      }
    }
    ctx.json(
        new ListedBooks(
            out,
            books.current(ctx),
            books.isStandalone(),
            signIn != null && signIn.booksCodeNeeded(),
            newBookFolder));
  }

  @OpenApi(
      path = OPEN_PATH,
      methods = HttpMethod.POST,
      operationId = "openBook",
      summary = "Standalone: open a book from the list, and close the one that is open",
      description =
          "Every window on the other book is told that it is closed. An encrypted book is then"
              + " locked, and is unlocked as at a start. Open already: answers its state. Errors: 404"
              + " NOT_FOUND, 409 BOOK_OPEN_FAILED (problem) or BOOK_BUSY (an import, a re-key or a"
              + " restore runs in the open one): the open book stays open.",
      tags = {"Book"},
      pathParams = {@OpenApiParam(name = ID, required = true)},
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = BookStatus.class)}),
        @OpenApiResponse(
            status = "404",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void open(Context ctx) {
    ctx.json(ctx.appData(ServerApp.BOOKS).open(ctx.pathParam(ID)));
  }

  @OpenApi(
      path = CLOSE_PATH,
      methods = HttpMethod.POST,
      operationId = "closeBook",
      summary = "Close a book: standalone in every window, a server only for you",
      description =
          "Your next window then shows the list of books, as does the next start. On a server the"
              + " book stays open for the others, so its state does not change. Closed already:"
              + " answers its state. Errors: 404 NOT_FOUND, 409 NO_BOOK (it is still to be made) or,"
              + " in standalone, BOOK_BUSY (an import, a re-key or a restore runs): the book stays"
              + " open.",
      tags = {"Book"},
      pathParams = {@OpenApiParam(name = ID, required = true)},
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = BookStatus.class)}),
        @OpenApiResponse(
            status = "404",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void close(Context ctx) {
    Books books = ctx.appData(ServerApp.BOOKS);
    String id = ctx.pathParam(ID);
    ctx.json(books.isStandalone() ? books.close(id) : books.closeFor(id, ctx));
  }

  @OpenApi(
      path = PATH,
      methods = HttpMethod.POST,
      operationId = "addBook",
      summary = "Begin another book",
      description =
          "Answers the id of a book that is still to be made (state NO_BOOK). The routes of setup,"
              + " POST /api/import and POST /api/book/restore then make it, as they do the first book,"
              + " when X-MoneyRedux-Book names it. It gets a folder of its own, and is in the list of"
              + " books once it has its name and base currency; until then only whoever began it can"
              + " use it. You make one book at a time: one you had not finished is given up, as by"
              + " POST /api/books/{id}/cancel. In standalone the open book is closed. Errors: 409"
              + " BOOK_BUSY (an import, a re-key or a restore runs in the book to be closed or given"
              + " up).",
      tags = {"Book"},
      responses = {
        @OpenApiResponse(
            status = "201",
            content = {@OpenApiContent(from = AddedBook.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "500",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void add(Context ctx) {
    ctx.status(201).json(new AddedBook(ctx.appData(ServerApp.BOOKS).add(SignIn.person(ctx))));
  }

  @OpenApi(
      path = CANCEL_PATH,
      methods = HttpMethod.POST,
      operationId = "cancelBook",
      summary = "Give up a book begun with POST /api/books, and delete what was made of it",
      description =
          "Errors: 404 NOT_FOUND, 409 BOOK_EXISTS (it is finished), NO_BOOK (the place of the first"
              + " book, which stays) or BOOK_BUSY (an import or a restore is making it): nothing has"
              + " changed.",
      tags = {"Book"},
      pathParams = {@OpenApiParam(name = ID, required = true)},
      responses = {
        @OpenApiResponse(status = "204"),
        @OpenApiResponse(
            status = "404",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void cancel(Context ctx) {
    ctx.appData(ServerApp.BOOKS).cancel(ctx.pathParam(ID), SignIn.person(ctx));
    ctx.status(204);
  }

  @OpenApi(
      path = FORGET_PATH,
      methods = HttpMethod.POST,
      operationId = "forgetBook",
      summary = "Standalone: take a book off the list, and leave its files alone",
      description =
          "It is closed in every window. A start whose book-file setting names it lists it again."
              + " Errors: 404 NOT_FOUND, 409 NO_BOOK (it is still to be made) or BOOK_BUSY (an import,"
              + " a re-key or a restore runs), 500 INTERNAL_ERROR (the list could not be written): it"
              + " is still in the list.",
      tags = {"Book"},
      pathParams = {@OpenApiParam(name = ID, required = true)},
      responses = {
        @OpenApiResponse(status = "204"),
        @OpenApiResponse(
            status = "404",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "500",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void forget(Context ctx) {
    ctx.appData(ServerApp.BOOKS).forget(ctx.pathParam(ID));
    ctx.status(204);
  }

  /**
   * @param signIn server mode's; null in standalone
   */
  @OpenApi(
      path = DELETION_PATH,
      methods = HttpMethod.GET,
      operationId = "getBookDeletion",
      summary = "Before a book is deleted: whether that needs a password, and what will stay",
      description =
          "Nothing is changed. Errors, as the deletion itself would give: 404 NOT_FOUND, 409 NO_BOOK,"
              + " BOOK_SHARED, BOOK_IS_LINK or BOOK_OPEN_FAILED (problem), 423 BOOK_LOCKED, 500"
              + " INTERNAL_ERROR.",
      tags = {"Book"},
      pathParams = {@OpenApiParam(name = ID, required = true)},
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = BookDeletion.class)}),
        @OpenApiResponse(
            status = "404",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "423",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "500",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void deletion(Context ctx, SignIn signIn) {
    Books books = ctx.appData(ServerApp.BOOKS);
    String id = ctx.pathParam(ID);
    ServedBook book = books.listed(id, SignIn.person(ctx));
    if (signIn != null) {
      signIn.requireNobodyElse(ctx, book);
    }
    ctx.json(books.deletion(id, SignIn.person(ctx), BookHandler.safeForSecrets(ctx)));
  }

  /**
   * @param signIn server mode's; null in standalone
   */
  @OpenApi(
      path = DELETE_PATH,
      methods = HttpMethod.POST,
      operationId = "deleteBook",
      summary = "Delete a book for good, after its name is typed, and its password if it has one",
      description =
          "Its files go, with its key file and the replaced book that a restore kept. Backups and"
              + " books that a restore set aside stay. Every window on it is closed. name is compared"
              + " unless the list has none for the book. password is the book's own or, on a server,"
              + " yours if it unlocks the book; it is not looked at for a book that needs none."
              + " Errors: 400 INVALID_REQUEST, BOOK_NAME_WRONG or BOOK_PASSWORD_NEEDED, 401"
              + " UNLOCK_FAILED, 403 SECRET_NEEDS_TLS, 404 NOT_FOUND, 409 NO_BOOK (it is still to be"
              + " made), BOOK_SHARED (someone else may open it), BOOK_BUSY (an import, a re-key or a"
              + " restore runs), BOOK_IS_LINK, BOOK_OPEN_FAILED (problem: another app has it open, or"
              + " it cannot be read, or is gone from outside the data folder), BOOK_KEY_FILE_MISSING"
              + " or BOOK_KEY_FILE_INVALID, 423 BOOK_LOCKED (unlock it first, to find out who has used"
              + " it), 429 UNLOCK_THROTTLED (retryAfterSeconds), 500 INTERNAL_ERROR: nothing has"
              + " changed. Or 500 BOOK_DELETE_PENDING: it is off the list, but some of its files could"
              + " not be deleted; the next start tries again.",
      tags = {"Book"},
      pathParams = {@OpenApiParam(name = ID, required = true)},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = DeleteBook.class)}),
      responses = {
        @OpenApiResponse(status = "204"),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "401",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "403",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "404",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "423",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "429",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "500",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void delete(Context ctx, SignIn signIn) {
    BookHandler.requireSafeForSecrets(ctx);
    Books books = ctx.appData(ServerApp.BOOKS);
    String id = ctx.pathParam(ID);
    String person = SignIn.person(ctx);
    try (SecretBody body = SecretBody.read(ctx, Set.of(NAME, PASSWORD))) {
      ServedBook book = books.listed(id, person);
      Set<String> gone = signIn == null ? Set.of() : signIn.requireNobodyElse(ctx, book);
      char[] name = body.string(NAME);
      char[] typed = body.string(PASSWORD);
      byte[] password =
          typed == null || typed.length == 0 ? null : PasswordKey.utf8Nfc(CharBuffer.wrap(typed));
      try {
        books.delete(
            id,
            name == null ? null : new String(name),
            BookHandler.retyped(ctx, password),
            SignIn.holder(ctx),
            person,
            gone);
      } finally {
        if (password != null) {
          Arrays.fill(password, (byte) 0);
        }
      }
    }
    ctx.status(204);
  }

  @OpenApi(
      path = NAME_PATH,
      methods = HttpMethod.PUT,
      operationId = "renameBook",
      summary = "Give the open book another name",
      description =
          "name: not blank, at most 100 characters, as at setup. It changes in the book and in the"
              + " list of books, where names are not encrypted. Errors: 400 BAD_REQUEST (field), 404"
              + " NOT_FOUND, 409 NO_BOOK (its setup is not finished), 415 UNSUPPORTED_MEDIA_TYPE,"
              + " 423 BOOK_LOCKED, BOOK_DAMAGED or BOOK_CLOSED.",
      tags = {"Book"},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = BookName.class)}),
      responses = {
        @OpenApiResponse(status = "204"),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "404",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "415",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "423",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void rename(Context ctx) {
    String name =
        ImportHandler.bookName(RequestBody.read(ctx, Set.of(NAME)).requiredString(NAME), NAME);
    String uid = ServerApp.book(ctx).holder().rename(ServerApp.dsl(ctx), name);
    ServerApp.changed(ctx, ChangeMessage.BOOK, uid, ChangeMessage.UPDATED);
    ctx.status(204);
  }

  /**
   * @param served null for a book this app does not serve
   */
  private static ListedBookState stateOf(ServedBook served) {
    if (served == null) {
      return ListedBookState.NOT_SERVED;
    }
    // The state alone: the rest would wait for a change that is going on in the book.
    BookHolder open = served.holderOrNull();
    if (open != null && open.state() != BookState.CLOSED) {
      return stateOf(open.state());
    }
    return served.failure() == null
        ? onDisk(served.file())
        : problem(served.failure(), served.file());
  }

  /** Why the book with this file did not open, as the list shows it. */
  static ListedBookState problem(BookException e, Path file) {
    return switch (e.reason()) {
      // Also said of something there that is not a file.
      case NOT_FOUND -> onDisk(file);
      case IN_USE -> ListedBookState.IN_USE;
      default -> ListedBookState.UNREADABLE;
    };
  }

  private static ListedBookState stateOf(BookState served) {
    return switch (served) {
      case NO_BOOK -> ListedBookState.MISSING;
      case LOCKED -> ListedBookState.LOCKED;
      case DAMAGED -> ListedBookState.DAMAGED;
      case UNLOCKED -> ListedBookState.OPEN;
      case REKEYING -> ListedBookState.REKEYING;
      case CLOSED -> ListedBookState.CLOSED;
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
