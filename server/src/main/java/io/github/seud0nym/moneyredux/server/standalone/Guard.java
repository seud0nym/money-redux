package io.github.seud0nym.moneyredux.server.standalone;

import io.javalin.config.JavalinConfig;

/**
 * Standalone security (docs/architecture.md, Standalone security). Every request must carry a
 * {@code Host} of {@code 127.0.0.1:<port>}, {@code localhost:<port>} or {@code [::1]:<port>}, else
 * 403 {@code HOST_NOT_ALLOWED}. Every {@code /api/} request, the WebSocket included, must carry the
 * per-launch token in the cookie {@link #cookieName(int)}, else 401 {@code UNAUTHORIZED}. {@code
 * GET /launch?code=<code>} spends a one-time launch code (valid {@link #LAUNCH_CODE_LIFETIME}),
 * sets the cookie (HttpOnly, SameSite=Strict, Path=/) and redirects (303) to {@code /}; a bad, used
 * or expired code gives 403 {@code LAUNCH_CODE_INVALID}. {@code POST /api/launch-codes} (token
 * required) returns {@code {"code": "..."}}: how a second launch opens a window on this instance.
 */
public final class Guard {

  public static final java.time.Duration LAUNCH_CODE_LIFETIME = java.time.Duration.ofSeconds(60);
  public static final String LAUNCH_PATH = "/launch";
  public static final String LAUNCH_CODES_PATH = "/api/launch-codes";

  /**
   * A guard with a new random token.
   *
   * @param onLaunchCode run each time a launch code is issued (the window tracker's {@code
   *     expectWindow})
   */
  public static Guard create(Runnable onLaunchCode) {
    throw new UnsupportedOperationException("stub");
  }

  /** The per-launch token. STUB. */
  public String token() {
    throw new UnsupportedOperationException("stub");
  }

  /** The token cookie's name for a server on this port: {@code mr_token_<port>}. STUB. */
  public static String cookieName(int port) {
    throw new UnsupportedOperationException("stub");
  }

  /** A new one-time launch code. STUB. */
  public String newLaunchCode() {
    throw new UnsupportedOperationException("stub");
  }

  /** Adds the checks and the launch routes to the app. STUB. */
  public void install(JavalinConfig cfg) {
    throw new UnsupportedOperationException("stub");
  }
}
