package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.BookPeople.BookPerson;
import io.github.seud0nym.moneyredux.server.UserAccounts.FileException;
import io.github.seud0nym.moneyredux.server.UserAccounts.User;
import io.github.seud0nym.moneyredux.server.book.KeyFile;
import io.github.seud0nym.moneyredux.server.book.PasswordKey;
import io.github.seud0nym.moneyredux.server.book.Users;
import io.github.seud0nym.moneyredux.server.log.Code;
import io.github.seud0nym.moneyredux.server.log.Field;
import io.javalin.config.JavalinConfig;
import io.javalin.http.Context;
import io.javalin.websocket.WsContext;
import java.io.IOException;
import java.nio.CharBuffer;
import java.nio.file.Path;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jooq.DSLContext;

/**
 * Server mode's sign-in (docs/architecture.md, Sign-in): the local accounts, the sessions, and the
 * rule that every {@code /api/} request and the WebSocket need a session, else 401 {@code
 * UNAUTHORIZED}. Only the routes of {@link #OPEN}, which sign in or say that the server is up, do
 * without. It adds to the network, {@code Host} and {@code Origin} checks of {@link ServerGuard},
 * which run first.
 *
 * <p>The first account needs a one-time code that only the server's operator can read: while there
 * is no account, each start writes a new one to {@link #CODE_FILE}, an owner-only file in the data
 * folder, and making the account deletes it. Whoever has an account can add and remove others, and
 * change their own password.
 *
 * <p>Wrong passwords and codes are throttled as failed unlocks are ({@link UnlockThrottle}), apart
 * from them, and counted by client and name: signing in to one's own account must not clear the
 * count of guesses at another's. The password typed again to change the accounts is counted by user
 * alone, outside the limit for all clients. One attempt is checked at a time, so guesses sent
 * together are throttled too, and Argon2id's memory is needed once. Never logged: a name, a
 * password, the code, a token or a path.
 *
 * <p>With an {@link Oidc} provider set, people can also sign in there. They get the same session,
 * but have no account or password here, so they cannot do what needs their own password again: add
 * or remove accounts, or let a sign-in password unlock the book.
 *
 * <p>Someone's password can also unlock the book, through a wrap in its key file that they turned
 * on ({@link #unlockBook}); it follows each change to their account. This class's lock is always
 * taken before {@link BookHolder}'s, never after.
 *
 * <p>Each book's list says who may open it ({@link #keepListsOf}, {@link BookList}). The lists are
 * changed here, under this class's lock, so that they and the accounts agree: anyone on a list can
 * put others on it and take them off, and no book is left with nobody.
 */
public final class SignIn {

  /** The accounts, in the data folder. */
  static final String ACCOUNTS_FILE = "sign-in.json";

  /** The code that proves who makes the first account, in the data folder. */
  static final String CODE_FILE = "sign-in-code.txt";

  /** The code for the books that nobody may open, in the data folder. */
  static final String BOOKS_CODE_FILE = "books-code.txt";

  /** The WebSocket's close code when its session has ended (from 4000 on, codes are the app's). */
  static final int SOCKET_SESSION_ENDED = 4401;

  /**
   * Names the sign-in ({@link Sessions.Session#id}) that answered a request. A window sends it back
   * with its next ones, which are refused once the browser's cookie is of another sign-in.
   */
  static final String SESSION_HEADER = "X-MoneyRedux-Session";

  private static final String COOKIE_PREFIX = "mr_session_";

  /** The request attribute that holds the {@link Sessions.Session}, once checked. */
  private static final String SESSION_ATTR = "moneyredux.session";

  /** What is served without a session, as method and path. */
  private static final Set<String> OPEN =
      Set.of(
          "GET " + HealthHandler.PATH,
          "GET " + SignInHandler.PATH,
          "POST " + SignInHandler.PATH,
          "POST " + SignInHandler.FIRST_PATH);

  /**
   * What a window of an earlier sign-in may still do: these are for the whole browser or the whole
   * book, whoever is signed in, and a refusal would leave open what someone meant to close.
   */
  private static final Set<String> ANY_WINDOW =
      Set.of(SignInHandler.OUT_PATH, BookHandler.LOCK_PATH);

  private final Log log;
  private final UnlockThrottle throttle;
  private final Sessions sessions;

  /** The provider people may sign in through; null when the operator set none. */
  private final Oidc oidc;

  // Guarded by this, as is what the accounts hold.
  private final UserAccounts accounts;

