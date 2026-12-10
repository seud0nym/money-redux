package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.imports.ImportService;
import io.github.seud0nym.moneyredux.server.imports.MnyExtractor;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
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
   * @throws UncheckedIOException if the folders cannot be resolved
   */
  public static ImportService open(Config config, Book book, Log log) {
    try {
      // Both resolved through symbolic links, and the resolved temp folder is the one the service
      // empties, so the check covers exactly what is deleted. The book is open, so its folder
      // exists.
      Path temp = Files.createDirectories(config.dataDir().resolve(TEMP_DIR)).toRealPath();
      Path bookFile = config.bookFile().toAbsolutePath();
      Path realBook = bookFile.getParent().toRealPath().resolve(bookFile.getFileName());
      if (realBook.startsWith(temp)) {
        throw new IllegalStateException("book file inside the import temp folder");
      }
      return new ImportService(book, new MnyExtractor(config.logDir()), temp, log);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
