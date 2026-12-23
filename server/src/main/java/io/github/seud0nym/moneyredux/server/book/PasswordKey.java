package io.github.seud0nym.moneyredux.server.book;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.text.Normalizer;
import java.util.Arrays;
import java.util.concurrent.locks.ReentrantLock;
import org.bouncycastle.crypto.generators.Argon2BytesGenerator;
import org.bouncycastle.crypto.params.Argon2Parameters;

/**
 * The password key: Argon2id (RFC 9106, version 1.3) over the password's UTF-8 after NFC
 * normalisation, so the same characters typed on any OS give the same key (docs/schema-design.md
 * D18.2). Bouncy Castle's pure-Java generator, no natives.
 *
 * <p>Every byte array this class returns is new and the caller's to zero.
 */
public final class PasswordKey {

  public static final int SALT_BYTES = 16;
  public static final int KEY_BYTES = 32;

  /**
   * Argon2id's cost, stored in each wrap so that raising it later takes effect at the next password
   * change. The ranges bound what a key file can ask for, so a damaged or hostile one cannot make
   * unlock allocate without limit.
   *
   * <p>{@link #affordable} also bounds the memory by this JVM's heap, checked before a stored wrap
   * is derived, so a key file cannot make unlock run out of memory.
   *
   * @param memoryKib memory in KiB: at least 8 per lane, at most 1 GiB (16 times the default)
   * @param iterations passes over the memory: 1 to 64
   * @param parallelism lanes: 1 to 16
   */
  public record Params(int memoryKib, int iterations, int parallelism) {

    /**
     * RFC 9106's second recommended option: 64 MiB, 3 passes, 4 lanes. Measured for D18.2 (issue
     * #271): well under the 1 s bar, so not lowered.
     */
    public static final Params DEFAULT = new Params(65_536, 3, 4);

    static final int MAX_MEMORY_KIB = 1024 * 1024;

    /** The share of the heap one derivation may take: a quarter, leaving room for the rest. */
    static final int HEAP_SHARE = 4;

    static final int MAX_ITERATIONS = 64;
    static final int MAX_PARALLELISM = 16;

    public Params {
      if (parallelism < 1
          || parallelism > MAX_PARALLELISM
          || iterations < 1
          || iterations > MAX_ITERATIONS
          || memoryKib < 8 * parallelism
          || memoryKib > MAX_MEMORY_KIB) {
        throw new IllegalArgumentException("Argon2id parameters out of range");
      }
    }

    /**
     * Whether a derivation with these parameters may run on a heap of this size. A memory cost up
     * to the default's is always allowed: the app writes the default, so a heap too small for it is
     * too small for the app, and refusing it would report a sound key file as damaged. A larger
     * cost must fit in {@code 1 / HEAP_SHARE} of the heap.
     */
    public boolean affordable(long maxHeapBytes) {
      return memoryKib <= DEFAULT.memoryKib || memoryKib * 1024L <= maxHeapBytes / HEAP_SHARE;
    }
  }

  /**
   * Held while a key is made from a password, whoever asks: a sign-in, an unlock or a backup. Each
   * takes 64 MiB, and the smallest heap the app supports has room for one at a time.
   */
  static final ReentrantLock MEMORY = new ReentrantLock();

  private PasswordKey() {}

  /**
   * The password as UTF-8 after NFC normalisation. A password already in NFC (almost every one) is
   * encoded straight from the characters given; only one that needs normalising passes through a
   * {@code String}, which cannot be zeroed. The buffer used to encode is zeroed.
   */
  public static byte[] utf8Nfc(CharSequence password) {
    CharSequence nfc =
        Normalizer.isNormalized(password, Normalizer.Form.NFC)
            ? password
            : Normalizer.normalize(password, Normalizer.Form.NFC);
    ByteBuffer encoded = UTF_8.encode(CharBuffer.wrap(nfc));
    byte[] out = new byte[encoded.remaining()];
    encoded.get(out);
    if (encoded.hasArray()) {
      Arrays.fill(encoded.array(), (byte) 0);
    }
    return out;
  }

  /**
   * Argon2id over the password bytes with the salt and parameters: {@link #KEY_BYTES} bytes, no
   * secret and no associated data. The password is not changed; the caller zeroes it. One runs at a
   * time ({@link #MEMORY}).
   */
  public static byte[] derive(byte[] password, byte[] salt, Params params) {
    if (salt.length != SALT_BYTES) {
      throw new IllegalArgumentException("salt must be " + SALT_BYTES + " bytes");
    }
    Argon2Parameters parameters =
        new Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
            .withVersion(Argon2Parameters.ARGON2_VERSION_13)
            .withSalt(salt)
            .withMemoryAsKB(params.memoryKib())
            .withIterations(params.iterations())
            .withParallelism(params.parallelism())
            .build();
    Argon2BytesGenerator generator = new Argon2BytesGenerator();
    MEMORY.lock();
    try {
      generator.init(parameters);
      byte[] key = new byte[KEY_BYTES];
      generator.generateBytes(password, key);
      return key;
    } finally {
      MEMORY.unlock();
      parameters.clear();
    }
  }
}
