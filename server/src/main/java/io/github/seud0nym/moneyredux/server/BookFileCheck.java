package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.server.book.BookFiles;
import io.github.seud0nym.moneyredux.server.standalone.AppWindow;
import io.github.seud0nym.moneyredux.server.standalone.DataFolder;
import io.github.seud0nym.moneyredux.server.standalone.InstanceLock;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Refuses a {@code book-file} that is one of the app's own files in the data folder, or its folder
 * for further books. The app empties, replaces or deletes those files without looking at them, and
 * with one the book. Also refuses a place that the user chose for a book in standalone, where the
 * app or its uninstaller would do that.
 */
final class BookFileCheck {

  /** How a Money file or its backup is named, in lower case. */
  private static final List<String> MONEY_NAMES = List.of(".mny", ".mbf");

  /** What begins the database of Microsoft Money, and of Access, on which that is built. */
  private static final byte[] ACCESS_HEADER = {0, 1, 0, 0};

  private static final List<String> ACCESS_NAMES =
      List.of("MSISAM Database", "Standard Jet DB", "Standard ACE DB");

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

  /** Folders in the data folder whose contents the app or its browser deletes. */
  private static final List<String> OWN_FOLDERS =
      List.of(ImportStarter.TEMP_DIR, AppWindow.PROFILES_DIR, DataFolder.CRASH_FOLDER);

  private BookFileCheck() {}

  /**
   * Whether a book that the user chose is at a place where it would not last: it is one of the
   * app's own files, is named like one, is what a setup did not finish, or is where the app is
   * installed. So is a link to such a place. Also if that cannot be told.
   */
  static boolean isReservedForApp(Path book, Path dataDir, BookList list) {
    try {
      return isReservedPlace(book, dataDir, list)
          || (Files.exists(book) && isReservedPlace(book.toRealPath(), dataDir, list));
    } catch (IOException | RuntimeException e) {
      return true;
    }
  }

  private static boolean isReservedPlace(Path book, Path dataDir, BookList list)
      throws IOException {
    Path folder = book.getParent();
    return book.getFileName() == null
        || BookFiles.isPassing(book.getFileName().toString())
        || isOwnFile(book, dataDir)
        || UnfinishedBook.isBegun(folder)
        || list.isToBeDeleted(book)
        || isInstalledIn(folder)
        || isInOwnFolder(folder, dataDir);
  }

  /**
   * Whether this is a Microsoft Money file, by its name or its first bytes. It can have the size of
   * an encrypted book, and nothing else tells one: listed as a book, a restore would replace it,
   * and nothing is ever written to a Money file.
   *
   * @throws IOException if it cannot be read
   */
  static boolean isMoneyFile(Path file) throws IOException {
    String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
    if (MONEY_NAMES.stream().anyMatch(name::endsWith)) {
      return true;
    }
    byte[] head;
    try (InputStream in = Files.newInputStream(file)) {
      head = in.readNBytes(ACCESS_HEADER.length + ACCESS_NAMES.getFirst().length());
    }
    return Arrays.equals(head, 0, Math.min(head.length, ACCESS_HEADER.length), ACCESS_HEADER, 0, 4)
        && ACCESS_NAMES.contains(new String(head, 4, head.length - 4, StandardCharsets.ISO_8859_1));
  }

  /**
   * Whether no folder for a book is to be made in this one, which exists: it is in the data folder,
   * where the app has a place for books, or where the app is installed. Also if that cannot be
   * told.
   */
  static boolean isFolderReserved(Path folder, BookList list) {
    try {
      return list.isInDataFolder(folder) || isInstalledIn(folder);
    } catch (IOException | RuntimeException e) {
      return true;
    }
  }

  private static boolean isInOwnFolder(Path folder, Path dataDir) throws IOException {
    for (String own : OWN_FOLDERS) {
      if (isIn(folder, dataDir.resolve(own))) {
        return true;
      }
    }
    return false;
  }

  /** The folder of the installed app, which goes when that is updated or uninstalled. */
  private static boolean isInstalledIn(Path folder) throws IOException {
    String launcher = System.getProperty(AppWindow.LAUNCHER_PROPERTY);
    return launcher != null && isIn(folder, Path.of(launcher).toAbsolutePath().getParent());
  }

  private static boolean isIn(Path folder, Path outer) throws IOException {
    return Files.exists(outer) && folder.toRealPath().startsWith(outer.toRealPath());
  }

  /**
   * To be called before the data folder's lock is taken, which empties the lock file.
   *
   * @throws ConfigException {@code BOOK_FILE_RESERVED} if the book is at the path of one of those
   *     files, whether or not it exists, or is the same file as one by another path; also if that
   *     cannot be told
   */
  static void check(Config config) throws ConfigException {
    try {
      if (isOwnFile(config.bookFile().toAbsolutePath(), config.dataDir())) {
        throw refused();
      }
    } catch (IOException | RuntimeException e) {
      throw refused();
    }
  }

  private static boolean isOwnFile(Path book, Path dataDir) throws IOException {
    Path name = book.getFileName();
    for (String own : OWN_FILES) {
      // Ignoring case, as the file system may.
      if (name != null
          && own.equalsIgnoreCase(name.toString())
          && same(book.getParent(), dataDir)) {
        return true;
      }
      if (same(book, dataDir.resolve(own))) {
        return true;
      }
    }
    return false;
  }

  /** Whether both exist and are one file or folder, with links followed. */
  private static boolean same(Path a, Path b) throws IOException {
    return Files.exists(a) && Files.exists(b) && Files.isSameFile(a, b);
  }

  private static ConfigException refused() {
    return new ConfigException(ConfigException.Reason.BOOK_FILE_RESERVED, ConfigKey.BOOK_FILE);
  }
}
