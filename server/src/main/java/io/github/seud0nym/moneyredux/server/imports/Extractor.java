package io.github.seud0nym.moneyredux.server.imports;

import java.nio.file.Path;

/** Turns a Money file into a staging file: the importer's extract step, replaceable in tests. */
@FunctionalInterface
public interface Extractor {

  /**
   * @param money the Money file (a copy inside {@code workDir})
   * @param password the file's password, or null
   * @param fullAccountNumbers whether staging is to hold whole account numbers (D11)
   * @param workDir an empty folder for the output; the caller deletes it afterwards
   * @return the staging file, inside {@code workDir}, and its key; the caller closes it when the
   *     run ends, whatever its outcome
   * @throws ExtractFailed when no staging file could be made
   */
  Extraction extract(Path money, String password, boolean fullAccountNumbers, Path workDir)
      throws ExtractFailed;
}
