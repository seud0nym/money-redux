package io.github.seud0nym.moneyredux.server;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * The sessions of the people signed in to a server (docs/architecture.md, Sign-in), in memory only:
 * a restart signs everyone out. A session ends when its user signs out or loses their account, when
 * they change their password in another session, when no request has used it for {@link #IDLE}, or
 * {@link #MAX_AGE} after the sign-in. What it holds open (its windows' sockets) is closed as it
 * ends.
 *
 * <p>Sessions are found by the SHA-256 of their token, so the server does not keep the tokens, and
 * how long a lookup takes says nothing about them. Thread-safe; what closes a socket runs outside
 * the lock.
 */
final class Sessions {

  static final Duration IDLE = Duration.ofHours(12);
  static final Duration MAX_AGE = Duration.ofDays(30);

  /** How long a token still finds its session after {@link #renew} has replaced it. */
  static final Duration RENEWED_GRACE = Duration.ofSeconds(10);

  private static final int TOKEN_BYTES = 32;
  private static final int ID_BYTES = 16;
  private static final SecureRandom RANDOM = new SecureRandom();

  /** One sign-in, in one browser. */
  static final class Session {
    private final UserAccounts.User user;
    private final String id = random(ID_BYTES);
    private final long startedAt;

    // Guarded by the Sessions.
    private long usedAt;
    private boolean ended;
    private final Set<Runnable> closers = new HashSet<>();

    private Session(UserAccounts.User user, long now) {
      this.user = user;
      this.startedAt = now;
      this.usedAt = now;
    }

    UserAccounts.User user() {
      return user;
    }

    /**
     * Tells the sign-in from every other. Not a secret: it finds no session, only the token does.
     */
    String id() {
      return id;
    }
  }

  /** A replaced token: what it still finds, and until when. */
  private record Replaced(Session session, long until) {}

  private final InstantSource clock;

  // Guarded by this.
  private final Map<String, Session> byToken = new HashMap<>();
  private final Map<String, Replaced> replaced = new HashMap<>();

  Sessions(InstantSource clock) {
    this.clock = clock;
  }

  /** Starts a session; returns its token, which is not kept. */
  synchronized String start(UserAccounts.User user) {
    String token = random(TOKEN_BYTES);
    byToken.put(key(token), new Session(user, clock.millis()));
    return token;
  }

  private static String random(int length) {
    byte[] bytes = new byte[length];
    RANDOM.nextBytes(bytes);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  /**
   * The session with this token, or null when there is none or it is over.
   *
   * @param use whether this counts as use, which puts off the idle end
   */
  synchronized Session find(String token, boolean use) {
    long now = clock.millis();
    Session s = token == null ? null : session(key(token), now);
    if (s == null || over(s, now)) {
      // One that is over is ended, with its sockets, by the next sweep.
      return null;
    }
    if (use) {
      s.usedAt = now;
    }
    return s;
  }

  private Session session(String key, long now) {
    Session current = byToken.get(key);
    if (current != null) {
      return current;
    }
    Replaced old = replaced.get(key);
    return old == null || old.session().ended || now >= old.until() ? null : old.session();
  }

  /**
   * Has {@code closer} run when the session ends.
   *
   * @return false when it has ended already: the closer will not run
   */
  synchronized boolean onEnd(Session session, Runnable closer) {
    if (session.ended || over(session, clock.millis())) {
      return false;
    }
    session.closers.add(closer);
    return true;
  }

  /** The closer is no longer wanted: what it would close has gone. */
  synchronized void forget(Session session, Runnable closer) {
    session.closers.remove(closer);
  }

  void end(Session session) {
    endAll(s -> s == session);
  }

  void endAllOf(UserAccounts.User user) {
    endAll(s -> s.user.subject().equals(user.subject()));
  }

  /**
   * Gives the session a new token in place of its old one, so whoever else holds a copy of the
   * cookie is left out. The old one still finds it for {@link #RENEWED_GRACE}: the browser's own
   * windows may have requests on the way that carry it, and a refusal would take their screens
   * away. The session and what it holds open go on.
   *
   * @return the new token, or null when the session has ended
   */
  synchronized String renew(Session session) {
    if (session.ended) {
      return null;
    }
    long until = clock.millis() + RENEWED_GRACE.toMillis();
    byToken
        .entrySet()
        .removeIf(
            e -> {
              if (e.getValue() != session) {
                return false;
              }
              replaced.put(e.getKey(), new Replaced(session, until));
              return true;
            });
    String token = random(TOKEN_BYTES);
    byToken.put(key(token), session);
    return token;
  }

  /** Ends every session of the session's user but this one. */
  void endOthersOf(Session keep) {
    endAll(s -> s != keep && s.user.subject().equals(keep.user.subject()));
  }

  /** Ends the sessions whose time is up. */
  void sweep() {
    long now = clock.millis();
    endAll(s -> over(s, now));
  }

  private void endAll(Predicate<Session> which) {
    List<Runnable> closers = new ArrayList<>();
    synchronized (this) {
      byToken
          .values()
          .removeIf(
              s -> {
                if (!which.test(s)) {
                  return false;
                }
                s.ended = true;
                closers.addAll(s.closers);
                return true;
              });
      long now = clock.millis();
      replaced.values().removeIf(r -> r.session().ended || now >= r.until());
    }
    closers.forEach(Runnable::run);
  }

  private static boolean over(Session s, long now) {
    return now - s.usedAt >= IDLE.toMillis() || now - s.startedAt >= MAX_AGE.toMillis();
  }

  private static String key(String token) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      // Every Java platform has it.
      throw new IllegalStateException(e);
    }
  }
}
