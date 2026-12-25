package io.github.seud0nym.moneyredux.server;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jose.proc.BadJOSEException;
import com.nimbusds.jose.proc.JWSVerificationKeySelector;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.proc.DefaultJWTClaimsVerifier;
import com.nimbusds.jwt.proc.DefaultJWTProcessor;
import io.github.seud0nym.moneyredux.server.OidcException.Reason;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.text.ParseException;
import java.time.Duration;
import java.time.InstantSource;
import java.util.Base64;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

/**
 * Talks to the OIDC provider: finds its endpoints (OpenID Connect Discovery), makes the URL that a
 * browser signs in at, and turns the code it comes back with into who signed in, once the ID token
 * has passed every check of OpenID Connect Core 3.1.3.7. Nothing the provider sends is logged or
 * put in an exception, and no token is kept. Thread-safe.
 */
final class OidcProvider {

  /** For the whole of one answer, its body included. */
  private static final Duration TIMEOUT = Duration.ofSeconds(10);

  /** How long the provider's endpoints are used before they are read again. */
  private static final Duration ENDPOINTS_AGE = Duration.ofHours(1);

  private static final int MAX_BODY_BYTES = 1024 * 1024;

  /** OpenID Connect Core allows a {@code sub} 255 characters. */
  private static final int MAX_SUBJECT = 255;

  /** How far the provider's clock may be from this one. */
  private static final int CLOCK_SKEW_SECONDS = 60;

  /**
   * The signatures accepted: only those made with a private key, checked with a key the provider
   * publishes. Never {@code none}, nor one made with the client secret ({@code HS256}).
   */
  private static final Set<JWSAlgorithm> ALGORITHMS =
      Set.of(
          JWSAlgorithm.RS256,
          JWSAlgorithm.RS384,
          JWSAlgorithm.RS512,
          JWSAlgorithm.PS256,
          JWSAlgorithm.PS384,
          JWSAlgorithm.PS512,
          JWSAlgorithm.ES256,
          JWSAlgorithm.ES384,
          JWSAlgorithm.ES512);

  private static final ObjectMapper JSON = new ObjectMapper();

  /**
   * Who signed in, as the ID token says.
   *
   * @param name what the provider calls them; null if it does not say
   */
  record Person(String subject, String name) {}

  /**
   * @param secretInBody the provider takes the client secret only in the form ({@code
   *     client_secret_post}), not in the {@code Authorization} header
   */
  private record Endpoints(
      URI authorization, URI token, URI keys, boolean secretInBody, long readAt) {}

  private final String issuer;
  private final String clientId;
  private final String clientSecret;
  private final InstantSource clock;

  /** Follows no redirect: what is asked for is where the provider said it is. */
  private final HttpClient http =
      HttpClient.newBuilder()
          .version(HttpClient.Version.HTTP_1_1)
          .connectTimeout(TIMEOUT)
          .followRedirects(HttpClient.Redirect.NEVER)
          .build();

  private volatile Endpoints endpoints;

  OidcProvider(String issuer, String clientId, String clientSecret, InstantSource clock) {
    this.issuer = issuer;
    this.clientId = clientId;
    this.clientSecret = clientSecret;
    this.clock = clock;
  }

  /**
   * Where the browser signs in.
   *
   * @param challenge the SHA-256 of the PKCE verifier, in base64url
   */
  String authorizationUrl(String redirectUri, String state, String nonce, String challenge)
      throws OidcException {
    URI at = endpoints().authorization();
    Map<String, String> query = new LinkedHashMap<>();
    query.put("response_type", "code");
    query.put("client_id", clientId);
    query.put("redirect_uri", redirectUri);
    query.put("scope", "openid profile");
    query.put("state", state);
    query.put("nonce", nonce);
    query.put("code_challenge", challenge);
    query.put("code_challenge_method", "S256");
    return at + (at.getRawQuery() == null ? "?" : "&") + form(query);
  }

  /**
   * Exchanges the code for an ID token, and checks it.
   *
   * @param redirectUri as it was in the {@link #authorizationUrl}
   * @param verifier the PKCE verifier of that URL's challenge
   * @param nonce as it was in that URL: the ID token must hold it
   */
  Person exchange(String code, String redirectUri, String verifier, String nonce)
      throws OidcException {
    Endpoints at = endpoints();
    Map<String, String> body = new LinkedHashMap<>();
    body.put("grant_type", "authorization_code");
    body.put("code", code);
    body.put("redirect_uri", redirectUri);
    body.put("code_verifier", verifier);
    HttpRequest.Builder request =
        HttpRequest.newBuilder(at.token())
            .header("Content-Type", "application/x-www-form-urlencoded")
            .header("Accept", "application/json");
    if (at.secretInBody()) {
      body.put("client_id", clientId);
      body.put("client_secret", clientSecret);
    } else {
      // RFC 6749, 2.3.1: each is form-encoded before the two are joined.
      byte[] pair = (encoded(clientId) + ":" + encoded(clientSecret)).getBytes(UTF_8);
      request.header("Authorization", "Basic " + Base64.getEncoder().encodeToString(pair));
    }
    byte[] answer =
        send(request.POST(HttpRequest.BodyPublishers.ofString(form(body))), Reason.TOKEN_REFUSED);
    String idToken = text(json(answer, Reason.TOKEN_INVALID), "id_token");
    if (idToken == null) {
      throw new OidcException(Reason.TOKEN_INVALID);
    }
    // Read anew each time: sign-ins are rare, and the provider may have changed its keys.
    byte[] keys = send(HttpRequest.newBuilder(at.keys()), Reason.DISCOVERY_INVALID);
    return person(idToken, keys, nonce);
  }

