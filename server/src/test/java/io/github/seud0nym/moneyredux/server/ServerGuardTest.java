package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.javalin.Javalin;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Server-mode access control: client network, proxy trust and Host checks. Synthetic data. */
class ServerGuardTest {

  private static final String CANARY_HOST = "canary-attacker.example";

  @TempDir Path tmp;

  private final ByteArrayOutputStream logBuffer = new ByteArrayOutputStream();
  private Javalin app;
  private WindowTracker tracker;
  private Book book;

  @AfterEach
  void stop() throws Exception {
    if (app != null) {
      app.stop();
    }
    if (tracker != null) {
      tracker.close();
    }
    if (book != null) {
      book.close();
    }
  }

  private int start(String networks, String proxies, String hosts, boolean withBook)
      throws Exception {
    Path data = Path.of("canary-data-dir");
    Config c =
        new Config(
            Mode.SERVER,
            "127.0.0.1",
            0,
            data,
            true,
            data.resolve("logs"),
            data.resolve("book.sqlite"),
            Duration.ofSeconds(15),
            NetworkAccess.parse(networks, proxies, hosts));
    Log log = Log.consoleOnly(new PrintStream(logBuffer, true, StandardCharsets.UTF_8));
    tracker = WindowTracker.counting();
    if (withBook) {
      book = Book.create(tmp.resolve("synthetic-book.sqlite"), log);
    }
    app = SignedInServer.create(c, log, tracker, null, book, null);
    app.start(c.host(), c.port());
    return app.port();
  }

  private int start(String networks, String proxies, String hosts) throws Exception {
    return start(networks, proxies, hosts, false);
  }

  private static void assertCode(RawRequest.Response r, int status, String code) {
    assertEquals(status, r.status(), r.body());
    assertTrue(r.compactBody().contains("\"code\":\"" + code + "\""), r.body());
  }

  private static void assertOk(RawRequest.Response r) {
    assertEquals(200, r.status(), r.body());
  }

  private RawRequest.Response health(int port, String host, String... headers) throws Exception {
    return RawRequest.get(port, "/api/health", host, headers);
  }

  // ---- direct client network ----

  @Test
  void defaultConfigAllowsLoopbackClient() throws Exception {
    int port = start(null, null, null);
    assertOk(health(port, "localhost:" + port));
  }

  @Test
  void clientOutsideAllowedNetworksIsRefused() throws Exception {
    int port = start("10.0.0.0/8", null, null);
    assertCode(health(port, "localhost"), 403, "CLIENT_NOT_ALLOWED");
  }

  @Test
  void clientInsideACustomAllowedNetworkIsAllowed() throws Exception {
    int port = start("127.0.0.0/8", null, null);
    assertOk(health(port, "localhost"));
  }

  @Test
  void bareAddressAllowedNetworkMatchesThatHost() throws Exception {
    int port = start("127.0.0.1", null, null);
    assertOk(health(port, "localhost"));
  }

  @Test
  void staticUiIsAlsoRefusedForADisallowedClient() throws Exception {
    int port = start("10.0.0.0/8", null, null);
    assertCode(RawRequest.get(port, "/", "localhost"), 403, "CLIENT_NOT_ALLOWED");
  }

  @Test
  void unknownRouteIsRefusedBeforeItIsLookedUp() throws Exception {
    int port = start("10.0.0.0/8", null, null);
    assertCode(RawRequest.get(port, "/api/does-not-exist", "localhost"), 403, "CLIENT_NOT_ALLOWED");
  }

  @Test
  void refusalBodyHasEmptyParamsAndNoClientAddress() throws Exception {
    int port = start("10.0.0.0/8", null, null);
    RawRequest.Response r = health(port, "localhost");
    assertEquals("{\"code\":\"CLIENT_NOT_ALLOWED\",\"params\":{}}", r.compactBody());
  }

