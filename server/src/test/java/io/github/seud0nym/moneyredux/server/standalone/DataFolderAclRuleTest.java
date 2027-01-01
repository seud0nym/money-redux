package io.github.seud0nym.moneyredux.server.standalone;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.UserPrincipal;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Which ACL entries make a data folder shared. Runs everywhere; no file system is involved. */
class DataFolderAclRuleTest {

  private static final UserPrincipal OWNER = () -> "canary-owner";
  private static final UserPrincipal OTHER = () -> "canary-other";

  private static AclEntry entry(
      AclEntryType type, UserPrincipal who, AclEntryPermission permission) {
    return AclEntry.newBuilder().setType(type).setPrincipal(who).setPermissions(permission).build();
  }

  @ParameterizedTest
  @EnumSource(names = {"WRITE_DATA", "APPEND_DATA", "DELETE_CHILD", "WRITE_ACL", "WRITE_OWNER"})
  void aWriteRightForAnotherIsShared(AclEntryPermission permission) {
    assertTrue(
        DataFolder.grantsWriteBeyond(
            List.of(entry(AclEntryType.ALLOW, OTHER, permission)), Set.of(OWNER)));
    assertFalse(
        DataFolder.grantsWriteBeyond(
            List.of(entry(AclEntryType.ALLOW, OWNER, permission)), Set.of(OWNER)));
    assertFalse(
        DataFolder.grantsWriteBeyond(
            List.of(entry(AclEntryType.DENY, OTHER, permission)), Set.of(OWNER)));
  }

  @Test
  void anotherWhoCanOnlyReadIsNotShared() {
    List<AclEntry> acl =
        List.of(
            entry(AclEntryType.ALLOW, OTHER, AclEntryPermission.READ_DATA),
            entry(AclEntryType.ALLOW, OTHER, AclEntryPermission.EXECUTE),
            entry(AclEntryType.ALLOW, OTHER, AclEntryPermission.READ_ACL));
    assertFalse(DataFolder.grantsWriteBeyond(acl, Set.of(OWNER)));
  }
}
