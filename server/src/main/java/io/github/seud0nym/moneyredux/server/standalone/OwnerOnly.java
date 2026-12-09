package io.github.seud0nym.moneyredux.server.standalone;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * Limits a file or folder to its owner: {@code rw-------} or {@code rwx------} where the file
 * system has POSIX permissions, else (Windows) an ACL with one entry for the owner. For files that
 * hold a secret (the lock file's token, a launch page's code, a browser profile's cookies), in case
 * the data folder is somewhere other users can read.
 */
public final class OwnerOnly {

  private OwnerOnly() {}

  public static void restrict(Path path) throws IOException {
    boolean dir = Files.isDirectory(path);
    Set<String> views = path.getFileSystem().supportedFileAttributeViews();
    if (views.contains("posix")) {
      Files.setPosixFilePermissions(
          path, PosixFilePermissions.fromString(dir ? "rwx------" : "rw-------"));
    } else if (views.contains("acl")) {
      AclFileAttributeView view = Files.getFileAttributeView(path, AclFileAttributeView.class);
      UserPrincipal owner = Files.getOwner(path);
      AclEntry entry =
          AclEntry.newBuilder()
              .setType(AclEntryType.ALLOW)
              .setPrincipal(owner)
              .setPermissions(EnumSet.allOf(AclEntryPermission.class))
              .setFlags(
                  dir
                      ? EnumSet.of(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT)
                      : EnumSet.noneOf(AclEntryFlag.class))
              .build();
      view.setAcl(List.of(entry));
    } else {
      // Fail loudly rather than leave a secret readable by others.
      throw new IOException();
    }
  }

  /**
   * Creates a folder that is owner-only from the moment it exists (its parents, if missing, get the
   * defaults), so no entry can be added to it before it is restricted. Where only ACLs are
   * supported, it is created and then restricted.
   *
   * @throws java.nio.file.FileAlreadyExistsException if something is already there
   */
  static void createDirectory(Path dir) throws IOException {
    dir = dir.toAbsolutePath();
    // A trailing "." names its parent: without this, the parent would be made with the default
    // permissions and the folder itself would then already exist.
    while (dir.getFileName() != null && dir.getFileName().toString().equals(".")) {
      dir = dir.getParent();
    }
    Path parent = dir.getParent();
    if (parent != null) {
      Files.createDirectories(parent);
    }
    if (dir.getFileSystem().supportedFileAttributeViews().contains("posix")) {
      // The umask can only take permissions away from rwx------.
      Files.createDirectory(
          dir, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    } else {
      Files.createDirectory(dir);
    }
    restrict(dir);
  }

  /** Creates the folder if needed (and its parents), then restricts it. */
  static Path directory(Path dir) throws IOException {
    Files.createDirectories(dir);
    restrict(dir);
    return dir;
  }
}
