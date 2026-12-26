package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.nimbusds.jwt.JWTClaimsSet;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.BookUnlock;
import io.github.seud0nym.moneyredux.server.book.Cipher;
import io.github.seud0nym.moneyredux.server.book.KeyFile;
import io.github.seud0nym.moneyredux.server.book.PasswordKey;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/**
 * Server mode's sign-in through an OIDC provider (issue #438), against {@link FakeOidcProvider}.
 */
class OidcSignInTest extends OidcTestBase {

  // ---- off and on -------------------------------------------------------------------------------

  @Test
  void withoutOidcTheStateSaysSoAndItsRoutesNeedASession() throws Exception {
    oidcOn = false;
    startWithPlainBook();
    assertFalse(get("/api/sign-in", null).json().get("oidc").asBoolean());
    assertError(post(START, null, null), 401, "UNAUTHORIZED");
    assertError(get(CALLBACK + "?code=x&state=y", null), 401, "UNAUTHORIZED");
    assertEquals(0, provider.requests.get());
  }

  @Test
  void withOidcTheStateSaysSoAndStartingTheServerAsksTheProviderNothing() throws Exception {
    startWithPlainBook();
    Resp state = get("/api/sign-in", null);
    assertTrue(state.json().get("oidc").asBoolean(), state.body());
    assertFalse(state.json().get("signedIn").asBoolean());
    assertFalse(state.body().contains(provider.issuer()));
    assertEquals(0, provider.requests.get());
  }

  // ---- the authorization request ----------------------------------------------------------------

  @Test
  void theAuthorizationUrlAsksForACodeWithPkceStateAndNonce() throws Exception {
    startWithPlainBook();
    Flow one = startFlow();
    Flow two = startFlow();
    assertTrue(one.url().startsWith(provider.issuer() + "/authorize?"), "at the provider");
    Map<String, String> q = FakeOidcProvider.query(one.url());
    assertEquals("code", q.get("response_type"));
    assertEquals(FakeOidcProvider.CLIENT_ID, q.get("client_id"));
    assertEquals("http://127.0.0.1:" + app.port() + CALLBACK, q.get("redirect_uri"));
    assertEquals("openid profile", q.get("scope"));
    assertEquals("S256", q.get("code_challenge_method"));
    assertTrue(q.get("code_challenge").matches("[A-Za-z0-9_-]{43}"));
    assertTrue(q.get("state").length() >= 16);
    assertTrue(q.get("nonce").length() >= 16);
    assertNotEquals(q.get("state"), q.get("nonce"));
    Map<String, String> other = FakeOidcProvider.query(two.url());
    for (String fresh : List.of("state", "nonce", "code_challenge")) {
      assertNotEquals(q.get(fresh), other.get(fresh), fresh);
    }
    assertFalse(q.containsKey("client_secret") || q.containsKey("code_verifier"));
    assertNotEquals(one.cookie(), two.cookie());
  }

  @Test
  void theFlowCookieIsHttpOnlyLaxForTheFlowsPathAndTenMinutes() throws Exception {
    startWithPlainBook();
    Resp r = post(START, null, null);
    String cookie = r.cookies("mr_oidc_").get(0);
    assertTrue(cookie.startsWith("mr_oidc_" + app.port() + "="), "named for the port");
    String lower = cookie.toLowerCase(Locale.ROOT);
    assertTrue(lower.contains("httponly"));
    assertTrue(lower.contains("samesite=lax"));
    assertTrue(lower.matches(".*;\\s*path=/api/sign-in/oidc\\s*(;.*)?"), "the flow's path");
    assertTrue(lower.matches(".*;\\s*max-age=600\\b.*"), "ten minutes");
    assertFalse(lower.matches(".*;\\s*secure\\b.*"), "not Secure over plain http");
  }

