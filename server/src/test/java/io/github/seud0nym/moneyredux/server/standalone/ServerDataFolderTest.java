package io.github.seud0nym.moneyredux.server.standalone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.seud0nym.moneyredux.server.Config;
import io.github.seud0nym.moneyredux.server.ConfigException;
import io.github.seud0nym.moneyredux.server.ConfigKey;
import io.github.seud0nym.moneyredux.server.Mode;
import io.github.seud0nym.moneyredux.server.NetworkAccess;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The owner-only data folder check in server mode, and its server-only opt-out. */
class ServerDataFolderTest {

  private static final String CANARY = "canary-shared-folder";

  @TempDir Path tmp;

  private Path home;
  private Path workDir;

  @BeforeEach
  void setUp() throws Exception {
    assumeTrue(Files.getFileStore(tmp).supportsFileAttributeView("posix"));
    home = Files.createDirectory(tmp.resolve("home"));
    workDir = Files.createDirectory(tmp.resolve("work"));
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
    assertNull(e.getMessage());
    assertNull(e.getCause());
    assertFalse(e.toString().contains(CANARY));
  }

  private Config load(Map<String, String> env, String... args) throws ConfigException {
    return Config.load(args, env, workDir, "Linux", home);
  }

  private void prepareServer(Path dir, String... more) throws ConfigException {
    String[] args = new String[2 + more.length];
    args[0] = "--mode=server";
    args[1] = "--data-dir=" + dir;
    System.arraycopy(more, 0, args, 2, more.length);
    DataFolder.prepare(load(Map.of(), args));
  }

  // ---- DataFolder.prepare(dir, configured, allowShared) ----

  @Test
  void aGroupWritableConfiguredFolderIsAcceptedAndUnchangedWhenSharedIsAllowed() throws Exception {
    Path dir = folder("rwxrwx---");
    DataFolder.prepare(dir, true, true);
    assertEquals("rwxrwx---", perms(dir));
  }

  @Test
  void anOthersWritableConfiguredFolderIsAcceptedAndUnchangedWhenSharedIsAllowed()
      throws Exception {
    Path dir = folder("rwx---rwx");
    DataFolder.prepare(dir, true, true);
    assertEquals("rwx---rwx", perms(dir));
  }

  @Test
  void aGroupWritableConfiguredFolderIsRefusedAndUnchangedWhenSharedIsNotAllowed()
      throws Exception {
    Path dir = folder("rwxrwx---");
    ConfigException e =
        assertThrows(ConfigException.class, () -> DataFolder.prepare(dir, true, false));
    assertRefused(e, ConfigException.Reason.DATA_DIR_NOT_PRIVATE);
    assertEquals("rwxrwx---", perms(dir));
  }

  @Test
  void anOthersWritableConfiguredFolderIsRefusedAndUnchangedWhenSharedIsNotAllowed()
      throws Exception {
    Path dir = folder("rwx---rwx");
    ConfigException e =
        assertThrows(ConfigException.class, () -> DataFolder.prepare(dir, true, false));
    assertRefused(e, ConfigException.Reason.DATA_DIR_NOT_PRIVATE);
    assertEquals("rwx---rwx", perms(dir));
  }

  @Test
  void theTwoArgumentPrepareBehavesAsSharedNotAllowed() throws Exception {
    Path dir = folder("rwxrwx---");
    ConfigException e = assertThrows(ConfigException.class, () -> DataFolder.prepare(dir, true));
    assertRefused(e, ConfigException.Reason.DATA_DIR_NOT_PRIVATE);
  }

  @Test
  void aDefaultPathLinkedToASharedFolderIsAcceptedAndUnchangedWhenSharedIsAllowed()
      throws Exception {
    Path shared = folder("rwxrwxr-x");
    Path link = Files.createSymbolicLink(tmp.resolve("link"), shared);
    DataFolder.prepare(link, false, true);
    assertEquals("rwxrwxr-x", perms(shared));
  }

  @Test
  void aMissingFolderIsStillCreatedOwnerOnlyWhenSharedIsAllowed() throws Exception {
    Path dir = tmp.resolve("new").resolve(CANARY);
    DataFolder.prepare(dir, true, true);
    assertEquals("rwx------", perms(dir));
  }

  @Test
  void anExistingDefaultFolderIsStillRestrictedWhenSharedIsAllowed() throws Exception {
    Path dir = folder("rwxrwxr-x");
    DataFolder.prepare(dir, false, true);
    assertEquals("rwx------", perms(dir));
  }

  @Test
  void aFileIsStillRefusedWhenSharedIsAllowed() throws Exception {
    Path file = Files.writeString(tmp.resolve(CANARY), "");
    ConfigException e =
        assertThrows(ConfigException.class, () -> DataFolder.prepare(file, true, true));
    assertRefused(e, ConfigException.Reason.INVALID_VALUE);
  }

