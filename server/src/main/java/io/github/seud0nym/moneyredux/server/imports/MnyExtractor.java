package io.github.seud0nym.moneyredux.server.imports;

import io.github.seud0nym.moneyredux.importer.mny.Main;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * The real extract step: the importer's {@code extract} command, run in this process. The importer
 * copies the Money file and opens the copy read-only; the file given is never written. Its typed
 * events go to its own log files in {@code logDir}, not to the console.
 */
public final class MnyExtractor implements Extractor {

  private final Path logDir;

  public MnyExtractor(Path logDir) {
    this.logDir = logDir;
  }

  @Override
  public Path extract(Path money, String password, Path workDir) {
    Path out = workDir.resolve("out");
    // Not created here: the importer makes it owner-only itself and refuses one that is not.
    Path report = workDir.resolve("report");
    int exit;
    try {
      Files.createDirectories(out);
      exit =
          Main.run(
              new String[] {
                "extract",
                "--money",
                money.toString(),
                "--out",
                out.toString(),
                "--logs",
                logDir.toString(),
                "--private",
                report.toString()
              },
              password == null || password.isEmpty()
                  ? Map.of()
                  : Map.of(Main.PASSWORD_ENV, password),
              new PrintStream(OutputStream.nullOutputStream()));
    } catch (IOException | RuntimeException e) {
      throw new ExtractFailed(ExtractFailed.Kind.FAILED);
    }
    if (exit == 1) {
      throw new ExtractFailed(ExtractFailed.Kind.VERIFY_FAILED);
    }
    Path staging = out.resolve("staging.sqlite");
    if (exit != 0 || !Files.isRegularFile(staging)) {
      throw new ExtractFailed(ExtractFailed.Kind.FAILED);
    }
    return staging;
  }
}