  @Test
  void behindAProxyTheRedirectUriIsTheBrowsersOriginAndTheCookiesAreSecure() throws Exception {
    access = NetworkAccess.parse("127.0.0.0/8,192.168.0.0/16", "127.0.0.1", null);
    headers.put("X-Forwarded-For", LAN);
    headers.put("X-Forwarded-Proto", "https");
    headers.put("X-Forwarded-Host", "money.home.arpa");
    startWithPlainBook();
    Resp r = post(START, null, null);
    assertTrue(r.cookies("mr_oidc_").get(0).toLowerCase(Locale.ROOT).contains("; secure"));
    Flow flow = startFlow();
    assertEquals(
        "https://money.home.arpa" + CALLBACK,
        FakeOidcProvider.query(flow.url()).get("redirect_uri"));
    unsent.add(SUB);
    // The provider also checks that the token request carries the same redirect_uri.
    Resp back = finish(flow, SUB);
    session(back);
    assertTrue(back.cookies("mr_session_").get(0).toLowerCase(Locale.ROOT).contains("; secure"));
  }

  @Test
  void aLanClientWithoutHttpsCannotStartASignIn() throws Exception {
    access = NetworkAccess.parse("127.0.0.0/8,192.168.0.0/16", "127.0.0.1", null);
    headers.put("X-Forwarded-For", LAN);
    startWithPlainBook();
    Resp r = post(START, null, null);
    assertError(r, 403, "SECRET_NEEDS_TLS");
    assertTrue(r.cookies("mr_oidc_").isEmpty());
  }

  @Test
  void aPageOnAnotherSiteCannotStartASignIn() throws Exception {
    startWithPlainBook();
    headers.put("Origin", "https://canary-elsewhere.example.invalid");
    Resp r = post(START, null, null);
    assertError(r, 403, "ORIGIN_NOT_ALLOWED");
    assertTrue(r.cookies("mr_oidc_").isEmpty());
  }

  @Test
  void aProviderThatCannotBeReachedGives502() throws Exception {
    startWithPlainBook();
    provider.close();
    assertError(post(START, null, null), 502, "OIDC_UNAVAILABLE");
    assertTrue(logged().contains("event=sign_in.oidc_failed"));
    assertTrue(logged().contains("oidc_reason=PROVIDER_UNREACHABLE"));
  }

  @Test
  void anUnusableDiscoveryDocumentOrAnotherIssuerGives502() throws Exception {
    Book.create(bookFile, log).close();
    for (String missing : List.of("authorization_endpoint", "token_endpoint", "jwks_uri")) {
      provider.discovery = d -> d.remove(missing);
      startServer();
      assertError(post(START, null, null), 502, "OIDC_UNAVAILABLE");
    }
    assertTrue(logged().contains("oidc_reason=DISCOVERY_INVALID"));
    provider.discovery = d -> d.put("issuer", "https://canary-other-issuer.example.invalid");
    startServer();
    assertError(post(START, null, null), 502, "OIDC_UNAVAILABLE");
    assertTrue(logged().contains("oidc_reason=ISSUER_MISMATCH"));
    provider.discovery = d -> {};
    provider.discoveryStatus = 500;
    startServer();
    assertError(post(START, null, null), 502, "OIDC_UNAVAILABLE");
  }

  // ---- a successful sign-in ---------------------------------------------------------------------

  @Test
  void aSignInMakesTheUsersRowAndTheSameSessionAsALocalAccounts() throws Exception {
    startWithPlainBook();
    openBookTo(SUB);
    provider.claims = b -> b.claim("name", NAME);
    Flow flow = startFlow();
    unsent.add(SUB);
    // As a browser sends it: a navigation from the provider's site, without any Strict cookie.
    headers.put("Sec-Fetch-Site", "cross-site");
    headers.put("Sec-Fetch-Mode", "navigate");
    Resp back = finish(flow, SUB);
    headers.clear();
    String cookie = session(back);

    String set = back.cookies("mr_session_").get(0).toLowerCase(Locale.ROOT);
    assertTrue(set.startsWith("mr_session_" + app.port() + "="));
    assertTrue(set.contains("httponly"));
    assertTrue(set.contains("samesite=strict"));
    String cleared = back.cookies("mr_oidc_").get(0).toLowerCase(Locale.ROOT);
    assertTrue(cleared.contains("max-age=0"), "the flow cookie is cleared");
    assertEquals(NAME, displayName(SUB), "made at the sign-in");
    assertTrue(logged().contains("event=sign_in.signed_in"));

    assertTrue(get("/api/sign-in", cookie).json().get("signedIn").asBoolean());
    assertEquals(200, get("/api/health", cookie).status());
    Resp mine = get("/api/settings", cookie);
    assertEquals(200, mine.status(), mine.body());
    assertTrue(mine.headers().firstValue(SignIn.SESSION_HEADER).isPresent());
    Socket s = connect(cookie);
    assertTrue(s.firstMessage.get(5, TimeUnit.SECONDS).contains("UNLOCKED"));
    assertUpgradeRefused(null);

    assertEquals(200, post("/api/sign-out", null, cookie).status());
    assertEquals(4401, s.closed.get(8, TimeUnit.SECONDS));
    assertError(get("/api/settings", cookie), 401, "UNAUTHORIZED");
    assertUpgradeRefused(cookie);
  }