  @Test
  void aMissingFolderNamedThroughDotDotIsStillRefusedWhenSharedIsAllowed() throws Exception {
    Path dir = tmp.resolve("new").resolve(CANARY).resolve("..");
    ConfigException e =
        assertThrows(ConfigException.class, () -> DataFolder.prepare(dir, true, true));
    assertRefused(e, ConfigException.Reason.INVALID_VALUE);
    assertFalse(Files.exists(tmp.resolve("new")));
  }

  // ---- server mode end to end: Config.load then DataFolder.prepare(Config) ----

  @Test
  void serverModeRefusesAGroupWritableConfiguredFolder() throws Exception {
    Path dir = folder("rwxrwx---");
    ConfigException e = assertThrows(ConfigException.class, () -> prepareServer(dir));
    assertRefused(e, ConfigException.Reason.DATA_DIR_NOT_PRIVATE);
    assertEquals("rwxrwx---", perms(dir));
  }

  @Test
  void serverModeRefusesAnOthersWritableConfiguredFolder() throws Exception {
    Path dir = folder("rwx---rwx");
    ConfigException e = assertThrows(ConfigException.class, () -> prepareServer(dir));
    assertRefused(e, ConfigException.Reason.DATA_DIR_NOT_PRIVATE);
    assertEquals("rwx---rwx", perms(dir));
  }

  @Test
  void serverModeAcceptsASharedFolderWithTheFlag() throws Exception {
    Path dir = folder("rwxrwxr-x");
    prepareServer(dir, "--allow-shared-data-dir=true");
    assertEquals("rwxrwxr-x", perms(dir));
  }

  @Test
  void serverModeAcceptsASharedFolderWithTheEnvironmentVariable() throws Exception {
    Path dir = folder("rwx---rwx");
    Config config =
        load(
            Map.of("MONEYREDUX_ALLOW_SHARED_DATA_DIR", "true"),
            "--mode=server",
            "--data-dir=" + dir);
    DataFolder.prepare(config);
    assertEquals("rwx---rwx", perms(dir));
  }

  @Test
  void serverModeStillRefusesASharedFolderWhenTheOptOutIsFalse() throws Exception {
    Path dir = folder("rwxrwx---");
    ConfigException e =
        assertThrows(
            ConfigException.class, () -> prepareServer(dir, "--allow-shared-data-dir=false"));
    assertRefused(e, ConfigException.Reason.DATA_DIR_NOT_PRIVATE);
  }

  @Test
  void serverModeAcceptsAPrivateConfiguredFolder() throws Exception {
    Path dir = folder("rwx------");
    prepareServer(dir);
    assertEquals("rwx------", perms(dir));
  }

  @Test
  void serverModeAcceptsAConfiguredFolderOthersCanOnlyRead() throws Exception {
    Path dir = folder("rwxr-xr-x");
    prepareServer(dir);
    assertEquals("rwxr-xr-x", perms(dir));
  }

  @Test
  void serverModeCreatesAMissingConfiguredFolderOwnerOnly() throws Exception {
    Path dir = tmp.resolve("container-data").resolve(CANARY);
    prepareServer(dir);
    assertEquals("rwx------", perms(dir));
  }

  @Test
  void serverModeCreatesTheDefaultFolderOwnerOnly() throws Exception {
    DataFolder.prepare(load(Map.of(), "--mode=server"));
    Path dir = home.resolve(".local").resolve("share").resolve("money-redux");
    assertTrue(Files.isDirectory(dir));
    assertEquals("rwx------", perms(dir));
  }

  @Test
  void serverModeRestrictsAnExistingDefaultFolderEvenWithTheOptOut() throws Exception {
    Path dir = home.resolve(".local").resolve("share").resolve("money-redux");
    Files.createDirectories(dir);
    Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwxrwxr-x"));
    DataFolder.prepare(load(Map.of(), "--mode=server", "--allow-shared-data-dir=true"));
    assertEquals("rwx------", perms(dir));
  }

  // ---- standalone never opts out ----

  @Test
  void standaloneRefusesASharedFolderEvenWithTheFlag() throws Exception {
    Path dir = folder("rwxrwx---");
    Config config = load(Map.of(), "--data-dir=" + dir, "--allow-shared-data-dir=true");
    ConfigException e = assertThrows(ConfigException.class, () -> DataFolder.prepare(config));
    assertRefused(e, ConfigException.Reason.DATA_DIR_NOT_PRIVATE);
    assertEquals("rwxrwx---", perms(dir));
  }

  @Test
  void aStandaloneConfigBuiltWithTheOptOutSetStillRefusesASharedFolder() throws Exception {
    Path dir = folder("rwxrwx---");
    Config config =
        new Config(
            Mode.STANDALONE,
            "127.0.0.1",
            0,
            dir,
            true,
            dir.resolve("logs"),
            dir.resolve("book.sqlite"),
            Duration.ofSeconds(15),
            NetworkAccess.DEFAULT,
            true,
            true);
    ConfigException e = assertThrows(ConfigException.class, () -> DataFolder.prepare(config));
    assertRefused(e, ConfigException.Reason.DATA_DIR_NOT_PRIVATE);
    assertEquals("rwxrwx---", perms(dir));
  }
}
