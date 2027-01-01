package io.github.seud0nym.moneyredux.server.standalone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/** The lock is held for its side effect, so the try-with-resources variables are never read. */
class InstanceLockTest {

  @TempDir Path dir;

  private Path lockFile() {
    return dir.resolve(InstanceLock.FILE_NAME);
  }

  private static boolean absentOrEmpty(Path file) throws Exception {
    return !Files.exists(file) || Files.size(file) == 0;
  }

  @Test
  void fileNameIsMoneyReduxLock() {
    assertEquals("money-redux.lock", InstanceLock.FILE_NAME);
  }

  @Test
  void tryAcquireOnAnEmptyFolderSucceedsAndCreatesTheLockFile() throws Exception {
    try (InstanceLock _ = InstanceLock.tryAcquire(dir).orElseThrow()) {
      assertTrue(Files.isRegularFile(lockFile()));
    }
  }

  @Test
  void tryAcquireCreatesAMissingDataFolder() throws Exception {
    Path nested = dir.resolve("CANARY_LOCK_a1").resolve("book");
    try (InstanceLock _ = InstanceLock.tryAcquire(nested).orElseThrow()) {
      assertTrue(Files.isRegularFile(nested.resolve(InstanceLock.FILE_NAME)));
    }
  }

  @Test
  @EnabledOnOs({OS.LINUX, OS.MAC})
  void aLinkInPlaceOfTheLockFileIsRefusedAndWhatItLeadsToIsKept() throws Exception {
    Path other = Files.writeString(dir.resolve("other"), "CANARY_LOCK_LINKED");
    Files.createSymbolicLink(lockFile(), other);
    assertThrows(IOException.class, () -> InstanceLock.tryAcquire(dir));
    assertEquals("CANARY_LOCK_LINKED", Files.readString(other));
  }

  /** As if a pipe took the file's place after it was checked. */
  @Test
  @EnabledOnOs({OS.LINUX, OS.MAC})
  @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  void openingAPipeDoesNotWaitForAReader() throws Exception {
    assertEquals(0, new ProcessBuilder("mkfifo", lockFile().toString()).start().waitFor());
    InstanceLock.openWithoutWaiting(lockFile()).close();
  }

  @Test
  void aSecondTryAcquireOnTheSameFolderWhileHeldReturnsEmpty() throws Exception {
    try (InstanceLock _ = InstanceLock.tryAcquire(dir).orElseThrow()) {
      assertEquals(Optional.empty(), InstanceLock.tryAcquire(dir));
    }
  }

  @Test
  void publishedDetailsAreReadBack() throws Exception {
    try (InstanceLock lock = InstanceLock.tryAcquire(dir).orElseThrow()) {
      lock.publish(new InstanceLock.Instance(45678, 4242L, "CANARY_TOKEN_0001"));
      assertEquals(
          Optional.of(new InstanceLock.Instance(45678, 4242L, "CANARY_TOKEN_0001")),
          InstanceLock.read(dir));
    }
  }

  @Test
  void afterCloseTheFileIsAbsentOrEmptyNothingIsReadableAndTheLockCanBeTakenAgain()
      throws Exception {
    InstanceLock lock = InstanceLock.tryAcquire(dir).orElseThrow();
    lock.publish(new InstanceLock.Instance(45678, 4242L, "CANARY_TOKEN_0002"));
    lock.close();
    assertTrue(absentOrEmpty(lockFile()));
    assertEquals(Optional.empty(), InstanceLock.read(dir));
    try (InstanceLock _ = InstanceLock.tryAcquire(dir).orElseThrow()) {
      assertTrue(Files.exists(lockFile()));
    }
  }

  @Test
  void aStaleLockFileWithNoLockHeldIsTakenOver() throws Exception {
    Files.writeString(lockFile(), "port=45678\npid=999999\ntoken=CANARY_STALE_0003\n");
    try (InstanceLock lock = InstanceLock.tryAcquire(dir).orElseThrow()) {
      lock.publish(new InstanceLock.Instance(11111, 1L, "CANARY_TOKEN_0004"));
      assertEquals(11111, InstanceLock.read(dir).orElseThrow().port());
    }
  }

  @Test
  void readOfAMissingFileIsEmpty() {
    assertEquals(Optional.empty(), InstanceLock.read(dir));
  }

  @Test
  void readOfAGarbageFileIsEmpty() throws Exception {
    Files.writeString(lockFile(), "CANARY_GARBAGE \u0000 not a lock file {{{");
    assertEquals(Optional.empty(), InstanceLock.read(dir));
  }

  @Test
  void readOfAnEmptyFileIsEmpty() throws Exception {
    Files.createFile(lockFile());
    assertEquals(Optional.empty(), InstanceLock.read(dir));
  }

  @Test
  void theLockFileIsOwnerOnlyOnPosix() throws Exception {
    assumeTrue(Files.getFileStore(dir).supportsFileAttributeView("posix"));
    try (InstanceLock lock = InstanceLock.tryAcquire(dir).orElseThrow()) {
      assertEquals(
          PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(lockFile()));
      lock.publish(new InstanceLock.Instance(45678, 4242L, "CANARY_TOKEN_0005"));
      assertEquals(
          PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(lockFile()));
      assertFalse(Files.size(lockFile()) == 0);
    }
  }

  @Test
  @EnabledOnOs(OS.WINDOWS)
  void theLockFileHasASingleOwnerAclEntryOnWindows() throws Exception {
    try (InstanceLock lock = InstanceLock.tryAcquire(dir).orElseThrow()) {
      lock.publish(new InstanceLock.Instance(45678, 4242L, "CANARY_TOKEN_0006"));
      List<AclEntry> acl =
          Files.getFileAttributeView(lockFile(), AclFileAttributeView.class).getAcl();
      assertEquals(1, acl.size());
      assertTrue(
          Files.getOwner(lockFile()).equals(acl.get(0).principal()), "ACL entry is not the owner");
      assertEquals(AclEntryType.ALLOW, acl.get(0).type());
    }
  }
}
