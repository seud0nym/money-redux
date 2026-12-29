package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.imports.ExtractFailed;
import io.github.seud0nym.moneyredux.server.imports.Extractor;
import io.github.seud0nym.moneyredux.server.imports.ImportService;
import io.javalin.Javalin;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Server mode refuses cross-site requests that change data: the Origin check (the fourth
 * ServerGuard check, after proxy, client and Host). Synthetic data, canary strings.
 *
 * <p>The code is given as text, not as an ErrorCode constant, so these tests compile before the
 * constant exists and fail on behaviour.
 */
class ServerGuardOriginTest {

  private static final String ORIGIN_CODE = "ORIGIN_NOT_ALLOWED";
  private static final String ATTACKER = "canary-attacker.example";
  private static final String CANARY_ORIGIN = "canary-origin.example";
  private static final String CANARY_FWD_HOST = "canary-fwd-host.example";
  private static final String JSON = "application/json";
  private static final String BOUNDARY = "----CanaryBoundaryOrigin1";
  private static final String[] VIA_PROXY = {
    "X-Forwarded-For",
    "192.168.1.20",
    "X-Forwarded-Host",
    "money.local",
    "X-Forwarded-Proto",
    "https"
  };

  @TempDir Path tmp;

  private final ByteArrayOutputStream logBuffer = new ByteArrayOutputStream();
  private final AtomicInteger extractions = new AtomicInteger();
  private final AtomicInteger payeeCounter = new AtomicInteger();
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

  /** A server-mode app with a book and an import service whose extractor only counts calls. */
  private int start(String networks, String proxies, String hosts) throws Exception {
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
    book = Book.create(tmp.resolve("synthetic-book.sqlite"), log);
    Extractor counting =
        (money, password, fullNumbers, workDir) -> {
          extractions.incrementAndGet();
          throw new ExtractFailed(ExtractFailed.Kind.FAILED);
        };
    ImportService imports = new ImportService(book, counting, tmp.resolve("imp"), log);
    app = SignedInServer.create(c, log, tracker, null, book, Clock.systemUTC(), imports, null);
    app.start(c.host(), c.port());
    return app.port();
  }

  private int start() throws Exception {
    return start(null, null, null);
  }

  // ---- helpers ----

  private static void assertCode(RawRequest.Response r, int status, String code) {
    assertEquals(status, r.status(), r.body());
    assertTrue(r.compactBody().contains("\"code\":\"" + code + "\""), r.body());
  }

  private static void assertOriginRefused(RawRequest.Response r) {
    assertCode(r, 403, ORIGIN_CODE);
  }

  private static void assertNotRefused(RawRequest.Response r) {
    assertNotEquals(403, r.status(), r.body());
  }

  private static void assertCreated(RawRequest.Response r) {
    assertEquals(201, r.status(), r.body());
  }

  private byte[] payeeBody() {
    return ("{\"name\":\"CANARY_Payee_" + payeeCounter.incrementAndGet() + "\"}")
        .getBytes(StandardCharsets.UTF_8);
  }

  /** POST /api/payees with a valid body: 201 when it gets through the guard. */
  private RawRequest.Response postPayee(int port, String host, String... headers) throws Exception {
    return RawRequest.post(port, "/api/payees", host, JSON, payeeBody(), withBuild(headers));
  }

  private static byte[] multipartUpload() {
    String body =
        "--"
            + BOUNDARY
            + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"CANARY_UPLOAD.bin\""
            + "\r\nContent-Type: application/octet-stream\r\n\r\nCANARY_FILE_CONTENT\r\n"
            + "--"
            + BOUNDARY
            + "\r\nContent-Disposition: form-data; name=\"lastModified\"\r\n\r\n1700000000000\r\n"
            // The book is new (no book row), so the first import must say what book to make.
            + "--"
            + BOUNDARY
            + "\r\nContent-Disposition: form-data; name=\"baseCurrency\"\r\n\r\nAUD\r\n"
            + "--"
            + BOUNDARY
            + "\r\nContent-Disposition: form-data; name=\"bookName\"\r\n\r\nCANARY_BOOK\r\n"
            + "--"
            + BOUNDARY
            + "--\r\n";
    return body.getBytes(StandardCharsets.UTF_8);
  }

