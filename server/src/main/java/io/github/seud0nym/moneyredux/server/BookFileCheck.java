package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.server.standalone.InstanceLock;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Refuses a {@code book-file} that is one of the app's own files in the data folder, or its folder
 * for further books. The app empties, replaces or deletes those files without looking at them, and
 * with one the book.
 */
final class BookFileCheck {

  private static final List<String> OWN_FILES =
      List.of(
          InstanceLock.FILE_NAME,
          SignIn.ACCOUNTS_FILE,
          SignIn.ACCOUNTS_FILE + UserAccounts.TEMP_SUFFIX,
          SignIn.CODE_FILE,
          SignIn.BOOKS_CODE_FILE,
          BookList.FILE,
          BookList.FILE + BookList.TEMP_SUFFIX,
          BookList.FOLDER);

  private BookFileCheck() {}

  /**
   * To be called before the data folder's lock is taken, which empties the lock file.
   *
   * @throws ConfigException {@code BOOK_FILE_RESERVED} if the book is at the path of one of those
   *     files, whether or not it exists, or is the same file as one by another path; also if that
   *     cannot be told
   */
  static void check(Config config) throws ConfigException {
    Path book = config.bookFile().toAbsolutePath();
    Path name = book.getFileName();
    try {
      for (String own : OWN_FILES) {
        // Ignoring case, as the file system may.
        if (name != null
            && own.equalsIgnoreCase(name.toString())
            && same(book.getParent(), config.dataDir())) {
          throw refused();
        }
        if (same(book, config.dataDir().resolve(own))) {
          throw refused();
        }
      }
    } catch (IOException | RuntimeException e) {
      throw refused();
    }
  }

  /** Whether both exist and are one file or folder, with links followed. */
  private static boolean same(Path a, Path b) throws IOException {
    return Files.exists(a) && Files.exists(b) && Files.isSameFile(a, b);
  }

  private static ConfigException refused() {
    return new ConfigException(ConfigException.Reason.BOOK_FILE_RESERVED, ConfigKey.BOOK_FILE);
  }
}