  private Person person(String idToken, byte[] keys, String nonce) throws OidcException {
    JWKSet published;
    try {
      published = JWKSet.parse(new String(keys, UTF_8));
    } catch (ParseException | RuntimeException e) {
      throw new OidcException(Reason.DISCOVERY_INVALID, e);
    }
    DefaultJWTClaimsVerifier<SecurityContext> claims =
        new DefaultJWTClaimsVerifier<>(
            clientId,
            new JWTClaimsSet.Builder().issuer(issuer).claim("nonce", nonce).build(),
            Set.of("sub", "iat", "exp")) {
          @Override
          protected Date currentTime() {
            return new Date(clock.millis());
          }
        };
    claims.setMaxClockSkew(CLOCK_SKEW_SECONDS);
    DefaultJWTProcessor<SecurityContext> processor = new DefaultJWTProcessor<>();
    processor.setJWSKeySelector(
        new JWSVerificationKeySelector<>(ALGORITHMS, new ImmutableJWKSet<>(published)));
    processor.setJWTClaimsSetVerifier(claims);
    try {
      JWTClaimsSet token = processor.process(idToken, null);
      // A token for several clients must say that it was given to this one.
      String party = token.getStringClaim("azp");
      if (party == null ? token.getAudience().size() > 1 : !party.equals(clientId)) {
        throw new OidcException(Reason.TOKEN_INVALID);
      }
      String subject = token.getSubject();
      if (subject.isBlank() || subject.length() > MAX_SUBJECT) {
        throw new OidcException(Reason.TOKEN_INVALID);
      }
      Object name = token.getClaim("name");
      if (!(name instanceof String s) || s.isBlank()) {
        name = token.getClaim("preferred_username");
      }
      return new Person(subject, name instanceof String s ? s : null);
    } catch (ParseException | BadJOSEException | JOSEException | RuntimeException e) {
      throw new OidcException(Reason.TOKEN_INVALID, e);
    }
  }

  // ---- the provider's own description -----------------------------------------------------------

  /** Read at the first sign-in, not at start: the server must start while the provider is down. */
  private Endpoints endpoints() throws OidcException {
    Endpoints known = endpoints;
    if (known != null && clock.millis() - known.readAt() < ENDPOINTS_AGE.toMillis()) {
      return known;
    }
    String base = issuer.endsWith("/") ? issuer.substring(0, issuer.length() - 1) : issuer;
    JsonNode found =
        json(
            send(
                HttpRequest.newBuilder(URI.create(base + "/.well-known/openid-configuration")),
                Reason.DISCOVERY_INVALID),
            Reason.DISCOVERY_INVALID);
    if (!issuer.equals(text(found, "issuer"))) {
      throw new OidcException(Reason.ISSUER_MISMATCH);
    }
    boolean basic = true;
    JsonNode methods = found.path("token_endpoint_auth_methods_supported");
    if (methods.isArray()) {
      Set<String> names =
          methods.valueStream().map(JsonNode::asText).collect(Collectors.toUnmodifiableSet());
      basic = names.contains("client_secret_basic");
      if (!basic && !names.contains("client_secret_post")) {
        throw new OidcException(Reason.DISCOVERY_INVALID);
      }
    }
    Endpoints read =
        new Endpoints(
            endpoint(found, "authorization_endpoint"),
            endpoint(found, "token_endpoint"),
            endpoint(found, "jwks_uri"),
            !basic,
            clock.millis());
    endpoints = read;
    return read;
  }

  private static URI endpoint(JsonNode found, String name) throws OidcException {
    String url = text(found, name);
    URI uri = url == null ? null : OidcSettings.uri(url);
    if (uri == null) {
      throw new OidcException(Reason.DISCOVERY_INVALID);
    }
    return uri;
  }

  // ---- requests ---------------------------------------------------------------------------------

  /**
   * @param refused the reason for an answer that is not 200, unless it is a server error
   */
  private byte[] send(HttpRequest.Builder request, Reason refused) throws OidcException {
    CompletableFuture<HttpResponse<byte[]>> sent =
        http.sendAsync(
            request.build(), BodyHandlers.limiting(BodyHandlers.ofByteArray(), MAX_BODY_BYTES));
    HttpResponse<byte[]> answer;
    try {
      // The request's own timeout would end once the headers are in.
      answer = sent.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      sent.cancel(true);
      Thread.currentThread().interrupt();
      throw new OidcException(Reason.PROVIDER_UNREACHABLE, e);
    } catch (ExecutionException | TimeoutException e) {
      sent.cancel(true);
      throw new OidcException(Reason.PROVIDER_UNREACHABLE, e);
    }
    int status = answer.statusCode();
    if (status != 200) {
      throw new OidcException(status >= 500 ? Reason.PROVIDER_UNREACHABLE : refused, status);
    }
    return answer.body();
  }

  private static JsonNode json(byte[] body, Reason invalid) throws OidcException {
    try {
      return JSON.readTree(body);
    } catch (IOException e) {
      throw new OidcException(invalid, e);
    }
  }

  private static String text(JsonNode node, String field) {
    JsonNode value = node.path(field);
    return value.isTextual() ? value.asText() : null;
  }

  private static String form(Map<String, String> fields) {
    return fields.entrySet().stream()
        .map(e -> e.getKey() + "=" + encoded(e.getValue()))
        .collect(Collectors.joining("&"));
  }

  private static String encoded(String text) {
    return URLEncoder.encode(text, UTF_8);
  }
}