  private RawRequest.Response postImport(int port, String host, String... headers)
      throws Exception {
    return RawRequest.post(
        port,
        ImportHandler.PATH,
        host,
        "multipart/form-data; boundary=" + BOUNDARY,
        multipartUpload(),
        concat(new String[] {"X-MoneyRedux-Request", "1"}, withBuild(headers)));
  }

  /** As the web app sends it, so that a write from a browser is not refused as an old one's. */
  private static String[] withBuild(String... headers) {
    return concat(headers, WebBuildGuard.HEADER, BuildInfo.current().commit());
  }

  private static String self(int port) {
    return "localhost:" + port;
  }

  private static String[] concat(String[] a, String... b) {
    String[] out = new String[a.length + b.length];
    System.arraycopy(a, 0, out, 0, a.length);
    System.arraycopy(b, 0, out, a.length, b.length);
    return out;
  }

  private static byte[] emptyJson() {
    return "{}".getBytes(StandardCharsets.UTF_8);
  }

  // ---- cross-site POST ----

  @Test
  void crossSitePostIsRefusedWithOriginNotAllowed() throws Exception {
    int port = start();
    assertOriginRefused(postPayee(port, self(port), "Origin", "http://" + ATTACKER));
  }

  @Test
  void refusalBodyIsExactlyTheCodeWithEmptyParams() throws Exception {
    int port = start();
    RawRequest.Response r = postPayee(port, self(port), "Origin", "http://" + ATTACKER);
    assertEquals("{\"code\":\"ORIGIN_NOT_ALLOWED\",\"params\":{}}", r.compactBody());
  }

  @Test
  void refusedCrossSitePostDoesNotCreateTheRecord() throws Exception {
    int port = start();
    postPayee(port, self(port), "Origin", "http://" + ATTACKER);
    RawRequest.Response list = RawRequest.get(port, "/api/payees", self(port));
    assertEquals(200, list.status());
    assertFalse(list.body().contains("CANARY_Payee_"), list.body());
  }

  @Test
  void crossSitePostToAnUnknownRouteIsRefusedBeforeLookup() throws Exception {
    int port = start();
    assertOriginRefused(
        RawRequest.post(
            port,
            "/api/does-not-exist",
            self(port),
            JSON,
            emptyJson(),
            "Origin",
            "http://" + ATTACKER));
    assertEquals(
        404,
        RawRequest.post(
                port,
                "/api/does-not-exist",
                self(port),
                JSON,
                emptyJson(),
                withBuild("Origin", "http://" + self(port)))
            .status());
  }

  @Test
  void crossSiteMultipartImportUploadIsRefusedAndNoImportStarts() throws Exception {
    int port = start();
    assertOriginRefused(postImport(port, self(port), "Origin", "http://" + ATTACKER));
    Thread.sleep(300);
    assertEquals(0, extractions.get(), "no import started");
    RawRequest.Response status = RawRequest.get(port, ImportHandler.PATH, self(port));
    assertEquals(200, status.status());
    assertTrue(status.compactBody().contains("\"state\":\"IDLE\""), status.body());
  }

  @Test
  void sameOriginMultipartImportUploadReachesTheRoute() throws Exception {
    int port = start();
    RawRequest.Response r = postImport(port, self(port), "Origin", "http://" + self(port));
    assertNotRefused(r);
    assertEquals(202, r.status(), r.body());
    long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (extractions.get() == 0 && System.nanoTime() < deadline) {
      Thread.sleep(20);
    }
    assertEquals(1, extractions.get(), "the same-origin upload started an import");
  }

  // ---- same-origin writes and Origin shapes ----

  @Test
  void sameOriginPostIsAllowed() throws Exception {
    int port = start();
    assertCreated(postPayee(port, self(port), "Origin", "http://" + self(port)));
  }

  @Test
  void originIsComparedCaseInsensitively() throws Exception {
    int port = start();
    assertCreated(postPayee(port, self(port), "Origin", "HTTP://LOCALHOST:" + port));
  }

  @Test
  void originWithAnotherSchemeIsRefused() throws Exception {
    int port = start();
    // The connection is plain HTTP, so an https page is another origin.
    assertOriginRefused(postPayee(port, "nas:8080", "Origin", "https://nas:8080"));
  }