  @Test
  void aSignInEndsTheSessionTheBrowserHadWhenItBegan() throws Exception {
    startWithPlainBook();
    String alice = localAccount();
    Resp begun = post(START, null, alice);
    String url = begun.json().get("url").asText();
    String flowCookie = begun.cookies("mr_oidc_").get(0).split(";", 2)[0];
    assertEquals(200, get("/api/settings", alice).status(), "not before it has succeeded");
    unsent.add(SUB);
    session(get(provider.authorize(url, SUB), flowCookie));
    assertError(get("/api/settings", alice), 401, "UNAUTHORIZED");
  }

  @Test
  void anOidcSessionExpiresAfter12IdleHoursAsALocalOneDoes() throws Exception {
    startWithPlainBook();
    openBookTo(SUB);
    String cookie = signInAs(SUB);
    millis += 11 * 60 * MINUTE;
    assertEquals(200, get("/api/settings", cookie).status());
    millis += 12 * 60 * MINUTE + 1000;
    assertError(get("/api/settings", cookie), 401, "UNAUTHORIZED");
  }

  @Test
  void theDisplayNameIsTheNameElseThePreferredUsernameElseTheSub() throws Exception {
    startWithPlainBook();
    String preferred = "CanaryPreferred_13cd";
    provider.claims = b -> b.claim("name", NAME).claim("preferred_username", preferred);
    unlogged.add(preferred);
    String third = "canary.oidc.third@example.invalid";
    openBookTo(SUB, SUB_2, third);
    signInAs(SUB);
    assertEquals(NAME, displayName(SUB));
    provider.claims = b -> b.claim("preferred_username", preferred);
    signInAs(SUB_2);
    assertEquals(preferred, displayName(SUB_2));
    provider.claims = b -> {};
    signInAs(third);
    assertEquals(third, displayName(third));
  }

  @Test
  void aUserIsKnownByTheSubExactlyAsSent() throws Exception {
    startWithPlainBook();
    openBookTo("CanarySubCase_Ab12", "canarysubcase_ab12");
    signInAs("CanarySubCase_Ab12");
    signInAs("canarysubcase_ab12");
    assertEquals("2", oidcRows());
    signInAs("CanarySubCase_Ab12");
    assertEquals("2", oidcRows(), "a second sign-in makes no second row");
  }

  @Test
  void aUserWhoSignsInBeforeThereIsABookGetsTheirRowLater() throws Exception {
    startServer();
    provider.claims = b -> b.claim("name", NAME);
    String cookie = signInAs(SUB);
    Resp made = post("/api/book/setup/plain", "{\"confirmNotEncrypted\":true}", cookie);
    assertEquals(200, made.status(), made.body());
    assertEquals(200, get("/api/settings", cookie).status());
    assertEquals(NAME, displayName(SUB));
  }

  @Test
  void theClientAuthenticatesAsTheProviderSaysItAccepts() throws Exception {
    Book.create(bookFile, log).close();
    String key = "token_endpoint_auth_methods_supported";
    Map<List<String>, String> cases = new LinkedHashMap<>();
    cases.put(List.of("client_secret_post", "client_secret_basic"), "client_secret_basic");
    cases.put(List.of("client_secret_basic"), "client_secret_basic");
    cases.put(List.of("client_secret_post"), "client_secret_post");
    unsent.add(SUB);
    for (var entry : cases.entrySet()) {
      provider.discovery = d -> d.put(key, entry.getKey());
      provider.authMethod = entry.getValue();
      startServer();
      session(finish(startFlow(), SUB));
    }
    assertEquals(List.of(), provider.problems);
  }

  // ---- state and the flow cookie ----------------------------------------------------------------

