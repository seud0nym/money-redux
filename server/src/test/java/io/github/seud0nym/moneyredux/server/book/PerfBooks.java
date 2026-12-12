package io.github.seud0nym.moneyredux.server.book;

import io.github.seud0nym.moneyredux.common.log.Log;
import java.nio.file.Path;

/** For the performance check (D18.11) outside this package: opens a book with a cache size. */
public final class PerfBooks {

  private PerfBooks() {}

  /** {@link Book#open(Path, byte[], Log)} with {@code cache_size = -cacheSizeKib}; 0: default. */
  public static Book open(Path file, byte[] dataKey, int cacheSizeKib, Log log) {
    return Book.open(file, dataKey, cacheSizeKib, log);
  }
}