  @Test
  void defaultPortsOfDifferentSchemesAreDifferentOrigins() throws Exception {
    int port = start();
    // Both omit the default port: https://nas is port 443, the request came over http (port 80).
    assertOriginRefused(postPayee(port, "nas", "Origin", "https://nas"));
    assertEquals(
        403, RawRequest.upgrade(port, ServerApp.WS_PATH, "nas", "Origin", "https://nas").status());
    assertCreated(postPayee(port, "nas", "Origin", "http://nas"));
  }

  @Test
  void viaATrustedProxyAPageOnTheOtherSchemeIsRefused() throws Exception {
    int port = start(null, "127.0.0.1", null);
    String[] via = {
      "X-Forwarded-For", "192.168.1.20", "X-Forwarded-Host", "nas", "X-Forwarded-Proto", "https"
    };
    assertOriginRefused(postPayee(port, "127.0.0.1:8080", concat(via, "Origin", "http://nas")));
    assertEquals(
        403,
        RawRequest.upgrade(
                port, ServerApp.WS_PATH, "127.0.0.1:8080", concat(via, "Origin", "http://nas"))
            .status());
    assertCreated(postPayee(port, "127.0.0.1:8080", concat(via, "Origin", "https://nas")));
  }

  @Test
  void trustedProxyWithoutForwardedProtoIsTakenAsPlainHttp() throws Exception {
    int port = start(null, "127.0.0.1", null);
    String[] via = {"X-Forwarded-For", "192.168.1.20", "X-Forwarded-Host", "money.local"};
    assertOriginRefused(
        postPayee(port, "127.0.0.1:8080", concat(via, "Origin", "https://money.local")));
    assertCreated(postPayee(port, "127.0.0.1:8080", concat(via, "Origin", "http://money.local")));
  }

  @Test
  void forwardedProtoThatIsNotOneHttpSchemeIsRefused() throws Exception {
    int port = start(null, "127.0.0.1", null);
    String[] via = {"X-Forwarded-For", "192.168.1.20", "X-Forwarded-Host", "money.local"};
    String origin = "https://money.local";
    assertOriginRefused(
        postPayee(
            port,
            "127.0.0.1:8080",
            concat(
                via,
                "X-Forwarded-Proto",
                "https",
                "X-Forwarded-Proto",
                "https",
                "Origin",
                origin)));
    assertOriginRefused(
        postPayee(
            port,
            "127.0.0.1:8080",
            concat(via, "X-Forwarded-Proto", "https, http", "Origin", origin)));
    assertOriginRefused(
        postPayee(
            port,
            "127.0.0.1:8080",
            concat(via, "X-Forwarded-Proto", "ftp", "Origin", "ftp://money.local")));
  }

  @Test
  void forwardedProtoFromAnUntrustedPeerIsIgnored() throws Exception {
    int port = start();
    assertOriginRefused(
        postPayee(
            port, self(port), "X-Forwarded-Proto", "https", "Origin", "https://" + self(port)));
    assertCreated(
        postPayee(
            port, self(port), "X-Forwarded-Proto", "https", "Origin", "http://" + self(port)));
  }

  @Test
  void originWithADifferentPortIsRefused() throws Exception {
    int port = start();
    assertOriginRefused(postPayee(port, self(port), "Origin", "http://localhost:9999"));
  }

  @Test
  void originWithoutThePortHostHasIsRefused() throws Exception {
    int port = start();
    assertOriginRefused(postPayee(port, self(port), "Origin", "http://localhost"));
  }

  @Test
  void originWithANonHttpSchemeIsRefused() throws Exception {
    int port = start();
    assertOriginRefused(postPayee(port, self(port), "Origin", "ftp://localhost:" + port));
  }

  @Test
  void originThatIsNotAUrlIsRefused() throws Exception {
    int port = start();
    assertOriginRefused(postPayee(port, self(port), "Origin", "not-a-url"));
  }

  @Test
  void originWithAPathIsRefused() throws Exception {
    int port = start();
    assertOriginRefused(postPayee(port, self(port), "Origin", "http://localhost:" + port + "/x"));
  }

  // ---- PUT and DELETE ----

  @Test
  void crossSiteDeleteIsRefused() throws Exception {
    int port = start();
    assertOriginRefused(
        RawRequest.send(
            port,
            "DELETE",
            "/api/transactions/CANARY_UID?version=1",
            self(port),
            null,
            null,
            "Origin",
            "http://" + ATTACKER));
  }

