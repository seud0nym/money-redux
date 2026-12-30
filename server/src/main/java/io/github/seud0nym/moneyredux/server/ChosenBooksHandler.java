package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.server.standalone.FileDialog;
import io.javalin.config.JavalinConfig;
import io.javalin.http.Context;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiContent;
import io.javalin.openapi.OpenApiNullable;
import io.javalin.openapi.OpenApiParam;
import io.javalin.openapi.OpenApiRequestBody;
import io.javalin.openapi.OpenApiResponse;
import java.util.Set;

/**
 * Standalone only: opens or makes a book where the user chose in the system's dialog ({@link
 * FileChoicesHandler}). No request or answer here has a path; a request names the choice.
 */
final class ChosenBooksHandler {

  static final String FROM_FILE_PATH = "/api/books/from-file";
  static final String IN_FOLDER_PATH = "/api/books/in-folder";
  static final String FOUND_PATH = "/api/books/{id}/found";

  private static final String ID = "id";
  private static final String CHOICE = "choice";
  private static final String WITHOUT_KEY_FILE = "withoutKeyFile";

  private static final String FILE_ERRORS =
      " FILE_CHOICE_GONE, PLACE_RESERVED, BOOK_FILE_NOT_A_BOOK, BOOK_FILE_NO_KEYS (it may be an"
          + " encrypted book without its key file, which only its recovery key could unlock: send"
          + " withoutKeyFile to go on), BOOK_FILE_IN_USE, BOOK_FILE_UNREADABLE or BOOK_BUSY (an"
          + " import, a re-key or a restore runs in the open book): nothing has changed, and the"
          + " choice can be used again.";

  private ChosenBooksHandler() {}

  /**
   * Request of {@code POST /api/books/from-file} and {@code POST /api/books/{id}/found}.
   *
   * @param choice the id of a file chosen ({@link FileChoice})
   * @param withoutKeyFile true to go on with what may be an encrypted book without its key file
   */
  public record ChosenBook(String choice, @OpenApiNullable Boolean withoutKeyFile) {}

  /**
   * Request of {@code POST /api/books/in-folder}.
   *
   * @param choice the id of a folder chosen ({@link FileChoice})
   */
  public record ChosenFolder(String choice) {}

  static void install(JavalinConfig cfg) {
    cfg.routes.post(FROM_FILE_PATH, ChosenBooksHandler::fromFile);
    cfg.routes.post(IN_FOLDER_PATH, ChosenBooksHandler::inFolder);
    cfg.routes.post(FOUND_PATH, ChosenBooksHandler::found);
  }

  @OpenApi(
      path = FROM_FILE_PATH,
      methods = HttpMethod.POST,
      operationId = "openBookFile",
      summary = "Standalone: open the book whose file was chosen, and put it on the list",
      description =
          "It stays where it is, and the book that was open is closed in every window. One on the"
              + " list already is opened as by POST /api/books/{id}/open. Errors: 400 BAD_REQUEST"
              + " (field), 404 NOT_FOUND (a server), 409"
              + FILE_ERRORS
              + " Or 409 BOOK_OPEN_FAILED, for a book of the list.",
      tags = {"Book"},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = ChosenBook.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = BooksHandler.AddedBook.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "404",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void fromFile(Context ctx) {
    Books books = ctx.appData(ServerApp.BOOKS);
    RequestBody body = RequestBody.read(ctx, Set.of(CHOICE, WITHOUT_KEY_FILE));
    String choice = body.requiredString(CHOICE);
    boolean withoutKeyFile = withoutKeyFile(body);
    String id =
        books
            .choices()
            .use(choice, FileDialog.Kind.BOOK, file -> books.openFile(file, withoutKeyFile));
    ctx.json(new BooksHandler.AddedBook(id));
  }

  @OpenApi(
      path = IN_FOLDER_PATH,
      methods = HttpMethod.POST,
      operationId = "addBookInFolder",
      summary = "Standalone: begin another book, in a folder of its own in the one chosen",
      description =
          "As POST /api/books, but for the place. Nothing is made there before setup, an import or"
              + " a restore makes the book. Errors: 400 BAD_REQUEST (field), 404 NOT_FOUND (a"
              + " server), 409 FILE_CHOICE_GONE, PLACE_RESERVED (such as a folder in the app's own),"
              + " FOLDER_NOT_WRITABLE or BOOK_BUSY.",
      tags = {"Book"},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = ChosenFolder.class)}),
      responses = {
        @OpenApiResponse(
            status = "201",
            content = {@OpenApiContent(from = BooksHandler.AddedBook.class)}),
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
            status = "500",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void inFolder(Context ctx) {
    Books books = ctx.appData(ServerApp.BOOKS);
    String choice = RequestBody.read(ctx, Set.of(CHOICE)).requiredString(CHOICE);
    String id = books.choices().use(choice, FileDialog.Kind.FOLDER, books::addIn);
    ctx.status(201).json(new BooksHandler.AddedBook(id));
  }

  @OpenApi(
      path = FOUND_PATH,
      methods = HttpMethod.POST,
      operationId = "foundBook",
      summary = "Standalone: open a missing book of the list from the file chosen",
      description =
          "It keeps its id, and is listed at its new place. Errors: 400 BAD_REQUEST (field), 404"
              + " NOT_FOUND, 409 BOOK_EXISTS (it is not missing), NO_BOOK (it is still to be made),"
              + " BOOK_FILE_LISTED (the file is another book of the list),"
              + FILE_ERRORS,
      tags = {"Book"},
      pathParams = {@OpenApiParam(name = ID, required = true)},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = ChosenBook.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = BooksHandler.AddedBook.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "404",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void found(Context ctx) {
    Books books = ctx.appData(ServerApp.BOOKS);
    String id = ctx.pathParam(ID);
    RequestBody body = RequestBody.read(ctx, Set.of(CHOICE, WITHOUT_KEY_FILE));
    String choice = body.requiredString(CHOICE);
    boolean withoutKeyFile = withoutKeyFile(body);
    String found =
        books
            .choices()
            .use(
                choice,
                FileDialog.Kind.BOOK,
                file -> {
                  books.found(id, file, withoutKeyFile);
                  return id;
                });
    ctx.json(new BooksHandler.AddedBook(found));
  }

  private static boolean withoutKeyFile(RequestBody body) {
    return Boolean.TRUE.equals(body.optionalBoolean(WITHOUT_KEY_FILE));
  }
}
