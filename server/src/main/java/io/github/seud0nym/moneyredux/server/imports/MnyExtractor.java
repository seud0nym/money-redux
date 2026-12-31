package io.github.seud0nym.moneyredux.server.imports;

import io.github.seud0nym.moneyredux.importer.mny.Main;
import io.github.seud0nym.moneyredux.importer.mny.SqliteFiles;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * The real extract step: the importer's {@code extract} command, run in this process. The importer
 * copies the Money file and opens the copy read-only; the file given is never written. The copy is
 * made in the run's folder, so the start-up sweep removes one a killed process left. Its typed
 * events go to its own log files in {@code logDir}, not to the console.
 *
 * <p>Whatever the book's state, the raw archive and staging are encrypted with a random key made
 * for the run (docs/schema-design.md D18.7): deleting them alone would leave the whole Money file
 * readable on the disk. The key is held only in memory, passed to the importer in-process, and
 * zeroed when the {@link Extraction} is closed or the extract fails. On a driver without the cipher
 * (xerial's, the {@code sqlite-xerial} profile) the extract fails before anything is written: it
 * never falls back to plain files. No private report is written.
 */
public final class MnyExtractor implements Extractor {

  private static final SecureRandom RANDOM = new SecureRandom();

  private final Path logDir;
  private final Supplier<byte[]> keys;

  public MnyExtractor(Path logDir) {
    this(logDir, MnyExtractor::newKey);
  }

  /**
   * @param keys makes each run's key; a test's, so it can look at the array afterwards
   */
  MnyExtractor(Path logDir, Supplier<byte[]> keys) {
    this.logDir = logDir;
    this.keys = keys;
  }

  private static byte[] newKey() {
    byte[] key = new byte[SqliteFiles.KEY_BYTES];
    RANDOM.nextBytes(key);
    return key;
  }

  @Override
  public Extraction extract(Path money, String password, boolean fullAccountNumbers, Path workDir) {
    byte[] key = keys.get();
    boolean handedOver = false;
    try {
      Extraction made =
          new Extraction(extract(money, password, fullAccountNumbers, workDir, key), key);
      handedOver = true;
      return made;
    } finally {
      if (!handedOver) {
        Arrays.fill(key, (byte) 0);
      }
    }
  }

  /** The importer's command line for one run. */
  List<String> arguments(Path money, boolean fullAccountNumbers, Path workDir) {
    List<String> args =
        new ArrayList<>(
            List.of(
                "extract",
                "--money",
                money.toString(),
                "--out",
                workDir.resolve("out").toString(),
                "--work",
                workDir.toString(),
                "--logs",
                logDir.toString(),
                "--no-report"));
    if (fullAccountNumbers) {
      args.add(Main.FULL_ACCOUNT_NUMBERS);
    }
    return args;
  }

  private Path extract(
      Path money, String password, boolean fullAccountNumbers, Path workDir, byte[] key) {
    Path out = workDir.resolve("out");
    List<String> args = arguments(money, fullAccountNumbers, workDir);
    int exit;
    try {
      Files.createDirectories(out);
      exit =
          Main.run(
              args.toArray(String[]::new),
              password == null || password.isEmpty()
                  ? Map.of()
                  : Map.of(Main.PASSWORD_ENV, password),
              new PrintStream(OutputStream.nullOutputStream()),
              key);
    } catch (IOException | RuntimeException e) {
      throw new ExtractFailed(ExtractFailed.Kind.FAILED);
    }
    if (exit == Main.EXIT_VERIFY_FAILED) {
      throw new ExtractFailed(ExtractFailed.Kind.VERIFY_FAILED);
    }
    if (exit == Main.EXIT_OUT_OF_MEMORY) {
      throw new ExtractFailed(ExtractFailed.Kind.OUT_OF_MEMORY);
    }
    Path staging = out.resolve("staging.sqlite");
    if (exit != 0 || !Files.isRegularFile(staging)) {
      throw new ExtractFailed(ExtractFailed.Kind.FAILED);
    }
    return staging;
  }
}
