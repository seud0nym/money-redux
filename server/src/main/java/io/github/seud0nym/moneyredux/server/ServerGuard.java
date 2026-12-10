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
 *       at this server sends its own name.
 * </ol>
 */
final class ServerGuard {

  private static final List<String> LOCAL_SUFFIXES = List.of(".local", ".home.arpa", ".internal");
  private static final String XFF = "X-Forwarded-For";

  private final NetworkAccess access;

  ServerGuard(NetworkAccess access) {
    this.access = access;
  }

  /** Adds the checks to the app. */
  void install(JavalinConfig cfg) {
    cfg.routes.before(this::check);
    // The WebSocket upgrade does not pass through the HTTP before-handlers.
    cfg.routes.wsBeforeUpgrade(this::check);
  }

  private void check(Context ctx) {
    InetAddress client = client(ctx);
    if (client == null || !NetworkAccess.anyContains(access.allowedNetworks(), client)) {
      throw refused(ErrorCode.CLIENT_NOT_ALLOWED);
    }
    if (!hostAllowed(ctx.header("Host"), access.allowedHosts())) {
      throw refused(ErrorCode.HOST_NOT_ALLOWED);
    }
  }

  /** The client's address, or null if it cannot be known. */
  private InetAddress client(Context ctx) {
    InetAddress peer = Cidr.literal(ctx.req().getRemoteAddr());
    if (peer == null) {
      return null;
    }
    if (!NetworkAccess.anyContains(access.trustedProxies(), peer)) {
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
