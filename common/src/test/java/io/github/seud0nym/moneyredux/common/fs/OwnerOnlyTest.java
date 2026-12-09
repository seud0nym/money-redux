package io.github.seud0nym.moneyredux.common.fs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.channels.WritableByteChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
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
      AclFileAttributeView view = Files.getFileAttributeView(dir, AclFileAttributeView.class);
      AclEntry everyone =
          AclEntry.newBuilder()
              .setType(AclEntryType.ALLOW)
              .setPrincipal(
                  dir.getFileSystem()
                      .getUserPrincipalLookupService()
                      .lookupPrincipalByName("Everyone"))
              .setPermissions(EnumSet.of(AclEntryPermission.READ_DATA))
              .build();
      List<AclEntry> widened = new ArrayList<>(view.getAcl());
      widened.add(everyone);
      view.setAcl(widened);
      assertFalse(OwnerOnly.isPrivateDirectory(dir));
    }
  }

  @Test
  void systemAndAdministratorsDoNotMakeAWindowsDirectoryShared() throws Exception {
    Path dir = Files.createDirectories(tmp.resolve("canary-trusted"));
    assumeTrue(acl(dir), "needs ACLs without POSIX permissions");
    OwnerOnly.restrict(dir);
    AclFileAttributeView view = Files.getFileAttributeView(dir, AclFileAttributeView.class);
    List<AclEntry> widened = new ArrayList<>(view.getAcl());
    for (String sid : List.of("S-1-5-18", "S-1-5-32-544")) {
      widened.add(
          AclEntry.newBuilder()
              .setType(AclEntryType.ALLOW)
              .setPrincipal(
                  dir.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByName(sid))
              .setPermissions(EnumSet.allOf(AclEntryPermission.class))
              .build());
    }
    view.setAcl(widened);
    assertTrue(OwnerOnly.isPrivateDirectory(dir));
  }

  @Test
  void aFileIsNotAPrivateDirectory() throws Exception {
    Path file = Files.createFile(tmp.resolve("canary-file"));
    assertFalse(OwnerOnly.isPrivateDirectory(file));
  }

  private static void assertOnlyOwnerAllowed(Path p) throws Exception {
    List<AclEntry> acl = Files.getFileAttributeView(p, AclFileAttributeView.class).getAcl();
    assertEquals(1, acl.size());
    assertEquals(Files.getOwner(p), acl.get(0).principal());
    assertEquals(AclEntryType.ALLOW, acl.get(0).type());
  }
}