  /** The first account's; none once there is an account. */
  private final OneTimeCode code;

  /** The one for books that nobody may open; none if there is no such book. */
  private final OneTimeCode booksCode;

  /** Whether {@link #booksCode} is waiting; read without the lock. */
  private volatile boolean booksCodeNeeded;

  /** See {@link #keepListsOf}; null before it, and if the books have no list. */
  private Books books;

  /** Ids of the people from OIDC, by subject, for the clients: a subject is not shown to them. */
  private final Map<String, String> oidcIds = new HashMap<>();

  private SignIn(
      Path folder,
      Log log,
      UnlockThrottle throttle,
      InstantSource clock,
      PasswordKey.Params params,
      Oidc oidc,
      UserAccounts.FolderSync folderSync) {
    this.oidc = oidc;
    this.code = new OneTimeCode(folder.resolve(CODE_FILE));
    this.booksCode = new OneTimeCode(folder.resolve(BOOKS_CODE_FILE));
    this.log = log;
    this.throttle = throttle;
    this.sessions = new Sessions(clock);
    try {
      this.accounts = new UserAccounts(folder.resolve(ACCOUNTS_FILE), params, log, folderSync);
      if (accounts.isEmpty()) {
        code.write();
      } else {
        // Left if the server stopped just after the first account was made.
        code.drop();
      }
    } catch (IOException | FileException e) {
      throw failed(e);
    }
  }

  /**
   * Reads the accounts in the data folder; with none, writes a new code for the first.
   *
   * @throws UserAccounts.FileException a file could not be read or written: already logged
   */
  public static SignIn open(Path folder, Log log) {
    return open(folder, log, null);
  }

  /**
   * As above, with the provider people may also sign in through, or null. The code for a first
   * account is written all the same: it is the way in when the provider is down.
   */
  static SignIn open(Path folder, Log log, Oidc oidc) {
    return open(
        folder,
        log,
        new UnlockThrottle(),
        InstantSource.system(),
        PasswordKey.Params.DEFAULT,
        oidc);
  }

  static SignIn open(
      Path folder,
      Log log,
      UnlockThrottle throttle,
      InstantSource clock,
      PasswordKey.Params params) {
    return open(folder, log, throttle, clock, params, null);
  }

  static SignIn open(
      Path folder,
      Log log,
      UnlockThrottle throttle,
      InstantSource clock,
      PasswordKey.Params params,
      Oidc oidc) {
    return open(folder, log, throttle, clock, params, oidc, KeyFile::syncFolder);
  }

  static SignIn open(
      Path folder,
      Log log,
      UnlockThrottle throttle,
      InstantSource clock,
      PasswordKey.Params params,
      Oidc oidc,
      UserAccounts.FolderSync folderSync) {
    return new SignIn(folder, log, throttle, clock, params, oidc, folderSync);
  }

  // ---- the check --------------------------------------------------------------------------------

  /** Adds the check to the app; after {@link ServerGuard}'s. */
  void install(JavalinConfig cfg) {
    cfg.routes.before(ctx -> check(ctx, false));
    // The WebSocket upgrade does not pass through the HTTP before-handlers.
    cfg.routes.wsBeforeUpgrade(ctx -> check(ctx, true));
  }

  private void check(Context ctx, boolean upgrade) {
    String path = ctx.path();
    if (!upgrade
        && (!path.startsWith(ServerApp.API_PREFIX)
            || OPEN.contains(ctx.req().getMethod() + " " + path)
            || (oidc != null && Oidc.needsNoSession(ctx.req().getMethod(), path)))) {
      return;
    }
    // A window left open keeps asking whether its session is alive and connects its socket again by
    // itself: neither says that anyone is there.
    boolean use = !upgrade && !path.equals(SessionCheckHandler.PATH);
    Sessions.Session session = sessions.find(token(ctx), use);
    if (session == null || (!ANY_WINDOW.contains(path) && ofAnotherSignIn(ctx, session))) {
      throw new ApiException(401, ErrorCode.UNAUTHORIZED, Map.of());
    }
    ctx.attribute(SESSION_ATTR, session);
    if (!upgrade) {
      ctx.header(SESSION_HEADER, session.id());
    }
  }

  /**
   * Whether the window that sent the request shows what an earlier sign-in in this browser was
   * given: its windows share one cookie, so another tab may have signed in as someone else. A
   * client that names no sign-in, such as a script or a socket, is known by its cookie alone.
   */
  private static boolean ofAnotherSignIn(Context ctx, Sessions.Session session) {
    String sent = ctx.header(SESSION_HEADER);
    return sent != null && !sent.equals(session.id());
  }

