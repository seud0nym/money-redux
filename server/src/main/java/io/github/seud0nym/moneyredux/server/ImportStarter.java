package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.imports.ImportService;
import io.github.seud0nym.moneyredux.server.imports.MnyExtractor;
import java.nio.file.Path;

/**
 * Makes the import service for the running app. Both modes use it, so they cannot differ.
 *
 * <p>The importer's own logs go to the log folder. Its working folders go under the data folder
 * (local disk), never the system temp folder; the service makes that folder owner-only.
 */
public final class ImportStarter {

  /** Under the data folder; emptied at start. */
  public static final String TEMP_DIR = "import-tmp";

  private ImportStarter() {}

  /**
   * @throws IllegalStateException if the book file is inside the temp folder: the service empties
   *     that folder at start, so it would delete the book
   */
  public static ImportService open(Config config, Book book, Log log) {
    // Not normalized for use: removing ".." before following a symbolic link can name another
    // folder, and the book opens from the path as given. Normalized only for the overlap check.
    Path temp = config.dataDir().resolve(TEMP_DIR);
    if (config
        .bookFile()
        .toAbsolutePath()
        .normalize()
        .startsWith(temp.toAbsolutePath().normalize())) {
      throw new IllegalStateException("book file inside the import temp folder");
    }
    return new ImportService(book, new MnyExtractor(config.logDir()), temp, log);
  }
}
