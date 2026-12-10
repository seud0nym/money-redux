package io.github.seud0nym.moneyredux.server.book;

import java.security.SecureRandom;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Makes the {@code uid} of a new row: a UUIDv7 (RFC 9562) as lowercase text, which is what every
 * {@code uid} column's {@code CHECK} accepts. The first 48 bits are the creation time in Unix epoch
 * milliseconds, so uids sort roughly by creation; the remaining 74 bits are random.
 */
public final class Uid {

  private static final SecureRandom RANDOM = new SecureRandom();

  /** What every {@code uid} column's {@code CHECK} accepts: a lowercase UUIDv7. */
  private static final Pattern VALID =
      Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}");

  private Uid() {}

  /** A new uid for a row made now. */
  public static String next() {
    return of(System.currentTimeMillis(), RANDOM.nextLong(), RANDOM.nextLong());
  }

  /**
   * Whether the text is a uid a row can take: one made elsewhere, such as by a client that names
   * the row it creates, must pass this before it is written.
   */
  public static boolean isValid(String uid) {
    return VALID.matcher(uid).matches();
  }

  /** A uid from a time and random bits: the version and variant bits are set over them. */
  static String of(long epochMillis, long randA, long randB) {
    long msb = (epochMillis << 16) | 0x7000L | (randA & 0x0FFFL);
    long lsb = (randB & 0x3FFF_FFFF_FFFF_FFFFL) | 0x8000_0000_0000_0000L;
    return new UUID(msb, lsb).toString();
  }
}