  @Test
  void noRefusalEchoesTheHostOrAnAddressInItsBodyOrTheLog() throws Exception {
    String forwarded = "203.0.113.9";
    String spoofed = "192.168.1.20";
    int port = start(null, "127.0.0.1", null);
    StringBuilder bodies = new StringBuilder();
    bodies.append(health(port, CANARY_HOST, "X-Forwarded-For", spoofed).body());
    bodies.append(health(port, "localhost", "X-Forwarded-For", forwarded).body());
    bodies.append(health(port, "localhost", "X-Forwarded-For", "canary-not-an-address").body());
    bodies.append(RawRequest.upgrade(port, ServerApp.WS_PATH, CANARY_HOST).body());
    app.stop();
    app = null;
    port = start(null, null, null);
    bodies.append(health(port, "localhost", "X-Real-IP", forwarded).body());
    bodies.append(health(port, "localhost", "Forwarded", "for=" + spoofed).body());
    String log = logBuffer.toString(StandardCharsets.UTF_8);
    for (String value : new String[] {CANARY_HOST, forwarded, spoofed, "canary-not-an-address"}) {
      assertFalse(bodies.toString().contains(value), value);
      assertFalse(log.contains(value), value);
    }
  }

  // ---- data routes ----

  @Test
  void accountsRouteIsServedByDefault() throws Exception {
    int port = start(null, null, null, true);
    assertOk(RawRequest.get(port, "/api/accounts", "localhost"));
  }

  @Test
  void accountsRouteIsRefusedWhenLoopbackIsNotAllowed() throws Exception {
    int port = start("10.0.0.0/8", null, null, true);
    assertCode(RawRequest.get(port, "/api/accounts", "localhost"), 403, "CLIENT_NOT_ALLOWED");
  }

  @Test
  void accountsRouteIsRefusedForAForeignHost() throws Exception {
    int port = start(null, null, null, true);
    assertCode(RawRequest.get(port, "/api/accounts", CANARY_HOST), 403, "HOST_NOT_ALLOWED");
  }

  // ---- trusted proxies ----

  @Test
  void trustedProxyWithAllowedForwardedClientIsAllowed() throws Exception {
    int port = start(null, "127.0.0.1", null);
    assertOk(health(port, "localhost", "X-Forwarded-For", "192.168.1.20"));
  }

  @Test
  void trustedProxyWithDisallowedForwardedClientIsRefused() throws Exception {
    int port = start(null, "127.0.0.1", null);
    assertCode(
        health(port, "localhost", "X-Forwarded-For", "203.0.113.9"), 403, "CLIENT_NOT_ALLOWED");
  }

  @Test
  void trustedProxyWithoutForwardedForIsRefused() throws Exception {
    int port = start(null, "127.0.0.1", null);
    assertCode(health(port, "localhost"), 403, "CLIENT_NOT_ALLOWED");
  }

  @Test
  void trustedProxyWithEmptyForwardedForIsRefused() throws Exception {
    int port = start(null, "127.0.0.1", null);
    assertCode(health(port, "localhost", "X-Forwarded-For", ""), 403, "CLIENT_NOT_ALLOWED");
  }

  @Test
  void trustedProxyWithUnknownForwardedForIsRefused() throws Exception {
    int port = start(null, "127.0.0.1", null);
    assertCode(health(port, "localhost", "X-Forwarded-For", "unknown"), 403, "CLIENT_NOT_ALLOWED");
  }

  @Test
  void trustedProxyWithAnyUnparseableEntryIsRefused() throws Exception {
    int port = start(null, "127.0.0.1", null);
    assertCode(
        health(port, "localhost", "X-Forwarded-For", "192.168.1.20, not-an-ip"),
        403,
        "CLIENT_NOT_ALLOWED");
  }

  @Test
  void rightmostUntrustedForwardedEntryIsTheClient() throws Exception {
    int port = start(null, "127.0.0.1", null);
    assertOk(health(port, "localhost", "X-Forwarded-For", "203.0.113.9, 192.168.1.20"));
  }

