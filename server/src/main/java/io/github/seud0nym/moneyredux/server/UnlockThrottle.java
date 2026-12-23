package io.github.seud0nym.moneyredux.server;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Slows online password guessing (docs/schema-design.md D18.8). There is no lockout: whoever holds
 * the book file guesses offline, where only Argon2id slows them.
 *
 * <ul>
 *   <li>Per client: the first {@value #FREE_FAILURES} consecutive failures cost nothing. After
 *       failure {@code n} ({@code n >= 5}) the client's next attempt waits {@code 2^(n-5)} seconds
 *       from that failure, at most {@value #MAX_DELAY_SECONDS}. A success resets the count.
 *   <li>Every client together: {@value #CEILING} failures within {@value #WINDOW_SECONDS} seconds
 *       hold every further attempt until the oldest of them is that old, so changing address does
 *       not dodge the rule. Exempt attempts (from loopback or the standalone window, and the
 *       password a signed-in user types again) are neither held by it nor counted in it.
 * </ul>
 *
 * Kept in memory: a restart resets it, which is acceptable because every attempt still costs a full
 * Argon2id. Thread-safe.
 */
final class UnlockThrottle {

  static final int FREE_FAILURES = 5;
  static final long MAX_DELAY_SECONDS = 300;
  static final int CEILING = 30;
  static final long WINDOW_SECONDS = 60;

  /** Bounds memory: the least recently failing clients are forgotten first. */
  static final int MAX_CLIENTS = 1024;

  private static final long SECOND = TimeUnit.SECONDS.toNanos(1);

  private final LongSupplier nanoTime;

  // Guarded by this.
  private final Map<String, Failures> clients =
      new LinkedHashMap<>(16, 0.75f, true) {
        private static final long serialVersionUID = 1L;

        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Failures> eldest) {
          return size() > MAX_CLIENTS;
        }
      };
  private final Deque<Long> recent = new ArrayDeque<>();

  private static final class Failures {
    int count;
    long lastAt;
  }

  UnlockThrottle(LongSupplier nanoTime) {
    this.nanoTime = nanoTime;
  }

  UnlockThrottle() {
    this(System::nanoTime);
  }

  /**
   * @throws ApiException 429 {@code UNLOCK_THROTTLED} with {@code retryAfterSeconds} when the
   *     attempt must wait
   */
  synchronized void check(String client, boolean exempt) {
    long now = nanoTime.getAsLong();
    long wait = 0;
    Failures f = clients.get(client);
    if (f != null && f.count >= FREE_FAILURES) {
      wait = f.lastAt + delaySeconds(f.count) * SECOND - now;
    }
    if (!exempt) {
      expire(now);
      if (recent.size() >= CEILING) {
        wait = Math.max(wait, recent.peekFirst() + WINDOW_SECONDS * SECOND - now);
      }
    }
    if (wait > 0) {
      long seconds = Math.max(1, (wait + SECOND - 1) / SECOND);
      throw new ApiException(
          429, ErrorCode.UNLOCK_THROTTLED, Map.of("retryAfterSeconds", Long.toString(seconds)));
    }
  }

  /** Records a failure; returns the client's consecutive failures. */
  synchronized int failed(String client, boolean exempt) {
    long now = nanoTime.getAsLong();
    Failures f = clients.computeIfAbsent(client, c -> new Failures());
    f.count++;
    f.lastAt = now;
    if (!exempt) {
      expire(now);
      recent.addLast(now);
    }
    return f.count;
  }

  /** A success: the client's count starts again. */
  synchronized void succeeded(String client) {
    clients.remove(client);
  }

  /** The wait after {@code count} consecutive failures, {@code count >= FREE_FAILURES}. */
  static long delaySeconds(int count) {
    int doublings = count - FREE_FAILURES;
    // 2^9 = 512 is already past the cap; larger shifts would overflow.
    return doublings >= 9 ? MAX_DELAY_SECONDS : Math.min(MAX_DELAY_SECONDS, 1L << doublings);
  }

  private void expire(long now) {
    for (Iterator<Long> it = recent.iterator(); it.hasNext(); ) {
      if (now - it.next() >= WINDOW_SECONDS * SECOND) {
        it.remove();
      } else {
        break;
      }
    }
  }
}
