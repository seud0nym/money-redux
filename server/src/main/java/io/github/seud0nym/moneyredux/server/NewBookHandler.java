package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.server.book.Seed;
import io.javalin.http.Context;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiContent;
import io.javalin.openapi.OpenApiNullable;
import io.javalin.openapi.OpenApiRequestBody;
import io.javalin.openapi.OpenApiResponse;
import java.util.List;
import java.util.Set;

/**
 * The last step of setup without an import (docs/schema-design.md D18.9 and section 7): {@code GET
 * /api/book/new} gives the base currencies to choose from, and {@code POST /api/book/new} gives the
 * open book its name, its base currency and the starter data. It is a step of its own, after the
 * book file is made, so that it also serves a book left without them. {@link BookStatus#newBook}
 * says when it is due.
 */
final class NewBookHandler {

  static final String PATH = "/api/book/new";

  private static final String NAME = "name";
  private static final String BASE_CURRENCY = "baseCurrency";

  private NewBookHandler() {}

  /**
   * Response of {@code GET /api/book/new}.
   *
   * @param baseCurrencies the codes a book may take as its base currency, by code: every current
   *     currency, unlike a Money import's, whose amounts are all in hundredths
   * @param defaultBaseCurrency the one to offer first: the currency of the user's locale's region;
   *     null when that names none
   */
  public record NewBookInfo(
      List<String> baseCurrencies, @OpenApiNullable String defaultBaseCurrency) {}

  /** Request of {@code POST /api/book/new}. */
  public record NewBookRequest(String name, String baseCurrency) {
    @Override
    public String toString() {
      // The name is the user's: never in a log or an error, even by accident.
      return "NewBookRequest[]";
    }
  }

  @OpenApi(
      path = PATH,
      methods = HttpMethod.GET,
      operationId = "getNewBook",
      summary = "The base currencies a new book may take, and the one to offer first",
      tags = {"Book"},
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = NewBookInfo.class)}),
        @OpenApiResponse(
            status = "423",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void info(Context ctx) {
    List<String> choices = Seed.currentCurrencyCodes();
    String preferred =
        ImportHandler.localeCurrency(SettingsHandler.currentLocale(ctx, ServerApp.dsl(ctx)));
    ctx.json(new NewBookInfo(choices, choices.contains(preferred) ? preferred : null));
  }

  @OpenApi(
      path = PATH,
      methods = HttpMethod.POST,
      operationId = "setUpNewBook",
      summary = "Give a new book its name, base currency and starter data",
      description =
          "Only for an open book that has none yet (newBook true in the book's state). name: not"
              + " blank, at most 100 characters; baseCurrency: one of GET's baseCurrencies. The book"
              + " then has the currencies, account groups, budget groups and starter categories, and"
              + " a first Money import into it is no longer possible. Errors: 400 BAD_REQUEST"
              + " (field), 409 BOOK_EXISTS, BOOK_BUSY (an import is running) or NO_BOOK, 415"
              + " UNSUPPORTED_MEDIA_TYPE, 423 BOOK_LOCKED or BOOK_DAMAGED.",
      tags = {"Book"},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = NewBookRequest.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = BookStatus.class)}),
        @OpenApiResponse(
            status = "400",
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
  static void create(Context ctx) {
    RequestBody body = RequestBody.read(ctx, Set.of(NAME, BASE_CURRENCY));
    String name = ImportHandler.bookName(body.requiredString(NAME), NAME);
    String currency = body.requiredString(BASE_CURRENCY);
    if (!Seed.currentCurrencyCodes().contains(currency)) {
      throw RequestBody.badRequest(BASE_CURRENCY);
    }
    BookHolder book = ServerApp.book(ctx).holder();
    ctx.json(
        book.runFor(
            SignIn.person(ctx),
            () ->
                book.setUpNewBook(name, currency, dsl -> SettingsHandler.currentLocale(ctx, dsl))));
  }
}