  @Test
  void aCallbackWithoutTheFlowsCookieOrWithAnUnknownOneIsRefused() throws Exception {
    startWithPlainBook();
    Flow flow = startFlow();
    unsent.add(SUB);
    String back = provider.authorize(flow.url(), SUB);
    assertFailed(get(back, null), "OIDC_SIGN_IN_FAILED", null);
    String forged = "mr_oidc_" + app.port() + "=CANARY_FORGED_FLOW";
    assertFailed(get(back, forged), "OIDC_SIGN_IN_FAILED", null);
    assertEquals(0, provider.tokenRequests.get());
    assertEquals("0", oidcRows());
  }

  @Test
  void aWrongOrMissingStateIsRefused() throws Exception {
    startWithPlainBook();
    unsent.add(SUB);
    Flow flow = startFlow();
    String back = provider.authorize(flow.url(), SUB);
    String wrong = back.replaceFirst("state=[^&]*", "state=CANARY_WRONG_STATE");
    assertFailed(get(wrong, flow.cookie()), "OIDC_SIGN_IN_FAILED", "STATE_MISMATCH");
    Flow next = startFlow();
    String bare = provider.authorize(next.url(), SUB).replaceFirst("&state=[^&]*", "");
    assertFailed(get(bare, next.cookie()), "OIDC_SIGN_IN_FAILED", null);
    assertEquals(0, provider.tokenRequests.get());
  }

  @Test
  void oneFlowsAnswerIsRefusedUnderAnotherFlowsCookie() throws Exception {
    startWithPlainBook();
    unsent.add(SUB);
    Flow mine = startFlow();
    Flow theirs = startFlow();
    String back = provider.authorize(theirs.url(), SUB);
    assertFailed(get(back, mine.cookie()), "OIDC_SIGN_IN_FAILED", "STATE_MISMATCH");
    assertEquals("0", oidcRows());
  }

  @Test
  void aFlowWorksOnlyOnce() throws Exception {
    startWithPlainBook();
    unsent.add(SUB);
    Flow flow = startFlow();
    String back = provider.authorize(flow.url(), SUB);
    session(get(back, flow.cookie()));
    assertFailed(get(back, flow.cookie()), "OIDC_SIGN_IN_FAILED", null);
    // Even with a new code from the provider for the same state and nonce.
    assertFailed(finish(flow, SUB), "OIDC_SIGN_IN_FAILED", null);
    assertEquals(1, provider.tokenRequests.get());
  }

  @Test
  void aFlowLastsTenMinutes() throws Exception {
    startWithPlainBook();
    unsent.add(SUB);
    Flow inTime = startFlow();
    millis += 10 * MINUTE - 1000;
    // Across the end of the year, too: the clock starts at five to midnight on 31 December.
    session(finish(inTime, SUB));
    Flow late = startFlow();
    millis += 10 * MINUTE + 1000;
    assertFailed(finish(late, SUB), "OIDC_SIGN_IN_FAILED", null);
    assertEquals(1, provider.tokenRequests.get());
  }

  @Test
  void anErrorFromTheProviderOrNoCodeIsRefused() throws Exception {
    startWithPlainBook();
    Flow flow = startFlow();
    String state = FakeOidcProvider.query(flow.url()).get("state");
    unsent.add("CANARY_PROVIDER_ERROR_TEXT");
    Resp refused =
        get(
            CALLBACK
                + "?error=access_denied&error_description=CANARY_PROVIDER_ERROR_TEXT&state="
                + state,
            flow.cookie());
    assertFailed(refused, "OIDC_SIGN_IN_FAILED", "PROVIDER_REFUSED");
    Flow next = startFlow();
    String bare = CALLBACK + "?state=" + FakeOidcProvider.query(next.url()).get("state");
    assertFailed(get(bare, next.cookie()), "OIDC_SIGN_IN_FAILED", null);
    assertEquals(0, provider.tokenRequests.get());
  }

  @Test
  void aRefusalAtTheTokenEndpointIsReported() throws Exception {
    startWithPlainBook();
    unsent.add(SUB);
    provider.tokenStatus = 400;
    assertFailed(finish(startFlow(), SUB), "OIDC_SIGN_IN_FAILED", "TOKEN_REFUSED");
    assertEquals("0", oidcRows());
  }

