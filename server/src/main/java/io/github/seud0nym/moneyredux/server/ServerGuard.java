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
 * Server-mode access control (docs/architecture.md, Server mode access). Server mode has no login
 * yet, so every request, the static UI and the WebSocket included, must come from the household
 * network:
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
final class ServerGuard {

  private static final List<String> LOCAL_SUFFIXES = List.of(".local", ".home.arpa", ".internal");
  private static final String XFF = "X-Forwarded-For";
  private static final String XFH = "X-Forwarded-Host";
  private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS");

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
    if ((upgrade || !SAFE_METHODS.contains(ctx.req().getMethod()))
        && !sameOrigin(
            Collections.list(ctx.req().getHeaders("Origin")),
            Collections.list(ctx.req().getHeaders("Sec-Fetch-Site")),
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
   *   <li>{@code Origin} is {@code http://} or {@code https://} and an authority that must equal
   *       {@code authority} (the {@code Host} the browser sent, or a trusted proxy's {@code
   *       X-Forwarded-Host}), ignoring case. The scheme is not compared: behind a proxy that adds
   *       TLS the app cannot see it, and one host and port serve one scheme.
   *   <li>{@code Origin: null} (a sandboxed frame, a {@code data:} URL, or a {@code no-referrer}
   *       policy) is accepted only with {@code Sec-Fetch-Site: same-origin}.
   *   <li>No {@code Origin} is a client that is not a browser (curl, a script), which could send
   *       any {@code Origin} it liked: accepted, unless {@code Sec-Fetch-Site}, which only browsers
   *       send, says the request crosses origins.
   * </ul>
   *
   * Each header must appear at most once.
   */
  static boolean sameOrigin(List<String> origins, List<String> fetchSites, String authority) {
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
    String lower = origin.toLowerCase(Locale.ROOT);
    String rest;
    if (lower.startsWith("http://")) {
      rest = lower.substring("http://".length());
    } else if (lower.startsWith("https://")) {
      rest = lower.substring("https://".length());
    } else {
      return false;
    }
    return authority != null
        && !rest.isEmpty()
        && rest.equals(authority.strip().toLowerCase(Locale.ROOT));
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