  /** The session of a request or a socket that passed the check. */
  static Sessions.Session session(Map<String, Object> attributes) {
    return (Sessions.Session) attributes.get(SESSION_ATTR);
  }

  /**
   * The {@code app_user.subject} the request is for: in server mode, the user signed in, whose row
   * is made here if it was not at the sign-in (there was no open book then, or a restore has
   * replaced it since); in standalone, {@link Users#LOCAL}.
   */
  static String subject(Context ctx, DSLContext dsl) {
    Sessions.Session session = ctx.attribute(SESSION_ATTR);
    if (session == null) {
      return Users.LOCAL;
    }
    Users.ensureSignedIn(dsl, session.user().subject(), session.user().name());
    return session.user().subject();
  }

  /** As above, without making the user's row: who the request is from. */
  static String subject(Context ctx) {
    Sessions.Session session = ctx.attribute(SESSION_ATTR);
    return session == null ? Users.LOCAL : session.user().subject();
  }

  /**
   * Who the request is from, as a book's list has them ({@link User#person}); null in standalone,
   * which has no people.
   */
  static String person(Context ctx) {
    return person(ctx.attributeMap());
  }

  /** As above, for who opened a socket. */
  static String person(WsContext ctx) {
    return person(ctx.attributeMap());
  }

  private static String person(Map<String, Object> attributes) {
    Sessions.Session session = session(attributes);
    return session == null ? null : session.user().person();
  }

  /** The holder of their wrap in a key file; null in standalone, and for someone from OIDC. */
  static String holder(Context ctx) {
    Sessions.Session session = session(ctx.attributeMap());
    return session == null ? null : session.user().holder();
  }

  Sessions sessions() {
    return sessions;
  }

  // ---- signing in and out -----------------------------------------------------------------------

  /** Whether there is no account yet. */
  public synchronized boolean firstAccountNeeded() {
    return accounts.isEmpty();
  }

  /** Whether the request's cookie is of a session that is not over; not counted as its use. */
  boolean signedIn(Context ctx) {
    return sessions.find(token(ctx), false) != null;
  }

  /**
   * Makes the first account and signs in. It may open every book.
   *
   * @param password as {@link PasswordKey#utf8Nfc}; the caller zeroes it, and the code
   * @throws ApiException 409 {@code SIGN_IN_ACCOUNT_EXISTS}, 403 {@code SIGN_IN_CODE_WRONG}, 429
   *     {@code UNLOCK_THROTTLED}, 400 {@code USER_NAME_INVALID}, 500 {@code INTERNAL_ERROR}
   */
  synchronized User first(Context ctx, char[] typedCode, char[] name, byte[] password) {
    if (!accounts.isEmpty()) {
      throw new ApiException(409, ErrorCode.SIGN_IN_ACCOUNT_EXISTS, Map.of());
    }
    String key = BookHandler.clientKey(ctx);
    boolean exempt = BookHandler.exempt(ctx);
    throttle(key, exempt);
    if (!code.matches(typedCode)) {
      throw refused(key, exempt, 403, ErrorCode.SIGN_IN_CODE_WRONG);
    }
    throttle.succeeded(key);
    User user = add(name, password);
    drop(code);
    if (books != null) {
      // Otherwise a server whose accounts file was deleted would lose its books.
      // People from OIDC stay on the lists while the settings do not let them in.
      books.list().openAllTo(user.person(), p -> User.isFromOidc(p) || isThere(p));
      dropBooksCode();
    }
    start(ctx, user);
    return user;
  }

  /**
   * Signs in: a new session, whose cookie goes with the response. One the browser had is ended.
   *
   * @throws ApiException 401 {@code SIGN_IN_FAILED}, the same whether the name or the password is
   *     wrong; 429 {@code UNLOCK_THROTTLED}
   */
  synchronized User signIn(Context ctx, char[] name, byte[] password) {
    User user = authenticate(ctx, CharBuffer.wrap(name), password);
    start(ctx, user);
    return user;
  }

  /** Whether people can also sign in through an OIDC provider. */
  boolean hasOidc() {
    return oidc != null;
  }

