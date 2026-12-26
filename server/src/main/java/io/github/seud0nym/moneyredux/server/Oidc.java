package io.github.seud0nym.moneyredux.server;

import static java.nio.charset.StandardCharsets.US_ASCII;

import io.github.seud0nym.moneyredux.server.OidcException.Reason;
import io.github.seud0nym.moneyredux.server.UserAccounts.User;
import io.javalin.http.Context;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.text.Normalizer;
import java.time.Duration;
import java.time.InstantSource;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Signing in through the operator's OIDC provider (docs/architecture.md, Sign-in): the
 * authorization code flow with PKCE. {@link #begin} sends the browser to the provider, and {@link
 * #finish} takes it back; {@link SignIn} then starts the same session as for a local account.
 *
 * <p>What a flow must match when it comes back ({@code state}, {@code nonce}, the PKCE verifier) is
 * kept here in memory, found by a random token in a cookie: so only the browser that began a flow
 * can finish it, once. The cookie is {@code SameSite=Lax}, unlike the session's: the browser comes
 * back from the provider's site, and would not send a {@code Strict} one. Thread-safe.
 */
final class Oidc {

  static final String PATH = "/api/sign-in/oidc";
  static final String CALLBACK_PATH = "/api/sign-in/oidc/callback";

  /** How long someone has to sign in at the provider. */
  static final Duration FLOW_AGE = Duration.ofMinutes(10);

  /**
   * Starts the {@code app_user.subject} of everyone who comes this way, so that a {@code sub} is
   * never taken for a local account or for {@link
   * io.github.seud0nym.moneyredux.server.book.Users#LOCAL}: their subjects are in lower case.
   */
  static final String SUBJECT_PREFIX = "OIDC:";

  private static final String COOKIE_PREFIX = "mr_oidc_";

  /** Bounds memory, as anyone on the network can begin a flow: the oldest are forgotten first. */
  private static final int MAX_FLOWS = 1024;

  /** 256 bits; as base64url, 43 characters, the least a PKCE verifier may have. */
  private static final int TOKEN_BYTES = 32;

  private static final SecureRandom RANDOM = new SecureRandom();

  /**
   * A sign-in that is under way at the provider.
   *
   * @param before the session the browser had when it began, which the new one replaces; may be
   *     null
   */
  private record Flow(
      String state,
      String nonce,
      String verifier,
      String redirectUri,
      Sessions.Session before,
      long until) {}

  /**
   * Who came back from the provider.
   *
   * @param before the session the browser had when it began; may be null
   */
  record Arrival(User user, Sessions.Session before) {}

  private final OidcProvider provider;
  private final Set<String> allowedUsers;
  private final InstantSource clock;

  /** By the cookie's token, in the order begun. Guarded by itself. */
  private final Map<String, Flow> flows =
      new LinkedHashMap<>() {
        private static final long serialVersionUID = 1L;

        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Flow> eldest) {
          return size() > MAX_FLOWS;
        }
      };

  private Oidc(OidcSettings settings, String secret, InstantSource clock) {
    this.provider = new OidcProvider(settings.issuer(), settings.clientId(), secret, clock);
    this.allowedUsers = settings.allowedUsers();
    this.clock = clock;
  }

  /**
   * Reads the client secret. The provider is asked for nothing yet, so it may be down.
   *
   * @throws ConfigException as {@link OidcSettings#readSecret}
   */
  static Oidc open(OidcSettings settings, InstantSource clock) throws ConfigException {
    return new Oidc(settings, settings.readSecret(), clock);
  }

  /** Whether this request belongs to the flow, and so needs no session. */
  static boolean needsNoSession(String method, String path) {
    return (method.equals("POST") && path.equals(PATH))
        || (method.equals("GET") && path.equals(CALLBACK_PATH));
  }

  /**
   * Begins a flow, whose cookie goes with the response.
   *
   * @param before the session the browser has now, or null
   * @return the URL the browser signs in at
   * @throws ApiException 403 {@code ORIGIN_NOT_ALLOWED} when the server's own address cannot be
   *     known, so the provider could not be told where to send the browser back to
   */
  String begin(Context ctx, Sessions.Session before) throws OidcException {
    String origin = ctx.attribute(ServerGuard.ORIGIN_ATTR);
    if (origin == null) {
      throw new ApiException(403, ErrorCode.ORIGIN_NOT_ALLOWED, Map.of());
    }
    Flow flow =
        new Flow(
            random(),
            random(),
            random(),
            origin + CALLBACK_PATH,
            before,
            clock.millis() + FLOW_AGE.toMillis());
    String url =
        provider.authorizationUrl(
            flow.redirectUri(), flow.state(), flow.nonce(), challenge(flow.verifier()));
    String token = random();
    synchronized (flows) {
      flows.put(token, flow);
    }
    setCookie(ctx, token, FLOW_AGE.toSeconds());
    return url;
  }

  /** Ends the flow the browser comes back from: whoever signed in at the provider, if they may. */
  Arrival finish(Context ctx) throws OidcException {
    String token = ctx.cookie(cookieName(ctx));
    Flow flow = null;
    if (token != null) {
      synchronized (flows) {
        flow = flows.remove(token);
      }
      setCookie(ctx, "", 0);
    }
    String state = ctx.queryParam("state");
    if (flow == null
        || clock.millis() >= flow.until()
        || state == null
        || !MessageDigest.isEqual(state.getBytes(US_ASCII), flow.state().getBytes(US_ASCII))) {
      throw new OidcException(Reason.STATE_MISMATCH);
    }
    String code = ctx.queryParam("code");
    if (code == null || code.isEmpty() || ctx.queryParam("error") != null) {
      throw new OidcException(Reason.PROVIDER_REFUSED);
    }
    OidcProvider.Person person =
        provider.exchange(code, flow.redirectUri(), flow.verifier(), flow.nonce());
    String subject = SUBJECT_PREFIX + person.subject();
    if (!allows(subject)) {
      throw new OidcException(Reason.USER_NOT_ALLOWED);
    }
    User user = new User(subject, displayName(person), "", null);
    return new Arrival(user, flow.before());
  }

  /**
   * Whether the settings let someone sign in; whether the provider still has them is not known.
   *
   * @param subject as {@link User#subject}, with the prefix
   */
  boolean allows(String subject) {
    return allowedUsers == null
        || allowedUsers.contains(subject.substring(SUBJECT_PREFIX.length()));
  }

  /** The provider's name for the person as the app would take one typed, or else their subject. */
  private static String displayName(OidcProvider.Person person) {
    if (person.name() == null) {
      return person.subject();
    }
    String name =
        Normalizer.normalize(person.name(), Normalizer.Form.NFC)
            .codePoints()
            .filter(c -> !UserAccounts.unprintable(c))
            .limit(UserAccounts.MAX_NAME)
            .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
            .toString()
            .strip();
    return name.isEmpty() ? person.subject() : name;
  }

  /** As the session's cookie, apart by port, and sent back only to the callback's own path. */
  private static String cookieName(Context ctx) {
    return COOKIE_PREFIX + ctx.req().getLocalPort();
  }

  private static void setCookie(Context ctx, String token, long maxAgeSeconds) {
    String secure = Boolean.TRUE.equals(ctx.attribute(ServerGuard.HTTPS_ATTR)) ? "; Secure" : "";
    // Added, not set: the session's cookie may go with the same response.
    ctx.res()
        .addHeader(
            "Set-Cookie",
            cookieName(ctx)
                + "="
                + token
                + "; Path="
                + PATH
                + "; HttpOnly; SameSite=Lax; Max-Age="
                + maxAgeSeconds
                + secure);
  }

  private static String challenge(String verifier) {
    try {
      return base64(MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(US_ASCII)));
    } catch (NoSuchAlgorithmException e) {
      // Every Java platform has it.
      throw new IllegalStateException(e);
    }
  }

  private static String random() {
    byte[] bytes = new byte[TOKEN_BYTES];
    RANDOM.nextBytes(bytes);
    return base64(bytes);
  }

  private static String base64(byte[] bytes) {
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }
}
