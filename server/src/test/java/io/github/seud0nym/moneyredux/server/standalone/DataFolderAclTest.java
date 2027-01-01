package io.github.seud0nym.moneyredux.server.standalone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.seud0nym.moneyredux.common.fs.OwnerOnly;
import io.github.seud0nym.moneyredux.server.ConfigException;
import io.github.seud0nym.moneyredux.server.ConfigKey;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/** A configured data folder's ACL, with real Windows accounts. */
@EnabledOnOs(OS.WINDOWS)
class DataFolderAclTest {

  private static final String CANARY = "canary-data-folder";

  private static final String EVERYONE = "S-1-1-0";
  private static final String AUTHENTICATED_USERS = "S-1-5-11";
  private static final String USERS = "S-1-5-32-545";

  @TempDir Path tmp;

  private Path privateFolder() throws IOException {
    return OwnerOnly.directory(tmp.resolve(CANARY));
  }

  private static void allow(Path dir, String sid, AclEntryPermission permission)
      throws IOException {
    AclFileAttributeView view = Files.getFileAttributeView(dir, AclFileAttributeView.class);
    List<AclEntry> acl = new ArrayList<>(view.getAcl());
    acl.add(
        AclEntry.newBuilder()
            .setType(AclEntryType.ALLOW)
            .setPrincipal(
                WindowsAccounts.bySid(sid, dir.getFileSystem().getUserPrincipalLookupService())
                    .orElseThrow())
            .setPermissions(permission)
            .build());
    view.setAcl(acl);
  }

  private static void assertRefused(Path dir) {
    ConfigException e = assertThrows(ConfigException.class, () -> DataFolder.prepare(dir, true));
    assertEquals(ConfigException.Reason.DATA_DIR_NOT_PRIVATE, e.reason());
    assertEquals(ConfigKey.DATA_DIR, e.key());
    assertNull(e.getMessage());
    assertNull(e.getCause());
    assertFalse(e.toString().contains(CANARY));
  }

  @Test
  void anOwnerOnlyFolderIsAccepted() throws Exception {
    DataFolder.prepare(privateFolder(), true);
  }

  /**
   * What a folder in a user's profile has: the user, SYSTEM and Administrators. Set here, as the
   * test's temporary folder need not be in one.
   */
  @Test
  void aFolderWithWindowsUsualEntriesIsAccepted() throws Exception {
    Path dir = privateFolder();
    allow(dir, "S-1-5-18", AclEntryPermission.WRITE_DATA);
    allow(dir, "S-1-5-32-544", AclEntryPermission.WRITE_ACL);
    allow(dir, "S-1-3-0", AclEntryPermission.WRITE_OWNER);
    allow(dir, USERS, AclEntryPermission.READ_DATA);
    DataFolder.prepare(dir, true);
  }

  /** What a folder at the top of a drive lets Users do: add files and folders. */
  @ParameterizedTest
  @EnumSource(names = {"APPEND_DATA", "DELETE_CHILD", "WRITE_ACL", "WRITE_OWNER"})
  void anyWriteRightForUsersIsRefused(AclEntryPermission permission) throws Exception {
    Path dir = privateFolder();
    allow(dir, USERS, permission);
    assertRefused(dir);
  }

  @ParameterizedTest
  @ValueSource(strings = {"S-1-5-18", "S-1-5-32-544", "S-1-3-0"})
  void systemAdministratorsAndCreatorOwnerMayWrite(String sid) throws Exception {
    Path dir = privateFolder();
    allow(dir, sid, AclEntryPermission.WRITE_DATA);
    DataFolder.prepare(dir, true);
  }

  @ParameterizedTest
  @ValueSource(strings = {EVERYONE, AUTHENTICATED_USERS, USERS})
  void aFolderOrdinaryUsersCanWriteToIsRefusedAndLeftAlone(String sid) throws Exception {
    Path dir = privateFolder();
    allow(dir, sid, AclEntryPermission.WRITE_DATA);
    AclFileAttributeView view = Files.getFileAttributeView(dir, AclFileAttributeView.class);
    List<AclEntry> before = view.getAcl();
    assertRefused(dir);
    // Not assertEquals: a failure would print account names.
    assertTrue(before.equals(view.getAcl()));
  }

  @Test
  void aFolderOrdinaryUsersCanOnlyReadIsAccepted() throws Exception {
    Path dir = privateFolder();
    allow(dir, USERS, AclEntryPermission.READ_DATA);
    DataFolder.prepare(dir, true);
  }

  @Test
  void serverModeCanAllowASharedFolder() throws Exception {
    Path dir = privateFolder();
    allow(dir, USERS, AclEntryPermission.WRITE_DATA);
    DataFolder.prepare(dir, true, true);
  }

  /** A junction needs no privilege to make, unlike a symbolic link. */
  @Test
  void aJunctionToASharedFolderIsRefused() throws Exception {
    Path target = privateFolder();
    allow(target, USERS, AclEntryPermission.WRITE_DATA);
    Path junction = tmp.resolve(CANARY + "-junction");
    Process mklink =
        new ProcessBuilder("cmd", "/c", "mklink", "/J", junction.toString(), target.toString())
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .start();
    assertTrue(mklink.waitFor(30, TimeUnit.SECONDS));
    assertEquals(0, mklink.exitValue());
    assertRefused(junction);
  }
}
