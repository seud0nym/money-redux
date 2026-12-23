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

/**
 * The checks on the machine key file, {@code book-key-file} (docs/schema-design.md D18.5), made at
 * start before it is read. The file's path is an ordinary setting, and like every path it is never
 * logged: a refusal names the setting and a reason only.
 *
 * <ul>
 *   <li>It must be a regular file (a link to one is followed), else {@code BOOK_KEY_FILE_UNUSABLE}.
 *   <li>It must not be inside the data folder or the book's folder (the real book's too, when the
 *       book file is a link), as given or once links are followed: a backup of one would then carry
 *       both the book and the key that opens it ({@code BOOK_KEY_FILE_IN_DATA_DIR}). Nor inside the
 *       import temp folder, which every start empties, wherever its link leads.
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
   * @throws ConfigException with {@link ConfigKey#BOOK_KEY_FILE} and the reason it is refused
   */
  static void check(Config config, Log log) throws ConfigException {
    Path given = config.bookKeyFile();
    if (given == null) {
      return;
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
    for (Path folder : protectedFolders(config)) {
      if (file.startsWith(folder) || real.startsWith(folder)) {
        throw refused(ConfigException.Reason.BOOK_KEY_FILE_IN_DATA_DIR);
      }
    }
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
   * The machine key, read while the server runs (the recovery key is being replaced, D18.6): the
   * file may have changed since the start, so {@link #check}'s checks are made again first.
   *
   * @return 32 bytes, which the caller zeroes; null if no file is set, it is refused ({@code
   *     config.invalid}, as at start) or it holds no machine key ({@code book.unlock_failed})
   */
  static byte[] checkAndRead(Config config, Log log) {
    if (config.bookKeyFile() == null) {
      return null;
    }
    try {
      check(config, log);
      return MachineKey.read(config.bookKeyFile(), log);
    } catch (ConfigException e) {
      log.event(Code.CONFIG_INVALID)
          .with(Field.CONFIG_REASON, e.reason())
          .with(Field.CONFIG_KEY, e.key())
          .emit();
      return null;
    } catch (BookKeyException e) {
      // Logged by MachineKey with its reason.
      return null;
    }
  }

  /**
   * The data folder, the book's folder and the import temp folder that every start empties: each as
   * given, once normalised, and, where it exists, with links followed. Links are followed on the
   * path as given, before any "..", as opening it does: normalising first could name another
   * folder. When the book file itself is a link, the folder of the real book too.
   */
  private static List<Path> protectedFolders(Config config) {
    List<Path> folders = new ArrayList<>();
    Path data = config.dataDir().toAbsolutePath();
    Path book = config.bookFile().toAbsolutePath();
    addReal(folders, book, true);
    Path[] given = {data, book.getParent(), data.resolve(ImportStarter.TEMP_DIR)};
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
