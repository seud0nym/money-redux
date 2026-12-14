package io.github.seud0nym.moneyredux.server.book;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.log.Code;
import io.github.seud0nym.moneyredux.server.log.Field;
import java.security.SecureRandom;
import java.util.Arrays;

/**
 * Times the password key's Argon2id derivation on this machine, to check D18.2's bar: an unlock
 * takes about 1 s or less. Run it from the server jar:
 *
 * <pre>java -cp money-redux.jar io.github.seud0nym.moneyredux.server.book.Argon2Timing [runs]</pre>
 *
 * <p>It derives {@code runs} keys (default {@value #DEFAULT_RUNS}, at most {@value #MAX_RUNS}) with
 * the default parameters, from random passwords and salts, and logs each time to the console. The
 * first derivation in a fresh JVM, which includes the JIT's warm-up, is what a person waits for at
 * unlock, so the verdict is on it; the median of the rest shows the steady speed. Only numbers are
 * logged: no password, salt or key.
 */
public final class Argon2Timing {

  /** The first derivation against D18.2's bar. */
  public enum Verdict {
    UNDER_ONE_SECOND,
    OVER_ONE_SECOND
  }

  static final int DEFAULT_RUNS = 5;
  static final int MAX_RUNS = 50;
  static final long BAR_MS = 1000;
  private static final int SECRET_BYTES = 16;
  private static final long MIB = 1024L * 1024;

  private Argon2Timing() {}

  public static void main(String[] args) {
    Log.silenceLibraryLogging();
    Log log = Log.consoleOnly(System.out); // lint-allow-console
    System.exit(run(args, log, PasswordKey.Params.DEFAULT)); // lint-allow-console
  }

  /** The command: 0 when timed, 1 when a derivation failed, 2 for a bad argument. */
  static int run(String[] args, Log log, PasswordKey.Params params) {
    int runs = runs(args);
    if (runs < 1) {
      log.event(Code.BOOK_ARGON2_TIMING_USAGE).with(Field.COUNT, MAX_RUNS).emit();
      return 2;
    }
    Runtime runtime = Runtime.getRuntime();
    log.event(Code.BOOK_ARGON2_TIMING_STARTED)
        .with(Field.MEMORY_KIB, params.memoryKib())
        .with(Field.ITERATIONS, params.iterations())
        .with(Field.PARALLELISM, params.parallelism())
        .with(Field.CORES, runtime.availableProcessors())
        .with(Field.HEAP_MIB, runtime.maxMemory() / MIB)
        .with(Field.COUNT, runs)
        .emit();
    long[] ms = new long[runs];
    try {
      for (int i = 0; i < runs; i++) {
        ms[i] = timeOne(params);
        log.event(Code.BOOK_ARGON2_TIMED).with(Field.RUN, i + 1).with(Field.MS, ms[i]).emit();
      }
    } catch (Error | RuntimeException e) {
      // Through the typed log, as its class names only, never the JVM's own stack trace.
      log.event(Code.BOOK_ARGON2_TIMING_FAILED).with(Field.EXCEPTION, e).emit();
      return 1;
    }
    Log.Event result =
        log.event(Code.BOOK_ARGON2_TIMING_RESULT)
            .with(Field.COLD_MS, ms[0])
            .with(Field.TIMING_VERDICT, verdict(ms[0]));
    if (runs > 1) {
      result.with(Field.WARM_MS, median(Arrays.copyOfRange(ms, 1, runs)));
    }
    result.emit();
    return 0;
  }

  /** The run count: none given is the default; anything but one whole number in range is -1. */
  static int runs(String[] args) {
    if (args.length == 0) {
      return DEFAULT_RUNS;
    }
    if (args.length > 1 || !args[0].matches("[0-9]{1,3}")) {
      return -1;
    }
    int n = Integer.parseInt(args[0]);
    return n >= 1 && n <= MAX_RUNS ? n : -1;
  }

  static Verdict verdict(long coldMs) {
    return coldMs <= BAR_MS ? Verdict.UNDER_ONE_SECOND : Verdict.OVER_ONE_SECOND;
  }

  /** The median, the lower of the middle two for an even count. */
  static long median(long[] values) {
    long[] sorted = values.clone();
    Arrays.sort(sorted);
    return sorted[(sorted.length - 1) / 2];
  }

  /** One derivation from a random password and salt, in milliseconds. */
  private static long timeOne(PasswordKey.Params params) {
    SecureRandom random = new SecureRandom();
    byte[] password = new byte[SECRET_BYTES];
    byte[] salt = new byte[PasswordKey.SALT_BYTES];
    random.nextBytes(password);
    random.nextBytes(salt);
    byte[] key = null;
    try {
      long started = System.nanoTime();
      key = PasswordKey.derive(password, salt, params);
      return (System.nanoTime() - started) / 1_000_000;
    } finally {
      Arrays.fill(password, (byte) 0);
      Arrays.fill(salt, (byte) 0);
      if (key != null) {
        Arrays.fill(key, (byte) 0);
      }
    }
  }
}
