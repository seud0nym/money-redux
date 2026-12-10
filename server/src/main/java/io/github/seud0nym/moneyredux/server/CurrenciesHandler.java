package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.db.Tables.CURRENCY;

import io.javalin.http.Context;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiContent;
import io.javalin.openapi.OpenApiResponse;
import java.util.List;
import org.jooq.DSLContext;

/**
 * {@code GET /api/currencies}: every currency in the book, historic and disabled ones included (old
 * rows and accounts can use them), by code. The book's {@code currency.minor_units} is the scale of
 * every amount in that currency; the web reads it here rather than from {@code Intl}, whose digits
 * are a display custom that differs from it for some currencies and between browsers.
 */
final class CurrenciesHandler {

  static final String PATH = "/api/currencies";

  private CurrenciesHandler() {}

  @OpenApi(
      path = PATH,
      methods = HttpMethod.GET,
      operationId = "listCurrencies",
      summary = "Every currency in the book, with the minor units its amounts are in",
      tags = {"Currencies"},
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = CurrencyList.class)})
      })
  static void list(Context ctx) {
    DSLContext dsl = ctx.appData(ServerApp.DSL);
    List<CurrencyItem> out =
        dsl.select(CURRENCY.CODE, CURRENCY.MINOR_UNITS, CURRENCY.IS_HISTORIC, CURRENCY.IS_ENABLED)
            .from(CURRENCY)
            .orderBy(CURRENCY.CODE)
            .fetch(
                r ->
                    new CurrencyItem(
                        r.get(CURRENCY.CODE),
                        Math.toIntExact(r.get(CURRENCY.MINOR_UNITS)),
                        r.get(CURRENCY.IS_HISTORIC) == 1,
                        r.get(CURRENCY.IS_ENABLED) == 1));
    ctx.json(new CurrencyList(out));
  }
}
