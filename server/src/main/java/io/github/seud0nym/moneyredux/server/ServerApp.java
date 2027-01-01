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
import io.javalin.http.Context;
import io.javalin.http.Handler;
import io.javalin.http.HandlerType;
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
import java.util.function.Function;
import org.eclipse.jetty.ee10.servlet.HttpInput;
import org.jooq.DSLContext;

/** Builds the Javalin app: API routes, OpenAPI description, error mapping and the web UI. */
public final class ServerApp {

  static final Key<Mode> MODE = new Key<>("moneyredux.mode");

  /** The books the server serves, in whatever state they are; set only when any are given. */
  static final Key<Books> BOOKS = new Key<>("moneyredux.books");

  /** Server mode's {@code allow-plain-secrets} (docs/schema-design.md D18.5). */
  static final Key<Boolean> PLAIN_SECRETS = new Key<>("moneyredux.plainSecrets");

  /** The schema version of the book a request names; null if there is none, or it is not open. */
  static final Key<Function<Context, Integer>> ABOUT_SCHEMA_VERSION =
      new Key<>("moneyredux.aboutSchemaVersion");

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

  /** The most of a request's unread body that is received before the answer is sent. */
  private static final int MAX_UNREAD_BODY_BYTES = 64 * 1024;

  /** The longest an answer waits for that body, so a slow sender cannot hold a worker. */
  private static final long MAX_UNREAD_BODY_WAIT_NANOS = TimeUnit.SECONDS.toNanos(5);

