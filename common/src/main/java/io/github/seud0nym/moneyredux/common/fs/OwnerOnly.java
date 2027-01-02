package io.github.seud0nym.moneyredux.common.fs;

import java.io.IOException;
import java.nio.channels.WritableByteChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.GroupPrincipal;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.nio.file.attribute.UserPrincipalNotFoundException;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Limits a file or folder to its owner: {@code rw-------} or {@code rwx------} where the file
 * system has POSIX permissions, else (Windows) an ACL with one entry for the owner. For files that
 * hold a secret (the lock file's token, a launch page's code, a browser profile's cookies), in case
 * the data folder is somewhere other users can read.
 */
public final class OwnerOnly {

  private OwnerOnly() {}

  /**
   * A file or folder just made could not be limited to its owner; it has been removed again. Apart
   * from other failures, so that a caller can say so.
   */
  public static final class NotRestrictedException extends IOException {
    private static final long serialVersionUID = 1L;

    private NotRestrictedException(Exception cause) {
      // No message: the cause's could hold a path.
      super(null, cause);
    }
  }

  public static void restrict(Path path) throws IOException {
    boolean dir = Files.isDirectory(path);
    Set<String> views = path.getFileSystem().supportedFileAttributeViews();
    if (views.contains("posix")) {
      Files.setPosixFilePermissions(
          path, PosixFilePermissions.fromString(dir ? "rwx------" : "rw-------"));
    } else if (views.contains("acl")) {
      AclFileAttributeView view = Files.getFileAttributeView(path, AclFileAttributeView.class);
      UserPrincipal owner = Files.getOwner(path);
      view.setAcl(List.of(ownerEntry(owner, dir)));
    } else {
      // Fail loudly rather than leave a secret readable by others.
      throw new IOException();
    }
  }

  /**
   * As {@link #restrict} for a file, but never through a link: for a name that someone else could
   * swap for a link, which would change the access to what it leads to. With ACLs only the link
   * itself is changed.
   */
  public static void restrictFileNoFollow(Path file) throws IOException {
    if (!supports(file, "posix")) {
      // The ACL view takes the option, unlike the plain POSIX one (see below).
      AclFileAttributeView view =
          Files.getFileAttributeView(file, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
      if (view == null) {
        throw new IOException();
      }
      view.setAcl(List.of(ownerEntry(Files.getOwner(file, LinkOption.NOFOLLOW_LINKS), false)));
      return;
    }
    // Files.getFileAttributeView(..., NOFOLLOW_LINKS) still changes a link's target on Linux; the
    // view of a directory stream does not.
    Path absolute = file.toAbsolutePath();
    try (DirectoryStream<Path> parent = Files.newDirectoryStream(absolute.getParent())) {
      if (parent instanceof SecureDirectoryStream<Path> secure) {
        secure
            .getFileAttributeView(
                absolute.getFileName(), PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS)
            .setPermissions(PosixFilePermissions.fromString("rw-------"));
        return;
      }
    }
    // A file system without one: refuse a link that is there now.
    if (Files.isSymbolicLink(file)) {
      throw new IOException();
    }
    restrict(file);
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
   * itself is restricted to its owner after it is made. Where there are no POSIX permissions, only
   * a folder this call makes is restricted, so one that appears first is never changed.
   *
   * @throws NotRestrictedException without POSIX permissions, if the folder could not be restricted
   * @throws java.nio.file.FileAlreadyExistsException without POSIX permissions, if the folder
   *     itself already exists
   */
  public static void createDirectories(Path dir) throws IOException {
    if (supports(dir, "posix")) {
      Files.createDirectories(
          dir, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    } else {
      // A trailing "." names its parent, which would then already exist.
      dir = dir.toAbsolutePath();
      while (dir.getFileName() != null && dir.getFileName().toString().equals(".")) {
        dir = dir.getParent();
      }
      Path parent = dir.getParent();
      if (parent != null) {
        Files.createDirectories(parent);
      }
      Files.createDirectory(dir);
      try {
        restrict(dir);
      } catch (IOException | RuntimeException e) {
        throw removed(dir, e);
      }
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
   *
   * @throws NotRestrictedException without POSIX permissions, if the file could not be restricted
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
      try {
        channel.close();
      } catch (IOException | RuntimeException suppressed) {
        e.addSuppressed(suppressed);
      }
      throw removed(file, e);
    }
    return channel;
  }

  /**
   * Removes what the caller has just made and could not restrict, so that a retry is not refused by
   * it. Something that was already there never gets here: making it failed first.
   */
  private static NotRestrictedException removed(Path made, Exception e) {
    try {
      Files.deleteIfExists(made);
    } catch (IOException | RuntimeException suppressed) {
      e.addSuppressed(suppressed);
    }
    return new NotRestrictedException(e);
  }

  /**
   * True if the folder is a real folder (not a link) that only its owner can use. With POSIX
   * permissions: no group or other access, and owned by the account this process runs as. Otherwise
   * (Windows): it is owned by that account (or a group, as for an elevated user) and no ACL entry
   * allows anyone but that owner. This is deliberately strict: SYSTEM and Administrators are not
   * exempted, because they can only be recognised by their localized names. A folder the importer
   * made, or {@link #restrict} was applied to, passes. A file system with neither view cannot be
   * checked, so is not private; nor is a folder with no ACL entries (see {@link #allowsOnly}), or
   * one owned by a user when the process's account cannot be found.
   */
  public static boolean isPrivateDirectory(Path dir) throws IOException {
    return isPrivateDirectory(dir, ProcessHandle.current().info().user());
  }

  static boolean isPrivateDirectory(Path dir, Optional<String> processUser) throws IOException {
    if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)
        || !(supports(dir, "posix") || supports(dir, "acl"))) {
      return false;
    }
    UserPrincipal owner = Files.getOwner(dir, LinkOption.NOFOLLOW_LINKS);
    if (supports(dir, "posix")) {
      boolean shared =
          Files.getPosixFilePermissions(dir, LinkOption.NOFOLLOW_LINKS).stream()
              .anyMatch(p -> p.name().startsWith("GROUP_") || p.name().startsWith("OTHERS_"));
      return !shared && isAccount(owner, processUser, dir);
    }
    // The owner is the current user, or a group (an elevated user's files are owned by the
    // Administrators group): whoever else could own it could not be made to share it by us, and
    // an owner can always rewrite the ACL.
    if (!(owner instanceof GroupPrincipal) && !isAccount(owner, processUser, dir)) {
      return false;
    }
    AclFileAttributeView view =
        Files.getFileAttributeView(dir, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
    return allowsOnly(view.getAcl(), owner);
  }

  /**
   * Whether the principal is the account the process runs as, by the name the runtime reports for
   * the process: on Windows that is qualified by its domain. {@code user.name} is not used: it has
   * no domain, so it may not resolve, or may find another account of the same name. False if the
   * account cannot be found.
   */
  private static boolean isAccount(UserPrincipal owner, Optional<String> processUser, Path dir)
      throws IOException {
    if (processUser.isEmpty()) {
      return false;
    }
    try {
      return owner.equals(
          dir.getFileSystem()
              .getUserPrincipalLookupService()
              .lookupPrincipalByName(processUser.get()));
    } catch (UserPrincipalNotFoundException unknown) {
      return false;
    }
  }

  /**
   * Whether an ACL allows its owner access and nobody else. One with no entries does not pass: a
   * file with no ACL at all, which everyone may use, also reads as an empty list (as on a Windows
   * drive whose file system keeps none, such as FAT).
   */
  private static boolean allowsOnly(List<AclEntry> acl, UserPrincipal owner) {
    List<AclEntry> allowed = acl.stream().filter(e -> e.type() == AclEntryType.ALLOW).toList();
    return !allowed.isEmpty() && allowed.stream().allMatch(e -> e.principal().equals(owner));
  }

  /**
   * True if only its owner has any access to the file (a link's target): no group or other access
   * with POSIX permissions, otherwise (Windows) no ACL entry that allows anyone but the owner. A
   * file made here, or {@link #restrict} was applied to, passes, unless its file system accepts
   * permissions and does not keep them. One with neither view does not. Also answers for a folder,
   * without asking who owns it ({@link #isPrivateDirectory} does).
   */
  public static boolean isPrivateFile(Path file) throws IOException {
    if (supports(file, "posix")) {
      return Files.getPosixFilePermissions(file).stream()
          .noneMatch(p -> p.name().startsWith("GROUP_") || p.name().startsWith("OTHERS_"));
    }
    if (supports(file, "acl")) {
      UserPrincipal owner = Files.getOwner(file);
      return allowsOnly(
          Files.getFileAttributeView(file, AclFileAttributeView.class).getAcl(), owner);
    }
    return false;
  }

  private static AclEntry ownerEntry(UserPrincipal owner, boolean dir) {
    return AclEntry.newBuilder()
        .setType(AclEntryType.ALLOW)
        .setPrincipal(owner)
        .setPermissions(EnumSet.allOf(AclEntryPermission.class))
        .setFlags(
            dir
                ? EnumSet.of(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT)
                : EnumSet.noneOf(AclEntryFlag.class))
        .build();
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
