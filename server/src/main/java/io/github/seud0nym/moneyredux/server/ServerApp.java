package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.imports.ImportService;
import io.github.seud0nym.moneyredux.server.log.Code;
import io.github.seud0nym.moneyredux.server.log.Field;
import io.github.seud0nym.moneyredux.server.standalone.Guard;
import io.javalin.Javalin;
import io.javalin.config.JavalinConfig;
import io.javalin.config.Key;
import io.javalin.config.SizeUnit;
import io.javalin.http.staticfiles.Location;
import io.javalin.openapi.plugin.OpenApiPlugin;
import io.javalin.websocket.WsContext;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.jooq.DSLContext;

/** Builds the Javalin app: API routes, OpenAPI description, error mapping and the web UI. */
public final class ServerApp {

  static final Key<Mode> MODE = new Key<>("moneyredux.mode");

  /** The open book's jOOQ context, for handlers; set only when a book is given. */
  static final Key<DSLContext> DSL = new Key<>("moneyredux.dsl");

  /** The import service, for handlers; set only when a book and a service are given. */
  static final Key<ImportService> IMPORTS = new Key<>("moneyredux.imports");

  /** The clock "today" is read from: the system clock, or a fixed one in tests. */
  static final Key<Clock> CLOCK = new Key<>("moneyredux.clock");

  /** Where the built web UI sits on the classpath. */
  static final String WEB_ROOT = "/web";

  static final String API_PREFIX = "/api/";
  static final String OPENAPI_PATH = "/api/openapi.json";

  /**
   * Each app window holds a WebSocket here: it keeps a standalone server alive, and in server mode
   * it will carry change notifications.
   */
  public static final String WS_PATH = "/api/ws";

  /** Keeps idle window sockets open and finds dead ones. */
  static final Duration PING_INTERVAL = Duration.ofSeconds(10);

  /** The largest upload accepted, in GB: the file's size is not known beforehand. */
  static final long MAX_UPLOAD_GB = 4;

  private ServerApp() {}

  /**
   * @param windows counts the windows connected to {@link #WS_PATH}
   * @param guard the standalone checks; required in standalone mode, null in server mode, which
   *     installs its own from {@link Config#access()}
   * @param extra further configuration, mainly extra routes in tests; may be null
   */
  public static Javalin create(
      Config config, Log log, WindowTracker windows, Guard guard, Consumer<JavalinConfig> extra) {
    return create(config, log, windows, guard, null, extra);
  }

  /**
   * As above, with the open book the data routes read from. With no book, the data routes are not
   * registered.
   */
  public static Javalin create(
      Config config,
      Log log,
      WindowTracker windows,
      Guard guard,
      Book book,
      Consumer<JavalinConfig> extra) {
    return create(config, log, windows, guard, book, Clock.systemDefaultZone(), extra);
  }

  /** As above, with the clock that gives today's date (bills and forecast). */
  public static Javalin create(
      Config config,
      Log log,
      WindowTracker windows,
      Guard guard,
      Book book,
      Clock clock,
      Consumer<JavalinConfig> extra) {
    return create(config, log, windows, guard, book, clock, null, extra);
  }

