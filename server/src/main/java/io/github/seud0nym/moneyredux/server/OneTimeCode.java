package io.github.seud0nym.moneyredux.server;

import static java.nio.charset.StandardCharsets.US_ASCII;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;

/**
 * A code that proves that whoever types it can read the server's files: it is written to an
 * owner-only file in the data folder for the operator, and works once. Never logged. Not
 * thread-safe: {@link SignIn} uses it under its lock.
 */
final class OneTimeCode {

  /** Without the letters that are taken for digits (I, L and O) and U, as in the recovery key. */
  private static final String ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";

  /** 20 characters of 5 bits: 100 bits. */
  private static final int CHARS = 20;

  private static final int GROUP = 5;
  private static final SecureRandom RANDOM = new SecureRandom();

  private final Path file;

  /** Without its hyphens; null while there is none. */
  private byte[] code;

  OneTimeCode(Path file) {
    this.file = file;
  }

  /** Whether one is waiting to be typed. */
  boolean isWaiting() {
    return code != null;
  }

  /** Makes a new code and writes it, in place of an earlier one. */
  void write() throws IOException {
    byte[] made = new byte[CHARS];
    StringBuilder shown = new StringBuilder();
    for (int i = 0; i < CHARS; i++) {
      char c = ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length()));
      made[i] = (byte) c;
      shown.append(i > 0 && i % GROUP == 0 ? "-" : "").append(c);
    }
    UserAccounts.writeNew(file, shown.append('\n').toString().getBytes(US_ASCII));
    code = made;
  }

  /** Whether what was typed is the code, whatever its case, hyphens and spaces. */
  boolean matches(char[] typed) {
    byte[] plain = new byte[typed.length];
    int n = 0;
    for (char c : typed) {
      if (c != '-' && !Character.isWhitespace(c)) {
        // Anything that is not ASCII is in no code.
        char upper = Character.toUpperCase(c);
        plain[n++] = upper < 128 ? (byte) upper : 0;
      }
    }
    byte[] compared = Arrays.copyOf(plain, n);
    try {
      return code != null && MessageDigest.isEqual(code, compared);
    } finally {
      Arrays.fill(plain, (byte) 0);
      Arrays.fill(compared, (byte) 0);
    }
  }

  /**
   * Of no use any more, whether it was typed or an earlier start left its file.
   *
   * @throws IOException the file is still there, with a code that no longer works; the next start
   *     deletes it
   */
  void drop() throws IOException {
    code = null;
    Files.deleteIfExists(file);
  }
}