  @Test
  void answersThatAreNotJsonAreRefusedAndNotRepeated() throws Exception {
    Book.create(bookFile, log).close();
    unsent.add(SUB);
    // At the start and within, as a parser's message quotes what it stopped at.
    for (String text :
        List.of(
            FakeOidcProvider.ERROR_TEXT,
            "{\"id_token\":\"" + FakeOidcProvider.ERROR_TEXT + "\",\"keys\":3}",
            "{\"keys\":[{\"kty\":\"" + FakeOidcProvider.ERROR_TEXT + "\"}]}")) {
      startServer();
      provider.discoveryBody = text;
      assertError(post(START, null, null), 502, "OIDC_UNAVAILABLE");
      assertTrue(logged().contains("oidc_reason="));
      provider.discoveryBody = null;
      provider.tokenBody = text;
      assertFailed(finish(startFlow(), SUB), "OIDC_SIGN_IN_FAILED", "TOKEN_INVALID");
      provider.tokenBody = null;
      provider.keysBody = text;
      Resp r = finish(startFlow(), SUB);
      assertEquals(303, r.status());
      assertTrue(r.location().startsWith("/?signInError="), "refused");
      provider.keysBody = null;
    }
    assertEquals("0", oidcRows());
  }

  @Test
  void aProviderGoneBeforeTheCallbackIsReportedAsUnavailable() throws Exception {
    startWithPlainBook();
    unsent.add(SUB);
    Flow flow = startFlow();
    provider.close();
    assertFailed(finish(flow, SUB), "OIDC_UNAVAILABLE", "PROVIDER_UNREACHABLE");
  }

  // ---- the ID token -----------------------------------------------------------------------------

  private Date after(long seconds) {
    return Date.from(clock.instant().plusSeconds(seconds));
  }

  private void assertTokenRefused(String what) throws Exception {
    int before = logged().length();
    Resp r = finish(startFlow(), SUB);
    assertEquals("/?signInError=OIDC_SIGN_IN_FAILED", r.location(), what);
    assertTrue(r.cookies("mr_session_").isEmpty(), what);
    assertTrue(logged().substring(before).contains("oidc_reason=TOKEN_INVALID"), what);
  }

  @Test
  void anIdTokenNotSignedByTheProvidersKeyIsRefused() throws Exception {
    startWithPlainBook();
    unsent.add(SUB);
    // Refused even from a provider that says it may sign so.
    provider.discovery =
        d -> d.put("id_token_signing_alg_values_supported", List.of("RS256", "HS256", "none"));
    for (FakeOidcProvider.Signing signing : FakeOidcProvider.Signing.values()) {
      if (signing != FakeOidcProvider.Signing.RS256) {
        provider.signing = signing;
        assertTokenRefused(signing.name());
      }
    }
    assertEquals("0", oidcRows());
  }

  @Test
  void anIdTokenWithWrongOrMissingClaimsIsRefused() throws Exception {
    startWithPlainBook();
    unsent.add(SUB);
    Map<String, Consumer<JWTClaimsSet.Builder>> cases = new LinkedHashMap<>();
    cases.put("issuer", b -> b.issuer("https://canary-other-issuer.example.invalid"));
    cases.put("no issuer", b -> b.issuer(null));
    cases.put("audience", b -> b.audience("canary-other-client"));
    cases.put("no audience", b -> b.audience((String) null));
    cases.put("azp of another", b -> b.claim("azp", "canary-other-client"));
    cases.put(
        "several audiences without azp",
        b -> b.audience(List.of(FakeOidcProvider.CLIENT_ID, "canary-other-client")));
    cases.put("expired beyond the skew", b -> b.expirationTime(after(-61)));
    cases.put("no expiry", b -> b.expirationTime(null));
    cases.put("no issue time", b -> b.issueTime(null));
    cases.put("no sub", b -> b.subject(null));
    cases.put("blank sub", b -> b.subject(""));
    cases.put("nonce", b -> b.claim("nonce", "CANARY_WRONG_NONCE"));
    cases.put("no nonce", b -> b.claim("nonce", null));
    for (var entry : cases.entrySet()) {
      provider.claims = entry.getValue();
      assertTokenRefused(entry.getKey());
    }
    assertEquals("0", oidcRows());
  }