  /**
   * Begins a sign-in at the OIDC provider. Not under the lock, nor is the end: either waits for the
   * provider.
   *
   * @return the URL the browser goes to
   * @throws ApiException 502 {@code OIDC_UNAVAILABLE}
   */
  String beginOidc(Context ctx) {
    try {
      return oidc.begin(ctx, sessions.find(token(ctx), false));
    } catch (OidcException e) {
      throw refused(e);
    }
  }

  /**
   * Signs in whoever the browser comes back from the provider as: a new session, as {@link #signIn}
   * starts, whose cookie goes with the response.
   *
   * @throws ApiException 401 {@code OIDC_SIGN_IN_FAILED}, 403 {@code OIDC_USER_NOT_ALLOWED} or 502
   *     {@code OIDC_UNAVAILABLE}
   */
  User finishOidc(Context ctx) {
    Oidc.Arrival arrival;
    try {
      arrival = oidc.finish(ctx);
    } catch (OidcException e) {
      throw refused(e);
    }
    BookList list = list();
    if (list != null) {
      // So that a book can be shared with them.
      list.remember(arrival.user().subject(), arrival.user().name());
    }
    start(ctx, arrival.user());
    if (arrival.before() != null) {
      // The browser did not send that session's cookie now: it comes from another site.
      sessions.end(arrival.before());
    }
    return arrival.user();
  }

  private ApiException refused(OidcException e) {
    Log.Event event = log.event(Code.SIGN_IN_OIDC_FAILED).with(Field.OIDC_REASON, e.reason());
    if (e.status() != null) {
      event.with(Field.STATUS, e.status());
    }
    if (e.original() != null) {
      event.with(Field.EXCEPTION, e);
    }
    event.emit();
    return switch (e.reason()) {
      case PROVIDER_UNREACHABLE, DISCOVERY_INVALID, ISSUER_MISMATCH ->
          new ApiException(502, ErrorCode.OIDC_UNAVAILABLE, Map.of());
      case USER_NOT_ALLOWED -> new ApiException(403, ErrorCode.OIDC_USER_NOT_ALLOWED, Map.of());
      case STATE_MISMATCH, PROVIDER_REFUSED, TOKEN_REFUSED, TOKEN_INVALID ->
          new ApiException(401, ErrorCode.OIDC_SIGN_IN_FAILED, Map.of());
    };
  }

  /** Ends the request's session and takes the cookie back. */
  void signOut(Context ctx) {
    sessions.end(session(ctx.attributeMap()));
    setCookie(ctx, "", "; Max-Age=0");
    log.event(Code.SIGNED_OUT).emit();
  }

  // ---- the accounts -----------------------------------------------------------------------------

  synchronized List<User> users() {
    return accounts.users();
  }

  /** Whether a change to the accounts is in use but might not survive a power cut. */
  synchronized boolean accountsUnsynced() {
    return accounts.unsynced();
  }

  /** At a clean stop: tries once more to get a change that might be lost to the disk. */
  synchronized void syncAccounts() {
    accounts.syncIfUnsynced();
  }

  /**
   * Adds an account, once the user signed in has typed their own password again. It may open no
   * book until someone shares one with it.
   *
   * @throws ApiException as {@link #signIn} for their own password, and 400 {@code
   *     USER_NAME_INVALID}, 409 {@code USER_EXISTS} or 500 {@code INTERNAL_ERROR}
   * @return the new account
   */
  synchronized User addUser(Context ctx, byte[] ownPassword, char[] name, byte[] password) {
    confirm(ctx, ownPassword);
    return add(name, password);
  }

  /**
   * Removes an account and ends its sessions, once the user signed in has typed their own password
   * again. It goes off every book's list. Its {@code app_user} row and settings stay in the books;
   * its wrap in their key files goes.
   *
   * @param id the account's {@link User#id}
   * @param served has the books whose key files may have the account's wrap; null if there are none
   * @throws ApiException as {@link #signIn} for their own password, and 409 {@code USER_GONE},
   *     {@code LAST_USER}, {@code USER_LAST_ON_BOOK} or {@code BOOK_BUSY}, or 500 {@code
   *     INTERNAL_ERROR}: nothing is changed
   * @return who it was ({@link User#person})
   */
  synchronized String removeUser(Context ctx, byte[] ownPassword, String id, Books served) {
    confirm(ctx, ownPassword);
    User removed = accounts.removable(id);
    BookList list = list();
    requireNotLastOnSome(removed);
    try {
      withWrap(
          served == null ? List.of() : served.bar(removed.person()),
          removed,
          null,
          null,
          () -> {
            // Again, now that they can make no book meanwhile.
            requireNotLastOnSome(removed);
            accounts.remove(removed);
          });
    } catch (RuntimeException e) {
      if (served != null) {
        served.unbar(removed.person());
      }
      throw e instanceof FileException failed ? internal(failed) : e;
    }
    if (list != null) {
      list.forget(removed.person(), removed.subject());
    }
    log.event(Code.SIGN_IN_USER_REMOVED).emit();
    sessions.endAllOf(removed);
    return removed.person();
  }

