package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.Uid;
import io.github.seud0nym.moneyredux.server.imports.ImportService;
import io.github.seud0nym.moneyredux.server.standalone.Guard;
import io.javalin.Javalin;
import io.javalin.config.JavalinConfig;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.function.Consumer;
import org.eclipse.jetty.http.HttpFields;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.server.Request;

/**
 * The app as {@link ServerApp#create} makes it, for tests that are not about signing in. In server
 * mode someone is signed in: their session's cookie is added to every request as it arrives, the
 * WebSocket's upgrade included, so each still passes the real check. They may open every book that
 * is there at the start. Standalone is left as it is.
 */
public final class SignedInServer {

  static final String SUBJECT = "canary_signed_in_user";
  static final String NAME = "CANARY_Signed_In_User";

  private SignedInServer() {}

  public static Javalin create(
      Config config, Log log, WindowTracker windows, Guard guard, Consumer<JavalinConfig> extra) {
    return create(config, log, windows, guard, (BookHolder) null, Clock.systemUTC(), extra);
  }

  static Javalin create(
      Config config,
      Log log,
      WindowTracker windows,
      Guard guard,
      Book book,
      Consumer<JavalinConfig> extra) {
    return create(config, log, windows, guard, book, Clock.systemDefaultZone(), extra);
  }

  static Javalin create(
      Config config,
      Log log,
      WindowTracker windows,
      Guard guard,
      Book book,
      Clock clock,
      Consumer<JavalinConfig> extra) {
    return create(config, log, windows, guard, book, clock, null, extra);
  }

  static Javalin create(
      Config config,
      Log log,
      WindowTracker windows,
      Guard guard,
      Book book,
      Clock clock,
      ImportService imports,
      Consumer<JavalinConfig> extra) {
    BookHolder books = book == null ? null : BookHolder.of(book, imports);
    return create(config, log, windows, guard, books, clock, extra);
  }

  static Javalin create(
      Config config,
      Log log,
      WindowTracker windows,
      Guard guard,
      BookHolder book,
      Clock clock,
      Consumer<JavalinConfig> extra) {
    Books books = book == null ? null : Books.of(book);
    return create(config, log, windows, guard, books, clock, extra);
  }

  static Javalin create(
      Config config,
      Log log,
      WindowTracker windows,
      Guard guard,
      Books books,
      Clock clock,
      Consumer<JavalinConfig> extra) {
    if (config.mode() == Mode.STANDALONE) {
      return ServerApp.create(config, log, windows, guard, books, clock, extra);
    }
    SignIn signIn = signIn(log);
    UserAccounts.User user = new UserAccounts.User(SUBJECT, NAME, "id", Uid.next());
    String token = signIn.sessions().start(user);
    Javalin app =
        ServerApp.create(
            config,
            log,
            windows,
            guard,
            signIn,
            books,
            clock,
            cfg -> {
              cfg.jetty.modifyHttpConfiguration(
                  http -> http.addCustomizer((request, response) -> withCookie(request, token)));
              if (extra != null) {
                extra.accept(cfg);
              }
            });
    if (books != null && books.list() != null) {
      books
          .list()
          .add(books.list().books().stream().map(BookList.Listed::id).toList(), user.person());
    }
    return app;
  }

  /** A sign-in with no accounts, whose files are not kept. */
  private static SignIn signIn(Log log) {
    try {
      Path folder = Files.createTempDirectory("money-redux-signed-in");
      SignIn signIn = SignIn.open(folder, log);
      Files.delete(folder.resolve(SignIn.CODE_FILE));
      Files.delete(folder);
      return signIn;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static Request withCookie(Request request, String token) {
    HttpFields headers =
        HttpFields.build(request.getHeaders())
            .add(HttpHeader.COOKIE, "mr_session_" + Request.getLocalPort(request) + "=" + token);
    return new Request.Wrapper(request) {
      @Override
      public HttpFields getHeaders() {
        return headers;
      }
    };
  }
}
