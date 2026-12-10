package io.github.seud0nym.moneyredux.server.standalone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.seud0nym.moneyredux.common.fs.OwnerOnly;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/** The owner-only launch page that keeps the launch code off the browser's command line. */
class LaunchPageTest {

  private static final String URL = "http://127.0.0.1:45678/launch?code=CANARY_CODE_0042";

  @TempDir Path temp;

  private static boolean posix(Path p) {
    return p.getFileSystem().supportedFileAttributeViews().contains("posix");
  }

  @Test
  void launchPageRedirectsToTheUrlAndSitsInTheFolder() throws Exception {
    Path page = AppWindow.writeLaunchPage(temp, URL);
    assertEquals(temp, page.getParent());
    assertTrue(page.getFileName().toString().startsWith(AppWindow.LAUNCH_PAGE_PREFIX));
    assertTrue(page.getFileName().toString().endsWith(AppWindow.LAUNCH_PAGE_SUFFIX));
    String html = Files.readString(page, StandardCharsets.UTF_8);
    assertTrue(html.contains("http-equiv=\"refresh\""));
    assertTrue(html.contains("0;url=" + URL + "\""));
    assertTrue(html.contains("no-referrer"));
    assertTrue(page.toUri().toString().startsWith("file:"));
    assertFalse(page.toUri().toString().contains("CANARY_CODE_0042"));
  }

  @Test
  void launchPageEscapesMarkup() throws Exception {
    Path page = AppWindow.writeLaunchPage(temp, "http://127.0.0.1:1/launch?code=a\"><b&c");
    String html = Files.readString(page, StandardCharsets.UTF_8);
    assertTrue(html.contains("code=a&quot;&gt;&lt;b&amp;c"));
    assertFalse(html.contains("a\"><b"));
  }

  @Test
  void launchPageIsOwnerOnlyOnPosix() throws Exception {
    assumeTrue(posix(temp));
    Path page = AppWindow.writeLaunchPage(temp, URL);
    assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(page)));
  }

  @Test
  void profilesFolderIsCreatedOwnerOnlyOnPosix() throws Exception {
    assumeTrue(posix(temp));
    Path dir = OwnerOnly.directory(temp.resolve("canary-browser"));
    assertTrue(Files.isDirectory(dir));
    assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dir)));
  }

  @Test
  @EnabledOnOs(OS.WINDOWS)
  void launchPageHasASingleOwnerAclEntryOnWindows() throws Exception {
    Path page = AppWindow.writeLaunchPage(temp, URL);
    List<AclEntry> acl = Files.getFileAttributeView(page, AclFileAttributeView.class).getAcl();
    assertEquals(1, acl.size());
    assertTrue(Files.getOwner(page).equals(acl.get(0).principal()), "ACL entry is not the owner");
    assertEquals(AclEntryType.ALLOW, acl.get(0).type());
  }

  @Test
  @EnabledOnOs(OS.WINDOWS)
  void theBrowserFolderHasASingleOwnerAclEntryOnWindows() throws Exception {
    Path folder = OwnerOnly.directory(temp.resolve("browser"));
    List<AclEntry> acl = Files.getFileAttributeView(folder, AclFileAttributeView.class).getAcl();
    assertEquals(1, acl.size());
    assertTrue(Files.getOwner(folder).equals(acl.get(0).principal()), "ACL entry is not the owner");
    assertEquals(AclEntryType.ALLOW, acl.get(0).type());
  }

  @Test
  void oldLaunchPagesAreRemovedAndFreshOnesKept() throws Exception {
    Path old = AppWindow.writeLaunchPage(temp, URL);
    Files.setLastModifiedTime(
        old, FileTime.from(Instant.now().minus(Guard.LAUNCH_CODE_LIFETIME).minusSeconds(5)));
    Path fresh = AppWindow.writeLaunchPage(temp, URL);
    Path other = Files.writeString(temp.resolve("canary-other.html"), "x");
    Files.setLastModifiedTime(other, FileTime.from(Instant.EPOCH));

    AppWindow.removeOldLaunchPages(temp);

    assertFalse(Files.exists(old));
    assertTrue(Files.exists(fresh));
    assertTrue(Files.exists(other), "only launch pages are removed");
  }
}
