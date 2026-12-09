package io.github.seud0nym.moneyredux.importer.mny;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Whether POSIX permissions can be set and read where a test writes. They cannot on Windows, so the
 * owner-only checks are skipped there and everything else in those tests still runs.
 */
final class Posix {
  private Posix() {}

  static boolean supported(Path p) {
    try {
      return Files.getFileStore(p).supportsFileAttributeView("posix");
    } catch (IOException e) {
      return false;
    }
  }
}
