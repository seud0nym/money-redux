package io.github.seud0nym.moneyredux.server;

import io.javalin.http.Context;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiContent;
import io.javalin.openapi.OpenApiResponse;

/** {@code GET /api/health}: the server is up. Also the example of an annotated handler. */
final class HealthHandler {

  static final String PATH = "/api/health";

  private HealthHandler() {}

  @OpenApi(
      path = PATH,
      methods = HttpMethod.GET,
      operationId = "getHealth",
      summary = "Server health",
      description =
          "For monitors. Needs no session in server mode, and says nothing of who asks; standalone"
              + " needs its token.",
      tags = {"System"},
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = Health.class)})
      })
  static void get(Context ctx) {
    Mode mode = ctx.appData(ServerApp.MODE);
    ctx.json(new Health("ok", mode.name().toLowerCase(java.util.Locale.ROOT)));
  }
}
