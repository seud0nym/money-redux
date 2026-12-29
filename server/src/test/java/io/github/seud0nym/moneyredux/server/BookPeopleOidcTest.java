package io.github.seud0nym.moneyredux.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.BookUnlock;
import io.github.seud0nym.moneyredux.server.book.Cipher;
import io.github.seud0nym.moneyredux.server.book.KeyFile;
import io.github.seud0nym.moneyredux.server.book.PasswordKey;
import io.github.seud0nym.moneyredux.server.book.Users;
import java.nio.file.Files;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A book's people who sign in through an OIDC provider (issue #613), against {@link
 * FakeOidcProvider}. One book, the one {@code book-file} names.
 */
class BookPeopleOidcTest extends OidcTestBase {

  private static final String OIDC_A = "OIDC:" + SUB;
  private static final ObjectMapper JSON = new ObjectMapper();

  private Books books;

  @BeforeEach
  void noSubInTheLog() {
    unlogged.addAll(List.of(SUB, SUB_2, BOOK_PW));
  }

  /** As the app starts: every book, not the one holder the base class serves. */
  @Override
  void startServer() throws Exception {
    stopServer();
    Config c =
        new Config(
            Mode.SERVER,
            "127.0.0.1",
            0,
            data,
            true,
            data.resolve("logs"),
            bookFile,
            Duration.ofSeconds(15),
            access,
            true,
            false,
            false,
            null);
    Oidc oidc =
        oidcOn
            ? Oidc.open(
                new OidcSettings(
                    provider.issuer(), FakeOidcProvider.CLIENT_ID, secretFile, allowedUsers),
                clock)
            : null;
    SignIn signIn =
        SignIn.open(
            data, log, new UnlockThrottle(() -> 0L), clock, new PasswordKey.Params(64, 1, 1), oidc);
    books = Books.start(c, log, Locale.getDefault(), () -> new UnlockThrottle(() -> 0L));
    tracker = WindowTracker.counting();
    app =
        ServerApp.create(
            c, log, tracker, null, signIn, books, Clock.systemDefaultZone(), cfg -> {});
    app.start(c.host(), 0);
  }

  @Override
  void stopServer() {
    super.stopServer();
    if (books != null) {
      books.close();
      books = null;
    }
  }

  // ---- helpers ----------------------------------------------------------------------------------

  private static void addSignIn(Book book) {
    Users.ensure(book.dsl(), OIDC_A, NAME, "en-AU");
  }

  /** A book from before lists had people, in which {@link #SUB} has signed in. */
  private void bookWithASignIn() {
    try (Book book = Book.create(bookFile, log)) {
      addSignIn(book);
    }
  }

  private JsonNode listFile() throws Exception {
    return JSON.readTree(Files.readAllBytes(data.resolve("books.json")));
  }

  private JsonNode entry() throws Exception {
    JsonNode entry = listFile().required("books").get(0);
    unlogged.add(entry.required("id").asText());
    return entry;
  }

  private String bookId() throws Exception {
    return entry().required("id").asText();
  }

  private List<String> peopleInFile() throws Exception {
    List<String> out = new ArrayList<>();
    entry().required("people").forEach(p -> out.add(p.asText()));
    return out;
  }

  private String holder() throws Exception {
    return JSON.readTree(Files.readAllBytes(data.resolve(SignIn.ACCOUNTS_FILE)))
        .required("accounts")
        .get(0)
        .required("holder")
        .asText();
  }

  private JsonNode ok(Resp r) throws Exception {
    assertEquals(200, r.status(), r.body());
    return r.json();
  }

  private int booksSeen(String cookie) throws Exception {
    return ok(get("/api/books", cookie)).required("books").size();
  }

  private JsonNode people(String cookie) throws Exception {
    return ok(get("/api/books/" + bookId() + "/people", cookie));
  }

  private JsonNode person(String cookie, String name) throws Exception {
    JsonNode answer = people(cookie);
    for (String list : List.of("people", "others")) {
      for (JsonNode p : answer.required(list)) {
        if (p.required("name").asText().equals(name)) {
          return p;
        }
      }
    }
    return fail("nobody of that name");
  }

  /** The body of a change; {@code password} null for someone who has none. */
  private Resp change(String what, String name, String password, String cookie) throws Exception {
    var body = JSON.createObjectNode().put("id", person(cookie, name).required("id").asText());
    if (password != null) {
      body.put("ownPassword", password);
    }
    return post("/api/books/" + bookId() + "/people" + what, body.toString(), cookie);
  }

