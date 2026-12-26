package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.imports.ImportService;
import io.github.seud0nym.moneyredux.server.imports.ImportStatus;
import io.github.seud0nym.moneyredux.server.log.Code;
import io.github.seud0nym.moneyredux.server.log.Field;
import io.github.seud0nym.moneyredux.server.standalone.Guard;
import io.javalin.Javalin;
import io.javalin.config.JavalinConfig;
import io.javalin.config.Key;
import io.javalin.config.SizeUnit;
import io.javalin.http.Context;
import io.javalin.http.Handler;
import io.javalin.http.staticfiles.Location;
import io.javalin.openapi.plugin.OpenApiPlugin;
import io.javalin.websocket.WsContext;
import jakarta.servlet.ServletInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.jooq.DSLContext;

/** Builds the Javalin app: API routes, OpenAPI description, error mapping and the web UI. */
public final class ServerApp {

  static final Key<Mode> MODE = new Key<>("moneyredux.mode");

  /** The book the server serves, in whatever state it is; set only when one is given. */
  static final Key<BookHolder> BOOKS = new Key<>("moneyredux.books");

  /** Server mode's {@code allow-plain-secrets} (docs/schema-design.md D18.5). */
  static final Key<Boolean> PLAIN_SECRETS = new Key<>("moneyredux.plainSecrets");

  static final Key<Supplier<Integer>> ABOUT_SCHEMA_VERSION =
      new Key<>("moneyredux.aboutSchemaVersion");

  /** The clock "today" is read from: the system clock, or a fixed one in tests. */
  static final Key<Clock> CLOCK = new Key<>("moneyredux.clock");

  /** Sends a {@link ChangeMessage} to every window while the book is open. */
  static final Key<Consumer<ChangeMessage>> CHANGES = new Key<>("moneyredux.changes");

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

  /**
   * How often every window is sent {@link AliveMessage}. The web takes a socket with no message for
   * 7 seconds as dead ({@code SOCKET_SILENCE_MS} in {@code useImport.ts}): two may be late or lost.
   */
  static final Duration ALIVE_INTERVAL = Duration.ofSeconds(3);

  /** The largest upload accepted, in GB: the file's size is not known beforehand. */
  static final long MAX_UPLOAD_GB = 4;

  /** The largest backup made: a restore's upload, less room for the request's other parts. */
  static final long MAX_BACKUP_BYTES = MAX_UPLOAD_GB * 1024 * 1024 * 1024 - 1024 * 1024;

  private ServerApp() {}

  /** The most of a refused request's body that is received before the refusal is sent. */
  private static final int MAX_REFUSED_BODY_BYTES = 64 * 1024;

  /** The longest a refusal waits for that body, so a slow sender cannot hold a worker. */
  private static final long MAX_REFUSED_BODY_WAIT_NANOS = TimeUnit.SECONDS.toNanos(5);

