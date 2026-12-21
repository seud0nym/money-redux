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
   * Makes the service for an open book. A service is made each time a book is opened (at start or
   * at unlock), and each one empties the temp folder: nothing in it outlives the book it was for.
   *
   * @param book the open book, or null when there is none yet: the service's first run makes it
   * @throws IllegalStateException if the book file is inside the temp folder: the service empties
   *     that folder at start, so it would delete the book
   * @throws UncheckedIOException if the folders cannot be resolved
   */
  public static ImportService open(Config config, Book book, Log log) {
    check(config);
    try {
      return new ImportService(book, new MnyExtractor(config.logDir()), tempRoot(config), log);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /**
   * Refuses a book file the temp folder's cleanup could delete: one written inside the folder, in a
   * folder that is inside it, or a link whose target is. Parts that do not exist yet (before setup
   * makes the book) are checked when they do, by {@link #open}.
   *
   * @throws IllegalStateException if the book file is inside the temp folder
   * @throws UncheckedIOException if the folders cannot be resolved
   */
  static void check(Config config) {
    try {
      // The service empties the resolved temp folder, deleting a link in it without following it.
      Path given = config.dataDir().resolve(TEMP_DIR);
      Path temp = tempRoot(config);
      Path configured = config.bookFile().toAbsolutePath();
      Path parent = configured.getParent();
      boolean inside =
          // Not normalized: removing ".." before following a link can name another folder. The
          // resolved checks below cover the folders actually reached.
          configured.startsWith(given.toAbsolutePath())
              || configured.startsWith(temp)
              || (parent != null && Files.exists(parent) && parent.toRealPath().startsWith(temp))
              || (Files.exists(configured) && configured.toRealPath().startsWith(temp));
      if (inside) {
        throw new IllegalStateException("book file inside the import temp folder");
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /**
   * Empties the temp folder of what a killed run left (a Money file, staging), whether or not a
   * book opens now, and returns the folder an upload too big for memory is spooled to, made so the
   * HTTP server can be pointed at it before any book is open. Call after {@link #check}.
   *
   * @throws UncheckedIOException if it cannot be made
   */
  static Path spoolDir(Config config, Log log) {
    try {
      return ImportService.prepareRoot(tempRoot(config), log);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static Path tempRoot(Config config) throws IOException {
    return Files.createDirectories(config.dataDir().resolve(TEMP_DIR)).toRealPath();
  }
}
