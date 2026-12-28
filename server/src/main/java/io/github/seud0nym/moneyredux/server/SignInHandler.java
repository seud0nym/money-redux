package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.BookException;
import io.github.seud0nym.moneyredux.server.book.PasswordKey;
import io.github.seud0nym.moneyredux.server.book.Users;
import io.github.seud0nym.moneyredux.server.log.Code;
import io.github.seud0nym.moneyredux.server.log.Field;
import io.javalin.config.JavalinConfig;
import io.javalin.http.Context;
import io.javalin.http.Handler;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiContent;
import io.javalin.openapi.OpenApiNullable;
import io.javalin.openapi.OpenApiRequestBody;
import io.javalin.openapi.OpenApiResponse;
import java.nio.CharBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The routes of server mode's sign-in ({@link SignIn}): signing in and out, the first account, the
 * accounts, one's own password, whether it unlocks the book, and signing in through an OIDC
 * provider when the operator set one. Not registered in standalone. Those that carry a password
 * follow the secrets rule (403 {@code SECRET_NEEDS_TLS}) and read their body with {@link
 * SecretBody}. Names travel in bodies, never in a URL, which a proxy may log.
 */
final class SignInHandler {

  static final String PATH = "/api/sign-in";
  static final String FIRST_PATH = "/api/sign-in/first";
  static final String OUT_PATH = "/api/sign-out";
  static final String USERS_PATH = "/api/users";
  static final String REMOVE_USER_PATH = "/api/users/remove";
  static final String PASSWORD_PATH = "/api/users/password";
  static final String BOOK_UNLOCK_PATH = "/api/users/book-unlock";
  static final String BOOK_UNLOCK_OFF_PATH = "/api/users/book-unlock/off";

  private static final String CODE = "code";
  private static final String ID = "id";
  private static final String NAME = "name";
  private static final String PASSWORD = "password";
  private static final String OWN_PASSWORD = "ownPassword";
  private static final String BOOK_PASSWORD = "bookPassword";

  private final SignIn signIn;
  private final Books books;
  private final Log log;

  private SignInHandler(SignIn signIn, Books books, Log log) {
    this.signIn = signIn;
    this.books = books;
    this.log = log;
  }

  /**
   * Registers the routes.
   *
   * @param books the books its users' rows are made in, and which their passwords may unlock; may
   *     be null
   */
  static void install(JavalinConfig cfg, SignIn signIn, Books books, Log log) {
    SignInHandler h = new SignInHandler(signIn, books, log);
    cfg.routes.get(PATH, h::state);
    cfg.routes.post(PATH, h::signIn);
    cfg.routes.post(FIRST_PATH, h::first);
    cfg.routes.post(OUT_PATH, h::signOut);
    cfg.routes.get(USERS_PATH, h::users);
    cfg.routes.post(USERS_PATH, h::addUser);
    cfg.routes.post(REMOVE_USER_PATH, h::removeUser);
    cfg.routes.post(PASSWORD_PATH, h::changePassword);
    cfg.routes.get(BOOK_UNLOCK_PATH, BookHandler.masked(h::bookUnlock));
    cfg.routes.post(BOOK_UNLOCK_PATH, BookHandler.masked(h.forBook(h::turnOnBookUnlock)));
    cfg.routes.post(BOOK_UNLOCK_OFF_PATH, h.forBook(h::turnOffBookUnlock));
    if (signIn.hasOidc()) {
      cfg.routes.post(Oidc.PATH, h::beginOidc);
      cfg.routes.get(Oidc.CALLBACK_PATH, h::finishOidc);
    }
  }

  /**
   * What the sign-in screen needs to know; given to anyone the network rules admit, so it names
   * nobody.
   *
   * @param signedIn the request carried a session
   * @param firstAccountNeeded there is no account yet: the first is made with the server's code
   * @param secretsAllowed this client may send a password, or sign in through the OIDC provider
   * @param oidc people can also sign in through an OIDC provider
   * @param unsynced told only to someone signed in: a change to the accounts is in use but might
   *     not survive a power cut
   */
  public record SignInState(
      boolean signedIn,
      boolean firstAccountNeeded,
      boolean secretsAllowed,
      boolean oidc,
      boolean unsynced) {}

  /** Where the browser goes to sign in at the OIDC provider. */
  public record OidcSignIn(String url) {}

  /** Request of {@code POST /api/sign-in}. */
  public record SignInRequest(String name, String password) {}

  /** Request of {@code POST /api/sign-in/first}: the code is in the server's data folder. */
  public record FirstAccount(String code, String name, String password) {}

