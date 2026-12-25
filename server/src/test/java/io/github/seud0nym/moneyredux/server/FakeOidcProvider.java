package io.github.seud0nym.moneyredux.server;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.JWSSigner;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.PlainJWT;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.InstantSource;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * A synthetic OIDC provider on loopback: discovery, JWKS and the token endpoint, with the browser's
 * visit to the authorization endpoint played by {@link #authorize}. A test changes what it answers
 * through the fields.
 */
final class FakeOidcProvider implements AutoCloseable {

  static final String CLIENT_ID = "canary-client-id";

  /** With characters that must be form-encoded before Basic; long enough for an HS256 key. */
  static final String CLIENT_SECRET = "CANARY_CLIENT_SECRET:+ &%=_4c1e_0123456789abcdef";

  /** In everything the provider sends that is not as it should be. */
  static final String ERROR_TEXT = "CANARY_PROVIDER_TEXT_6d0b";

  private static final String REFUSAL =
      "{\"error\":\"invalid_grant\",\"error_description\":\"" + ERROR_TEXT + "\"}";

  /** How the ID token is signed. */
  enum Signing {
    RS256,
    OTHER_KEY,
    HS256_WITH_CLIENT_SECRET,
    UNSIGNED
  }

  private static final RSAKey KEY = newKey();
  private static final RSAKey OTHER = newKey();
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String REALM = "/canary-realm";

  private record Grant(String sub, String nonce, String challenge, String redirectUri) {}

  private final InstantSource clock;
  private final HttpServer server;
  private final Map<String, Grant> grants = new ConcurrentHashMap<>();
  private final AtomicInteger codes = new AtomicInteger();

  /** Changes to the ID token's claims; a claim set to null is left out. */
  volatile Consumer<JWTClaimsSet.Builder> claims = b -> {};

  /** Changes to the discovery document. */
  volatile Consumer<Map<String, Object>> discovery = d -> {};

  volatile Signing signing = Signing.RS256;
  volatile int tokenStatus = 200;
  volatile int discoveryStatus = 200;

  /** Sent as they are in place of the real answers, unless null. */
  volatile String discoveryBody;

  volatile String keysBody;
  volatile String tokenBody;

  /** The token endpoint's only accepted way of client authentication. */
  volatile String authMethod = "client_secret_basic";

  final AtomicInteger requests = new AtomicInteger();
  final AtomicInteger tokenRequests = new AtomicInteger();

  /** What was wrong with token requests, by name. */
  final List<String> problems = new CopyOnWriteArrayList<>();

  /** Codes, tokens, verifiers and credentials that must be in no log or answer. */
  final List<String> secrets = new CopyOnWriteArrayList<>();

  FakeOidcProvider(InstantSource clock) throws IOException {
    this.clock = clock;
    server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
    server.createContext(REALM + "/.well-known/openid-configuration", this::serveDiscovery);
    server.createContext(REALM + "/jwks", this::serveKeys);
    server.createContext(REALM + "/token", this::serveToken);
    server.start();
    secrets.add(ERROR_TEXT);
    secrets.add(CLIENT_SECRET);
    secrets.add(formEncoded(CLIENT_SECRET));
    secrets.add(basicCredentials());
  }

  String issuer() {
    return "http://127.0.0.1:" + server.getAddress().getPort() + REALM;
  }

  @Override
  public void close() {
    server.stop(0);
  }

  /** The query parameters of a URL, decoded. */
  static Map<String, String> query(String url) {
    return form(URI.create(url).getRawQuery());
  }

  /**
   * Plays the browser at the authorization endpoint, where {@code sub} signs in.
   *
   * @return the path and query of the callback the browser is sent to
   */
  String authorize(String url, String sub) {
    Map<String, String> q = query(url);
    String code = "CANARY_CODE_" + codes.incrementAndGet() + "_" + UUID.randomUUID();
    secrets.add(code);
    grants.put(
        code, new Grant(sub, q.get("nonce"), q.get("code_challenge"), q.get("redirect_uri")));
    return URI.create(q.get("redirect_uri")).getRawPath()
        + "?code="
        + formEncoded(code)
        + "&state="
        + formEncoded(q.get("state"));
  }

  // ---- the endpoints ----------------------------------------------------------------------------

  private void serveDiscovery(HttpExchange x) throws IOException {
    requests.incrementAndGet();
    Map<String, Object> doc = new LinkedHashMap<>();
    doc.put("issuer", issuer());
    doc.put("authorization_endpoint", issuer() + "/authorize");
    doc.put("token_endpoint", issuer() + "/token");
    doc.put("jwks_uri", issuer() + "/jwks");
    doc.put("response_types_supported", List.of("code"));
    doc.put("subject_types_supported", List.of("public"));
    doc.put("id_token_signing_alg_values_supported", List.of("RS256"));
    doc.put("code_challenge_methods_supported", List.of("S256"));
    discovery.accept(doc);
    answer(
        x, discoveryStatus, discoveryBody == null ? JSON.writeValueAsString(doc) : discoveryBody);
  }

  private void serveKeys(HttpExchange x) throws IOException {
    requests.incrementAndGet();
    answer(x, 200, keysBody == null ? new JWKSet(KEY.toPublicJWK()).toString() : keysBody);
  }

  private void serveToken(HttpExchange x) throws IOException {
    requests.incrementAndGet();
    tokenRequests.incrementAndGet();
    Map<String, String> body = form(new String(x.getRequestBody().readAllBytes(), UTF_8));
    String verifier = body.get("code_verifier");
    if (verifier != null) {
      secrets.add(verifier);
    }
    String code = body.get("code");
    Grant grant = code == null ? null : grants.remove(code);
    String problem = problem(x, body, grant);
    if (problem != null) {
      problems.add(problem);
      answer(x, 400, REFUSAL);
      return;
    }
    if (tokenStatus != 200) {
      answer(x, tokenStatus, REFUSAL);
      return;
    }
    if (tokenBody != null) {
      answer(x, 200, tokenBody);
      return;
    }
    String idToken = idToken(grant);
    String access = "CANARY_ACCESS_TOKEN_" + UUID.randomUUID();
    secrets.add(idToken);
    secrets.add(access);
    answer(
        x,
        200,
        JSON.writeValueAsString(
            Map.of(
                "access_token",
                access,
                "token_type",
                "Bearer",
                "expires_in",
                300,
                "id_token",
                idToken)));
  }

  /** Null if the token request is in order. */
  private String problem(HttpExchange x, Map<String, String> body, Grant grant) {
    if (!x.getRequestMethod().equals("POST")) {
      return "method";
    }
    String type = x.getRequestHeaders().getFirst("Content-Type");
    if (type == null || !type.startsWith("application/x-www-form-urlencoded")) {
      return "content type";
    }
    if (!"authorization_code".equals(body.get("grant_type"))) {
      return "grant_type";
    }
    if (grant == null) {
      return "code";
    }
    if (!grant.redirectUri().equals(body.get("redirect_uri"))) {
      return "redirect_uri";
    }
    String verifier = body.get("code_verifier");
    if (verifier == null
        || !verifier.matches("[A-Za-z0-9._~-]{43,128}")
        || !challengeOf(verifier).equals(grant.challenge())) {
      return "code_verifier";
    }
    String header = x.getRequestHeaders().getFirst("Authorization");
    if (authMethod.equals("client_secret_post")) {
      boolean right =
          header == null
              && CLIENT_ID.equals(body.get("client_id"))
              && CLIENT_SECRET.equals(body.get("client_secret"));
      return right ? null : "client_secret_post";
    }
    if (header == null || !header.startsWith("Basic ") || body.containsKey("client_secret")) {
      return "client_secret_basic";
    }
    String pair = new String(Base64.getDecoder().decode(header.substring(6).strip()), UTF_8);
    String[] parts = pair.split(":", -1);
    boolean right =
        parts.length == 2
            && CLIENT_ID.equals(URLDecoder.decode(parts[0], UTF_8))
            && CLIENT_SECRET.equals(URLDecoder.decode(parts[1], UTF_8));
    return right ? null : "client credentials";
  }

  private String idToken(Grant grant) {
    Date now = Date.from(clock.instant());
    JWTClaimsSet.Builder b =
        new JWTClaimsSet.Builder()
            .issuer(issuer())
            .audience(CLIENT_ID)
            .subject(grant.sub())
            .issueTime(now)
            .expirationTime(Date.from(clock.instant().plusSeconds(300)))
            .claim("nonce", grant.nonce());
    claims.accept(b);
    JWTClaimsSet set = b.build();
    try {
      return switch (signing) {
        case RS256 -> signed(set, JWSAlgorithm.RS256, new RSASSASigner(KEY));
        case OTHER_KEY -> signed(set, JWSAlgorithm.RS256, new RSASSASigner(OTHER));
        case HS256_WITH_CLIENT_SECRET ->
            signed(set, JWSAlgorithm.HS256, new MACSigner(CLIENT_SECRET.getBytes(UTF_8)));
        case UNSIGNED -> new PlainJWT(set).serialize();
      };
    } catch (JOSEException e) {
      throw new IllegalStateException(e);
    }
  }

  /** Always under the published key's id, whichever key signs. */
  private static String signed(JWTClaimsSet set, JWSAlgorithm algorithm, JWSSigner signer)
      throws JOSEException {
    SignedJWT jwt =
        new SignedJWT(new JWSHeader.Builder(algorithm).keyID(KEY.getKeyID()).build(), set);
    jwt.sign(signer);
    return jwt.serialize();
  }

  // ---- helpers ----------------------------------------------------------------------------------

  private static RSAKey newKey() {
    try {
      return new RSAKeyGenerator(2048)
          .keyID("canary-kid-" + UUID.randomUUID())
          .keyUse(KeyUse.SIGNATURE)
          .generate();
    } catch (JOSEException e) {
      throw new IllegalStateException(e);
    }
  }

  private static String challengeOf(String verifier) {
    try {
      byte[] hash = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(US_ASCII));
      return Base64.getUrlEncoder().withoutPadding().encodeToString(hash);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static String formEncoded(String text) {
    return URLEncoder.encode(text, UTF_8);
  }

  private static String basicCredentials() {
    String pair = formEncoded(CLIENT_ID) + ":" + formEncoded(CLIENT_SECRET);
    return Base64.getEncoder().encodeToString(pair.getBytes(UTF_8));
  }

  private static Map<String, String> form(String encoded) {
    Map<String, String> out = new HashMap<>();
    if (encoded == null || encoded.isEmpty()) {
      return out;
    }
    for (String pair : encoded.split("&")) {
      int eq = pair.indexOf('=');
      String name = eq < 0 ? pair : pair.substring(0, eq);
      String value = eq < 0 ? "" : pair.substring(eq + 1);
      out.put(URLDecoder.decode(name, UTF_8), URLDecoder.decode(value, UTF_8));
    }
    return out;
  }

  private static void answer(HttpExchange x, int status, String json) throws IOException {
    byte[] bytes = json.getBytes(UTF_8);
    x.getResponseHeaders().set("Content-Type", "application/json");
    x.sendResponseHeaders(status, bytes.length);
    x.getResponseBody().write(bytes);
    x.close();
  }
}
