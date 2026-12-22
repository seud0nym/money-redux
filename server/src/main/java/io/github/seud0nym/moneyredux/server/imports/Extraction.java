package io.github.seud0nym.moneyredux.server.imports;

import java.nio.file.Path;
import java.util.Arrays;

/**
 * What an extract step made: the staging file, and the key made for this run that it is encrypted
 * with (docs/schema-design.md D18.7). Closed when the run ends, which zeroes the key, so what the
 * run leaves on the disk cannot be read again.
 */
public final class Extraction implements AutoCloseable {

  private final Path staging;
  private final byte[] key;

  /**
   * @param staging the staging file, inside the run's folder
   * @param key the key it is encrypted with, or null for a plain file, which {@link MnyExtractor}
   *     never makes; not copied: this object owns the array and zeroes it
   */
  public Extraction(Path staging, byte[] key) {
    this.staging = staging;
    this.key = key;
  }

  public Path staging() {
    return staging;
  }

  /** The key itself, not a copy; all zeros once closed. Null for a plain file. */
  public byte[] key() {
    return key;
  }

  @Override
  public void close() {
    if (key != null) {
      Arrays.fill(key, (byte) 0);
    }
  }

  @Override
  public String toString() {
    // Neither the path nor the key, even by accident.
    return "Extraction[]";
  }
}
