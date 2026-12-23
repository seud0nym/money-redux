package io.github.seud0nym.moneyredux.server;

import io.javalin.config.JavalinConfig;
import io.javalin.http.Context;
import java.util.Map;

/**
 * Refuses a write from a web app built from another version than this server (issue #358), such as
 * a tab left open while the server was upgraded: a {@code PUT} replaces every editable field, so
 * the old app would clear each field it does not know. The rules are in {@code server/README.md},
 * Web app version.
 */
final class WebBuildGuard {

  /** The commit the web app was built from, which it sends with every request. */
  static final String HEADER = "X-MoneyRedux-Build";

  /** What the web app sends from Vite's dev server, whose code is always current. */
  static final String DEV = "dev";

  private final String build;

  /**
   * @param build this server's {@link BuildInfo#commit()}. A build without a git checkout has
   *     {@code unknown}, and so does the web app built with it.
   */
  WebBuildGuard(String build) {
    this.build = build;
  }

  /** Adds the check to the app; after the access checks, so that what they refuse stays theirs. */
  void install(JavalinConfig cfg) {
    cfg.routes.before(this::check);
  }

  private void check(Context ctx) {
    // Lock now sends no data, and must close the book from any window.
    if (ServerGuard.SAFE_METHODS.contains(ctx.req().getMethod())
        || ctx.path().equals(BookHandler.LOCK_PATH)) {
      return;
    }
    String sent = ctx.header(HEADER);
    boolean current = sent == null ? !fromBrowser(ctx) : sent.equals(build) || sent.equals(DEV);
    if (!current) {
      throw new ApiException(409, ErrorCode.WEB_APP_OUTDATED, Map.of());
    }
  }

  /**
   * Browsers send {@code Origin} with every write, and a script has no reason to. A page that sends
   * no build is the web app from before it sent one.
   */
  private static boolean fromBrowser(Context ctx) {
    return ctx.header("Origin") != null || ctx.header("Sec-Fetch-Site") != null;
  }
}
