package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.BookKeyException;
import io.github.seud0nym.moneyredux.server.book.MachineKey;
import io.github.seud0nym.moneyredux.server.log.Code;
import io.github.seud0nym.moneyredux.server.log.Field;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * The checks on the machine key file, {@code book-key-file} (docs/schema-design.md D18.5), made at
 * start before it is read. The file's path is an ordinary setting, and like every path it is never
 * logged: a refusal names the setting and a reason only.
 *
 * <ul>
 *   <li>It must be a regular file (a link to one is followed), else {@code BOOK_KEY_FILE_UNUSABLE}.
 *   <li>It must not be inside the data folder or the folder of any book in the list (the real
 *       book's too, when the book file is a link), as given or once links are followed: a backup of
 *       one would then carry both a book and the key that opens it ({@code
 *       BOOK_KEY_FILE_IN_DATA_DIR}). Nor inside the import temp folder, which every start empties,
 *       wherever its link leads.
 *   <li>Group or others must not be able to write to it ({@code BOOK_KEY_FILE_NOT_PRIVATE}): they
 *       could replace it.
 *   <li>Group or others being able to read it is logged ({@code server.book_key_file_readable}),
 *       not refused: Docker and Kubernetes mount secrets readable by all, and the container has one
 *       user.
 * </ul>
 *
 * Where the file system has no POSIX permissions (Windows), the permission checks are skipped.
 */
final class MachineKeyFile {

  private MachineKeyFile() {}

  /**
   * Checks {@link Config#bookKeyFile()}, if one is set; logs the warning when others can read it.
   *
   * @param books the files of the books in the list ({@link BookList#files}); the place {@code
   *     book-file} names is always checked
   * @throws ConfigException with {@link ConfigKey#BOOK_KEY_FILE} and the reason it is refused
   */
  static void check(Config config, List<Path> books, Log log) throws ConfigException {
    if (config.bookKeyFile() == null) {
      return;
    }
    Path real = checkPlace(config, books);
    if (!real.getFileSystem().supportedFileAttributeViews().contains("posix")) {
      return;
    }
    Set<PosixFilePermission> perms;
    try {
      perms = Files.getPosixFilePermissions(real);
    } catch (IOException | RuntimeException e) {
      throw refused(ConfigException.Reason.BOOK_KEY_FILE_UNUSABLE);
    }
    if (perms.contains(PosixFilePermission.GROUP_WRITE)
        || perms.contains(PosixFilePermission.OTHERS_WRITE)) {
      throw refused(ConfigException.Reason.BOOK_KEY_FILE_NOT_PRIVATE);
    }
    if (perms.contains(PosixFilePermission.GROUP_READ)
        || perms.contains(PosixFilePermission.OTHERS_READ)) {
      log.event(Code.SERVER_BOOK_KEY_FILE_READABLE).emit();
    }
  }

  /**
   * Of {@link #check}'s checks, that there is a file and where it is.
   *
   * @return the file with links followed; null if none is set
   */
  static Path checkPlace(Config config, List<Path> books) throws ConfigException {
    Path given = config.bookKeyFile();
    if (given == null) {
      return null;
    }
    // The file the server will open: links followed before any "..", as opening it does. Only the
    // lexical form below is normalised, and only to compare it with the folders.
    Path abs = given.toAbsolutePath();
    Path file = abs.normalize();
    Path real;
    try {
      if (!Files.isRegularFile(abs)) {
        throw refused(ConfigException.Reason.BOOK_KEY_FILE_UNUSABLE);
      }
      real = abs.toRealPath();
    } catch (IOException | RuntimeException e) {
      throw refused(ConfigException.Reason.BOOK_KEY_FILE_UNUSABLE);
    }
    for (Path folder : protectedFolders(config, books)) {
      if (file.startsWith(folder) || real.startsWith(folder)) {
        throw refused(ConfigException.Reason.BOOK_KEY_FILE_IN_DATA_DIR);
      }
    }
    return real;
  }

  /**
   * The machine keys, read while the server runs (a recovery key is being replaced, D18.6): the
   * file and the list may have changed since the start, so {@link #check}'s checks are made again
   * first.
   *
   * @return the keys, which the caller zeroes; none if no file is set, it is refused ({@code
   *     config.invalid}, as at start) or it holds no machine key ({@code book.unlock_failed})
   */
  static List<byte[]> checkAndRead(Config config, List<Path> books, Log log) {
    if (config.bookKeyFile() == null) {
      return List.of();
    }
    try {
      check(config, books, log);
      return MachineKey.readAll(config.bookKeyFile(), log);
    } catch (ConfigException e) {
      log.event(Code.CONFIG_INVALID)
          .with(Field.CONFIG_REASON, e.reason())
          .with(Field.CONFIG_KEY, e.key())
          .emit();
      return List.of();
    } catch (BookKeyException e) {
      // Logged by MachineKey with its reason.
      return List.of();
    }
  }

  /**
   * The machine keys for the books of one start, whose caller has made {@link #check}'s checks: the
   * file is read once, when the first encrypted book asks, and the keys are zeroed at the end.
   */
  static final class Keys implements AutoCloseable {

    private final Config config;
    private final Log log;
    private List<byte[]> keys;

    Keys(Config config, Log log) {
      this.config = config;
      this.log = log;
    }

    /** None if no file is set or it holds none ({@code book.unlock_failed}, logged once). */
    List<byte[]> get() {
      if (keys == null) {
        try {
          keys =
              config.bookKeyFile() == null
                  ? List.of()
                  : MachineKey.readAll(config.bookKeyFile(), log);
        } catch (BookKeyException e) {
          // Logged by MachineKey with its reason.
          keys = List.of();
        }
      }
      return keys;
    }

    @Override
    public void close() {
      if (keys != null) {
        MachineKey.zero(keys);
      }
    }
  }

  /**
   * The data folder, each book's folder, the folder for further books and the import temp folder
   * that every start empties: each as given, once normalised, and, where it exists, with links
   * followed. Links are followed on the path as given, before any "..", as opening it does:
   * normalising first could name another folder. When a book file itself is a link, the folder of
   * the real book too.
   */
  private static List<Path> protectedFolders(Config config, List<Path> books) {
    List<Path> folders = new ArrayList<>();
    Path data = config.dataDir().toAbsolutePath();
    // The folder for further books too: a start whose list was lost takes in what is there.
    List<Path> given =
        new ArrayList<>(
            List.of(data, data.resolve(ImportStarter.TEMP_DIR), data.resolve(BookList.FOLDER)));
    for (Path file : Stream.concat(Stream.of(config.bookFile()), books.stream()).toList()) {
      Path book = file.toAbsolutePath();
      addReal(folders, book, true);
      given.add(book.getParent());
    }
    for (Path folder : given) {
      if (folder == null) {
        continue;
      }
      folders.add(folder.normalize());
      addReal(folders, folder, false);
    }
    return folders;
  }

  /** Adds the path with links followed (its parent if {@code parent}), if it exists. */
  private static void addReal(List<Path> folders, Path path, boolean parent) {
    try {
      Path real = path.toRealPath();
      Path folder = parent ? real.getParent() : real;
      if (folder != null) {
        folders.add(folder);
      }
    } catch (IOException | RuntimeException e) {
      // Not there yet: nothing can be inside it once links are followed.
    }
  }

  private static ConfigException refused(ConfigException.Reason reason) {
    return new ConfigException(reason, ConfigKey.BOOK_KEY_FILE);
  }
}