  /**
   * Changes the password of the user signed in, once they have typed the current one, and ends
   * their other sessions. The one that made the change goes on, under a new cookie, so a copy of
   * the old one is soon of no more use ({@link Sessions#RENEWED_GRACE}). If the password unlocked a
   * book, the new one does instead.
   *
   * @param books those whose key files may have the user's wrap
   * @throws ApiException as {@link #signIn} for the current password, and 409 {@code BOOK_BUSY} or
   *     500 {@code INTERNAL_ERROR}: nothing is changed
   */
  synchronized void changePassword(
      Context ctx, byte[] ownPassword, byte[] password, List<BookHolder> books) {
    User user = confirm(ctx, ownPassword);
    Sessions.Session current = session(ctx.attributeMap());
    try {
      withWrap(books, user, ownPassword, password, () -> accounts.setPassword(user, password));
    } catch (FileException e) {
      throw internal(e);
    }
    log.event(Code.SIGN_IN_PASSWORD_CHANGED).emit();
    sessions.endOthersOf(current);
    String token = sessions.renew(current);
    if (token != null) {
      setCookie(ctx, token, "");
    }
  }

  /**
   * Lets the password of the user signed in unlock the book from now on, once they have typed it
   * and the book's own password: a wrap of the book's key made from it ({@link KeyFile}).
   *
   * @param bookPassword as {@link PasswordKey#utf8Nfc}, as is {@code ownPassword}; the caller
   *     zeroes both
   * @throws ApiException as {@link #signIn} for their own password, and as {@link
   *     BookHolder#addUserWrap}
   */
  synchronized void unlockBook(
      Context ctx, byte[] ownPassword, byte[] bookPassword, BookHolder book) {
    User user = confirm(ctx, ownPassword);
    // Again, under the lock that keeps the lists as they are: a wrap is only for someone on them.
    if (!book.isOpenTo(user.person())) {
      throw new ApiException(404, ErrorCode.NOT_FOUND, Map.of());
    }
    try {
      accounts.keepHolders();
    } catch (FileException e) {
      throw internal(e);
    }
    book.addUserWrap(
        user.holder(),
        ownPassword,
        accounts.holders(),
        bookPassword,
        BookHandler.clientKey(ctx),
        BookHandler.exempt(ctx));
  }

  /**
   * The password of the user signed in no longer unlocks the book, once they have typed it.
   *
   * @throws ApiException as {@link #signIn} for their own password, and as {@link
   *     BookHolder#removeUserWrap}: it still does
   */
  synchronized void stopUnlockingBook(Context ctx, byte[] ownPassword, BookHolder book) {
    User user = confirm(ctx, ownPassword);
    book.removeUserWrap(user.holder());
  }

  // ---- who may open each book -------------------------------------------------------------------

  /**
   * Before the app is served: has the lists of people follow the accounts from now on. If no server
   * has kept the list of books yet, everyone with an account may open each of them. If some book
   * then has nobody, as after the list was lost, writes the code that lets whoever types it open
   * it; unless nobody can sign in yet: the first account may open every book.
   *
   * @throws FileException a file could not be written: already logged
   * @throws BookListException as above
   */
  synchronized void keepListsOf(Books served) {
    if (served == null || served.list() == null) {
      return;
    }
    books = served;
    BookList list = books.list();
    if (!list.keepsPeople()) {
      if (!accounts.isEmpty()) {
        try {
          // An account from before they had a holder has a new one, which the lists are to name.
          accounts.keepHolders();
        } catch (FileException e) {
          throw failed(e);
        }
      }
      list.keepPeople(accounts.users().stream().map(User::person).toList());
      books.holders().forEach(BookHolder::updateList);
    }
    int nobody = list.withNobody(this::isThere).size();
    try {
      if (nobody > 0 && (!accounts.isEmpty() || oidc != null)) {
        booksCode.write();
        booksCodeNeeded = true;
        log.event(Code.BOOKS_NOBODY).with(Field.COUNT, nobody).emit();
      } else {
        booksCode.drop();
      }
    } catch (IOException e) {
      throw failed(e);
    }
  }

