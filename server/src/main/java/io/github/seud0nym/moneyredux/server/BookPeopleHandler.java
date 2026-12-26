package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.server.book.PasswordKey;
import io.javalin.config.JavalinConfig;
import io.javalin.http.Context;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiContent;
import io.javalin.openapi.OpenApiNullable;
import io.javalin.openapi.OpenApiParam;
import io.javalin.openapi.OpenApiRequestBody;
import io.javalin.openapi.OpenApiResponse;
import java.nio.CharBuffer;
import java.util.Arrays;
import java.util.Set;

/**
 * Server mode's routes for the people who may open each book (docs/architecture.md, Several books):
 * who they are, adding and removing them, and the code for books that nobody may open. {@link
 * SignIn} does the work, as it knows the accounts. A name travels in a body only, never in a URL.
 */
final class BookPeopleHandler {

  static final String PATH = "/api/books/{id}/people";
  static final String REMOVE_PATH = "/api/books/{id}/people/remove";
  static final String CODE_PATH = "/api/books/code";

  private static final String ID = "id";
  private static final String OWN_PASSWORD = "ownPassword";
  private static final String CODE = "code";

  private final SignIn signIn;

  private BookPeopleHandler(SignIn signIn) {
    this.signIn = signIn;
  }

  static void install(JavalinConfig cfg, SignIn signIn) {
    BookPeopleHandler h = new BookPeopleHandler(signIn);
    cfg.routes.get(PATH, h::list);
    cfg.routes.post(PATH, h::add);
    cfg.routes.post(REMOVE_PATH, h::remove);
    cfg.routes.post(CODE_PATH, h::code);
  }

  /**
   * Request of the routes that add and remove someone.
   *
   * @param id whom ({@link BookPeople.BookPerson#id})
   * @param ownPassword the caller's own password again; left out by someone who has none here, as
   *     they signed in through the OIDC provider
   */
  public record ChangePerson(String id, @OpenApiNullable String ownPassword) {}

  /** Request of {@code POST /api/books/code}: the code is in the server's data folder. */
  public record BooksCode(String code) {}

  @OpenApi(
      path = PATH,
      methods = HttpMethod.GET,
      operationId = "listBookPeople",
      summary = "Server mode: who may open a book, and who else it could be shared with",
      description =
          "Errors: 404 NOT_FOUND (there is no such book, or you may not open it), 409 NO_BOOK (it is"
              + " still to be made).",
      tags = {"Book"},
      pathParams = {@OpenApiParam(name = ID, required = true)},
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = BookPeople.class)}),
        @OpenApiResponse(
            status = "404",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  private void list(Context ctx) {
    ctx.json(signIn.bookPeople(ctx, ctx.pathParam(ID)));
  }

  @OpenApi(
      path = PATH,
      methods = HttpMethod.POST,
      operationId = "addBookPerson",
      summary = "Server mode: let someone open a book, after your own password is typed again",
      description =
          "Anyone who may open the book can. Someone who signed in through the OIDC provider leaves"
              + " ownPassword out. An encrypted book still needs its password. Nothing changes if they"
              + " may open it already. Errors: 400 INVALID_REQUEST, 401 SIGN_IN_FAILED (your own"
              + " password), 403 SECRET_NEEDS_TLS, 404 NOT_FOUND (there is no such book, or you may"
              + " not open it), 409 NO_BOOK or USER_GONE, 429 UNLOCK_THROTTLED (retryAfterSeconds),"
              + " 500 INTERNAL_ERROR (nothing is changed).",
      tags = {"Book"},
      pathParams = {@OpenApiParam(name = ID, required = true)},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = ChangePerson.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = BookPeople.class)}),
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
            status = "429",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "500",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  private void add(Context ctx) {
    change(ctx, signIn::addBookPerson);
  }

  @OpenApi(
      path = REMOVE_PATH,
      methods = HttpMethod.POST,
      operationId = "removeBookPerson",
      summary =
          "Server mode: take someone, or yourself, off a book, after your own password is typed again",
      description =
          "Closes their windows on the book, and their sign-in password no longer unlocks it. Someone"
              + " who signed in through the OIDC provider leaves ownPassword out. Nothing changes if"
              + " they may not open it. Errors: 400 INVALID_REQUEST, 401 SIGN_IN_FAILED (your own"
              + " password), 403 SECRET_NEEDS_TLS, 404 NOT_FOUND (there is no such book, or you may"
              + " not open it), 409 NO_BOOK, USER_GONE, BOOK_LAST_PERSON or BOOK_BUSY, 423 BOOK_CLOSED"
              + " (the server could not open the book, so it cannot change its key file), 429"
              + " UNLOCK_THROTTLED (retryAfterSeconds), 500 INTERNAL_ERROR (nothing is changed).",
      tags = {"Book"},
      pathParams = {@OpenApiParam(name = ID, required = true)},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = ChangePerson.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = BookPeople.class)}),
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
  private void remove(Context ctx) {
    change(ctx, signIn::removeBookPerson);
  }

  private interface Change {
    BookPeople apply(Context ctx, String bookId, String personId, byte[] ownPassword);
  }

  private void change(Context ctx, Change change) {
    BookHandler.requireSafeForSecrets(ctx);
    try (SecretBody body = SecretBody.read(ctx, Set.of(ID, OWN_PASSWORD))) {
      String person = new String(body.requiredString(ID));
      char[] typed = body.string(OWN_PASSWORD);
      byte[] own = typed == null ? null : PasswordKey.utf8Nfc(CharBuffer.wrap(typed));
      try {
        ctx.json(change.apply(ctx, ctx.pathParam(ID), person, own));
      } finally {
        if (own != null) {
          Arrays.fill(own, (byte) 0);
        }
      }
    }
  }

  @OpenApi(
      path = CODE_PATH,
      methods = HttpMethod.POST,
      operationId = "openBooksWithCode",
      summary = "Server mode: may open every book that nobody may, with the server's code",
      description =
          "While GET /api/books says codeNeeded, as after the list of books was lost, the code is in"
              + " books-code.txt in the server's data folder. It works once. Answers the list."
              + " Errors: 400 INVALID_REQUEST, 403 SECRET_NEEDS_TLS or BOOKS_CODE_WRONG, 409"
              + " BOOKS_CODE_NOT_NEEDED, 429 UNLOCK_THROTTLED (retryAfterSeconds), 500"
              + " INTERNAL_ERROR (nothing is changed).",
      tags = {"Book"},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = BooksCode.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = ListedBooks.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "403",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "429",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "500",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  private void code(Context ctx) {
    BookHandler.requireSafeForSecrets(ctx);
    try (SecretBody body = SecretBody.read(ctx, Set.of(CODE))) {
      signIn.openBooksWithCode(ctx, body.requiredString(CODE));
    }
    BooksHandler.list(ctx, signIn);
  }
}