  /**
   * As above, with the service that imports an uploaded Money file; its routes are registered only
   * when both a book and a service are given. Each import's progress is sent to every window
   * connected to {@link #WS_PATH}.
   */
  public static Javalin create(
      Config config,
      Log log,
      WindowTracker windows,
      Guard guard,
      Book book,
      Clock clock,
      ImportService imports,
      Consumer<JavalinConfig> extra) {
    if ((config.mode() == Mode.STANDALONE) != (guard != null)) {
      // Standalone without its checks would expose the API to every local user and web page.
      throw new IllegalArgumentException("standalone mode needs a guard, server mode none");
    }
    byte[] index = readIndex();
    Set<WsContext> sockets = ConcurrentHashMap.newKeySet();
    if (book != null && imports != null) {
      imports.onChange(status -> broadcast(sockets, ImportHandler.ImportMessage.of(status), log));
    }
    return Javalin.create(
        cfg -> {
          cfg.startup.showJavalinBanner = false;
          cfg.appData(MODE, config.mode());
          cfg.appData(CLOCK, clock);

          cfg.registerPlugin(
              new OpenApiPlugin(openApi -> openApi.withDocumentationPath(OPENAPI_PATH)));

          if (book != null && imports != null) {
            // An upload larger than memory is spooled here, not to the system temp folder; the
            // server deletes it when the request ends.
            cfg.jetty.multipartConfig.cacheDirectory(imports.spoolDir().toString());
            cfg.jetty.multipartConfig.maxFileSize(MAX_UPLOAD_GB, SizeUnit.GB);
            cfg.jetty.multipartConfig.maxTotalRequestSize(MAX_UPLOAD_GB, SizeUnit.GB);
            cfg.appData(IMPORTS, imports);
          }

          if (guard != null) {
            guard.install(cfg);
          } else {
            // Server mode has no login yet: only the household network is served.
            new ServerGuard(config.access()).install(cfg);
          }
          cfg.routes.get(HealthHandler.PATH, HealthHandler::get);
          if (book != null) {
            cfg.appData(DSL, book.dsl());
            if (imports != null) {
              cfg.routes.get(ImportHandler.PATH, ImportHandler::info);
              cfg.routes.post(ImportHandler.PATH, ImportHandler::start);
            }
            cfg.routes.get(AccountsHandler.LIST_PATH, AccountsHandler::list);
            cfg.routes.get(AccountsHandler.ITEM_PATH, AccountsHandler::get);
            cfg.routes.get(SettingsHandler.PATH, SettingsHandler::get);
            cfg.routes.put(SettingsHandler.PATH, SettingsHandler::put);
            cfg.routes.get(RegisterHandler.PATH, RegisterHandler::get);
            cfg.routes.get(BillsHandler.LIST_PATH, BillsHandler::list);
            cfg.routes.post(BillsHandler.ENTER_PATH, BillsHandler::enter);
            cfg.routes.post(BillsHandler.SKIP_PATH, BillsHandler::skip);
            cfg.routes.get(ForecastHandler.PATH, ForecastHandler::get);
            cfg.routes.get(InvestmentsHandler.LIST_PATH, InvestmentsHandler::list);
            cfg.routes.post(InvestmentsHandler.PRICES_PATH, InvestmentsHandler::putPrice);
            cfg.routes.post(
                InvestmentsHandler.VALUATIONS_PATH, InvestmentsHandler::createValuation);
            cfg.routes.get(PayeesHandler.PATH, PayeesHandler::list);
            cfg.routes.post(PayeesHandler.PATH, PayeesHandler::create);
            cfg.routes.get(PayeesHandler.LAST_PATH, PayeesHandler::last);
            cfg.routes.get(CategoriesHandler.PATH, CategoriesHandler::list);
            cfg.routes.post(CategoriesHandler.PATH, CategoriesHandler::create);
            cfg.routes.get(ClassificationsHandler.PATH, ClassificationsHandler::list);
            cfg.routes.get(CurrenciesHandler.PATH, CurrenciesHandler::list);
            cfg.routes.post(TransactionsHandler.CREATE_PATH, TransactionsHandler::create);
            cfg.routes.get(TransactionsHandler.ITEM_PATH, TransactionsHandler::get);
            cfg.routes.put(TransactionsHandler.ITEM_PATH, TransactionsHandler::update);
            cfg.routes.delete(TransactionsHandler.ITEM_PATH, TransactionsHandler::delete);
          }
          cfg.routes.ws(
              WS_PATH,
              ws -> {
                ws.onConnect(
                    ctx -> {
                      ctx.enableAutomaticPings(PING_INTERVAL.toMillis(), TimeUnit.MILLISECONDS);
                      sockets.add(ctx);
                      windows.opened();
                    });
                ws.onClose(
                    ctx -> {
                      sockets.remove(ctx);
                      windows.closed();
                    });
              });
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

  /** Sends {@code message} to every connected window; one that cannot be reached is dropped. */
  private static void broadcast(Set<WsContext> sockets, Object message, Log log) {
    for (WsContext ctx : sockets) {
      try {
        ctx.send(message);
      } catch (RuntimeException e) {
        sockets.remove(ctx);
        log.event(Code.IMPORT_PROGRESS_FAILED).with(Field.EXCEPTION, e).emit();
      }
    }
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