  /** Whether some book has nobody, and the code for it is waiting to be typed. */
  boolean booksCodeNeeded() {
    return booksCodeNeeded;
  }

  /**
   * Who may open a book, and who else could.
   *
   * @throws ApiException 404 {@code NOT_FOUND}: there is no such book, or the user signed in may
   *     not open it; 409 {@code NO_BOOK}: it is still to be made
   */
  synchronized BookPeople bookPeople(Context ctx, String bookId) {
    requireListed(ctx, bookId);
    return people(ctx, bookId);
  }

  /**
   * Lets someone open a book, once the user signed in, who may, has typed their own password again
   * if they have one here.
   *
   * @param personId theirs in {@link BookPeople}
   * @param ownPassword null if none was sent
   * @throws ApiException as {@link #bookPeople}, as {@link #signIn} for their own password, and 400
   *     {@code INVALID_REQUEST} if it is missing, 409 {@code USER_GONE} or 500 {@code
   *     INTERNAL_ERROR}: nothing is changed
   */
  synchronized BookPeople addBookPerson(
      Context ctx, String bookId, String personId, byte[] ownPassword) {
    requireListed(ctx, bookId);
    confirmIfPassword(ctx, ownPassword);
    String person = personOf(personId);
    if (!books.list().mayOpen(bookId, person)) {
      try {
        books.list().add(List.of(bookId), person);
      } catch (BookListException e) {
        throw internal();
      }
      log.event(Code.BOOKS_PERSON_ADDED).emit();
    }
    return people(ctx, bookId);
  }

  /**
   * As above, takes someone off a book: closes their windows on it, and removes the wrap that lets
   * their sign-in password unlock it.
   *
   * @throws ApiException as {@link #addBookPerson}, and 409 {@code BOOK_LAST_PERSON} or {@code
   *     BOOK_BUSY}, or 423 {@code BOOK_CLOSED} if the app does not have the book open, so that its
   *     key file may still have the wrap
   */
  synchronized BookPeople removeBookPerson(
      Context ctx, String bookId, String personId, byte[] ownPassword) {
    requireListed(ctx, bookId);
    confirmIfPassword(ctx, ownPassword);
    String person = personOf(personId);
    BookList list = books.list();
    if (list.mayOpen(bookId, person)) {
      if (list.isLastOn(bookId, person, this::isThere)) {
        throw new ApiException(409, ErrorCode.BOOK_LAST_PERSON, Map.of());
      }
      ServedBook book = books.served(bookId);
      try {
        if (User.isFromOidc(person)) {
          list.remove(bookId, person);
        } else if (book == null) {
          throw new ApiException(423, ErrorCode.BOOK_CLOSED, Map.of());
        } else {
          book.holder().changeUserWrap(person, null, null, () -> list.remove(bookId, person));
        }
      } catch (BookListException e) {
        throw internal();
      }
      log.event(Code.BOOKS_PERSON_REMOVED).emit();
      if (book != null) {
        book.windows().closeOthers();
      }
    }
    return people(ctx, bookId);
  }

  /**
   * Before a book is deleted: nobody else may open it.
   *
   * @throws ApiException 409 {@code BOOK_SHARED}, or 423 {@code BOOK_LOCKED} if that cannot be told
   *     before the book is unlocked: whoever has used it through OIDC is still to be read from it
   * @return those on its list who cannot sign in any more, and so count as nobody; they stay so, as
   *     an account made later is another person
   */
  synchronized Set<String> requireNobodyElse(Context ctx, ServedBook book) {
    BookList list = books.list();
    Set<String> gone = new HashSet<>(list.peopleOf(book.id()));
    gone.remove(person(ctx));
    if (gone.stream().anyMatch(this::isThere)) {
      throw new ApiException(409, ErrorCode.BOOK_SHARED, Map.of());
    }
    if (oidc != null
        && list.wantsSignIns(book.id())
        && book.holderOrNull() instanceof BookHolder open
        && open.state() == BookState.LOCKED) {
      throw new ApiException(423, ErrorCode.BOOK_LOCKED, Map.of());
    }
    return gone;
  }

