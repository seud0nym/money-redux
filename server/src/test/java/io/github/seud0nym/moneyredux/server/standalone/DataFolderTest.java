package io.github.seud0nym.moneyredux.server.standalone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.seud0nym.moneyredux.server.ConfigException;
import io.github.seud0nym.moneyredux.server.ConfigKey;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DataFolderTest {

  private static final String CANARY = "canary-data-folder";

  @TempDir Path tmp;

  @BeforeEach
  void posixOnly() throws Exception {
    assumeTrue(Files.getFileStore(tmp).supportsFileAttributeView("posix"));
  }

  private Path folder(String perms) throws Exception {
    Path dir = Files.createDirectory(tmp.resolve(CANARY));
    Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString(perms));
    return dir;
  }

  private static String perms(Path dir) throws Exception {
    return PosixFilePermissions.toString(Files.getPosixFilePermissions(dir));
  }

  private static void assertRefused(ConfigException e, ConfigException.Reason reason) {
    assertEquals(reason, e.reason());
    assertEquals(ConfigKey.DATA_DIR, e.key());
    // Never the path: no message, no cause, nothing in toString.
    assertNull(e.getMessage());
    assertNull(e.getCause());
    assertFalse(e.toString().contains(CANARY));
  }

  // ---- the default folder ----

  @Test
  void theDefaultFolderIsCreatedOwnerOnly() throws Exception {
    Path dir = tmp.resolve("home").resolve(".local").resolve("share").resolve(CANARY);
    DataFolder.prepare(dir, false);
    assertTrue(Files.isDirectory(dir));
    assertEquals("rwx------", perms(dir));
  }

  @Test
  void anExistingDefaultFolderIsMadeOwnerOnly() throws Exception {
    Path dir = folder("rwxrwxr-x");
    DataFolder.prepare(dir, false);
    assertEquals("rwx------", perms(dir));
  }

  // ---- a configured folder ----

  @Test
  void aPrivateConfiguredFolderIsAcceptedAndLeftAlone() throws Exception {
    Path dir = folder("rwx------");
    DataFolder.prepare(dir, true);
    assertEquals("rwx------", perms(dir));
  }

  @Test
  void aConfiguredFolderOthersCanOnlyReadIsAccepted() throws Exception {
    Path dir = folder("rwxr-xr-x");
    DataFolder.prepare(dir, true);
    assertEquals("rwxr-xr-x", perms(dir));
  }

  @Test
  void aMissingConfiguredFolderIsCreatedOwnerOnly() throws Exception {
    Path dir = tmp.resolve("new").resolve(CANARY);
    DataFolder.prepare(dir, true);
    assertEquals("rwx------", perms(dir));
  }

  @Test
  void aGroupWritableConfiguredFolderIsRefusedAndLeftAlone() throws Exception {
    Path dir = folder("rwxrwx---");
    ConfigException e = assertThrows(ConfigException.class, () -> DataFolder.prepare(dir, true));
    assertRefused(e, ConfigException.Reason.DATA_DIR_NOT_PRIVATE);
    assertEquals("rwxrwx---", perms(dir));
  }

  @Test
  void anOthersWritableConfiguredFolderIsRefused() throws Exception {
    Path dir = folder("rwx---rwx");
    ConfigException e = assertThrows(ConfigException.class, () -> DataFolder.prepare(dir, true));
    assertRefused(e, ConfigException.Reason.DATA_DIR_NOT_PRIVATE);
  }

  @Test
  void aConfiguredFileIsNotAFolder() throws Exception {
    Path file = Files.writeString(tmp.resolve(CANARY), "");
    ConfigException e = assertThrows(ConfigException.class, () -> DataFolder.prepare(file, true));
    assertRefused(e, ConfigException.Reason.INVALID_VALUE);
  }

  @Test
  void aFolderThatCannotBeCreatedIsUnusable() throws Exception {
    Path file = Files.writeString(tmp.resolve("blocker"), "");
    ConfigException e =
        assertThrows(ConfigException.class, () -> DataFolder.prepare(file.resolve(CANARY), false));
    assertRefused(e, ConfigException.Reason.DATA_DIR_UNUSABLE);
  }

  @Test
  void aMissingConfiguredFolderEndingInDotIsCreatedOwnerOnly() throws Exception {
    Path dir = tmp.resolve("new").resolve(CANARY);
    DataFolder.prepare(dir.resolve(".").resolve("."), true);
    assertEquals("rwx------", perms(dir));
  }

  @Test
  void aMissingFolderNamedThroughDotDotIsRefusedAndNothingIsCreated() throws Exception {
    Path dir = tmp.resolve("new").resolve(CANARY).resolve("..");
    ConfigException e = assertThrows(ConfigException.class, () -> DataFolder.prepare(dir, true));
    assertRefused(e, ConfigException.Reason.INVALID_VALUE);
    assertFalse(Files.exists(tmp.resolve("new")));
  }

  @Test
  void anExistingFolderNamedThroughDotDotIsChecked() throws Exception {
    Path dir = folder("rwx------");
    Files.createDirectory(dir.resolve("inner"));
    DataFolder.prepare(dir.resolve("inner").resolve(".."), true);
    assertEquals("rwx------", perms(dir));
  }

  @Test
  void aDefaultPathLinkedToASharedFolderIsCheckedNotChanged() throws Exception {
    Path shared = folder("rwxrwxr-x");
    Path link = Files.createSymbolicLink(tmp.resolve("link"), shared);
    ConfigException e = assertThrows(ConfigException.class, () -> DataFolder.prepare(link, false));
    assertRefused(e, ConfigException.Reason.DATA_DIR_NOT_PRIVATE);
    assertEquals("rwxrwxr-x", perms(shared));
  }

  @Test
  void aDefaultPathLinkedToAPrivateFolderIsAcceptedAndLeftAlone() throws Exception {
    Path target = folder("rwxr-xr-x");
    Path link = Files.createSymbolicLink(tmp.resolve("link"), target);
    DataFolder.prepare(link, false);
    assertEquals("rwxr-xr-x", perms(target));
  }

  @Test
  void aDefaultFileIsNotAFolder() throws Exception {
    Path file = Files.writeString(tmp.resolve(CANARY), "");
    ConfigException e = assertThrows(ConfigException.class, () -> DataFolder.prepare(file, false));
    assertRefused(e, ConfigException.Reason.INVALID_VALUE);
  }

  @Test
  void aFolderThatCannotBeCheckedIsUnusableNotInvalid() throws Exception {
    Path locked = folder("---------");
    try {
      // Root can search any folder, so the check cannot fail for it.
      assumeFalse(Files.isExecutable(locked));
      ConfigException e =
          assertThrows(
              ConfigException.class, () -> DataFolder.prepare(locked.resolve("inner"), true));
      assertRefused(e, ConfigException.Reason.DATA_DIR_UNUSABLE);
    } finally {
      Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("rwx------"));
    }
  }

  // ---- the crash folder ----

  @Test
  void theCrashFolderIsCreatedOwnerOnlyAndRestrictedAgain() throws Exception {
    Path dir = folder("rwx------");
    DataFolder.prepareCrashFolder(dir);
    assertEquals("rwx------", perms(dir.resolve("crash")));

    Files.setPosixFilePermissions(
        dir.resolve("crash"), PosixFilePermissions.fromString("rwxrwxr-x"));
    DataFolder.prepareCrashFolder(dir);
    assertEquals("rwx------", perms(dir.resolve("crash")));
  }

  @Test
  void aCrashLinkIsReportedAndItsTargetLeftAlone() throws Exception {
    Path dir = folder("rwx------");
    Path target = Files.createDirectory(tmp.resolve("elsewhere"));
    Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rwxr-xr-x"));
    Files.createSymbolicLink(dir.resolve("crash"), target);

    assertThrows(IOException.class, () -> DataFolder.prepareCrashFolder(dir));
    assertEquals("rwxr-xr-x", perms(target));
  }
}
