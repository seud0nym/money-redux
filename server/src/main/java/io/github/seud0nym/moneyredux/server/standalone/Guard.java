package io.github.seud0nym.moneyredux.server.standalone;

import io.github.seud0nym.moneyredux.server.ApiException;
import io.github.seud0nym.moneyredux.server.ErrorBody;
import io.github.seud0nym.moneyredux.server.ErrorCode;
import io.github.seud0nym.moneyredux.server.ServerGuard;
import io.javalin.config.JavalinConfig;
import io.javalin.http.Context;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiContent;
import io.javalin.openapi.OpenApiRequestBody;
import io.javalin.openapi.OpenApiResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Standalone security (docs/architecture.md, Standalone security). Every request must carry a
 * {@code Host} of {@code 127.0.0.1:<port>}, {@code localhost:<port>} or {@code [::1]:<port>}, else
 * 403 {@code HOST_NOT_ALLOWED}: a page on another site whose name a DNS-rebinding attack points at
 * 127.0.0.1 sends its own name. Every request that can change data (any method but {@code GET},
 * {@code HEAD} and {@code OPTIONS}) and every WebSocket upgrade must come from the window's own
 * origin, else 403 {@code ORIGIN_NOT_ALLOWED} (the rules of {@link ServerGuard#checkOrigin}): ports
 * are not part of a site, so a page on another port of the same loopback host is same-site, and the
 * browser sends the SameSite=Strict cookie from there too. Every {@code /api/} request, the
 * WebSocket included, must then carry the per-launch token in the cookie {@link #cookieName(int)},
 * else 401 {@code UNAUTHORIZED}: other local users and other sites' pages cannot read or send it
 * (HttpOnly, SameSite=Strict).
 *
 * <p>A request with no {@code Origin} is accepted, given the token, unless {@code Sec-Fetch-Site}
 * says it crosses origins. Browsers send {@code Origin} on every request this check covers, so one
 * without it is a client that is not a browser, such as a second launch asking for a launch code;
 * it could send any {@code Origin} it liked, and it needs the token anyway.
 *
 * <p>{@code GET /launch?code=<code>} spends a one-time launch code (valid {@link
 * #LAUNCH_CODE_LIFETIME}), sets the cookie (HttpOnly, SameSite=Strict, Path=/) and redirects (303)
 * to {@code /}, or to {@link #STILL_UNLOCKED_TARGET} when the code was issued for a launch that
 * found an encrypted book still unlocked with no window on it, so that the window can say why it
 * asked for no password; a bad, used or expired code gives 403 {@code LAUNCH_CODE_INVALID}. The
 * token itself never appears in a URL. {@code POST /api/launch-codes} (token required) returns
 * {@code {"code": "..."}}: how a second launch, which reads the token from the lock file, opens a
 * window here. {@code GET /api/windows} (token required) tells it first whether one is open, and
 * {@code POST /api/book-check} (token required), sent by a launch that names a book file, whether
 * such a window would show another book.
 */
public final class Guard {

  public static final Duration LAUNCH_CODE_LIFETIME = Duration.ofSeconds(60);
  public static final String LAUNCH_PATH = "/launch";
  public static final String LAUNCH_CODES_PATH = "/api/launch-codes";
  public static final String WINDOWS_PATH = "/api/windows";
  public static final String BOOK_CHECK_PATH = "/api/book-check";

  /** Where a launch that found the book still unlocked lands; the web app reads the parameter. */
  public static final String STILL_UNLOCKED_TARGET = "/?stillUnlocked=1";

  static final String COOKIE_PREFIX = "mr_token_";
  private static final String API_PREFIX = "/api/";
  private static final int SECRET_BYTES = 32;

  /** Codes are short-lived and few; the cap only bounds memory if something mints in a loop. */
  private static final int MAX_PENDING_CODES = 32;

  private static final SecureRandom RANDOM = new SecureRandom();

  private final String token;
  private final byte[] tokenBytes;
  private final Runnable onLaunchCode;
  private final BooleanSupplier stillUnlocked;
  private final Supplier<OpenWindows> windows;
  private final Clock clock;
  private final Predicate<Path> otherBook;
  private final Map<String, Code> codes = new HashMap<>();

  /** A pending launch code: until when it can be spent, and where it then leads. */
  private record Code(Instant expiry, String target) {}

  private Guard(
      String token,
      Runnable onLaunchCode,
      BooleanSupplier stillUnlocked,
      Supplier<OpenWindows> windows,
      Predicate<Path> otherBook,
      Clock clock) {
    this.token = token;
    this.tokenBytes = token.getBytes(StandardCharsets.US_ASCII);
    this.onLaunchCode = onLaunchCode;
    this.stillUnlocked = stillUnlocked;
    this.windows = windows;
    this.otherBook = otherBook;
    this.clock = clock;
  }

  /**
   * A guard with a new random token.
   *
   * @param onLaunchCode run before each launch code is issued (the window tracker's {@code
   *     expectWindow}); it may throw an {@link ApiException} to refuse
   */
  public static Guard create(Runnable onLaunchCode) {
    return create(onLaunchCode, () -> false, () -> OpenWindows.NONE, _ -> false);
  }

  /**
   * As {@link #create(Runnable)}.
   *
   * @param stillUnlocked asked as each launch code is issued: whether its window will find an
   *     encrypted book unlocked that no window is showing
   * @param windows the windows open now
   * @param otherBook whether a window would show a book other than the one in this file
   */
  public static Guard create(
      Runnable onLaunchCode,
      BooleanSupplier stillUnlocked,
      Supplier<OpenWindows> windows,
      Predicate<Path> otherBook) {
    return new Guard(
        randomSecret(), onLaunchCode, stillUnlocked, windows, otherBook, Clock.systemUTC());
  }

  /** The per-launch token. */
  public String token() {
    return token;
  }

  /**
   * The token cookie's name for a server on this port: {@code mr_token_<port>}. Cookies are not
   * kept apart by port, so instances on other data folders must not overwrite each other's.
   */
  public static String cookieName(int port) {
    return COOKIE_PREFIX + port;
  }

  /**
   * A new one-time launch code.
   *
   * @throws ApiException from {@code onLaunchCode}, which runs first and may refuse (503 {@code
   *     SHUTTING_DOWN}); no code is issued then
   */
  public String newLaunchCode() {
    if (onLaunchCode != null) {
      onLaunchCode.run();
    }
    String code = randomSecret();
    String target = stillUnlocked.getAsBoolean() ? STILL_UNLOCKED_TARGET : "/";
    synchronized (codes) {
      Instant now = clock.instant();
      codes.values().removeIf(pending -> !pending.expiry().isAfter(now));
      if (codes.size() >= MAX_PENDING_CODES) {
        // Drop the oldest-expiring code: a window that slow will simply need another launch.
        Iterator<Map.Entry<String, Code>> oldest =
            codes.entrySet().stream()
                .sorted(Map.Entry.comparingByValue(Comparator.comparing(Code::expiry)))
                .limit(1)
                .iterator();
        codes.remove(oldest.next().getKey());
      }
      codes.put(code, new Code(now.plus(LAUNCH_CODE_LIFETIME), target));
    }
    return code;
  }

  /** Adds the checks and the launch routes to the app. */
  public void install(JavalinConfig cfg) {
    cfg.routes.before(ctx -> check(ctx, false));
    // The WebSocket upgrade does not pass through the HTTP before-handlers.
    cfg.routes.wsBeforeUpgrade(ctx -> check(ctx, true));
    cfg.routes.get(LAUNCH_PATH, this::launch);
    cfg.routes.post(LAUNCH_CODES_PATH, this::issueLaunchCode);
    cfg.routes.get(WINDOWS_PATH, this::openWindows);
    cfg.routes.post(BOOK_CHECK_PATH, this::checkBook);
  }

  private void check(Context ctx, boolean upgrade) {
    int port = ctx.req().getLocalPort();
    if (!hostAllowed(ctx.header("Host"), port)) {
      throw new ApiException(403, ErrorCode.HOST_NOT_ALLOWED, Map.of());
    }
    // Standalone serves plain HTTP on loopback only, and Host is now known to be its own name.
    ServerGuard.checkOrigin(ctx, upgrade, "http", ctx.header("Host"));
    if (ctx.path().startsWith(API_PREFIX) && !tokenMatches(ctx.cookie(cookieName(port)))) {
      throw new ApiException(401, ErrorCode.UNAUTHORIZED, Map.of());
    }
  }

  static boolean hostAllowed(String host, int port) {
    if (host == null) {
      return false;
    }
    String h = host.toLowerCase(Locale.ROOT);
    String suffix = ":" + port;
    return h.equals("127.0.0.1" + suffix)
        || h.equals("localhost" + suffix)
        || h.equals("[::1]" + suffix);
  }

  private boolean tokenMatches(String presented) {
    return presented != null
        && MessageDigest.isEqual(tokenBytes, presented.getBytes(StandardCharsets.US_ASCII));
  }

  private void launch(Context ctx) {
    String target = spend(ctx.queryParam("code"));
    if (target == null) {
      throw new ApiException(403, ErrorCode.LAUNCH_CODE_INVALID, Map.of());
    }
    int port = ctx.req().getLocalPort();
    ctx.header(
        "Set-Cookie", cookieName(port) + "=" + token + "; Path=/; HttpOnly; SameSite=Strict");
    // Keep the spent code out of caches and out of the next page's Referer.
    ctx.header("Cache-Control", "no-store");
    ctx.header("Referrer-Policy", "no-referrer");
    ctx.redirect(target, io.javalin.http.HttpStatus.SEE_OTHER);
  }

  /** Where the code leads; null if it cannot be spent. */
  private String spend(String code) {
    if (code == null) {
      return null;
    }
    synchronized (codes) {
      Code pending = codes.remove(code);
      return pending != null && clock.instant().isBefore(pending.expiry())
          ? pending.target()
          : null;
    }
  }

  @OpenApi(
      path = LAUNCH_CODES_PATH,
      methods = HttpMethod.POST,
      operationId = "createLaunchCode",
      summary = "Standalone: a one-time code for GET /launch, to open another window",
      tags = {"System"},
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = LaunchCode.class)}),
        @OpenApiResponse(
            status = "401",
            description = "UNAUTHORIZED: no token cookie",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "403",
            description = "HOST_NOT_ALLOWED or ORIGIN_NOT_ALLOWED",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "503",
            description = "SHUTTING_DOWN: launch again to start a fresh server",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  private void issueLaunchCode(Context ctx) {
    ctx.header("Cache-Control", "no-store");
    ctx.json(new LaunchCode(newLaunchCode()));
  }

  @OpenApi(
      path = WINDOWS_PATH,
      methods = HttpMethod.GET,
      operationId = "getOpenWindows",
      summary = "Standalone: whether an app window is open, for a second launch to bring forward",
      tags = {"System"},
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = OpenWindows.class)}),
        @OpenApiResponse(
            status = "401",
            description = "UNAUTHORIZED: no token cookie",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "403",
            description = "HOST_NOT_ALLOWED",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  private void openWindows(Context ctx) {
    ctx.header("Cache-Control", "no-store");
    ctx.json(windows.get());
  }

  @OpenApi(
      path = BOOK_CHECK_PATH,
      methods = HttpMethod.POST,
      operationId = "checkLaunchBook",
      summary = "Standalone: whether a window would show a book other than a launch's book file",
      tags = {"System"},
      requestBody =
          @OpenApiRequestBody(
              description = "The absolute path of the book file",
              content = {@OpenApiContent(from = String.class, mimeType = "text/plain")}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = BookCheck.class)}),
        @OpenApiResponse(
            status = "401",
            description = "UNAUTHORIZED: no token cookie",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "403",
            description = "HOST_NOT_ALLOWED or ORIGIN_NOT_ALLOWED",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  private void checkBook(Context ctx) {
    ctx.header("Cache-Control", "no-store");
    // An unreadable path is this app's own second launch gone wrong: it fails as a 500, with no
    // value echoed, and the launch gives up.
    ctx.json(new BookCheck(otherBook.test(Path.of(ctx.body()))));
  }

  private static String randomSecret() {
    byte[] bytes = new byte[SECRET_BYTES];
    RANDOM.nextBytes(bytes);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }
}