  /**
   * Lets the user signed in open every book that nobody may, with the code that only the server's
   * operator can read. It works once.
   *
   * @throws ApiException 409 {@code BOOKS_CODE_NOT_NEEDED}, 403 {@code BOOKS_CODE_WRONG}, 429
   *     {@code UNLOCK_THROTTLED} or 500 {@code INTERNAL_ERROR}
   */
  synchronized void openBooksWithCode(Context ctx, char[] typedCode) {
    if (!booksCode.isWaiting()) {
      throw new ApiException(409, ErrorCode.BOOKS_CODE_NOT_NEEDED, Map.of());
    }
    User user = session(ctx.attributeMap()).user();
    // Counted for the user, as their own password is, but apart from it.
    String key = "\n\n" + user.subject();
    throttle(key, true);
    if (!booksCode.matches(typedCode)) {
      throw refused(key, true, 403, ErrorCode.BOOKS_CODE_WRONG);
    }
    throttle.succeeded(key);
    try {
      books.list().add(books.list().withNobody(this::isThere), user.person());
    } catch (BookListException e) {
      throw internal();
    }
    log.event(Code.BOOKS_PERSON_ADDED).emit();
    dropBooksCode();
  }

  // ---- inside; callers hold the lock ------------------------------------------------------------

  private BookList list() {
    return books == null ? null : books.list();
  }

  /**
   * Whether a person on a book's list can still sign in: an account can be gone if the accounts
   * file was deleted, or replaced by an earlier copy, and only those whom the settings let in come
   * from OIDC. Whether the provider still has someone is not known here.
   */
  private boolean isThere(String person) {
    return User.isFromOidc(person)
        ? oidc != null && oidc.allows(person)
        : accounts.users().stream().anyMatch(u -> u.person().equals(person));
  }

  private void requireNotLastOnSome(User user) {
    if (list() != null && list().isLastOnSome(user.person(), this::isThere)) {
      throw new ApiException(409, ErrorCode.USER_LAST_ON_BOOK, Map.of());
    }
  }

  private void requireListed(Context ctx, String bookId) {
    String person = person(ctx);
    if (books.list().isListed(bookId)) {
      if (!books.list().mayOpen(bookId, person)) {
        throw new ApiException(404, ErrorCode.NOT_FOUND, Map.of());
      }
      return;
    }
    ServedBook book = books.served(bookId);
    boolean toBeMade = book != null && books.isOpenTo(book, person);
    throw toBeMade
        ? new ApiException(409, ErrorCode.NO_BOOK, Map.of())
        : new ApiException(404, ErrorCode.NOT_FOUND, Map.of());
  }

  private BookPeople people(Context ctx, String bookId) {
    String self = person(ctx);
    List<BookPerson> people = new ArrayList<>();
    List<BookPerson> others = new ArrayList<>();
    for (User u : accounts.users()) {
      (books.list().mayOpen(bookId, u.person()) ? people : others)
          .add(new BookPerson(u.id(), u.name(), u.person().equals(self), false));
    }
    books
        .list()
        .oidcPeople()
        .forEach(
            (subject, name) ->
                (books.list().mayOpen(bookId, subject) ? people : others)
                    .add(new BookPerson(oidcId(subject), name, subject.equals(self), true)));
    return new BookPeople(people, others);
  }

  private String oidcId(String subject) {
    return oidcIds.computeIfAbsent(subject, _ -> UserAccounts.newId());
  }

  /** The {@link User#person} with this id in {@link BookPeople}. */
  private String personOf(String id) {
    for (User u : accounts.users()) {
      if (u.id().equals(id)) {
        return u.person();
      }
    }
    for (String subject : books.list().oidcPeople().keySet()) {
      if (oidcId(subject).equals(id)) {
        return subject;
      }
    }
    throw new ApiException(409, ErrorCode.USER_GONE, Map.of());
  }

  /** {@link #confirm}, but for someone who has no password here, whose session has to do. */
  private void confirmIfPassword(Context ctx, byte[] ownPassword) {
    if (!session(ctx.attributeMap()).user().hasPassword()) {
      return;
    }
    if (ownPassword == null) {
      throw SecretBody.invalid();
    }
    confirm(ctx, ownPassword);
  }

  private void dropBooksCode() {
    booksCodeNeeded = false;
    drop(booksCode);
  }

  private void drop(OneTimeCode used) {
    try {
      used.drop();
    } catch (IOException e) {
      // Of no use any more, and deleted at the next start.
      log.event(Code.SIGN_IN_FILE_FAILED).with(Field.EXCEPTION, e).emit();
    }
  }

