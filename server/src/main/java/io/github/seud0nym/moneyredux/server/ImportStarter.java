package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.imports.ImportService;
import io.github.seud0nym.moneyredux.server.imports.MnyExtractor;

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

  public static ImportService open(Config config, Book book, Log log) {
    return new ImportService(
        book, new MnyExtractor(config.logDir()), config.dataDir().resolve(TEMP_DIR), log);
  }
}
