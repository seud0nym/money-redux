package io.github.seud0nym.moneyredux.server;

import io.javalin.config.JavalinConfig;
import io.javalin.http.Context;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Server-mode access control (docs/architecture.md, Server mode access). Every request, the static
 * UI and the WebSocket included, must come from the household network; {@link SignIn} then asks for
 * a session:
 *
 * <ol>
 *   <li>The client is the connection's peer, unless the peer is a trusted proxy: then {@code
 *       X-Forwarded-For} is required, and the client is its rightmost address that is not itself a
 *       trusted proxy (its leftmost if all are). A missing or unreadable list gives 403 {@code
 *       CLIENT_NOT_ALLOWED}. A peer that is not trusted but sends {@code X-Forwarded-For}, {@code
 *       Forwarded} or {@code X-Real-IP} is a proxy nobody configured, which would hide where its
 *       requests come from: 403 {@code PROXY_NOT_TRUSTED}.
 *   <li>A client outside the allowed networks gives 403 {@code CLIENT_NOT_ALLOWED}.
 *   <li>The {@code Host} must be an IP literal, a single-label name, a name under a local-only
 *       domain ({@code .local}, {@code .home.arpa}, {@code .internal}) or a listed name, else 403
 *       {@code HOST_NOT_ALLOWED}: a page on another site whose name a DNS-rebinding attack points
 *       at this server sends its own name. A trusted proxy's {@code X-Forwarded-Host}, if sent,
 *       must pass the same check and hold one name.
 *   <li>A request that can change data (any method but {@code GET}, {@code HEAD} and {@code
 *       OPTIONS}) and every WebSocket upgrade must come from this server's own origin, else 403
 *       {@code ORIGIN_NOT_ALLOWED}: a page on another site, open in a household member's browser,
 *       can send such a request to an address it guesses (see {@link #sameOrigin}).
 * </ol>
 */
public final class ServerGuard {

  private static final List<String> LOCAL_SUFFIXES = List.of(".local", ".home.arpa", ".internal");
  private static final String XFF = "X-Forwarded-For";
  private static final String XFH = "X-Forwarded-Host";
  private static final String XFP = "X-Forwarded-Proto";

  /** The methods that change nothing. */
  static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS");

  /**
   * The request attribute holding the client's address as these rules determined it (the forwarded
   * client behind a trusted proxy): for the unlock throttle and the secrets rule.
   */
  static final String CLIENT_ATTR = "moneyredux.client";

  /**
   * The request attribute that is {@code true} when the request came through a trusted proxy that
   * reports {@code X-Forwarded-Proto: https} (one value), else {@code false}: for the secrets rule
   * (docs/schema-design.md D18.5). From any other peer the header is ignored.
   */
  static final String HTTPS_ATTR = "moneyredux.https";

  /**
   * The request attribute holding this server's origin as the browser sees it ({@code
   * https://money.home.arpa}), by the same rules as the {@code Origin} check; absent when a proxy's
   * headers do not say.
   */
  static final String ORIGIN_ATTR = "moneyredux.origin";

  private final NetworkAccess access;

  ServerGuard(NetworkAccess access) {
    this.access = access;
  }

  /** Adds the checks to the app. */
  void install(JavalinConfig cfg) {
    cfg.routes.before(ctx -> check(ctx, false));
    // The WebSocket upgrade does not pass through the HTTP before-handlers.
    cfg.routes.wsBeforeUpgrade(ctx -> check(ctx, true));
  }

  private void check(Context ctx, boolean upgrade) {
    InetAddress peer = Cidr.literal(ctx.req().getRemoteAddr());
    boolean viaProxy = peer != null && NetworkAccess.anyContains(access.trustedProxies(), peer);
    InetAddress client = client(ctx, peer, viaProxy);
    if (client == null || !NetworkAccess.anyContains(access.allowedNetworks(), client)) {
      throw refused(ErrorCode.CLIENT_NOT_ALLOWED);
    }
    ctx.attribute(CLIENT_ATTR, client);
    String authority = ctx.header("Host");
    if (!hostAllowed(authority, access.allowedHosts())) {
      throw refused(ErrorCode.HOST_NOT_ALLOWED);
    }
    if (viaProxy) {
      // A proxy that replaces Host (nginx's default) can send the name the browser used here.
      List<String> forwarded = Collections.list(ctx.req().getHeaders(XFH));
      if (!forwarded.isEmpty()) {
        String name = forwarded.getFirst();
        if (forwarded.size() > 1
            || name.indexOf(',') >= 0
            || !hostAllowed(name, access.allowedHosts())) {
          throw refused(ErrorCode.HOST_NOT_ALLOWED);
        }
        authority = name;
      }
    }
    String scheme = ctx.req().getScheme();
    boolean https = false;
    if (viaProxy) {
      // A proxy that adds TLS says so here; the app sees only the plain connection.
      List<String> protos = Collections.list(ctx.req().getHeaders(XFP));
      if (!protos.isEmpty()) {
        scheme = protos.size() == 1 ? protos.getFirst() : null;
        https = scheme != null && scheme.strip().equalsIgnoreCase("https");
      }
    }
    ctx.attribute(HTTPS_ATTR, https);
    ctx.attribute(ORIGIN_ATTR, ownOrigin(scheme, authority));
    checkOrigin(ctx, upgrade, scheme, authority);
  }

  /**
   * Refuses a request that can change data (any method but {@code GET}, {@code HEAD} and {@code
   * OPTIONS}), and a WebSocket upgrade, from another origin (see {@link #sameOrigin}). Standalone
   * mode checks its requests with this too.
   *
   * @throws ApiException 403 {@code ORIGIN_NOT_ALLOWED}
   */
  public static void checkOrigin(Context ctx, boolean upgrade, String scheme, String authority) {
    if ((upgrade || !SAFE_METHODS.contains(ctx.req().getMethod()))
        && !sameOrigin(
            Collections.list(ctx.req().getHeaders("Origin")),
            Collections.list(ctx.req().getHeaders("Sec-Fetch-Site")),
            scheme,
            authority)) {
      throw refused(ErrorCode.ORIGIN_NOT_ALLOWED);
    }
  }

  /**
   * Whether a request comes from the page's own origin, as far as a browser says. Browsers send
   * {@code Origin} on every request whose method is not {@code GET} or {@code HEAD}, and on every
   * WebSocket upgrade, so a page on another site cannot hide where it is.
   *
   * <ul>
   *   <li>{@code Origin} must equal {@code scheme://authority}, ignoring case: {@code scheme} is
   *       the connection's, or a trusted proxy's {@code X-Forwarded-Proto}, and must be {@code
   *       http} or {@code https}; {@code authority} is the {@code Host} the browser sent, or a
   *       trusted proxy's {@code X-Forwarded-Host}. The scheme matters because a browser omits a
   *       default port: {@code http://nas} (port 80) and {@code https://nas} (port 443) both send
   *       {@code Host: nas}.
   *   <li>{@code Origin: null} (a sandboxed frame, a {@code data:} URL, or a {@code no-referrer}
   *       policy) is accepted only with {@code Sec-Fetch-Site: same-origin}.
   *   <li>No {@code Origin} is a client that is not a browser (curl, a script), which could send
   *       any {@code Origin} it liked: accepted, unless {@code Sec-Fetch-Site}, which only browsers
   *       send, says the request crosses origins.
   * </ul>
   *
   * Each header must appear at most once.
   */
  static boolean sameOrigin(
      List<String> origins, List<String> fetchSites, String scheme, String authority) {
    if (origins.size() > 1 || fetchSites.size() > 1) {
      return false;
    }
    String fetchSite =
        fetchSites.isEmpty() ? null : fetchSites.getFirst().strip().toLowerCase(Locale.ROOT);
    if (origins.isEmpty()) {
      return fetchSite == null || fetchSite.equals("same-origin") || fetchSite.equals("none");
    }
    String origin = origins.getFirst().strip();
    if (origin.equals("null")) {
      return "same-origin".equals(fetchSite);
    }
    return origin.toLowerCase(Locale.ROOT).equals(ownOrigin(scheme, authority));
  }

  /** This server's own origin in lower case, or null if it cannot be known. */
  private static String ownOrigin(String scheme, String authority) {
    if (scheme == null || authority == null || authority.isBlank()) {
      return null;
    }
    String own = scheme.strip().toLowerCase(Locale.ROOT);
    if (!own.equals("http") && !own.equals("https")) {
      return null;
    }
    return own + "://" + authority.strip().toLowerCase(Locale.ROOT);
  }

  /** The client's address, or null if it cannot be known. */
  private InetAddress client(Context ctx, InetAddress peer, boolean viaProxy) {
    if (peer == null) {
      return null;
    }
    if (!viaProxy) {
      if (ctx.header(XFF) != null
          || ctx.header("Forwarded") != null
          || ctx.header("X-Real-IP") != null) {
        throw refused(ErrorCode.PROXY_NOT_TRUSTED);
      }
      return peer;
    }
    List<InetAddress> hops = new ArrayList<>();
    for (String header : Collections.list(ctx.req().getHeaders(XFF))) {
      for (String entry : header.split(",", -1)) {
        InetAddress hop = Cidr.literal(entry);
        if (hop == null) {
          return null;
        }
        hops.add(hop);
      }
    }
    if (hops.isEmpty()) {
      return null;
    }
    for (int i = hops.size() - 1; i > 0; i--) {
      if (!NetworkAccess.anyContains(access.trustedProxies(), hops.get(i))) {
        return hops.get(i);
      }
    }
    return hops.getFirst();
  }

  static boolean hostAllowed(String host, Set<String> allowedHosts) {
    if (host == null) {
      return false;
    }
    String h = host.strip().toLowerCase(Locale.ROOT);
    if (h.startsWith("[")) {
      int close = h.indexOf(']');
      if (close < 0) {
        return false;
      }
      String rest = h.substring(close + 1);
      if (!rest.isEmpty() && !(rest.startsWith(":") && port(rest.substring(1)))) {
        return false;
      }
      return Cidr.literal(h.substring(0, close + 1)) != null;
    }
    int colon = h.lastIndexOf(':');
    if (colon >= 0) {
      if (!port(h.substring(colon + 1))) {
        return false;
      }
      h = h.substring(0, colon);
    }
    if (h.endsWith(".")) {
      h = h.substring(0, h.length() - 1);
    }
    if (h.isEmpty() || !h.matches("[a-z0-9-]+(\\.[a-z0-9-]+)*")) {
      return false;
    }
    if (h.indexOf('.') < 0 || Cidr.literal(h) != null || allowedHosts.contains(h)) {
      return true;
    }
    for (String suffix : LOCAL_SUFFIXES) {
      if (h.endsWith(suffix)) {
        return true;
      }
    }
    return false;
  }

  private static boolean port(String text) {
    return !text.isEmpty()
        && text.length() <= 5
        && text.chars().allMatch(c -> c >= '0' && c <= '9');
  }

  private static ApiException refused(ErrorCode code) {
    return new ApiException(403, code, Map.of());
  }
}