  /** Request of {@code POST /api/users}: the new account, and the caller's own password again. */
  public record NewUser(String name, String password, String ownPassword) {}

  /** Request of {@code POST /api/users/remove}: the account's id, and the caller's own password. */
  public record RemoveUser(String id, String ownPassword) {}

  /**
   * Request of {@code POST /api/users/password}: the caller's new password, and the current one.
   */
  public record NewOwnPassword(String password, String ownPassword) {}

  /** Request of {@code POST /api/users/book-unlock}: the caller's own password, and the book's. */
  public record TurnOnSignInUnlock(String ownPassword, String bookPassword) {}

  /** Request of {@code POST /api/users/book-unlock/off}. */
  public record OwnPassword(String ownPassword) {}

  /** Whether the caller's sign-in password also unlocks the book. */
  public record SignInUnlock(boolean on) {}

  /**
   * @param id of this account, not of a later one with its name; until the server restarts
   * @param self this is the account signed in
   */
  public record UserItem(String id, String name, boolean self) {}

  /**
   * Everyone with an account here, in the order they were made.
   *
   * @param oidc people can also sign in through an OIDC provider: they have no account here, so
   *     they are not in the list
   * @param unsynced a change to the accounts is in use but might not survive a power cut: the data
   *     folder could not be synced
   * @param added the {@link UserItem#id} of the account this request made, whose name may not be
   *     quite the one typed; null in every other answer
   */
  public record UserList(
      List<UserItem> users, boolean oidc, boolean unsynced, @OpenApiNullable String added) {}

