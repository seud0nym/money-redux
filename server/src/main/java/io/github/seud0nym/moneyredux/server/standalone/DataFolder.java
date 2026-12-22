package io.github.seud0nym.moneyredux.server.standalone;

import io.github.seud0nym.moneyredux.common.fs.OwnerOnly;
import io.github.seud0nym.moneyredux.server.Config;
import io.github.seud0nym.moneyredux.server.ConfigException;
import io.github.seud0nym.moneyredux.server.ConfigKey;
import io.github.seud0nym.moneyredux.server.Mode;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Set;

/**
 * Makes sure the data folder is private to its owner before anything is written to it, in both
 * modes: other local users must not be able to replace the lock file or the books
 * (docs/architecture.md, Data folder).
 */
public final class DataFolder {

  /**
   * Where the launch options of the container image (and of the installer) have the JVM write its
   * crash files (D18.7). Never the log folder: logs are safe to share and crash files are not.
   */
  private static final String CRASH_FOLDER = "crash";

  private DataFolder() {}

  /**
   * Makes the owner-only {@code crash/} folder in a prepared data folder, or restricts the one that
   * is there. The JVM does not create it, and writes a crash file elsewhere if it is missing.
   *
   * @throws IOException if it cannot be made owner-only, or something other than a folder (a
   *     symbolic link included) has its name
   */
  public static void prepareCrashFolder(Path dataDir) throws IOException {
    Path crash = dataDir.resolve(CRASH_FOLDER);
    try {
      OwnerOnly.createDirectory(crash);
    } catch (FileAlreadyExistsException e) {
      // A link's target may be a folder others rely on: it is not ours to change.
      if (!Files.isDirectory(crash, LinkOption.NOFOLLOW_LINKS)) {
        throw e;
      }
      OwnerOnly.restrict(crash);
    }
  }

  /**
   * Prepares the configured data folder at startup, in either mode. Only server mode honours {@link
   * Config#allowSharedDataDir()}; standalone has no opt-out.
   *
   * @throws ConfigException with the reason and {@link ConfigKey#DATA_DIR}, never the path
   */
  public static void prepare(Config config) throws ConfigException {
    prepare(
        config.dataDir(),
        config.dataDirConfigured(),
        config.mode() == Mode.SERVER && config.allowSharedDataDir());
  }

  /** As {@link #prepare(Path, boolean, boolean)}, refusing a folder others can write to. */
  public static void prepare(Path dir, boolean configured) throws ConfigException {
    prepare(dir, configured, false);
  }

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
   * @param allowShared accept a configured folder (or a default path that is a symbolic link) that
   *     group or others can write to; nothing else is relaxed
   * @throws ConfigException with the reason and {@link ConfigKey#DATA_DIR}, never the path
   */
  public static void prepare(Path dir, boolean configured, boolean allowShared)
      throws ConfigException {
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
      if (!allowShared && dir.getFileSystem().supportedFileAttributeViews().contains("posix")) {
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