  @Test
  void spoofedLeftmostEntryDoesNotHelpADisallowedClient() throws Exception {
    int port = start(null, "127.0.0.1", null);
    assertCode(
        health(port, "localhost", "X-Forwarded-For", "192.168.1.20, 203.0.113.9"),
        403,
        "CLIENT_NOT_ALLOWED");
  }

  @Test
  void trustedHopsAtTheRightAreSkipped() throws Exception {
    int port = start(null, "127.0.0.1", null);
    assertOk(health(port, "localhost", "X-Forwarded-For", "192.168.1.20, 127.0.0.1"));
  }

  @Test
  void whenEveryEntryIsTrustedTheLeftmostIsTheClient() throws Exception {
    int port = start("127.0.0.0/8", "127.0.0.0/8", null);
    assertOk(health(port, "localhost", "X-Forwarded-For", "127.0.0.2, 127.0.0.1"));
  }

  @Test
  void bracketedIpv6ForwardedEntryIsAccepted() throws Exception {
    int port = start("::1/128", "127.0.0.1", null);
    assertOk(health(port, "localhost", "X-Forwarded-For", "[::1]"));
  }

  @Test
  void ipv6ForwardedEntryOutsideAllowedNetworksIsRefused() throws Exception {
    int port = start(null, "127.0.0.1", null);
    assertCode(
        health(port, "localhost", "X-Forwarded-For", "2001:db8::1"), 403, "CLIENT_NOT_ALLOWED");
  }

  @Test
  void trustedProxyStillGetsTheHostCheck() throws Exception {
    int port = start(null, "127.0.0.1", null);
    assertCode(
        health(port, CANARY_HOST, "X-Forwarded-For", "192.168.1.20"), 403, "HOST_NOT_ALLOWED");
  }

  // ---- untrusted peers sending proxy headers ----

  @Test
  void forwardedForFromAnUntrustedPeerIsRefused() throws Exception {
    int port = start(null, null, null);
    assertCode(
        health(port, "localhost", "X-Forwarded-For", "192.168.1.20"), 403, "PROXY_NOT_TRUSTED");
  }

  @Test
  void forwardedHeaderFromAnUntrustedPeerIsRefused() throws Exception {
    int port = start(null, null, null);
    assertCode(
        health(port, "localhost", "Forwarded", "for=192.168.1.20"), 403, "PROXY_NOT_TRUSTED");
  }

  @Test
  void realIpHeaderFromAnUntrustedPeerIsRefused() throws Exception {
    int port = start(null, null, null);
    assertCode(health(port, "localhost", "X-Real-IP", "192.168.1.20"), 403, "PROXY_NOT_TRUSTED");
  }

  @Test
  void proxyHeaderFromAnUntrustedPeerIsRefusedEvenWhenTheClientIsAllowed() throws Exception {
    int port = start(null, "10.1.2.3", null);
    assertCode(health(port, "localhost", "X-Forwarded-For", "127.0.0.1"), 403, "PROXY_NOT_TRUSTED");
  }

  // ---- Host header ----

  @Test
  void ipv4LiteralHostIsAllowed() throws Exception {
    int port = start(null, null, null);
    assertOk(health(port, "127.0.0.1:" + port));
  }

  @Test
  void bracketedIpv6LiteralHostIsAllowed() throws Exception {
    int port = start(null, null, null);
    assertOk(health(port, "[::1]:" + port));
  }

  @Test
  void singleLabelHostIsAllowed() throws Exception {
    int port = start(null, null, null);
    assertOk(health(port, "nas"));
  }

  @Test
  void hostSuffixesLocalHomeArpaAndInternalAreAllowed() throws Exception {
    int port = start(null, null, null);
    assertOk(health(port, "money.local"));
    assertOk(health(port, "money.home.arpa:8080"));
    assertOk(health(port, "money.internal"));
  }

