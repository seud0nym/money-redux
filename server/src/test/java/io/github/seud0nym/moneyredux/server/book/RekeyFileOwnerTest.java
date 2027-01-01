package io.github.seud0nym.moneyredux.server.book;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.GroupPrincipal;
import java.nio.file.attribute.UserPrincipal;
import java.nio.file.attribute.UserPrincipalLookupService;
import java.nio.file.attribute.UserPrincipalNotFoundException;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RekeyFileOwnerTest {

  @TempDir Path tmp;

  private static final UserPrincipal ACCOUNT = () -> "canary-account";

  private static final GroupPrincipal GROUP = () -> "canary-group";

  /** Knows only the qualified name of {@link #ACCOUNT}. */
  private static final UserPrincipalLookupService ACCOUNTS =
      new UserPrincipalLookupService() {
        @Override
        public UserPrincipal lookupPrincipalByName(String name) throws IOException {
          if (name.equals("CANARY\\canary-account")) {
            return ACCOUNT;
          }
          throw new UserPrincipalNotFoundException(name);
        }

        @Override
        public GroupPrincipal lookupPrincipalByGroupName(String group) throws IOException {
          throw new UserPrincipalNotFoundException(group);
        }
      };

  @Test
  void aUserWhoOwnsTheNewFileIsTheAccountWithoutAnyLookup() throws Exception {
    UserPrincipal owner = () -> "canary-owner";
    assertSame(owner, Book.processAccount(owner, Optional.empty(), ACCOUNTS));
  }

  @Test
  void aGroupOwnerGivesTheProcessesOwnAccountNotTheGroup() throws Exception {
    assertSame(
        ACCOUNT, Book.processAccount(GROUP, Optional.of("CANARY\\canary-account"), ACCOUNTS));
  }

  @Test
  void aGroupOwnerWithNoKnownAccountIsRefused() {
    assertThrows(IOException.class, () -> Book.processAccount(GROUP, Optional.empty(), ACCOUNTS));
    assertThrows(
        IOException.class,
        () -> Book.processAccount(GROUP, Optional.of("CANARY\\canary-other"), ACCOUNTS));
  }

  /**
   * On the Windows CI job, which runs elevated, so the new file's owner starts as Administrators.
   */
  @Test
  void onWindowsTheCopyAllowsOnlyTheProcessesAccountWhateverUserNameSays() throws Exception {
    var fs = tmp.getFileSystem();
    assumeTrue(
        !fs.supportedFileAttributeViews().contains("posix")
            && fs.supportedFileAttributeViews().contains("acl"),
        "Windows ACLs");
    // No failure here may print the account's name: it can be a developer's own.
    UserPrincipal account = null;
    try {
      account =
          fs.getUserPrincipalLookupService()
              .lookupPrincipalByName(ProcessHandle.current().info().user().orElseThrow());
    } catch (IOException _) {
      fail("account lookup failed");
    }
    Path copy = tmp.resolve("canary.rekey");
    String userName = System.getProperty("user.name");
    System.setProperty("user.name", "canary-no-such-account");
    try {
      Book.createRekeyFile(copy);
    } finally {
      System.setProperty("user.name", userName);
    }

    AclFileAttributeView view = Files.getFileAttributeView(copy, AclFileAttributeView.class);
    assertFalse(account instanceof GroupPrincipal);
    assertTrue(account.equals(view.getOwner()), "the owner is the process's account");
    List<AclEntry> acl = view.getAcl();
    assertEquals(1, acl.size());
    assertTrue(account.equals(acl.get(0).principal()), "the entry is for the process's account");
    assertEquals(AclEntryType.ALLOW, acl.get(0).type());
    assertEquals(EnumSet.allOf(AclEntryPermission.class), acl.get(0).permissions());
    assertEquals(0, Files.size(copy));
  }
}
