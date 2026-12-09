package io.github.seud0nym.moneyredux.server.standalone;

import io.github.seud0nym.moneyredux.common.fs.OwnerOnly;
import io.github.seud0nym.moneyredux.server.ConfigException;
import io.github.seud0nym.moneyredux.server.ConfigKey;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Set;

/**
 * Makes sure the standalone data folder is private to its owner before anything is written to it:
 * other local users must not be able to replace the lock file or the books.
 */
public final class DataFolder {

  private DataFolder() {}

  /**
   * Prepares the data folder. A missing folder is created owner-only, as is the default per-user
   * folder, which is the app's own and is restricted on every start. A folder the user configured
   * is never changed: if group or others can write to it, startup stops. Neither is a default path
   * that is a symbolic link: its target is checked in the same way.
   *
   * <p>Where the file system has no POSIX permissions (Windows), a configured folder that already
   * exists is not checked: its ACL normally grants SYSTEM and Administrators too, so there is no
   * simple owner-only test.
   *
   * @param configured whether the folder came from {@code --data-dir}, its environment variable or
   *     the properties file, rather than the per-user default
   * @throws ConfigException with the reason and {@link ConfigKey#DATA_DIR}, never the path
   */
  public static void prepare(Path dir, boolean configured) throws ConfigException {
    try {
      BasicFileAttributes attrs;
      try {
        attrs = Files.readAttributes(dir, BasicFileAttributes.class);
      } catch (NoSuchFileException e) {
        // Creating through ".." would make folders other than the one named, with the default
        // permissions; removing it lexically can disagree with how symbolic links resolve.
        for (Path name : dir) {
          if (name.toString().equals("..")) {
            throw new ConfigException(ConfigException.Reason.INVALID_VALUE, ConfigKey.DATA_DIR);
          }
        }
        try {
          OwnerOnly.createDirectory(dir);
          return;
        } catch (FileAlreadyExistsException raced) {
          // Made by someone else since the check: treat it as an existing folder, never restrict
          // a configured one.
          attrs = Files.readAttributes(dir, BasicFileAttributes.class);
        }
      }
      if (!attrs.isDirectory()) {
        throw new ConfigException(ConfigException.Reason.INVALID_VALUE, ConfigKey.DATA_DIR);
      }
      // A default path that is a symbolic link leads to a folder the user chose: check it like a
      // configured one rather than change a folder that others may rely on.
      if (!configured && !Files.isSymbolicLink(dir)) {
        OwnerOnly.restrict(dir);
        return;
      }
      if (dir.getFileSystem().supportedFileAttributeViews().contains("posix")) {
        Set<PosixFilePermission> perms = Files.getPosixFilePermissions(dir);
        if (perms.contains(PosixFilePermission.GROUP_WRITE)
            || perms.contains(PosixFilePermission.OTHERS_WRITE)) {
          throw new ConfigException(
              ConfigException.Reason.DATA_DIR_NOT_PRIVATE, ConfigKey.DATA_DIR);
        }
      }
    } catch (IOException | RuntimeException e) {
      // Report the setting, never the path or the exception's message. RuntimeException covers
      // SecurityException and UnsupportedOperationException, which would otherwise reach the JVM's
      // default handler and print their message.
      throw new ConfigException(ConfigException.Reason.DATA_DIR_UNUSABLE, ConfigKey.DATA_DIR);
    }
  }
}