  /**
   * Receives the body of a request that is being refused, if it is small and arrives soon. A
   * refusal can be decided on the headers alone; if the connection then closes before the body has
   * arrived, Windows resets it and the client loses the response (#407). Nothing of the body is
   * kept or used.
   */
  private static void receiveSmallBody(Context ctx) {
    long left = ctx.req().getContentLengthLong();
    if (left <= 0 || left > MAX_REFUSED_BODY_BYTES) {
      return;
    }
    long deadline = System.nanoTime() + MAX_REFUSED_BODY_WAIT_NANOS;
    byte[] discarded = new byte[4096];
    try {
      ServletInputStream in = ctx.req().getInputStream();
      while (left > 0 && !in.isFinished() && System.nanoTime() - deadline < 0) {
        // Read only what has arrived: a blocking read would have no total time limit.
        if (in.available() > 0) {
          int read = in.read(discarded);
          left -= Math.max(read, 0);
        } else {
          Thread.sleep(5);
        }
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (IOException | IllegalStateException e) {
      // The client has gone, or the body was already read as text: nothing is left to do.
    }
  }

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
   * when both a book and a service are given. The book is served as already unlocked.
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
    return create(
        config,
        log,
        windows,
        guard,
        book == null ? null : BookHolder.of(book, imports),
        clock,
        extra);
  }

  /** As below, with no sign-in: for standalone, as every method above is. */
  public static Javalin create(
      Config config,
      Log log,
      WindowTracker windows,
      Guard guard,
      BookHolder books,
      Clock clock,
      Consumer<JavalinConfig> extra) {
    return create(config, log, windows, guard, null, books, clock, extra);
  }

  /**
   * As above, with the book in whatever state it starts in (docs/schema-design.md D18.4): its own
   * routes ({@link BookHandler}) are served in every state, every other book route only while it is
   * unlocked (423 {@code BOOK_LOCKED} otherwise). Each change of state, and each import's progress,
   * is sent to every window connected to {@link #WS_PATH}; a window that connects is sent the
   * current state. With no holder, no book route is registered.
   *
   * @param signIn server mode's sign-in, which it cannot be served without; null in standalone
   */
  public static Javalin create(
      Config config,
      Log log,
      WindowTracker windows,
      Guard guard,
      SignIn signIn,
      BookHolder books,
      Clock clock,
      Consumer<JavalinConfig> extra) {
    if ((config.mode() == Mode.STANDALONE) != (guard != null)) {
      // Standalone without its checks would expose the API to every local user and web page.
      throw new IllegalArgumentException("standalone mode needs a guard, server mode none");
    }
    if ((config.mode() == Mode.SERVER) != (signIn != null)) {
      // Server mode without a sign-in would open the book to everyone on the network.
      throw new IllegalArgumentException("server mode needs a sign-in, standalone mode none");
    }
    if (books != null) {
      WarmUp.start(log);
    }
    byte[] index = readIndex();
    Set<WsContext> sockets = ConcurrentHashMap.newKeySet();
    Object bookMessages = new Object();
    // The book state last sent, under bookMessages: what a new window is sent first, and whether an
    // import's news may go out. Those two read it here, never from the holder: an import's news
    // comes from its worker, which a lock waits for while it holds the book's write lock.
    BookStatus[] shown = {books == null ? null : books.status()};
    // A data change goes out only while the book is open, as an import's news does: a window that
    // shows the unlock screen holds no book data to refresh.
    Consumer<ChangeMessage> tell =
        message -> {
          synchronized (bookMessages) {
            if (shown[0] != null && shown[0].state() == BookState.UNLOCKED) {
              broadcast(sockets, message, log, Code.CHANGE_BROADCAST_FAILED);
            }
          }
        };
    AutoEnter autoEnter = new AutoEnter(clock, log, tell);
    if (books != null) {
      // Each book message is the state as it is when sent, under one monitor with a new window's
      // first message: whichever order they race in, the last a window gets is the current state.
      books.onChange(
          status -> {
            synchronized (bookMessages) {
              shown[0] = books.status();
              broadcast(sockets, BookHandler.BookMessage.of(shown[0]), log);
            }
          });
      if (books.importsEnabled()) {
        // The import brought Money's bills. Before the windows are told, as they then read again.
        books.onImportChange(
            status -> {
              if (ImportStatus.DONE.equals(status.state())) {
                autoEnter.askAgain();
              }
            });
        // Only while the book is open, or while an import is making it (its news is then states and
        // codes only): news of an import that ends as the book locks would put
        // book data in windows that show the unlock screen.
        books.onImportChange(
            status -> {
              synchronized (bookMessages) {
                BookState now = shown[0].state();
                if (now == BookState.UNLOCKED || now == BookState.NO_BOOK) {
                  broadcast(sockets, ImportHandler.ImportMessage.of(status), log);
                  if (shown[0].newBook() && ImportStatus.DONE.equals(status.state())) {
                    // The import made the book row. Not from the holder: see above.
                    shown[0] = shown[0].named();
                    broadcast(sockets, BookHandler.BookMessage.of(shown[0]), log);
                  }
                }
              }
            });
      }
    }
    Consumer<ChangeMessage> changes =
        message -> {
          // A bill made automatic or due, or an account opened again, may now be entered.
          if (ChangeMessage.SCHEDULE.equals(message.entity())
              || ChangeMessage.ACCOUNT.equals(message.entity())) {
            autoEnter.askAgain();
          }
          tell.accept(message);
        };
    return Javalin.create(
        cfg -> {
          cfg.startup.showJavalinBanner = false;
          cfg.appData(MODE, config.mode());
          cfg.appData(PLAIN_SECRETS, config.allowPlainSecrets());
          cfg.appData(CLOCK, clock);
          cfg.appData(CHANGES, changes);
          cfg.appData(ABOUT_SCHEMA_VERSION, () -> books == null ? null : books.schemaVersion());

          keepTelling(cfg, sockets, signIn, log);

          cfg.registerPlugin(
              new OpenApiPlugin(openApi -> openApi.withDocumentationPath(OPENAPI_PATH)));

          if (books != null && books.importsEnabled()) {
            // An upload larger than memory is spooled here, not to the system temp folder; the
            // server deletes it when the request ends.
            cfg.jetty.multipartConfig.cacheDirectory(books.spoolDir().toString());
            cfg.jetty.multipartConfig.maxFileSize(MAX_UPLOAD_GB, SizeUnit.GB);
            cfg.jetty.multipartConfig.maxTotalRequestSize(MAX_UPLOAD_GB, SizeUnit.GB);
          }

          // Before the guard, so that what it refuses is not stored either.
          cfg.routes.before(ServerApp::noStore);
          cfg.routes.wsBeforeUpgrade(ServerApp::noStore);

          if (guard != null) {
            guard.install(cfg);
          } else {
            // Only the household network is served, and of it only who has signed in.
            new ServerGuard(config.access()).install(cfg);
            signIn.install(cfg);
            // After the last request: a change to the accounts may still need to reach the disk.
            cfg.events.serverStopped(signIn::syncAccounts);
          }
          new WebBuildGuard(BuildInfo.current().commit()).install(cfg);
          if (signIn != null) {
            SignInHandler.install(cfg, signIn, books, log);
          }
          cfg.routes.get(HealthHandler.PATH, HealthHandler::get);
          cfg.routes.get(AboutHandler.PATH, AboutHandler::get);
          if (books != null) {
            cfg.appData(BOOKS, books);
            BookHandler.install(cfg);
            if (books.list() != null) {
              cfg.routes.get(BooksHandler.PATH, BooksHandler::list);
            }
            cfg.routes.get(NewBookHandler.PATH, open(books, autoEnter, NewBookHandler::info));
            // Not under the book's read lock: it takes the write lock.
            cfg.routes.post(NewBookHandler.PATH, NewBookHandler::create);
            // Every route below reads the book: served only while it is unlocked. The import is
            // also served while there is no book, which it then makes (D18.10).
            if (books.importsEnabled()) {
              cfg.routes.get(
                  ImportHandler.PATH, ctx -> books.serveImport(ctx, ImportHandler::info));
              cfg.routes.post(
                  ImportHandler.PATH, ctx -> books.serveImport(ctx, ImportHandler::start));
            }
            cfg.routes.get(
                AccountsHandler.LIST_PATH, open(books, autoEnter, AccountsHandler::list));
            cfg.routes.post(
                AccountsHandler.LIST_PATH, open(books, autoEnter, AccountsHandler::create));
            cfg.routes.get(AccountsHandler.ITEM_PATH, open(books, autoEnter, AccountsHandler::get));
            cfg.routes.put(
                AccountsHandler.ITEM_PATH, open(books, autoEnter, AccountsHandler::update));
            cfg.routes.get(SettingsHandler.PATH, open(books, autoEnter, SettingsHandler::get));
            cfg.routes.put(SettingsHandler.PATH, open(books, autoEnter, SettingsHandler::put));
            cfg.routes.get(RegisterHandler.PATH, open(books, autoEnter, RegisterHandler::get));
            cfg.routes.get(
                StatementsHandler.LIST_PATH, open(books, autoEnter, StatementsHandler::list));
            cfg.routes.post(
                StatementsHandler.LIST_PATH, open(books, autoEnter, StatementsHandler::start));
            cfg.routes.get(
                StatementsHandler.ITEM_PATH, open(books, autoEnter, StatementsHandler::get));
            cfg.routes.put(
                StatementsHandler.ITEM_PATH, open(books, autoEnter, StatementsHandler::update));
            cfg.routes.delete(
                StatementsHandler.ITEM_PATH, open(books, autoEnter, StatementsHandler::delete));
            cfg.routes.post(
                StatementsHandler.TICKS_PATH, open(books, autoEnter, StatementsHandler::ticks));
            cfg.routes.post(
                StatementsHandler.AUTO_BALANCE_PATH,
                open(books, autoEnter, StatementsHandler::autoBalance));
            cfg.routes.post(
                StatementsHandler.ADJUSTMENT_PATH,
                open(books, autoEnter, StatementsHandler::adjust));
            cfg.routes.post(
                StatementsHandler.FINISH_PATH, open(books, autoEnter, StatementsHandler::finish));
            cfg.routes.get(
                StatementsHandler.PAYMENT_PATH, open(books, autoEnter, StatementsHandler::payment));
            cfg.routes.get(BillsHandler.LIST_PATH, open(books, autoEnter, BillsHandler::list));
            cfg.routes.post(BillsHandler.ENTER_PATH, open(books, autoEnter, BillsHandler::enter));
            cfg.routes.post(BillsHandler.SKIP_PATH, open(books, autoEnter, BillsHandler::skip));
            cfg.routes.post(
                SchedulesHandler.LIST_PATH, open(books, autoEnter, SchedulesHandler::create));
            cfg.routes.get(
                SchedulesHandler.ITEM_PATH, open(books, autoEnter, SchedulesHandler::get));
            cfg.routes.put(
                SchedulesHandler.ITEM_PATH, open(books, autoEnter, SchedulesHandler::update));
            cfg.routes.delete(
                SchedulesHandler.ITEM_PATH, open(books, autoEnter, SchedulesHandler::delete));
            cfg.routes.post(
                SchedulesHandler.END_PATH, open(books, autoEnter, SchedulesHandler::end));
            cfg.routes.put(
                SchedulesHandler.EXCEPTION_PATH,
                open(books, autoEnter, SchedulesHandler::putException));
            cfg.routes.delete(
                SchedulesHandler.EXCEPTION_PATH,
                open(books, autoEnter, SchedulesHandler::deleteException));
            cfg.routes.get(
                ScheduleDatesHandler.PATH, open(books, autoEnter, ScheduleDatesHandler::get));
            cfg.routes.get(ForecastHandler.PATH, open(books, autoEnter, ForecastHandler::get));
            cfg.routes.get(SpendingHandler.PATH, open(books, autoEnter, SpendingHandler::get));
            cfg.routes.get(
                InvestmentsHandler.LIST_PATH, open(books, autoEnter, InvestmentsHandler::list));
            cfg.routes.get(PortfolioHandler.PATH, open(books, autoEnter, PortfolioHandler::get));
            cfg.routes.post(
                InvestmentsHandler.PRICES_PATH,
                open(books, autoEnter, InvestmentsHandler::putPrice));
            cfg.routes.post(
                InvestmentsHandler.VALUATIONS_PATH,
                open(books, autoEnter, InvestmentsHandler::createValuation));
            cfg.routes.get(
                SecuritiesHandler.LIST_PATH, open(books, autoEnter, SecuritiesHandler::list));
            cfg.routes.post(
                SecuritiesHandler.LIST_PATH, open(books, autoEnter, SecuritiesHandler::create));
            cfg.routes.get(
                SecuritiesHandler.ITEM_PATH, open(books, autoEnter, SecuritiesHandler::get));
            cfg.routes.put(
                SecuritiesHandler.ITEM_PATH, open(books, autoEnter, SecuritiesHandler::update));
            cfg.routes.delete(
                SecuritiesHandler.ITEM_PATH, open(books, autoEnter, SecuritiesHandler::delete));
            cfg.routes.get(PayeesHandler.PATH, open(books, autoEnter, PayeesHandler::list));
            cfg.routes.post(PayeesHandler.PATH, open(books, autoEnter, PayeesHandler::create));
            // Before ITEM_PATH, which would otherwise take "letters" for a uid.
            cfg.routes.get(
                PayeesHandler.LETTERS_PATH, open(books, autoEnter, PayeesHandler::letters));
            cfg.routes.get(PayeesHandler.LAST_PATH, open(books, autoEnter, PayeesHandler::last));
            cfg.routes.get(PayeesHandler.ITEM_PATH, open(books, autoEnter, PayeesHandler::get));
            cfg.routes.put(PayeesHandler.ITEM_PATH, open(books, autoEnter, PayeesHandler::update));
            cfg.routes.post(PayeesHandler.MERGE_PATH, open(books, autoEnter, PayeesHandler::merge));
            cfg.routes.get(
                CategoriesHandler.ITEM_PATH, open(books, autoEnter, CategoriesHandler::get));
            cfg.routes.put(
                CategoriesHandler.ITEM_PATH, open(books, autoEnter, CategoriesHandler::update));
            cfg.routes.post(
                CategoriesHandler.MOVE_PATH, open(books, autoEnter, CategoriesHandler::move));
            cfg.routes.post(
                CategoriesHandler.MERGE_PATH, open(books, autoEnter, CategoriesHandler::merge));
            cfg.routes.get(CategoriesHandler.PATH, open(books, autoEnter, CategoriesHandler::list));
            cfg.routes.post(
                CategoriesHandler.PATH, open(books, autoEnter, CategoriesHandler::create));
            cfg.routes.get(
                ClassificationsHandler.PATH, open(books, autoEnter, ClassificationsHandler::list));
            cfg.routes.post(
                ClassificationsHandler.VALUES_PATH,
                open(books, autoEnter, ClassificationsHandler::createValue));
            cfg.routes.get(CurrenciesHandler.PATH, open(books, autoEnter, CurrenciesHandler::list));
            cfg.routes.post(
                TransactionsHandler.CREATE_PATH,
                open(books, autoEnter, TransactionsHandler::create));
            cfg.routes.get(
                TransactionsHandler.ITEM_PATH, open(books, autoEnter, TransactionsHandler::get));
            cfg.routes.put(
                TransactionsHandler.ITEM_PATH, open(books, autoEnter, TransactionsHandler::update));
            cfg.routes.delete(
                TransactionsHandler.ITEM_PATH, open(books, autoEnter, TransactionsHandler::delete));
          }
          cfg.routes.ws(
              WS_PATH,
              ws -> {
                ws.onConnect(
                    ctx -> {
                      ctx.enableAutomaticPings(PING_INTERVAL.toMillis(), TimeUnit.MILLISECONDS);
                      windows.opened();
                      if (signIn != null && !holdSocket(ctx, signIn, sockets, log)) {
                        // The session ended as the socket opened: it is sent nothing.
                        return;
                      }
                      if (books == null) {
                        sockets.add(ctx);
                        return;
                      }
                      synchronized (bookMessages) {
                        // The state only: while locked, no book data goes over the socket. Before
                        // the window is one of those told anything else, so it comes first.
                        try {
                          ctx.send(BookHandler.BookMessage.of(shown[0]));
                        } catch (RuntimeException e) {
                          log.event(Code.IMPORT_PROGRESS_FAILED).with(Field.EXCEPTION, e).emit();
                        }
                        sockets.add(ctx);
                      }
                    });
                ws.onClose(
                    ctx -> {
                      sockets.remove(ctx);
                      if (signIn != null) {
                        releaseSocket(ctx, signIn);
                      }
                      windows.closed();
                    });
              });
          if (extra != null) {
            extra.accept(cfg);
          }

          cfg.routes.exception(
              ApiException.class,
              (e, ctx) -> {
                receiveSmallBody(ctx);
                ctx.status(e.status()).json(new ErrorBody(e.code().name(), e.params()));
              });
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

  /**
   * API responses carry transactions and balances, so no browser may write one to its disk cache
   * (docs/schema-design.md D18). The static UI keeps its own caching.
   */
  private static void noStore(Context ctx) {
    if (ctx.path().startsWith(API_PREFIX)) {
      ctx.header("Cache-Control", "no-store");
    }
  }

  /**
   * A book route: run only while the book is unlocked, with the book held open throughout, and once
   * the automatic bills that are due have been entered. The list of books notes who used it.
   */
  private static Handler open(BookHolder books, AutoEnter autoEnter, Handler handler) {
    return ctx ->
        books.serve(
            ctx,
            c -> {
              if (books.list() != null) {
                books.refreshList();
                books.list().usedBy(SignIn.subject(c));
              }
              autoEnter.beforeRequest(
                  c.attribute(BookHolder.BOOK_ATTR), c.attribute(BookHolder.IMPORTS_ATTR));
              handler.handle(c);
            });
  }

  /** The open book's jOOQ context, inside a book route. */
  static DSLContext dsl(Context ctx) {
    Book book = ctx.attribute(BookHolder.BOOK_ATTR);
    if (book == null) {
      throw new IllegalStateException("not a book route");
    }
    return book.dsl();
  }

  /** Tells every window that a request changed a row; call once the change is committed. */
  static void changed(Context ctx, String entity, String uid, String action) {
    ctx.appData(CHANGES).accept(ChangeMessage.of(entity, uid, action));
  }

  /** The open book's import service, inside an import route. */
  static ImportService imports(Context ctx) {
    ImportService service = ctx.attribute(BookHolder.IMPORTS_ATTR);
    if (service == null) {
      throw new IllegalStateException("not an import route");
    }
    return service;
  }

  /**
   * While the server runs, sends every window {@link AliveMessage} each {@link #ALIVE_INTERVAL},
   * but first ends the sessions whose time is up, with their sockets. Not under the monitor of the
   * book's messages: a change of state that waits must not make every window believe that its
   * connection is dead.
   */
  private static void keepTelling(
      JavalinConfig cfg, Set<WsContext> sockets, SignIn signIn, Log log) {
    ScheduledExecutorService timer =
        Executors.newSingleThreadScheduledExecutor(
            r -> {
              Thread t = new Thread(r, "window-alive");
              t.setDaemon(true);
              return t;
            });
    long every = ALIVE_INTERVAL.toMillis();
    cfg.events.serverStarted(
        () ->
            timer.scheduleAtFixedRate(
                () -> {
                  if (signIn != null) {
                    signIn.sessions().sweep();
                  }
                  broadcast(sockets, AliveMessage.ALIVE, log, Code.CHANGE_BROADCAST_FAILED);
                },
                every,
                every,
                TimeUnit.MILLISECONDS));
    cfg.events.serverStopping(timer::shutdownNow);
  }

  /** The socket attribute that holds what closes the socket when its session ends. */
  private static final String CLOSER_ATTR = "moneyredux.closer";

  /**
   * Ties a socket to the session that opened it: when the session ends, the socket is sent nothing
   * more and is closed with {@link SignIn#SOCKET_SESSION_ENDED}. Its pings do not keep the session
   * alive: only requests do.
   *
   * @return false if the session has ended already; the socket is closed
   */
  private static boolean holdSocket(WsContext ctx, SignIn signIn, Set<WsContext> sockets, Log log) {
    Runnable closer =
        () -> {
          sockets.remove(ctx);
          try {
            ctx.closeSession(SignIn.SOCKET_SESSION_ENDED, "");
          } catch (RuntimeException e) {
            log.event(Code.SIGN_IN_SOCKET_CLOSE_FAILED).with(Field.EXCEPTION, e).emit();
          }
        };
    ctx.attribute(CLOSER_ATTR, closer);
    if (signIn.sessions().onEnd(SignIn.session(ctx.attributeMap()), closer)) {
      return true;
    }
    closer.run();
    return false;
  }

  private static void releaseSocket(WsContext ctx, SignIn signIn) {
    Runnable closer = ctx.attribute(CLOSER_ATTR);
    if (closer != null) {
      signIn.sessions().forget(SignIn.session(ctx.attributeMap()), closer);
    }
  }

  /** Sends {@code message} to every connected window; one that cannot be reached is dropped. */
  private static void broadcast(Set<WsContext> sockets, Object message, Log log) {
    broadcast(sockets, message, log, Code.IMPORT_PROGRESS_FAILED);
  }

  /** As above, logging a window that cannot be reached under {@code failed}. */
  private static void broadcast(Set<WsContext> sockets, Object message, Log log, Code failed) {
    for (WsContext ctx : sockets) {
      try {
        ctx.send(message);
      } catch (RuntimeException e) {
        sockets.remove(ctx);
        log.event(failed).with(Field.EXCEPTION, e).emit();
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
