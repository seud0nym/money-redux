package io.github.seud0nym.moneyredux.server.book;

import java.security.SecureRandom;
import java.util.UUID;

/**
 * Makes the {@code uid} of a new row: a UUIDv7 (RFC 9562) as lowercase text, which is what every
 * {@code uid} column's {@code CHECK} accepts. The first 48 bits are the creation time in Unix epoch
 * milliseconds, so uids sort roughly by creation; the remaining 74 bits are random.
 */
public final class Uid {

  private static final SecureRandom RANDOM = new SecureRandom();

  private Uid() {}

  /** A new uid for a row made now. */
  public static String next() {
    return of(System.currentTimeMillis(), RANDOM.nextLong(), RANDOM.nextLong());
  }

  /** A uid from a time and random bits: the version and variant bits are set over them. */
  static String of(long epochMillis, long randA, long randB) {
    long msb = (epochMillis << 16) | 0x7000L | (randA & 0x0FFFL);
    long lsb = (randB & 0x3FFF_FFFF_FFFF_FFFFL) | 0x8000_0000_0000_0000L;
    return new UUID(msb, lsb).toString();
  }
}