  @Test
  void anIdTokenWithinTheSkewOrWithSeveralAudiencesAndOurAzpIsAccepted() throws Exception {
    startWithPlainBook();
    provider.claims = b -> b.expirationTime(after(-30));
    signInAs(SUB);
    provider.claims =
        b ->
            b.audience(List.of(FakeOidcProvider.CLIENT_ID, "canary-other-client"))
                .claim("azp", FakeOidcProvider.CLIENT_ID);
    signInAs(SUB_2);
  }

  // ---- who may sign in --------------------------------------------------------------------------

  @Test
  void onlyTheListedSubsMaySignInAndTheirCaseCounts() throws Exception {
    allowedUsers = Set.of(SUB);
    startWithPlainBook();
    openBookTo(SUB, SUB_2);
    for (String other : List.of(SUB_2, SUB.toUpperCase(Locale.ROOT))) {
      unsent.add(other);
      assertFailed(finish(startFlow(), other), "OIDC_USER_NOT_ALLOWED", "USER_NOT_ALLOWED");
    }
    assertEquals("0", oidcRows(), "no row for someone refused");
    signInAs(SUB);
    assertEquals("1", oidcRows());
  }

  // ---- local accounts and OIDC users apart ------------------------------------------------------

  @Test
  void aSubEqualToALocalAccountsSubjectIsNotThatAccount() throws Exception {
    startWithPlainBook();
    String alice = localAccount();
    String aliceSubject = ALICE.toLowerCase(Locale.ROOT);
    provider.claims = b -> b.claim("name", ALICE);
    openBookTo(aliceSubject, "local");
    // The sub is the local account's subject, which the list of users may hold as a name.
    String cookie = session(finish(startFlow(), aliceSubject));
    String local = session(finish(startFlow(), "local"));
    assertEquals(ALICE, displayName(aliceSubject));
    assertEquals("2", oidcRows());

    long version = get("/api/settings", cookie).json().get("version").asLong();
    String change =
        "{\"locale\":\"de-DE\",\"fyStartMonth\":2,\"fyStartDay\":1,\"firstDayOfWeek\":1,"
            + "\"version\":"
            + version
            + "}";
    assertEquals(200, send("PUT", "/api/settings", change, cookie).status());
    for (String other : List.of(alice, local)) {
      assertNotEquals("de-DE", get("/api/settings", other).json().get("locale").asText());
    }
  }

  @Test
  void theBookStateSaysWhetherTheUserHasASignInPassword() throws Exception {
    startWithPlainBook();
    openBookTo(SUB);
    String alice = localAccount();
    String oidc = signInAs(SUB);
    JsonNode local = get("/api/book/state", alice).json();
    assertTrue(local.get("signedIn").asBoolean());
    assertTrue(local.get("hasSignInPassword").asBoolean());
    JsonNode other = get("/api/book/state", oidc).json();
    assertTrue(other.get("signedIn").asBoolean());
    assertFalse(other.get("hasSignInPassword").asBoolean());
  }

  @Test
  void theUserListHoldsOnlyLocalAccountsAndSaysThatOthersCanSignIn() throws Exception {
    startWithPlainBook();
    String alice = localAccount();
    provider.claims = b -> b.claim("name", NAME);
    String oidc = signInAs(SUB);
    Resp mine = get("/api/users", oidc);
    assertEquals(200, mine.status(), mine.body());
    assertTrue(mine.json().get("oidc").asBoolean(), mine.body());
    assertEquals(1, mine.json().get("users").size());
    assertEquals(ALICE, mine.json().get("users").get(0).get("name").asText());
    assertFalse(mine.json().get("users").get(0).get("self").asBoolean());
    Resp hers = get("/api/users", alice);
    assertTrue(hers.json().get("oidc").asBoolean(), hers.body());
    assertEquals(1, hers.json().get("users").size());
    assertTrue(hers.json().get("users").get(0).get("self").asBoolean());
    oidcOn = false;
    startServer();
    Resp again =
        post("/api/sign-in", "{\"name\":\"" + ALICE + "\",\"password\":\"" + PW + "\"}", null);
    String pair = again.cookies("mr_session_").get(0).split(";", 2)[0];
    assertFalse(get("/api/users", pair).json().get("oidc").asBoolean());
  }

