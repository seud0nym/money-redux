package io.github.seud0nym.moneyredux.common.fs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.google.common.jimfs.Configuration;
import com.google.common.jimfs.Jimfs;
import java.io.IOException;
import java.nio.channels.WritableByteChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.GroupPrincipal;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OwnerOnlyTest {

  @TempDir Path tmp;

  private static boolean posix(Path p) {
    return p.getFileSystem().supportedFileAttributeViews().contains("posix");
  }

  private static boolean acl(Path p) {
    return !posix(p) && p.getFileSystem().supportedFileAttributeViews().contains("acl");
  }

  @Test
  void restrictFileNoFollowNeverChangesWhatALinkLeadsTo() throws Exception {
    assumeTrue(posix(tmp));
    Path target = Files.createFile(tmp.resolve("canary-target"));
    Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rw-r--r--"));
    Path link = Files.createSymbolicLink(tmp.resolve("canary-link"), target);
    assertThrows(IOException.class, () -> OwnerOnly.restrictFileNoFollow(link));
    assertEquals("rw-r--r--", PosixFilePermissions.toString(Files.getPosixFilePermissions(target)));
    OwnerOnly.restrictFileNoFollow(target);
    assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(target)));
  }

  @Test
  void createdDirectoriesArePrivate() throws Exception {
    Path dir = tmp.resolve("canary-a").resolve("canary-b");
    OwnerOnly.createDirectories(dir);
    assertTrue(OwnerOnly.isPrivateDirectory(dir));
    if (posix(dir)) {
      assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dir)));
    }
  }

  @Test
  void createdFilesAreOwnerOnlyAndNeverReplaced() throws Exception {
    Path dir = tmp.resolve("canary-dir");
    OwnerOnly.createDirectories(dir);
    Path file = dir.resolve("canary.txt");
    OwnerOnly.createFile(file);
    if (posix(file)) {
      assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
    } else if (acl(file)) {
      assertOnlyOwnerAllowed(file);
    }
    assertThrows(FileAlreadyExistsException.class, () -> OwnerOnly.createFile(file));
    assertThrows(FileAlreadyExistsException.class, () -> OwnerOnly.createAndOpen(file));
  }

  @Test
  void createAndOpenGivesAWritableOwnerOnlyFile() throws Exception {
    Path file = tmp.resolve("canary-open.txt");
    try (WritableByteChannel ch = OwnerOnly.createAndOpen(file)) {
      ch.write(java.nio.ByteBuffer.wrap(new byte[] {1}));
    }
    assertEquals(1, Files.size(file));
    if (posix(file)) {
      assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
    } else if (acl(file)) {
      assertOnlyOwnerAllowed(file);
    }
  }

  @Test
  void aSharedDirectoryIsNotPrivate() throws Exception {
    Path dir = Files.createDirectories(tmp.resolve("canary-shared"));
    if (posix(dir)) {
      Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwxr-x---"));
      assertFalse(OwnerOnly.isPrivateDirectory(dir));
      Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
      assertTrue(OwnerOnly.isPrivateDirectory(dir));
    } else {
      assumeTrue(acl(dir), "needs POSIX permissions or ACLs");
      OwnerOnly.restrict(dir);
      assertTrue(OwnerOnly.isPrivateDirectory(dir));
      letEveryoneRead(dir);
      assertFalse(OwnerOnly.isPrivateDirectory(dir));
    }
  }

  @Test
  void aFileOthersCanReadIsNotPrivateUntilRestricted() throws Exception {
    Path file = tmp.resolve("canary-file.txt");
    OwnerOnly.createFile(file);
    assertTrue(OwnerOnly.isPrivateFile(file));
    if (posix(file)) {
      Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw----r--"));
    } else {
      assumeTrue(acl(file), "needs POSIX permissions or ACLs");
      letEveryoneRead(file);
    }
    assertFalse(OwnerOnly.isPrivateFile(file));
    OwnerOnly.restrict(file);
    assertTrue(OwnerOnly.isPrivateFile(file));
  }

  private static void letEveryoneRead(Path p) throws Exception {
    AclFileAttributeView view = Files.getFileAttributeView(p, AclFileAttributeView.class);
    AclEntry everyone =
        AclEntry.newBuilder()
            .setType(AclEntryType.ALLOW)
            .setPrincipal(
                p.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName("Everyone"))
            .setPermissions(EnumSet.of(AclEntryPermission.READ_DATA))
            .build();
    List<AclEntry> widened = new ArrayList<>(view.getAcl());
    widened.add(everyone);
    view.setAcl(widened);
  }

  @Test
  void anExistingFolderIsNeverRestrictedByCreateDirectories() throws Exception {
    Path dir = Files.createDirectories(tmp.resolve("canary-existing"));
    assumeTrue(!posix(dir), "POSIX permissions make createDirectories idempotent");
    assertThrows(FileAlreadyExistsException.class, () -> OwnerOnly.createDirectories(dir));
  }

  @Test
  void aTrailingDotNamesTheFolderItselfNotItsParent() throws Exception {
    Path made = tmp.resolve("canary-dot");
    OwnerOnly.createDirectories(made.resolve("."));
    assertTrue(OwnerOnly.isPrivateDirectory(made));
  }

  @Test
  void aFileIsNotAPrivateDirectory() throws Exception {
    Path file = Files.createFile(tmp.resolve("canary-file"));
    assertFalse(OwnerOnly.isPrivateDirectory(file));
  }

  private static String processUser() {
    return ProcessHandle.current().info().user().orElseThrow();
  }

  /** On the real file system, so on Windows it goes through the real account lookup. */
  @Test
  void theProcessAccountIsFoundWhateverUserNameSays() throws Exception {
    Path dir = ownedByProcessAccount(tmp.resolve("canary-mine"));
    String userName = System.getProperty("user.name");
    System.setProperty("user.name", "canary-no-such-account");
    try {
      assertTrue(OwnerOnly.isPrivateDirectory(dir));
    } finally {
      System.setProperty("user.name", userName);
    }
  }

  @Test
  void aFolderOfAnotherUserIsNotPrivate() throws Exception {
    Path dir = ownedByProcessAccount(tmp.resolve("canary-theirs"));
    // The process runs as someone else than the folder's owner: an account that exists.
    String other = posix(dir) ? "nobody" : "Guest";
    assumeTrue(!other.equals(processUser()));
    // Looked up here first: a name that does not resolve would be refused for that alone.
    assertNotEquals(
        Files.getOwner(dir),
        dir.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName(other));
    assertFalse(OwnerOnly.isPrivateDirectory(dir, Optional.of(other)));
  }

  @Test
  void aProcessAccountThatCannotBeFoundOwnsNothing() throws Exception {
    Path dir = ownedByProcessAccount(tmp.resolve("canary-unknown"));
    assertFalse(OwnerOnly.isPrivateDirectory(dir, Optional.empty()));
    assertFalse(OwnerOnly.isPrivateDirectory(dir, Optional.of("canary-no-such-account")));
  }

  /**
   * An owner-only folder owned by the account itself. An elevated process on Windows (as on the CI
   * runner) makes folders owned by Administrators, which would not reach the account check.
   */
  private static Path ownedByProcessAccount(Path dir) throws Exception {
    OwnerOnly.createDirectories(dir);
    if (acl(dir)) {
      Files.setOwner(
          dir,
          dir.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName(processUser()));
      OwnerOnly.restrict(dir);
      assertFalse(Files.getOwner(dir) instanceof GroupPrincipal);
    }
    return dir;
  }

  @Test
  void aDomainAccountIsFoundByItsQualifiedName() throws Exception {
    String account = "CANARY\\canary-account";
    try (FileSystem fs =
        Jimfs.newFileSystem(
            Configuration.windows().toBuilder()
                .setAttributeViews("basic", "owner", "acl")
                .setDefaultAttributeValue("owner:owner", account)
                .build())) {
      Path dir = fs.getPath("C:\\canary");
      OwnerOnly.createDirectories(dir);
      assertTrue(OwnerOnly.isPrivateDirectory(dir, Optional.of(account)));
      assertFalse(OwnerOnly.isPrivateDirectory(dir, Optional.of("canary-account")));
    }
  }

  /** As on Windows: ACLs and no POSIX permissions. Files there belong to the current user. */
  private static FileSystem aclOnly() {
    return Jimfs.newFileSystem(
        Configuration.windows().toBuilder()
            .setAttributeViews("basic", "owner", "acl")
            .setDefaultAttributeValue("owner:owner", processUser())
            .build());
  }

  @Test
  void withOnlyAclsWhatIsMadeAllowsItsOwnerAlone() throws Exception {
    try (FileSystem fs = aclOnly()) {
      Path dir = fs.getPath("C:\\canary");
      OwnerOnly.createDirectories(dir);
      assertOnlyOwnerAllowed(dir);
      assertTrue(OwnerOnly.isPrivateDirectory(dir));
      Path file = dir.resolve("canary.txt");
      OwnerOnly.createAndOpen(file).close();
      assertOnlyOwnerAllowed(file);
      assertTrue(OwnerOnly.isPrivateFile(file));
      letEveryoneRead(dir);
      assertFalse(OwnerOnly.isPrivateDirectory(dir));
      letEveryoneRead(file);
      assertFalse(OwnerOnly.isPrivateFile(file));
    }
  }

  /** What a Windows drive that keeps no ACLs answers, where everyone has access. */
  @Test
  void anAclWithNoEntriesIsNotPrivate() throws Exception {
    try (FileSystem fs = aclOnly()) {
      Path dir = Files.createDirectory(fs.getPath("C:\\canary"));
      assertFalse(OwnerOnly.isPrivateDirectory(dir));
      Path file = Files.createFile(dir.resolve("canary.txt"));
      assertFalse(OwnerOnly.isPrivateFile(file));
    }
  }

  @Test
  void whatCannotBeRestrictedIsRefusedAndRemoved() throws Exception {
    try (FileSystem fs =
        Jimfs.newFileSystem(
            Configuration.windows().toBuilder().setAttributeViews("basic").build())) {
      Path dir = fs.getPath("C:\\canary");
      assertThrows(OwnerOnly.NotRestrictedException.class, () -> OwnerOnly.createDirectories(dir));
      assertFalse(Files.exists(dir));
      Files.createDirectory(dir);
      assertFalse(OwnerOnly.isPrivateDirectory(dir));
      Path file = dir.resolve("canary.txt");
      assertThrows(OwnerOnly.NotRestrictedException.class, () -> OwnerOnly.createAndOpen(file));
      assertFalse(Files.exists(file));
    }
  }

  private static void assertOnlyOwnerAllowed(Path p) throws Exception {
    List<AclEntry> acl = Files.getFileAttributeView(p, AclFileAttributeView.class).getAcl();
    assertEquals(1, acl.size());
    assertEquals(Files.getOwner(p), acl.get(0).principal());
    assertEquals(AclEntryType.ALLOW, acl.get(0).type());
  }
}
