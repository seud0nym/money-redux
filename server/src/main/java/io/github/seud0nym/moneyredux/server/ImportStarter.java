package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.imports.Extractor;
import io.github.seud0nym.moneyredux.server.imports.ImportService;
import io.github.seud0nym.moneyredux.server.imports.ImportTurn;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Makes the import service for the running app. Both modes use it, so they cannot differ.
 *
 * <p>Its working folders go under the data folder (local disk), never the system temp folder, in
 * one folder for each book; the service makes that folder owner-only.
 */
public final class ImportStarter {

  /** Under the data folder; emptied at start. */
  public static final String TEMP_DIR = "import-tmp";

  private ImportStarter() {}

  /**
   * Makes the service for an open book. A service is made each time a book is opened (at start or
   * at unlock), and each one empties its book's own folder in the temp folder: nothing in it
   * outlives the opening it was for, and no other book's is touched.
   *
   * @param bookFile the book's file
   * @param bookId the book's id in the list, which its working folder is named by
   * @param book the open book, or null when there is none yet: the service's first run makes it
   * @param turn shared by the books, so that one import runs at a time
   * @throws IllegalStateException if the book file is inside the temp folder, which every start
   *     empties, so it would delete the book
   * @throws UncheckedIOException if the folders cannot be resolved
   */
  static ImportService open(
      Path dataDir,
      Path bookFile,
      String bookId,
      Book book,
      Extractor extractor,
      ImportTurn turn,
      Log log) {
    check(dataDir, bookFile);
    try {
      return new ImportService(book, extractor, tempRoot(dataDir).resolve(bookId), log, turn);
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
  static void check(Path dataDir, Path bookFile) {
    try {
      // The service empties the resolved temp folder, deleting a link in it without following it.
      Path given = dataDir.resolve(TEMP_DIR);
      Path temp = tempRoot(dataDir);
      Path configured = bookFile.toAbsolutePath();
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
   * At start, before any book is opened: empties the temp folder of what a killed run left (a Money
   * file, staging), and returns the folder an upload too big for memory is spooled to, whichever
   * book it is for. Call after {@link #check} of every book that may be opened.
   *
   * @throws UncheckedIOException if it cannot be made
   */
  static Path prepare(Path dataDir, Log log) {
    try {
      return ImportService.prepareRoot(tempRoot(dataDir), log);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Where the backups of a book are made: the spool folder of its {@link ImportService}. */
  static Path spoolDir(Path dataDir, String bookId) {
    try {
      return ImportService.spoolDir(tempRoot(dataDir).resolve(bookId));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static Path tempRoot(Path dataDir) throws IOException {
    return Files.createDirectories(dataDir.resolve(TEMP_DIR)).toRealPath();
  }
}
