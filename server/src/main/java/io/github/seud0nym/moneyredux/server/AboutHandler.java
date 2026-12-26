package io.github.seud0nym.moneyredux.server;

import io.javalin.http.Context;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiContent;
import io.javalin.openapi.OpenApiResponse;
import java.sql.SQLException;
import java.util.Locale;

/** {@code GET /api/about}: identifies this build and its runtime. */
final class AboutHandler {

  static final String PATH = "/api/about";
  private static final BuildInfo BUILD = BuildInfo.current();

  private AboutHandler() {}

  @OpenApi(
      path = PATH,
      methods = HttpMethod.GET,
      operationId = "getAbout",
      summary = "Build and runtime details",
      tags = {"System"},
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = About.class)})
      })
  static void get(Context ctx) throws SQLException {
    Mode mode = ctx.appData(ServerApp.MODE);
    Integer schema = ctx.appData(ServerApp.ABOUT_SCHEMA_VERSION).apply(ctx);
    String sqliteVersion = io.github.seud0nym.moneyredux.server.book.Book.sqliteVersion();
    ctx.json(
        new About(
            BUILD.version(),
            BUILD.commit(),
            BUILD.commitShort(),
            BUILD.commitTime(),
            BUILD.buildTime(),
            BUILD.dirty(),
            mode.name().toLowerCase(Locale.ROOT),
            schema,
            sqliteVersion,
            Runtime.version().toString()));
  }
}