  @OpenApi(
      path = PATH,
      methods = HttpMethod.GET,
      operationId = "getSignIn",
      summary = "Server mode: whether this window is signed in, and what it can do if not",
      description = "Needs no session, so it also shows that the server is up.",
      tags = {"Sign-in"},
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = SignInState.class)})
      })
  private void state(Context ctx) {
    answer(ctx, signIn.signedIn(ctx));
  }

  @OpenApi(
      path = PATH,
      methods = HttpMethod.POST,
      operationId = "signIn",
      summary = "Server mode: sign in with a local account",
      description =
          "Answers with the session's cookie. Also unlocks the book this person used last, if it is"
              + " locked and they turned that on; if it cannot, the book stays locked and the answer is the same. Errors:"
              + " 400 INVALID_REQUEST, 401 SIGN_IN_FAILED (the name or the password: not said which),"
              + " 403 SECRET_NEEDS_TLS, 429 UNLOCK_THROTTLED (retryAfterSeconds).",
      tags = {"Sign-in"},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = SignInRequest.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = SignInState.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "401",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "403",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "429",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  private void signIn(Context ctx) throws Exception {
    BookHandler.requireSafeForSecrets(ctx);
    try (SecretBody body = SecretBody.read(ctx, Set.of(NAME, PASSWORD))) {
      char[] name = body.requiredString(NAME);
      byte[] password = bytes(body, PASSWORD);
      try {
        UserAccounts.User user = signIn.signIn(ctx, name, password);
        // One at most: trying them all would make a sign-in slower with every book.
        BookHolder book = books == null ? null : books.forSignIn(user);
        if (book != null) {
          book.unlockWithUserPassword(user.holder(), password);
        }
        ensureInBook(ctx, user);
      } finally {
        Arrays.fill(password, (byte) 0);
      }
    }
    answer(ctx, true);
  }

  @OpenApi(
      path = Oidc.PATH,
      methods = HttpMethod.POST,
      operationId = "beginOidcSignIn",
      summary = "Server mode: begin to sign in through the OIDC provider",
      description =
          "Answers with the provider's URL, for the browser to go to, and a cookie that only this"
              + " browser can finish with. The provider sends it back to"
              + " /api/sign-in/oidc/callback, which answers with the session's cookie and goes on to"
              + " the app, at / or, if it failed, at /?signInError= and OIDC_SIGN_IN_FAILED,"
              + " OIDC_USER_NOT_ALLOWED, OIDC_UNAVAILABLE or SECRET_NEEDS_TLS. Errors: 401"
              + " UNAUTHORIZED (no provider is set), 403 SECRET_NEEDS_TLS, 502 OIDC_UNAVAILABLE.",
      tags = {"Sign-in"},
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = OidcSignIn.class)}),
        @OpenApiResponse(
            status = "401",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "403",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "502",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  private void beginOidc(Context ctx) {
    // The session it leads to must not cross the network in clear, no more than a password's.
    BookHandler.requireSafeForSecrets(ctx);
    ctx.json(new OidcSignIn(signIn.beginOidc(ctx)));
  }

  /**
   * Where the provider sends the browser back to. The browser shows this answer, so it always leads
   * to the app, which says what went wrong. The app's own requests then carry the session's {@code
   * SameSite=Strict} cookie: its page is this site's, whichever site led to it.
   */
  private void finishOidc(Context ctx) throws Exception {
    String to = "/";
    try {
      BookHandler.requireSafeForSecrets(ctx);
      ensureInBook(ctx, signIn.finishOidc(ctx));
    } catch (ApiException e) {
      to = "/?signInError=" + e.code();
    }
    ctx.status(303).header("Location", to);
  }

  @OpenApi(
      path = FIRST_PATH,
      methods = HttpMethod.POST,
      operationId = "makeFirstAccount",
      summary = "Server mode: make the first account with the server's code, and sign in",
      description =
          "The code is in sign-in-code.txt in the server's data folder while there is no account."
              + " This account may open every book."
              + " Errors: 400 INVALID_REQUEST or USER_NAME_INVALID, 403 SECRET_NEEDS_TLS or"
              + " SIGN_IN_CODE_WRONG, 409 SIGN_IN_ACCOUNT_EXISTS, 429 UNLOCK_THROTTLED"
              + " (retryAfterSeconds).",
      tags = {"Sign-in"},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = FirstAccount.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = SignInState.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "403",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "429",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  private void first(Context ctx) throws Exception {
    BookHandler.requireSafeForSecrets(ctx);
    try (SecretBody body = SecretBody.read(ctx, Set.of(CODE, NAME, PASSWORD))) {
      char[] code = body.requiredString(CODE);
      char[] name = newName(body);
      byte[] password = bytes(body, PASSWORD);
      try {
        ensureInBook(ctx, signIn.first(ctx, code, name, password));
      } finally {
        Arrays.fill(password, (byte) 0);
      }
    }
    answer(ctx, true);
  }

  @OpenApi(
      path = OUT_PATH,
      methods = HttpMethod.POST,
      operationId = "signOut",
      summary = "Server mode: end this browser's session, and close its windows' connections",
      tags = {"Sign-in"},
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = SignInState.class)}),
        @OpenApiResponse(
            status = "401",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  private void signOut(Context ctx) {
    signIn.signOut(ctx);
    answer(ctx, false);
  }

  @OpenApi(
      path = USERS_PATH,
      methods = HttpMethod.GET,
      operationId = "listUsers",
      summary = "Server mode: everyone with an account to sign in with",
      tags = {"Sign-in"},
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = UserList.class)}),
        @OpenApiResponse(
            status = "401",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  private void users(Context ctx) {
    answerUsers(ctx, null);
  }

  private void answerUsers(Context ctx, String added) {
    String self = SignIn.session(ctx.attributeMap()).user().subject();
    ctx.json(
        new UserList(
            signIn.users().stream()
                .map(u -> new UserItem(u.id(), u.name(), u.subject().equals(self)))
                .toList(),
            signIn.hasOidc(),
            signIn.accountsUnsynced(),
            added));
  }

  @OpenApi(
      path = USERS_PATH,
      methods = HttpMethod.POST,
      operationId = "addUser",
      summary = "Server mode: add an account, after your own password is typed again",
      description =
          "They may open no book until someone shares one with them: added is the new account's id."
              + " Errors: 400 INVALID_REQUEST or USER_NAME_INVALID, 401 SIGN_IN_FAILED (your own"
              + " password), 403 SECRET_NEEDS_TLS, 409 USER_EXISTS or NO_SIGN_IN_PASSWORD, 429 UNLOCK_THROTTLED"
              + " (retryAfterSeconds).",
      tags = {"Sign-in"},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = NewUser.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = UserList.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "401",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "403",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "429",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  private void addUser(Context ctx) {
    BookHandler.requireSafeForSecrets(ctx);
    String added;
    try (SecretBody body = SecretBody.read(ctx, Set.of(NAME, PASSWORD, OWN_PASSWORD))) {
      char[] name = newName(body);
      byte[] password = bytes(body, PASSWORD);
      byte[] own = null;
      try {
        own = bytes(body, OWN_PASSWORD);
        added = signIn.addUser(ctx, own, name, password).id();
      } finally {
        Arrays.fill(password, (byte) 0);
        if (own != null) {
          Arrays.fill(own, (byte) 0);
        }
      }
    }
    answerUsers(ctx, added);
  }

  @OpenApi(
      path = REMOVE_USER_PATH,
      methods = HttpMethod.POST,
      operationId = "removeUser",
      summary = "Server mode: remove an account, after your own password is typed again",
      description =
          "Ends the account's sessions and takes it off every book; its settings stay in the books,"
              + " for an account made again with the name. Errors: 400 INVALID_REQUEST, 401 SIGN_IN_FAILED (your own"
              + " password), 403 SECRET_NEEDS_TLS, 409 USER_GONE, LAST_USER, USER_LAST_ON_BOOK"
              + " (nobody else may open one of its books), NO_SIGN_IN_PASSWORD or BOOK_BUSY, 429"
              + " UNLOCK_THROTTLED (retryAfterSeconds).",
      tags = {"Sign-in"},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = RemoveUser.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = UserList.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "401",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "403",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "429",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  private void removeUser(Context ctx) {
    BookHandler.requireSafeForSecrets(ctx);
    try (SecretBody body = SecretBody.read(ctx, Set.of(ID, OWN_PASSWORD))) {
      String id = new String(body.requiredString(ID));
      byte[] own = bytes(body, OWN_PASSWORD);
      try {
        String removed = signIn.removeUser(ctx, own, id, books);
        if (books != null) {
          // Not while the sign-in is held: closing a book can take a while.
          books.cancelFor(removed);
        }
      } finally {
        Arrays.fill(own, (byte) 0);
      }
    }
    users(ctx);
  }

  @OpenApi(
      path = PASSWORD_PATH,
      methods = HttpMethod.POST,
      operationId = "changePassword",
      summary = "Server mode: change your own password, after the current one is typed",
      description =
          "Ends your other sessions; this one goes on, with a new cookie. If the password unlocked"
              + " the book, the new one does instead. Errors: 400 INVALID_REQUEST, 401"
              + " SIGN_IN_FAILED (the current password), 403 SECRET_NEEDS_TLS, 409 BOOK_BUSY or NO_SIGN_IN_PASSWORD, 429"
              + " UNLOCK_THROTTLED (retryAfterSeconds).",
      tags = {"Sign-in"},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = NewOwnPassword.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = SignInState.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "401",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "403",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "429",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  private void changePassword(Context ctx) {
    BookHandler.requireSafeForSecrets(ctx);
    try (SecretBody body = SecretBody.read(ctx, Set.of(PASSWORD, OWN_PASSWORD))) {
      byte[] password = bytes(body, PASSWORD);
      byte[] own = null;
      try {
        own = bytes(body, OWN_PASSWORD);
        signIn.changePassword(ctx, own, password, holders());
      } finally {
        Arrays.fill(password, (byte) 0);
        if (own != null) {
          Arrays.fill(own, (byte) 0);
        }
      }
    }
    answer(ctx, true);
  }

  @OpenApi(
      path = BOOK_UNLOCK_PATH,
      methods = HttpMethod.GET,
      operationId = "getSignInUnlock",
      summary = "Server mode: whether your sign-in password also unlocks the book",
      description =
          "Errors: 409 BOOK_NOT_ENCRYPTED, NO_BOOK, BOOK_KEY_FILE_MISSING or BOOK_KEY_FILE_INVALID"
              + " (401 UNLOCK_FAILED for a client that is not loopback), 423 BOOK_LOCKED or"
              + " BOOK_DAMAGED.",
      tags = {"Sign-in"},
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = SignInUnlock.class)}),
        @OpenApiResponse(
            status = "401",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "423",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  private void bookUnlock(Context ctx) {
    UserAccounts.User user = SignIn.session(ctx.attributeMap()).user();
    // First, so that a book that is not there is said to be so to anyone.
    BookHolder book = book(ctx);
    ctx.json(new SignInUnlock(user.hasPassword() && book.hasUserWrap(user.holder())));
  }

  @OpenApi(
      path = BOOK_UNLOCK_PATH,
      methods = HttpMethod.POST,
      operationId = "turnOnSignInUnlock",
      summary = "Server mode: let your sign-in password unlock the book too",
      description =
          "Needs your own password and the book's. From then on, signing in unlocks a locked book"
              + " for everyone. Errors: 400 INVALID_REQUEST, 401 SIGN_IN_FAILED (your own password) or"
              + " UNLOCK_FAILED (the book's), 403 SECRET_NEEDS_TLS, 409 NO_SIGN_IN_PASSWORD, BOOK_NOT_ENCRYPTED, NO_BOOK,"
              + " BOOK_BUSY, BOOK_KEY_FILE_MISSING or BOOK_KEY_FILE_INVALID, 423 BOOK_LOCKED or"
              + " BOOK_DAMAGED, 429 UNLOCK_THROTTLED (retryAfterSeconds).",
      tags = {"Sign-in"},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = TurnOnSignInUnlock.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = SignInUnlock.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "401",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "403",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "423",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "429",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  private void turnOnBookUnlock(Context ctx) {
    BookHandler.requireSafeForSecrets(ctx);
    try (SecretBody body = SecretBody.read(ctx, Set.of(OWN_PASSWORD, BOOK_PASSWORD))) {
      byte[] own = bytes(body, OWN_PASSWORD);
      byte[] password = null;
      try {
        password = bytes(body, BOOK_PASSWORD);
        signIn.unlockBook(ctx, own, password, book(ctx));
      } finally {
        Arrays.fill(own, (byte) 0);
        if (password != null) {
          Arrays.fill(password, (byte) 0);
        }
      }
    }
    ctx.json(new SignInUnlock(true));
  }

  @OpenApi(
      path = BOOK_UNLOCK_OFF_PATH,
      methods = HttpMethod.POST,
      operationId = "turnOffSignInUnlock",
      summary = "Server mode: your sign-in password no longer unlocks the book",
      description =
          "Nothing changes if it did not. Errors: 400 INVALID_REQUEST, 401 SIGN_IN_FAILED (your own"
              + " password), 403 SECRET_NEEDS_TLS, 409 NO_SIGN_IN_PASSWORD, NO_BOOK or BOOK_BUSY, 429 UNLOCK_THROTTLED"
              + " (retryAfterSeconds), 500 INTERNAL_ERROR (it could not be turned off).",
      tags = {"Sign-in"},
      requestBody =
          @OpenApiRequestBody(
              required = true,
              content = {@OpenApiContent(from = OwnPassword.class)}),
      responses = {
        @OpenApiResponse(
            status = "200",
            content = {@OpenApiContent(from = SignInUnlock.class)}),
        @OpenApiResponse(
            status = "400",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "401",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "403",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "409",
            content = {@OpenApiContent(from = ErrorBody.class)}),
        @OpenApiResponse(
            status = "429",
            content = {@OpenApiContent(from = ErrorBody.class)})
      })
  private void turnOffBookUnlock(Context ctx) {
    BookHandler.requireSafeForSecrets(ctx);
    try (SecretBody body = SecretBody.read(ctx, Set.of(OWN_PASSWORD))) {
      byte[] own = bytes(body, OWN_PASSWORD);
      try {
        signIn.stopUnlockingBook(ctx, own, book(ctx));
      } finally {
        Arrays.fill(own, (byte) 0);
      }
    }
    ctx.json(new SignInUnlock(false));
  }

  private Handler forBook(Handler handler) {
    return books == null ? handler : ServerApp.forBook(handler);
  }

  private BookHolder book(Context ctx) {
    if (books == null) {
      throw new ApiException(409, ErrorCode.NO_BOOK, Map.of());
    }
    return ServerApp.book(ctx).holder();
  }

  private List<BookHolder> holders() {
    return books == null ? List.of() : books.holders();
  }

  private void answer(Context ctx, boolean signedIn) {
    ctx.json(
        new SignInState(
            signedIn,
            signIn.firstAccountNeeded(),
            BookHandler.safeForSecrets(ctx),
            signIn.hasOidc(),
            signedIn && signIn.accountsUnsynced()));
  }

  /**
   * The name for a new account: an empty one is told apart from none, as a name that will not do.
   */
  private static char[] newName(SecretBody body) {
    char[] name = body.string(NAME);
    if (name == null) {
      throw SecretBody.invalid();
    }
    return name;
  }

  private static byte[] bytes(SecretBody body, String field) {
    return PasswordKey.utf8Nfc(CharBuffer.wrap(body.requiredString(field)));
  }

  /**
   * Makes the user's row in the book they used last, if they have none (D17). In any other book, or
   * if that one is not open or it fails, their first request for their settings makes it ({@link
   * SignIn#subject}).
   */
  private void ensureInBook(Context ctx, UserAccounts.User user) throws Exception {
    BookHolder book = books == null ? null : books.forSignIn(user);
    if (book == null || book.state() != BookState.UNLOCKED) {
      return;
    }
    try {
      book.serve(ctx, c -> Users.ensureSignedIn(ServerApp.dsl(c), user.subject(), user.name()));
    } catch (BookException e) {
      log.event(Code.BOOK_FAILED)
          .with(Field.BOOK_REASON, e.reason())
          .with(Field.EXCEPTION, e)
          .emit();
    } catch (ApiException e) {
      if (e.code() != ErrorCode.BOOK_LOCKED) {
        throw e;
      }
      // Locked meanwhile. Never BOOK_DAMAGED: a book is only found to be that before it is open.
    }
  }
}