  private String signInAlice() throws Exception {
    return post("/api/sign-in", "{\"name\":\"" + ALICE + "\",\"password\":\"" + PW + "\"}", null)
        .cookies("mr_session_")
        .get(0)
        .split(";", 2)[0];
  }

  // ---- tests ------------------------------------------------------------------------------------

  @Test
  void signInsAlreadyInAnOpenBookAreAddedAtTheUpgrade() throws Exception {
    bookWithASignIn();

    startServer();

    assertEquals(List.of(OIDC_A), peopleInFile());
    assertEquals(NAME, listFile().required("oidcPeople").required(OIDC_A).asText());
    assertFalse(entry().has("addSignIns"));
    assertEquals(1, booksSeen(signInAs(SUB)));
    assertEquals(0, booksSeen(signInAs(SUB_2)));
  }

  @Test
  void theFirstAccountJoinsTheOidcPeopleAlreadyOnABook() throws Exception {
    bookWithASignIn();
    startServer();

    String alice = localAccount();

    assertEquals(Set.of(OIDC_A, holder()), Set.copyOf(peopleInFile()));
    assertEquals(1, booksSeen(alice));
    assertTrue(person(alice, NAME).required("oidc").asBoolean());
  }

  @Test
  void signInsInALockedBookAreAddedWhenItIsUnlocked() throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    byte[] key = BookUnlock.newDataKey();
    try (Book book = Book.create(bookFile, key, log)) {
      addSignIn(book);
    }
    KeyFile.create(key, BOOK_PW.getBytes(UTF_8)).writeFirst(bookFile, log);
    startServer();
    assertTrue(entry().required("addSignIns").asBoolean());
    assertEquals(List.of(), peopleInFile());
    String alice = localAccount();
    // Still to be added after a restart, until the book is first open.
    startServer();
    assertTrue(entry().required("addSignIns").asBoolean());
    alice = signInAlice();

    ok(post("/api/book/unlock", "{\"password\":\"" + BOOK_PW + "\"}", alice));

