package io.github.seud0nym.moneyredux.server;

import io.javalin.http.Context;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiContent;
import io.javalin.openapi.OpenApiResponse;

/**
 * {@code GET /api/session}: whether this window's requests are still accepted. It answers 204 only
 * to a request that passed the check before it: a session in server mode, the token in standalone.
 * The web app asks it every so often, and when its WebSocket is refused, so it never counts as use
 * of a session ({@link SignIn}).
 */
final class SessionCheckHandler {

  static final String PATH = "/api/session";

  private SessionCheckHandler() {}

  @OpenApi(
      path = PATH,
      methods = HttpMethod.GET,
      operationId = "checkSession",
      summary = "Whether this window's session (standalone: its token) is still accepted",
      description =
          "Needs what every other route needs, and does not keep a session alive. Errors: 401"
              + " UNAUTHORIZED.",
      tags = {"System"},
      responses = {
        @OpenApiResponse(status = "204"),
        @OpenApiResponse(
            status = "401",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  static void get(Context ctx) {
    ctx.status(204);
  }
}
