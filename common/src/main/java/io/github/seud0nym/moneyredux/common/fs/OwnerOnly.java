package io.github.seud0nym.moneyredux.common.fs;

import java.io.IOException;
import java.nio.channels.WritableByteChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.nio.file.attribute.UserPrincipalNotFoundException;
import java.util.EnumSet;
import java.util.HashSet;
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
  public static void createDirectory(Path dir) throws IOException {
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

  /**
   * Creates the folder and any missing parents. Where the file system has POSIX permissions, every
   * folder made is {@code rwx------} from the moment it exists; otherwise (Windows) the folder
   * itself is restricted to its owner after it is made.
   */
  public static void createDirectories(Path dir) throws IOException {
    if (supports(dir, "posix")) {
      Files.createDirectories(
          dir, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    } else {
      Files.createDirectories(dir);
      restrict(dir);
    }
  }

  /**
   * Creates a new, empty file that only its owner can access; fails if anything is already there.
   * Without POSIX permissions it is restricted right after creation (its folder, if owner-only,
   * already denies others by inheritance).
   */
  public static void createFile(Path file) throws IOException {
    if (supports(file, "posix")) {
      Files.createFile(
          file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
    } else {
      Files.createFile(file);
      restrict(file);
    }
  }

  /**
   * Creates a new file that only its owner can access and opens it for writing in one call; fails
   * if anything, a symbolic link included, is already there. The file is not followed if it is a
   * link.
   */
  public static WritableByteChannel createAndOpen(Path file) throws IOException {
    Set<OpenOption> opts =
        Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
    if (supports(file, "posix")) {
      return Files.newByteChannel(
          file,
          opts,
          PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
    }
    WritableByteChannel channel = Files.newByteChannel(file, opts);
    try {
      restrict(file);
    } catch (IOException | RuntimeException e) {
      channel.close();
      throw e;
    }
    return channel;
  }

  /**
   * True if the folder is a real folder (not a link) that only its owner can use. With POSIX
   * permissions: no group or other access, and owned by the current user. Otherwise (Windows): no
   * ACL entry allows anyone but the owner, SYSTEM or Administrators, who can take ownership anyway.
   * A file system with neither view cannot be checked, so is not private.
   */
  public static boolean isPrivateDirectory(Path dir) throws IOException {
    if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
      return false;
    }
    UserPrincipal owner = Files.getOwner(dir, LinkOption.NOFOLLOW_LINKS);
    if (supports(dir, "posix")) {
      boolean shared =
          Files.getPosixFilePermissions(dir, LinkOption.NOFOLLOW_LINKS).stream()
              .anyMatch(p -> p.name().startsWith("GROUP_") || p.name().startsWith("OTHERS_"));
      UserPrincipal me =
          dir.getFileSystem()
              .getUserPrincipalLookupService()
              .lookupPrincipalByName(System.getProperty("user.name"));
      return !shared && owner.equals(me);
    }
    if (supports(dir, "acl")) {
      AclFileAttributeView view =
          Files.getFileAttributeView(dir, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
      Set<UserPrincipal> trusted = trustedWindowsPrincipals(dir);
      for (AclEntry entry : view.getAcl()) {
        if (entry.type() == AclEntryType.ALLOW
            && !entry.principal().equals(owner)
            && !trusted.contains(entry.principal())) {
          return false;
        }
      }
      return true;
    }
    return false;
  }

  /**
   * SYSTEM and Administrators can always take over a Windows file, so allowing them adds no
   * exposure. Windows resolves the English well-known names to the real accounts whatever the
   * display language, and principals are then compared by SID, not by the (localized) name an ACL
   * entry shows. The JDK cannot look an account up from a SID string.
   */
  public static final List<String> WINDOWS_TRUSTED_ACCOUNTS =
      List.of("NT AUTHORITY\\SYSTEM", "BUILTIN\\Administrators");

  private static Set<UserPrincipal> trustedWindowsPrincipals(Path p) throws IOException {
    Set<UserPrincipal> out = new HashSet<>();
    for (String name : WINDOWS_TRUSTED_ACCOUNTS) {
      try {
        out.add(p.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName(name));
      } catch (UserPrincipalNotFoundException absent) {
        // Not resolvable here: nothing extra is trusted, so the folder is refused (fails safe).
      }
    }
    return out;
  }

  private static boolean supports(Path p, String view) {
    return p.getFileSystem().supportedFileAttributeViews().contains(view);
  }

  /** Creates the folder if needed (and its parents), then restricts it. */
  public static Path directory(Path dir) throws IOException {
    Files.createDirectories(dir);
    restrict(dir);
    return dir;
  }
}