  /**
   * Makes a change to an account together with the one to its wrap in each book. Each book's key
   * file is put back if the next one's, or the account's own, cannot be changed.
   */
  private static void withWrap(
      List<BookHolder> books,
      User user,
      byte[] password,
      byte[] newPassword,
      Runnable accountChange) {
    if (books.isEmpty()) {
      accountChange.run();
    } else {
      books
          .getFirst()
          .changeUserWrap(
              user.holder(),
              password,
              newPassword,
              () ->
                  withWrap(
                      books.subList(1, books.size()), user, password, newPassword, accountChange));
    }
  }

  private User add(char[] name, byte[] password) {
    User user;
    try {
      user = accounts.add(CharBuffer.wrap(name), password);
    } catch (FileException e) {
      throw internal(e);
    }
    log.event(Code.SIGN_IN_USER_ADDED).emit();
    return user;
  }

  private User authenticate(Context ctx, CharSequence name, byte[] password) {
    // The name typed, whether or not it has an account: the throttle must not tell the two apart.
    String key = BookHandler.clientKey(ctx) + "\n" + UserAccounts.subjectOf(name);
    return check(key, BookHandler.exempt(ctx), name, password);
  }

  /**
   * Checks the own password of the user signed in. Outside the limit that all clients share, which
   * anyone can use up with wrong sign-ins: that must not stop an account from being removed.
   * Counted for the user instead, from whatever address.
   *
   * @return the user as their account is now: it may have been made again since they signed in
   * @throws ApiException 409 {@code NO_SIGN_IN_PASSWORD} for someone who has no account here: the
   *     provider's name for them may be that of someone who has
   */
  private User confirm(Context ctx, byte[] ownPassword) {
    User user = session(ctx.attributeMap()).user();
    if (!user.hasPassword()) {
      throw new ApiException(409, ErrorCode.NO_SIGN_IN_PASSWORD, Map.of());
    }
    return check("\n" + user.subject(), true, user.name(), ownPassword);
  }

  private User check(String key, boolean exempt, CharSequence name, byte[] password) {
    throttle(key, exempt);
    User user = accounts.check(name, password);
    if (user == null) {
      throw refused(key, exempt, 401, ErrorCode.SIGN_IN_FAILED);
    }
    throttle.succeeded(key);
    return user;
  }

  private void throttle(String key, boolean exempt) {
    try {
      throttle.check(key, exempt);
    } catch (ApiException e) {
      log.event(Code.SIGN_IN_THROTTLED)
          .with(Field.SECONDS, Long.parseLong(e.params().get("retryAfterSeconds")))
          .emit();
      throw e;
    }
  }

  private ApiException refused(String key, boolean exempt, int status, ErrorCode error) {
    int failures = throttle.failed(key, exempt);
    log.event(Code.SIGN_IN_FAILED).with(Field.FAILURES, failures).emit();
    return new ApiException(status, error, Map.of());
  }

  private void start(Context ctx, User user) {
    Sessions.Session before = sessions.find(token(ctx), false);
    setCookie(ctx, sessions.start(user), "");
    if (before != null) {
      sessions.end(before);
    }
    log.event(Code.SIGNED_IN).emit();
  }

  private FileException failed(Exception e) {
    log.event(Code.SIGN_IN_FILE_FAILED).with(Field.EXCEPTION, e).emit();
    return e instanceof FileException f ? f : new FileException(e);
  }

  private ApiException internal(FileException e) {
    failed(e);
    return internal();
  }

  /** After a failure that is already logged. */
  private static ApiException internal() {
    return new ApiException(500, ErrorCode.INTERNAL_ERROR, Map.of());
  }

  // ---- the cookie -------------------------------------------------------------------------------

  /**
   * Cookies are not kept apart by port, so servers on one host must not overwrite each other's. Two
   * containers there listen on the same port inside: give one another port, or its own host name.
   */
  private static String cookieName(Context ctx) {
    return COOKIE_PREFIX + ctx.req().getLocalPort();
  }

  private static String token(Context ctx) {
    return ctx.cookie(cookieName(ctx));
  }

  private static void setCookie(Context ctx, String token, String more) {
    String secure = Boolean.TRUE.equals(ctx.attribute(ServerGuard.HTTPS_ATTR)) ? "; Secure" : "";
    // Added, not set: the end of an OIDC sign-in takes its own cookie back in the same response.
    ctx.res()
        .addHeader(
            "Set-Cookie",
            cookieName(ctx) + "=" + token + "; Path=/; HttpOnly; SameSite=Strict" + secure + more);
  }
}