  @Test
  void sameOriginDeleteIsNotRefused() throws Exception {
    int port = start();
    assertNotRefused(
        RawRequest.send(
            port,
            "DELETE",
            "/api/transactions/CANARY_UID?version=1",
            self(port),
            null,
            null,
            withBuild("Origin", "http://" + self(port))));
  }

  @Test
  void crossSitePutIsRefused() throws Exception {
    int port = start();
    assertOriginRefused(
        RawRequest.send(
            port,
            "PUT",
            "/api/transactions/CANARY_UID",
            self(port),
            JSON,
            emptyJson(),
            "Origin",
            "http://" + ATTACKER));
  }

  // ---- GET, HEAD and OPTIONS are never refused by the Origin check ----

  @Test
  void getWithAForeignOriginIsAllowed() throws Exception {
    int port = start();
    RawRequest.Response r =
        RawRequest.get(port, "/api/health", self(port), "Origin", "http://" + ATTACKER);
    assertEquals(200, r.status(), r.body());
  }

  @Test
  void getWithCrossSiteFetchMetadataAndNoOriginIsAllowed() throws Exception {
    int port = start();
    assertEquals(
        200,
        RawRequest.get(port, "/api/health", self(port), "Sec-Fetch-Site", "cross-site").status());
  }

  @Test
  void headAndOptionsWithAForeignOriginAreNotRefused() throws Exception {
    int port = start();
    for (String method : new String[] {"HEAD", "OPTIONS"}) {
      assertNotRefused(
          RawRequest.send(
              port, method, "/api/health", self(port), null, null, "Origin", "http://" + ATTACKER));
    }
  }

  // ---- Origin: null ----

  @Test
  void nullOriginWithSameOriginFetchMetadataIsAllowed() throws Exception {
    int port = start();
    assertCreated(postPayee(port, self(port), "Origin", "null", "Sec-Fetch-Site", "same-origin"));
  }

  @Test
  void nullOriginWithoutFetchMetadataIsRefused() throws Exception {
    int port = start();
    assertOriginRefused(postPayee(port, self(port), "Origin", "null"));
  }

  @Test
  void nullOriginWithAnyOtherFetchMetadataIsRefused() throws Exception {
    int port = start();
    for (String site : new String[] {"cross-site", "same-site", "none", "canary-unknown"}) {
      assertOriginRefused(postPayee(port, self(port), "Origin", "null", "Sec-Fetch-Site", site));
    }
  }

  // ---- no Origin header ----

  @Test
  void noOriginAndNoFetchMetadataIsAllowedForNonBrowserClients() throws Exception {
    int port = start();
    assertCreated(postPayee(port, self(port)));
  }

  @Test
  void noOriginWithSameOriginOrNoneFetchMetadataIsAllowed() throws Exception {
    int port = start();
    assertCreated(postPayee(port, self(port), "Sec-Fetch-Site", "same-origin"));
    assertCreated(postPayee(port, self(port), "Sec-Fetch-Site", "none"));
  }

  @Test
  void noOriginWithCrossSiteOrSameSiteFetchMetadataIsRefused() throws Exception {
    int port = start();
    assertOriginRefused(postPayee(port, self(port), "Sec-Fetch-Site", "cross-site"));
    assertOriginRefused(postPayee(port, self(port), "Sec-Fetch-Site", "same-site"));
  }

  // ---- WebSocket ----

  @Test
  void webSocketUpgradeWithAForeignOriginIsRefused() throws Exception {
    int port = start();
    assertEquals(
        403,
        RawRequest.upgrade(port, ServerApp.WS_PATH, self(port), "Origin", "http://" + ATTACKER)
            .status());
  }

  @Test
  void webSocketUpgradeWithNoOriginIsAccepted() throws Exception {
    int port = start();
    assertEquals(101, RawRequest.upgrade(port, ServerApp.WS_PATH, self(port)).status());
  }

  @Test
  void webSocketUpgradeWithTheSameOriginIsAccepted() throws Exception {
    int port = start();
    assertEquals(
        101,
        RawRequest.upgrade(port, ServerApp.WS_PATH, self(port), "Origin", "http://" + self(port))
            .status());
  }

