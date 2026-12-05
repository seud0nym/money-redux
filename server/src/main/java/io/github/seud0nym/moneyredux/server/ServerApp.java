package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.log.Code;
import io.github.seud0nym.moneyredux.server.log.Field;
import io.javalin.Javalin;
import io.javalin.config.JavalinConfig;
import io.javalin.config.Key;
import io.javalin.http.staticfiles.Location;
import io.javalin.openapi.plugin.OpenApiPlugin;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;

/** Builds the Javalin app: API routes, OpenAPI description, error mapping and the web UI. */
public final class ServerApp {

  static final Key<Mode> MODE = new Key<>("moneyredux.mode");

  /** Where the built web UI sits on the classpath. */
  static final String WEB_ROOT = "/web";

  static final String API_PREFIX = "/api/";
  static final String OPENAPI_PATH = "/api/openapi.json";

  private ServerApp() {}

  public static Javalin create(Config config, Log log) {
    return create(config, log, null);
  }

  /**
   * @param extra further configuration, mainly extra routes in tests; may be null
   */
  public static Javalin create(Config config, Log log, Consumer<JavalinConfig> extra) {
    byte[] index = readIndex();
    return Javalin.create(
        cfg -> {
          cfg.startup.showJavalinBanner = false;
          cfg.appData(MODE, config.mode());

          cfg.registerPlugin(
              new OpenApiPlugin(openApi -> openApi.withDocumentationPath(OPENAPI_PATH)));

          cfg.routes.get(HealthHandler.PATH, HealthHandler::get);
          if (extra != null) {
            extra.accept(cfg);
          }

          cfg.routes.exception(
              ApiException.class,
              (e, ctx) -> ctx.status(e.status()).json(new ErrorBody(e.code().name(), e.params())));
          cfg.routes.exception(
              Exception.class,
              (e, ctx) -> {
                log.event(Code.REQUEST_FAILED)
                    .with(Field.STATUS, 500)
                    .with(Field.ERROR_CODE, ErrorCode.INTERNAL_ERROR)
                    .with(Field.EXCEPTION, e)
                    .emit();
                ctx.status(500).json(ErrorBody.of(ErrorCode.INTERNAL_ERROR));
              });
          cfg.routes.error(404, ctx -> ctx.json(ErrorBody.of(ErrorCode.NOT_FOUND)));

          if (index == null) {
            log.event(Code.WEB_UI_MISSING).emit();
          } else {
            cfg.staticFiles.add(WEB_ROOT, Location.CLASSPATH);
            // Any other non-API path is a client-side route of the single-page app.
            cfg.spaRoot.addHandler(
                "/",
                ctx -> {
                  if (ctx.path().startsWith(API_PREFIX)) {
                    throw new ApiException(404, ErrorCode.NOT_FOUND, java.util.Map.of());
                  }
                  ctx.contentType("text/html; charset=utf-8").result(index);
                });
          }
        });
  }

  /** Starts the app on the configured host and port. */
  public static Javalin start(Config config, Log log) {
    Javalin app = create(config, log);
    app.start(config.host(), config.port());
    return app;
  }

  private static byte[] readIndex() {
    try (InputStream in = ServerApp.class.getResourceAsStream(WEB_ROOT + "/index.html")) {
      return in == null ? null : in.readAllBytes();
    } catch (IOException e) {
      return null;
    }
  }

  static String utf8(byte[] bytes) {
    return new String(bytes, StandardCharsets.UTF_8);
  }
}