  @Test
  void hostIsMatchedCaseInsensitivelyAndTrailingDotIgnored() throws Exception {
    int port = start(null, null, null);
    assertOk(health(port, "MONEY.LOCAL"));
    assertOk(health(port, "nas."));
  }

  @Test
  void foreignHostWithPortIsRefused() throws Exception {
    int port = start(null, null, null);
    assertCode(health(port, "attacker.example:8080"), 403, "HOST_NOT_ALLOWED");
  }

  @Test
  void publicNameIsRefusedUnlessListed() throws Exception {
    int port = start(null, null, null);
    assertCode(health(port, "money.example.com"), 403, "HOST_NOT_ALLOWED");
  }

  @Test
  void listedHostIsAllowedWithAnyCaseAndPort() throws Exception {
    int port = start(null, null, "Money.Example.com");
    assertOk(health(port, "money.example.com"));
    assertOk(health(port, "MONEY.EXAMPLE.COM:8443"));
    assertCode(health(port, "other.example.com"), 403, "HOST_NOT_ALLOWED");
  }

  @Test
  void missingHostHeaderIsRefused() throws Exception {
    int port = start(null, null, null);
    assertCode(health(port, null), 403, "HOST_NOT_ALLOWED");
  }

  @Test
  void clientCheckComesBeforeHostCheck() throws Exception {
    int port = start("10.0.0.0/8", null, null);
    assertCode(health(port, CANARY_HOST), 403, "CLIENT_NOT_ALLOWED");
  }

  @Test
  void proxyCheckComesBeforeClientAndHostChecks() throws Exception {
    int port = start("10.0.0.0/8", null, null);
    assertCode(health(port, CANARY_HOST, "X-Real-IP", "10.1.1.1"), 403, "PROXY_NOT_TRUSTED");
  }

  // ---- WebSocket ----

  @Test
  void webSocketUpgradeWithABadHostIsRefused() throws Exception {
    int port = start(null, null, null);
    // A refused upgrade has no error body: the status is all a client sees.
    assertEquals(403, RawRequest.upgrade(port, ServerApp.WS_PATH, CANARY_HOST).status());
  }

  @Test
  void webSocketUpgradeFromADisallowedClientIsRefused() throws Exception {
    int port = start("10.0.0.0/8", null, null);
    assertEquals(403, RawRequest.upgrade(port, ServerApp.WS_PATH, "localhost").status());
  }

  @Test
  void webSocketUpgradeWithAGoodHostIsAccepted() throws Exception {
    int port = start(null, null, null);
    assertEquals(101, RawRequest.upgrade(port, ServerApp.WS_PATH, "localhost:" + port).status());
  }

  // ---- hostAllowed helper ----

  @Test
  void hostAllowedAcceptsLoopbackNamesAndLiterals() {
    Set<String> none = Set.of();
    assertTrue(ServerGuard.hostAllowed("localhost:8080", none));
    assertTrue(ServerGuard.hostAllowed("192.168.1.5", none));
    assertTrue(ServerGuard.hostAllowed("[fe80::1]:8080", none));
    assertTrue(ServerGuard.hostAllowed("Nas.", none));
  }

  @Test
  void hostAllowedRejectsNullBlankAndForeignNames() {
    Set<String> none = Set.of();
    assertFalse(ServerGuard.hostAllowed(null, none));
    assertFalse(ServerGuard.hostAllowed("", none));
    assertFalse(ServerGuard.hostAllowed(CANARY_HOST, none));
    assertFalse(ServerGuard.hostAllowed("a.b.c.example.com:80", none));
  }

  @Test
  void hostAllowedAcceptsOnlyExactListedNames() {
    Set<String> listed = Set.of("money.example.com");
    assertTrue(ServerGuard.hostAllowed("money.example.com:443", listed));
    assertFalse(ServerGuard.hostAllowed("evil.money.example.com", listed));
    assertFalse(ServerGuard.hostAllowed("example.com", listed));
  }
}