  @Test
  void webSocketUpgradeWithNullOriginAndNoFetchMetadataIsRefused() throws Exception {
    int port = start();
    assertEquals(
        403, RawRequest.upgrade(port, ServerApp.WS_PATH, self(port), "Origin", "null").status());
  }

  @Test
  void webSocketUpgradeWithNoOriginAndCrossSiteFetchMetadataIsRefused() throws Exception {
    int port = start();
    assertEquals(
        403,
        RawRequest.upgrade(port, ServerApp.WS_PATH, self(port), "Sec-Fetch-Site", "cross-site")
            .status());
  }

  // ---- trusted proxy and X-Forwarded-Host ----

  @Test
  void sameOriginPostThroughATrustedProxyThatRewritesHostIsAllowed() throws Exception {
    int port = start(null, "127.0.0.1", null);
    assertCreated(
        postPayee(port, "127.0.0.1:8080", concat(VIA_PROXY, "Origin", "https://money.local")));
  }

  @Test
  void forwardedHostKeepsANonDefaultPortThatTheOriginMustMatch() throws Exception {
    int port = start(null, "127.0.0.1", null);
    String[] via = {
      "X-Forwarded-For",
      "192.168.1.20",
      "X-Forwarded-Host",
      "nas:8443",
      "X-Forwarded-Proto",
      "https"
    };
    assertCreated(postPayee(port, "127.0.0.1:8080", concat(via, "Origin", "https://nas:8443")));
    // A proxy that forwards the name without its port (nginx's $host) cannot match the origin.
    String[] noPort = {
      "X-Forwarded-For", "192.168.1.20", "X-Forwarded-Host", "nas", "X-Forwarded-Proto", "https"
    };
    assertOriginRefused(
        postPayee(port, "127.0.0.1:8080", concat(noPort, "Origin", "https://nas:8443")));
  }

  @Test
  void crossSitePostThroughATrustedProxyIsRefused() throws Exception {
    int port = start(null, "127.0.0.1", null);
    assertOriginRefused(
        postPayee(port, "127.0.0.1:8080", concat(VIA_PROXY, "Origin", "https://" + ATTACKER)));
  }

  @Test
  void viaATrustedProxyAnOriginMatchingOnlyTheRewrittenHostIsRefused() throws Exception {
    int port = start(null, "127.0.0.1", null);
    assertOriginRefused(
        postPayee(port, "127.0.0.1:8080", concat(VIA_PROXY, "Origin", "http://127.0.0.1:8080")));
  }

  @Test
  void forwardedHostFromAnUntrustedPeerIsIgnoredSoItsOriginIsRefused() throws Exception {
    int port = start();
    assertOriginRefused(
        postPayee(
            port, self(port), "X-Forwarded-Host", "money.local", "Origin", "http://money.local"));
  }

  @Test
  void forwardedHostFromAnUntrustedPeerIsIgnoredSoHostIsUsedForTheOrigin() throws Exception {
    int port = start();
    assertCreated(
        postPayee(
            port, self(port), "X-Forwarded-Host", "money.local", "Origin", "http://" + self(port)));
  }

  @Test
  void forwardedHostFromAnUntrustedPeerIsNotRefusedEvenWhenNotAnAllowedName() throws Exception {
    int port = start();
    assertEquals(
        200,
        RawRequest.get(port, "/api/health", self(port), "X-Forwarded-Host", ATTACKER).status());
  }

  @Test
  void forwardedHostThatIsNotAnAllowedNameIsRefusedAsHostNotAllowedEvenOnGet() throws Exception {
    int port = start(null, "127.0.0.1", null);
    assertCode(
        RawRequest.get(
            port,
            "/api/health",
            self(port),
            "X-Forwarded-For",
            "192.168.1.20",
            "X-Forwarded-Host",
            ATTACKER),
        403,
        "HOST_NOT_ALLOWED");
  }

  @Test
  void twoForwardedHostHeadersAreRefusedAsHostNotAllowed() throws Exception {
    int port = start(null, "127.0.0.1", null);
    assertCode(
        RawRequest.get(
            port,
            "/api/health",
            self(port),
            "X-Forwarded-For",
            "192.168.1.20",
            "X-Forwarded-Host",
            "money.local",
            "X-Forwarded-Host",
            "nas"),
        403,
        "HOST_NOT_ALLOWED");
  }