  @Test
  void anOidcUserCannotUseAPasswordRouteEvenWithALocalAccountsNameAndPassword() throws Exception {
    startWithPlainBook();
    openBookTo(SUB);
    String alice = localAccount();
    provider.claims = b -> b.claim("name", ALICE);
    String oidc = signInAs(SUB);
    String id = get("/api/users", alice).json().get("users").get(0).get("id").asText();
    String own = "\"ownPassword\":\"" + PW + "\"";
    Map<String, String> routes = new LinkedHashMap<>();
    routes.put(
        "/api/users", "{\"name\":\"CanaryCarol\",\"password\":\"CANARY_PW_CAROL\"," + own + "}");
    routes.put("/api/users/remove", "{\"id\":\"" + id + "\"," + own + "}");
    routes.put("/api/users/password", "{\"password\":\"CANARY_PW_NEW_2b77\"," + own + "}");
    routes.put("/api/users/book-unlock", "{" + own + ",\"bookPassword\":\"" + BOOK_PW + "\"}");
    routes.put("/api/users/book-unlock/off", "{" + own + "}");
    unsent.addAll(List.of("CANARY_PW_CAROL", "CANARY_PW_NEW_2b77", BOOK_PW));
    for (var route : routes.entrySet()) {
      assertError(post(route.getKey(), route.getValue(), oidc), 409, "NO_SIGN_IN_PASSWORD");
    }
    Resp unlock = get("/api/users/book-unlock", oidc);
    assertEquals(200, unlock.status(), unlock.body());
    assertFalse(unlock.json().get("on").asBoolean());
    headers.put("X-MoneyRedux-Book", "01900000-0000-7000-8000-0000000000ff");
    assertError(get("/api/users/book-unlock", oidc), 404, "NOT_FOUND");
    headers.clear();
    Resp after = get("/api/users", alice);
    assertEquals(1, after.json().get("users").size());
    Resp still =
        post("/api/sign-in", "{\"name\":\"" + ALICE + "\",\"password\":\"" + PW + "\"}", null);
    assertEquals(200, still.status(), still.body());
    String pair = still.cookies("mr_session_").get(0).split(";", 2)[0];
    unsent.add(pair.substring(pair.indexOf('=') + 1));
  }

  // ---- the encrypted book, and proxy headers ----------------------------------------------------

  @Test
  void anOidcSignInLeavesAnEncryptedBookLockedUntilTheBookPasswordIsTyped() throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    unsent.add(BOOK_PW);
    byte[] dataKey = BookUnlock.newDataKey();
    Book.create(bookFile, dataKey, log).close();
    KeyFile.create(dataKey, PasswordKey.utf8Nfc(BOOK_PW)).writeFirst(bookFile, log);
    startServer();
    openBookTo(SUB);
    String cookie = signInAs(SUB);
    JsonNode locked = get("/api/book/state", cookie).json();
    assertEquals("LOCKED", locked.get("state").asText());
    assertTrue(locked.get("signedIn").asBoolean());
    assertFalse(locked.get("hasSignInPassword").asBoolean());
    Resp unlocked = post("/api/book/unlock", "{\"password\":\"" + BOOK_PW + "\"}", cookie);
    assertEquals(200, unlocked.status(), unlocked.body());
    assertEquals("UNLOCKED", get("/api/book/state", cookie).json().get("state").asText());
    assertEquals(200, get("/api/settings", cookie).status());
  }

  @Test
  void aUserNameInAProxysHeaderIsNotASignIn() throws Exception {
    access = NetworkAccess.parse("127.0.0.0/8,192.168.0.0/16", "127.0.0.1", null);
    startWithPlainBook();
    headers.put("X-Forwarded-For", LAN);
    headers.put("X-Forwarded-Proto", "https");
    localAccount();
    signInAs(SUB);
    for (String header :
        List.of("Remote-User", "X-Forwarded-User", "X-Auth-Request-User", "X-authentik-username")) {
      for (String user : List.of(SUB, ALICE)) {
        headers.put(header, user);
        assertError(get("/api/users", null), 401, "UNAUTHORIZED");
        assertError(get("/api/book/state", null), 401, "UNAUTHORIZED");
        Resp state = get("/api/sign-in", null);
        assertFalse(state.json().get("signedIn").asBoolean(), header);
        assertTrue(state.cookies("mr_session_").isEmpty(), header);
        assertUpgradeRefused(null);
        headers.remove(header);
      }
    }
  }
}