    assertEquals(Set.of(OIDC_A, holder()), Set.copyOf(peopleInFile()));
    assertFalse(entry().has("addSignIns"));
    assertEquals(1, booksSeen(signInAs(SUB)));
  }

  @Test
  void aLockedBookIsNotDeletedBeforeTheOidcPeopleInItAreKnown() throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    byte[] key = BookUnlock.newDataKey();
    try (Book book = Book.create(bookFile, key, log)) {
      addSignIn(book);
    }
    KeyFile.create(key, BOOK_PW.getBytes(UTF_8)).writeFirst(bookFile, log);
    startServer();
    String alice = localAccount();
    String path = "/api/books/" + bookId();
    String body = "{\"password\":\"" + BOOK_PW + "\"}";

    Resp locked = post(path + "/delete", body, alice);
    assertEquals(423, locked.status(), locked.body());
    assertEquals("BOOK_LOCKED", locked.json().required("code").asText());
    ok(post("/api/book/unlock", body, alice));
    for (Resp shared :
        List.of(post(path + "/delete", body, alice), get(path + "/deletion", alice))) {
      assertEquals(409, shared.status(), shared.body());
      assertEquals("BOOK_SHARED", shared.json().required("code").asText());
    }
    assertTrue(Files.isRegularFile(bookFile));
    ok(change("/remove", NAME, PW, alice));

    assertEquals(204, post(path + "/delete", body, alice).status());

    assertFalse(Files.exists(bookFile));
    assertEquals(0, booksSeen(alice));
  }

  @Test
  void someoneTakenOffALockedBookIsNotAddedAgainWhenItIsUnlocked() throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    byte[] key = BookUnlock.newDataKey();
    try (Book book = Book.create(bookFile, key, log)) {
      addSignIn(book);
    }
    KeyFile.create(key, BOOK_PW.getBytes(UTF_8)).writeFirst(bookFile, log);
    startServer();
    String alice = localAccount();
    provider.claims = b -> b.claim("name", NAME);
    signInAs(SUB);
    ok(change("", NAME, PW, alice));
    ok(change("/remove", NAME, PW, alice));
    startServer();
    alice = signInAlice();

    ok(post("/api/book/unlock", "{\"password\":\"" + BOOK_PW + "\"}", alice));

    assertEquals(List.of(holder()), peopleInFile());
    assertFalse(entry().has("addSignIns"));
    assertFalse(entry().has("takenOff"));
    assertEquals(0, booksSeen(signInAs(SUB)));
  }

  @Test
  void aBookWhoseOidcPeopleMayNoLongerSignInGetsACode() throws Exception {
    bookWithASignIn();
    startServer();
    localAccount();
    provider.claims = b -> b.claim("name", NAME);
    ok(change("/remove", ALICE, null, signInAs(SUB)));
    allowedUsers = Set.of(SUB);
    startServer();
    assertFalse(Files.exists(data.resolve("books-code.txt")));
    allowedUsers = Set.of(SUB_2);

    startServer();

    unlogged.add(Files.readString(data.resolve("books-code.txt")).strip());
  }

  @Test
  void someoneWhoSignedInIsRememberedByNameAndCanBeAdded() throws Exception {
    startWithPlainBook();
    String alice = localAccount();
    provider.claims = b -> b.claim("name", NAME);
    assertEquals(0, booksSeen(signInAs(SUB)));
    startServer();
    assertEquals(NAME, listFile().required("oidcPeople").required(OIDC_A).asText());
    alice = signInAlice();
    assertTrue(person(alice, NAME).required("oidc").asBoolean());
    assertEquals(NAME, people(alice).required("others").get(0).required("name").asText());

    ok(change("", NAME, PW, alice));

    assertEquals(1, booksSeen(signInAs(SUB)));
    assertTrue(peopleInFile().contains(OIDC_A));
  }

  @Test
  void someoneWhoSignsInThroughOidcSharesAndRemovesWithoutAPassword() throws Exception {
    bookWithASignIn();
    startServer();
    String alice = localAccount();
    String other = "CanaryOidcOther_613";
    provider.claims = b -> b.claim("name", other);
    signInAs(SUB_2);
    unlogged.add(other);
    provider.claims = b -> b.claim("name", NAME);
    String cookie = signInAs(SUB);
    assertTrue(person(cookie, NAME).required("self").asBoolean());

    ok(change("", other, null, cookie));
    ok(change("/remove", ALICE, null, cookie));

    assertEquals(Set.of(OIDC_A, "OIDC:" + SUB_2), Set.copyOf(peopleInFile()));
    assertEquals(0, booksSeen(alice));
  }

  @Test
  void removingSomeoneWhoSignsInThroughOidcClosesTheirSocket() throws Exception {
    bookWithASignIn();
    startServer();
    String alice = localAccount();
    provider.claims = b -> b.claim("name", NAME);
    String cookie = signInAs(SUB);
    Socket s = connect(cookie);
    s.firstMessage.get(5, TimeUnit.SECONDS);

    ok(change("/remove", NAME, PW, alice));

    assertEquals(4404, s.closed.get(8, TimeUnit.SECONDS));
    assertEquals(0, booksSeen(cookie));
  }

  @Test
  void aBookWithOnlyOidcPeopleGetsACodeWhileOidcIsOffAndKeepsThem() throws Exception {
    bookWithASignIn();
    startServer();
    localAccount();
    provider.claims = b -> b.claim("name", NAME);
    ok(change("/remove", ALICE, null, signInAs(SUB)));
    oidcOn = false;

    startServer();

    String code = Files.readString(data.resolve("books-code.txt")).strip();
    unlogged.add(code);
    String alice = signInAlice();
    assertEquals(0, booksSeen(alice));
    ok(post("/api/books/code", "{\"code\":\"" + code + "\"}", alice));
    assertEquals(1, booksSeen(alice));
    assertEquals(Set.of(OIDC_A, holder()), Set.copyOf(peopleInFile()));
  }

  @Test
  void withOidcOnAListMadeAgainGetsACodeThatAnOidcPersonCanUse() throws Exception {
    Files.createDirectories(data.resolve("books"));
    bookWithASignIn();

    startServer();

    assertTrue(Files.isRegularFile(data.resolve("books-code.txt")), "no code for the books");
    String code = Files.readString(data.resolve("books-code.txt")).strip();
    unlogged.add(code);
    assertEquals(List.of(), peopleInFile());
    String cookie = signInAs(SUB);
    assertEquals(0, booksSeen(cookie));
    ok(post("/api/books/code", "{\"code\":\"" + code + "\"}", cookie));
    assertEquals(List.of(OIDC_A), peopleInFile());
    assertEquals(1, booksSeen(cookie));
  }
}