  /**
   * Receives what is left of a request's body, if it is small and arrives soon. An answer can be
   * decided before the body has arrived: a refusal on the headers alone, a path that has no route,
   * or a handler that takes no body. If the connection then closes, Windows resets it when the body
   * arrives and the client loses the answer (#407, #670). So this runs after every request, however
   * it was answered, and before the answer is sent. Nothing of the body is kept or used.
   */
  private static void receiveSmallBody(Context ctx) {
    long left = ctx.req().getContentLengthLong();
    if (left <= 0 || left > MAX_UNREAD_BODY_BYTES) {
      return;
    }
    long deadline = System.nanoTime() + MAX_UNREAD_BODY_WAIT_NANOS;
    byte[] discarded = new byte[4096];
    try {
      ServletInputStream in = ctx.req().getInputStream();
      while (left > 0 && !in.isFinished() && System.nanoTime() - deadline < 0) {
        // Read only what has arrived: a blocking read would have no total time limit. The end
        // of a body counts as arrived but not as available, and is left unread by a form's parser.
        if (in.available() > 0 || (in instanceof HttpInput input && input.hasContent())) {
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

  /** As above, with every book the app serves. */
  public static Javalin create(
      Config config,
      Log log,
      WindowTracker windows,
      Guard guard,
      Books books,
      Clock clock,
      Consumer<JavalinConfig> extra) {
    return create(config, log, windows, guard, null, books, clock, extra);
  }

  /** As below, over one book that the caller has opened. */
  public static Javalin create(
      Config config,
      Log log,
      WindowTracker windows,
      Guard guard,
      SignIn signIn,
      BookHolder book,
      Clock clock,
      Consumer<JavalinConfig> extra) {
    return create(
        config, log, windows, guard, signIn, book == null ? null : Books.of(book), clock, extra);
  }

  /**
   * As above, with every book in whatever state it starts in (docs/schema-design.md D18.4): a
   * book's own routes ({@link BookHandler}) are served in every state, every other book route only
   * while it is unlocked (423 {@code BOOK_LOCKED} otherwise). A request says which book it is for
   * ({@link Books#HEADER}), and so does a window that connects to {@link #WS_PATH}: it is sent that
   * book's current state, then each change of state and each import's progress. With no books, no
   * book route is registered.
   *
   * @param signIn server mode's sign-in, which it cannot be served without; null in standalone
   */
  public static Javalin create(
      Config config,
      Log log,
      WindowTracker windows,
      Guard guard,
      SignIn signIn,
      Books books,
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
    // Every window, whichever book it shows, or none: each is told that its connection is alive.
    Set<WsContext> sockets = ConcurrentHashMap.newKeySet();
    if (books != null) {
      books.connect(clock, log);
    }
    if (signIn != null) {
      signIn.keepListsOf(books);
    }
    return Javalin.create(
        cfg -> {
          cfg.startup.showJavalinBanner = false;
          cfg.appData(MODE, config.mode());
          cfg.appData(PLAIN_SECRETS, config.allowPlainSecrets());
          cfg.appData(CLOCK, clock);
          cfg.appData(ABOUT_SCHEMA_VERSION, ctx -> books == null ? null : books.schemaVersion(ctx));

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
          cfg.routes.after(ServerApp::receiveSmallBody);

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
          if (books != null) {
            // Here, where a book that is not there can still be answered with an error; and after
            // the checks, so that only who may ask learns it.
            cfg.routes.wsBeforeUpgrade(
                ctx -> {
                  if (ctx.path().equals(WS_PATH)) {
                    ctx.attribute(SERVED_ATTR, books.ofSocket(ctx));
                  }
                });
          }
          if (signIn != null) {
            SignInHandler.install(cfg, signIn, books, log);
          }
          cfg.routes.get(HealthHandler.PATH, HealthHandler::get);
          cfg.routes.get(SessionCheckHandler.PATH, SessionCheckHandler::get);
          cfg.routes.get(AboutHandler.PATH, AboutHandler::get);
          if (books != null) {
            cfg.appData(BOOKS, books);
            BookHandler.install(cfg);
            if (books.list() != null) {
              cfg.routes.get(BooksHandler.PATH, ctx -> BooksHandler.list(ctx, signIn));
              cfg.routes.post(BooksHandler.PATH, BooksHandler::add);
              cfg.routes.post(BooksHandler.CANCEL_PATH, BooksHandler::cancel);
              if (signIn != null) {
                BookPeopleHandler.install(cfg, signIn);
              }
              if (books.isStandalone()) {
                // On a server every book is open, to whoever is on its list.
                cfg.routes.post(BooksHandler.OPEN_PATH, BooksHandler::open);
                // There, only the operator could put it on the list again.
                cfg.routes.post(BooksHandler.FORGET_PATH, BooksHandler::forget);
                // Only here does the user sit at the machine whose files these are.
                FileChoicesHandler.install(cfg);
                ChosenBooksHandler.install(cfg);
              }
              cfg.routes.post(BooksHandler.CLOSE_PATH, BooksHandler::close);
              cfg.routes.get(BooksHandler.DELETION_PATH, ctx -> BooksHandler.deletion(ctx, signIn));
              cfg.routes.post(
                  BooksHandler.DELETE_PATH,
                  BookHandler.masked(ctx -> BooksHandler.delete(ctx, signIn)));
            }
            cfg.routes.put(BooksHandler.NAME_PATH, open(BooksHandler::rename));
            cfg.routes.get(NewBookHandler.PATH, open(NewBookHandler::info));
            // Not under the book's read lock: it takes the write lock.
            cfg.routes.post(NewBookHandler.PATH, forBook(NewBookHandler::create));
            // Every route below reads the book: served only while it is unlocked. The import is
            // also served while there is no book, which it then makes (D18.10).
            if (books.importsEnabled()) {
              cfg.routes.get(
                  ImportHandler.PATH,
                  ctx -> book(ctx).holder().serveImport(ctx, ImportHandler::info));
              cfg.routes.post(
                  ImportHandler.PATH,
                  ctx -> book(ctx).holder().serveImport(ctx, ImportHandler::start));
            }
            cfg.routes.get(AccountsHandler.LIST_PATH, open(AccountsHandler::list));
            cfg.routes.post(AccountsHandler.LIST_PATH, open(AccountsHandler::create));
            cfg.routes.get(AccountsHandler.ITEM_PATH, open(AccountsHandler::get));
            cfg.routes.put(AccountsHandler.ITEM_PATH, open(AccountsHandler::update));
            cfg.routes.get(
                AccountsHandler.TRANSFER_TARGETS_PATH, open(AccountsHandler::transferTargets));
            cfg.routes.get(AccountNumbersHandler.NUMBER_PATH, open(AccountNumbersHandler::reveal));
            cfg.routes.get(AccountNumbersHandler.SETTING_PATH, open(AccountNumbersHandler::get));
            cfg.routes.put(AccountNumbersHandler.SETTING_PATH, open(AccountNumbersHandler::put));
            cfg.routes.get(SettingsHandler.PATH, open(SettingsHandler::get));
            cfg.routes.put(SettingsHandler.PATH, open(SettingsHandler::put));
            cfg.routes.get(RegisterHandler.PATH, open(RegisterHandler::get));
            cfg.routes.get(InvestmentTxnsHandler.PATH, open(InvestmentTxnsHandler::get));
            cfg.routes.post(InvestmentTxnsHandler.PATH, open(InvestmentTxnHandler::create));
            cfg.routes.get(InvestmentTxnHandler.ITEM_PATH, open(InvestmentTxnHandler::get));
            cfg.routes.put(InvestmentTxnHandler.ITEM_PATH, open(InvestmentTxnHandler::update));
            cfg.routes.delete(InvestmentTxnHandler.ITEM_PATH, open(InvestmentTxnHandler::delete));
            cfg.routes.get(StatementsHandler.LIST_PATH, open(StatementsHandler::list));
            cfg.routes.post(StatementsHandler.LIST_PATH, open(StatementsHandler::start));
            cfg.routes.get(StatementsHandler.ITEM_PATH, open(StatementsHandler::get));
            cfg.routes.put(StatementsHandler.ITEM_PATH, open(StatementsHandler::update));
            cfg.routes.delete(StatementsHandler.ITEM_PATH, open(StatementsHandler::delete));
            cfg.routes.post(StatementsHandler.TICKS_PATH, open(StatementsHandler::ticks));
            cfg.routes.post(
                StatementsHandler.AUTO_BALANCE_PATH, open(StatementsHandler::autoBalance));
            cfg.routes.post(StatementsHandler.ADJUSTMENT_PATH, open(StatementsHandler::adjust));
            cfg.routes.post(StatementsHandler.FINISH_PATH, open(StatementsHandler::finish));
            cfg.routes.get(StatementsHandler.PAYMENT_PATH, open(StatementsHandler::payment));
            cfg.routes.get(BillsHandler.LIST_PATH, open(BillsHandler::list));
            cfg.routes.post(BillsHandler.ENTER_PATH, open(BillsHandler::enter));
            cfg.routes.post(BillsHandler.SKIP_PATH, open(BillsHandler::skip));
            cfg.routes.post(SchedulesHandler.LIST_PATH, open(SchedulesHandler::create));
            cfg.routes.get(SchedulesHandler.ITEM_PATH, open(SchedulesHandler::get));
            cfg.routes.put(SchedulesHandler.ITEM_PATH, open(SchedulesHandler::update));
            cfg.routes.delete(SchedulesHandler.ITEM_PATH, open(SchedulesHandler::delete));
            cfg.routes.post(SchedulesHandler.END_PATH, open(SchedulesHandler::end));
            cfg.routes.put(SchedulesHandler.EXCEPTION_PATH, open(SchedulesHandler::putException));
            cfg.routes.delete(
                SchedulesHandler.EXCEPTION_PATH, open(SchedulesHandler::deleteException));
            cfg.routes.get(ScheduleDatesHandler.PATH, open(ScheduleDatesHandler::get));
            cfg.routes.get(ForecastHandler.PATH, open(ForecastHandler::get));
            cfg.routes.get(SpendingHandler.PATH, open(SpendingHandler::get));
            cfg.routes.get(InvestmentsHandler.LIST_PATH, open(InvestmentsHandler::list));
            cfg.routes.get(PortfolioHandler.PATH, open(PortfolioHandler::get));
            cfg.routes.post(InvestmentsHandler.PRICES_PATH, open(InvestmentsHandler::putPrice));
            cfg.routes.post(
                InvestmentsHandler.VALUATIONS_PATH, open(InvestmentsHandler::createValuation));
            cfg.routes.get(SecuritiesHandler.LIST_PATH, open(SecuritiesHandler::list));
            cfg.routes.post(SecuritiesHandler.LIST_PATH, open(SecuritiesHandler::create));
            cfg.routes.get(SecuritiesHandler.ITEM_PATH, open(SecuritiesHandler::get));
            cfg.routes.put(SecuritiesHandler.ITEM_PATH, open(SecuritiesHandler::update));
            cfg.routes.delete(SecuritiesHandler.ITEM_PATH, open(SecuritiesHandler::delete));
            cfg.routes.get(PayeesHandler.PATH, open(PayeesHandler::list));
            cfg.routes.post(PayeesHandler.PATH, open(PayeesHandler::create));
            // Before ITEM_PATH, which would otherwise take "letters" for a uid.
            cfg.routes.get(PayeesHandler.LETTERS_PATH, open(PayeesHandler::letters));
            cfg.routes.get(PayeesHandler.LAST_PATH, open(PayeesHandler::last));
            cfg.routes.get(PayeesHandler.ITEM_PATH, open(PayeesHandler::get));
            cfg.routes.put(PayeesHandler.ITEM_PATH, open(PayeesHandler::update));
            cfg.routes.post(PayeesHandler.MERGE_PATH, open(PayeesHandler::merge));
            cfg.routes.get(CategoriesHandler.ITEM_PATH, open(CategoriesHandler::get));
            cfg.routes.put(CategoriesHandler.ITEM_PATH, open(CategoriesHandler::update));
            cfg.routes.post(CategoriesHandler.MOVE_PATH, open(CategoriesHandler::move));
            cfg.routes.post(CategoriesHandler.MERGE_PATH, open(CategoriesHandler::merge));
            cfg.routes.get(CategoriesHandler.PATH, open(CategoriesHandler::list));
            cfg.routes.post(CategoriesHandler.PATH, open(CategoriesHandler::create));
            cfg.routes.get(ClassificationsHandler.PATH, open(ClassificationsHandler::list));
            cfg.routes.post(
                ClassificationsHandler.VALUES_PATH, open(ClassificationsHandler::createValue));
            cfg.routes.get(CurrenciesHandler.PATH, open(CurrenciesHandler::list));
            cfg.routes.post(TransactionsHandler.CREATE_PATH, open(TransactionsHandler::create));
            cfg.routes.get(TransactionsHandler.ITEM_PATH, open(TransactionsHandler::get));
            cfg.routes.put(TransactionsHandler.ITEM_PATH, open(TransactionsHandler::update));
            cfg.routes.delete(TransactionsHandler.ITEM_PATH, open(TransactionsHandler::delete));
            cfg.routes.post(TransactionsHandler.MOVE_PATH, open(TransactionsHandler::move));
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
                      ServedBook book = ctx.attribute(SERVED_ATTR);
                      if (book != null) {
                        book.windows().add(ctx);
                      }
                      sockets.add(ctx);
                    });
                ws.onClose(
                    ctx -> {
                      dropSocket(ctx, sockets);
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
  private static Handler open(Handler handler) {
    return ctx -> {
      ServedBook book = book(ctx);
      BookHolder holder = book.holder();
      holder.serve(
          ctx,
          c -> {
            if (holder.list() != null) {
              holder.refreshList();
              holder.list().usedBy(SignIn.subject(c), book.id());
            }
            book.windows()
                .beforeRequest(
                    c.attribute(BookHolder.BOOK_ATTR), c.attribute(BookHolder.IMPORTS_ATTR));
            if (c.method() == HandlerType.GET || c.method() == HandlerType.HEAD) {
              handler.handle(c);
            } else {
              // Counted, so that a window that was not connected learns it missed a change.
              book.windows().writing(() -> handler.handle(c));
            }
          });
    };
  }

  /**
   * A route of a book, in whatever state it is: refused before anything else if whoever is signed
   * in may not open the book, so that it is answered as one that does not exist.
   */
  static Handler forBook(Handler handler) {
    return ctx -> {
      book(ctx);
      handler.handle(ctx);
    };
  }

  /** The context attribute that holds the {@link ServedBook} a request or a socket is for. */
  private static final String SERVED_ATTR = "moneyredux.served";

  /**
   * The book a request is for, whether or not it is open; one that whoever is signed in may open.
   *
   * @throws ApiException 404 {@code NOT_FOUND} or 400 {@code BOOK_NOT_NAMED}, as {@link Books#of}
   */
  static ServedBook book(Context ctx) {
    ServedBook book = ctx.attribute(SERVED_ATTR);
    if (book == null) {
      book = ctx.appData(BOOKS).of(ctx);
      ctx.attribute(SERVED_ATTR, book);
    }
    return book;
  }

  /** The open book's jOOQ context, inside a book route. */
  static DSLContext dsl(Context ctx) {
    Book book = ctx.attribute(BookHolder.BOOK_ATTR);
    if (book == null) {
      throw new IllegalStateException("not a book route");
    }
    return book.dsl();
  }

  /** Tells the book's windows that a request changed a row; call once the change is committed. */
  static void changed(Context ctx, String entity, String uid, String action) {
    book(ctx).windows().changed(ChangeMessage.of(entity, uid, action));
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
                  BookWindows.broadcast(
                      sockets, AliveMessage.ALIVE, log, Code.CHANGE_BROADCAST_FAILED);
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
          dropSocket(ctx, sockets);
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

  /** Sends the window nothing more. */
  private static void dropSocket(WsContext ctx, Set<WsContext> sockets) {
    sockets.remove(ctx);
    ServedBook book = ctx.attribute(SERVED_ATTR);
    if (book != null) {
      book.windows().remove(ctx);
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