  @Test
  void commaSeparatedForwardedHostIsRefusedAsHostNotAllowed() throws Exception {
    int port = start(null, "127.0.0.1", null);
    assertCode(
        RawRequest.get(
            port,
            "/api/health",
            self(port),
            "X-Forwarded-For",
            "192.168.1.20",
            "X-Forwarded-Host",
            "money.local, nas"),
        403,
        "HOST_NOT_ALLOWED");
  }

  @Test
  void validForwardedHostFromATrustedProxyIsAllowedOnGet() throws Exception {
    int port = start(null, "127.0.0.1", null);
    assertEquals(200, RawRequest.get(port, "/api/health", "127.0.0.1:8080", VIA_PROXY).status());
  }

  @Test
  void hostIsStillCheckedWhenForwardedHostIsGood() throws Exception {
    int port = start(null, "127.0.0.1", null);
    assertCode(RawRequest.get(port, "/api/health", ATTACKER, VIA_PROXY), 403, "HOST_NOT_ALLOWED");
  }

  // ---- order of the checks ----

  @Test
  void hostCheckComesBeforeTheOriginCheck() throws Exception {
    int port = start();
    assertCode(postPayee(port, ATTACKER, "Origin", "http://" + ATTACKER), 403, "HOST_NOT_ALLOWED");
  }

  @Test
  void clientCheckComesBeforeTheOriginCheck() throws Exception {
    int port = start("10.0.0.0/8", null, null);
    assertCode(
        postPayee(port, self(port), "Origin", "http://" + ATTACKER), 403, "CLIENT_NOT_ALLOWED");
  }

  @Test
  void proxyCheckComesBeforeTheOriginCheck() throws Exception {
    int port = start();
    assertCode(
        postPayee(port, self(port), "Origin", "http://" + ATTACKER, "X-Real-IP", "10.1.1.1"),
        403,
        "PROXY_NOT_TRUSTED");
  }

  // ---- no value echoed ----

  @Test
  void noRefusalEchoesAnOriginHostOrForwardedHostInItsBodyOrTheLog() throws Exception {
    int port = start(null, "127.0.0.1", null);
    String origin = "http://" + CANARY_ORIGIN;
    String[] via = {"X-Forwarded-For", "192.168.1.20"};
    StringBuilder bodies = new StringBuilder();
    bodies.append(postPayee(port, self(port), concat(via, "Origin", origin)).body());
    bodies.append(
        postPayee(
                port,
                self(port),
                concat(via, "X-Forwarded-Host", CANARY_FWD_HOST, "Origin", origin))
            .body());
    bodies.append(
        RawRequest.get(
                port, "/api/health", self(port), concat(via, "X-Forwarded-Host", CANARY_FWD_HOST))
            .body());
    bodies.append(postPayee(port, CANARY_FWD_HOST, concat(via, "Origin", origin)).body());
    bodies.append(
        RawRequest.upgrade(port, ServerApp.WS_PATH, self(port), concat(via, "Origin", origin))
            .body());
    String log = logBuffer.toString(StandardCharsets.UTF_8);
    for (String value : new String[] {CANARY_ORIGIN, CANARY_FWD_HOST}) {
      assertFalse(bodies.toString().contains(value), value);
      assertFalse(log.contains(value), value);
    }
  }

  // ---- sameOrigin helper: edge cases ----

  @Test
  void sameOriginRefusesDuplicateOriginOrFetchMetadataHeaders() {
    assertFalse(
        ServerGuard.sameOrigin(List.of("http://nas", "http://nas"), List.of(), "http", "nas"));
    assertFalse(
        ServerGuard.sameOrigin(List.of(), List.of("same-origin", "cross-site"), "http", "nas"));
  }

  @Test
  void sameOriginRefusesAnEmptyOriginAndATrailingSlash() {
    assertFalse(ServerGuard.sameOrigin(List.of(""), List.of(), "http", "nas"));
    assertFalse(ServerGuard.sameOrigin(List.of("http://"), List.of(), "http", "nas"));
    assertFalse(ServerGuard.sameOrigin(List.of("http://nas/"), List.of(), "http", "nas"));
  }

  @Test
  void sameOriginAcceptsAMatchingOriginWithSurroundingSpace() {
    assertTrue(
        ServerGuard.sameOrigin(List.of(" https://Nas:8443 "), List.of(), "HTTPS", "nas:8443"));
  }
}
