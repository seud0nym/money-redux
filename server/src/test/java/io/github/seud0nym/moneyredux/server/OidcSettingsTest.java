package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The settings of sign-in through an OIDC provider, and its client secret file (issue #438). */
class OidcSettingsTest {

  private static final String ISSUER = "https://id.example.invalid/canary-realm";
  private static final String CLIENT = "canary-client-id";
  private static final String SECRET = "CANARY_SETTINGS_SECRET_77d0";
  private static final Path HOME = Path.of("/home/canary-user");

  @TempDir Path work;

  /** Server mode with all four settings, as flags. */
  private static Map<ConfigKey, String> all() {
    Map<ConfigKey, String> s = new LinkedHashMap<>();
    s.put(ConfigKey.MODE, "server");
    s.put(ConfigKey.OIDC_ISSUER, ISSUER);
    s.put(ConfigKey.OIDC_CLIENT_ID, CLIENT);
    s.put(ConfigKey.OIDC_CLIENT_SECRET_FILE, "/run/canary-secret-file");
    s.put(ConfigKey.OIDC_ALLOWED_USERS, "*");
    return s;
  }

  private Config load(Map<ConfigKey, String> settings) throws ConfigException {
    List<String> args = new ArrayList<>();
    settings.forEach((key, value) -> args.add(key.flag() + "=" + value));
    return Config.load(args.toArray(String[]::new), Map.of(), work, "Linux", HOME);
  }

  private Config with(ConfigKey key, String value) throws ConfigException {
    Map<ConfigKey, String> s = all();
    s.put(key, value);
    return load(s);
  }

  private void assertInvalid(ConfigKey key, String value) {
    ConfigException e = assertThrows(ConfigException.class, () -> with(key, value));
    assertEquals(ConfigException.Reason.INVALID_VALUE, e.reason(), value);
    assertEquals(key, e.key(), value);
  }

  // ---- on and off -------------------------------------------------------------------------------

  @Test
  void oidcIsOffByDefaultInBothModes() throws Exception {
    assertNull(load(Map.of()).oidc());
    assertNull(load(Map.of(ConfigKey.MODE, "server")).oidc());
  }

  @Test
  void theSettingNamesAreTheDocumentedOnes() {
    Map<ConfigKey, String> names =
        Map.of(
            ConfigKey.OIDC_ISSUER, "oidc-issuer",
            ConfigKey.OIDC_CLIENT_ID, "oidc-client-id",
            ConfigKey.OIDC_CLIENT_SECRET_FILE, "oidc-client-secret-file",
            ConfigKey.OIDC_ALLOWED_USERS, "oidc-allowed-users");
    names.forEach(
        (key, name) -> {
          assertEquals(name, key.property());
          assertEquals("--" + name, key.flag());
          assertEquals("MONEYREDUX_" + name.toUpperCase().replace('-', '_'), key.env());
        });
  }

  @Test
  void theSettingsAreReadFromFlags() throws Exception {
    OidcSettings o = load(all()).oidc();
    assertEquals(ISSUER, o.issuer());
    assertEquals(CLIENT, o.clientId());
    // On Windows the path has no drive of its own, so the working folder gives one.
    assertEquals(work.resolve("/run/canary-secret-file"), o.clientSecretFile());
    assertNull(o.allowedUsers(), "* admits any user of the provider");
  }

  @Test
  void theSettingsAreReadFromTheEnvironment() throws Exception {
    Map<String, String> env = new LinkedHashMap<>();
    all().forEach((key, value) -> env.put(key.env(), value));
    Config c = Config.load(new String[0], env, work, "Linux", HOME);
    assertEquals(load(all()).oidc(), c.oidc());
  }

  @Test
  void theSettingsAreReadFromThePropertiesFile() throws Exception {
    StringBuilder text = new StringBuilder();
    all().forEach((key, v) -> text.append(key.property()).append('=').append(v).append('\n'));
    Files.writeString(work.resolve("money-redux.properties"), text);
    Config c = Config.load(new String[0], Map.of(), work, "Linux", HOME);
    assertEquals(load(all()).oidc(), c.oidc());
  }

  @Test
  void aServerWithOnlySomeOfTheSettingsNamesTheMissingOne() {
    for (ConfigKey missing :
        List.of(
            ConfigKey.OIDC_ISSUER,
            ConfigKey.OIDC_CLIENT_ID,
            ConfigKey.OIDC_CLIENT_SECRET_FILE,
            ConfigKey.OIDC_ALLOWED_USERS)) {
      Map<ConfigKey, String> s = all();
      s.remove(missing);
      ConfigException e = assertThrows(ConfigException.class, () -> load(s), missing.name());
      assertEquals(ConfigException.Reason.OIDC_INCOMPLETE, e.reason());
      assertEquals(missing, e.key());
    }
  }

  @Test
  void standaloneIgnoresTheSettingsWhateverTheyHold() throws Exception {
    Map<ConfigKey, String> complete = all();
    complete.remove(ConfigKey.MODE);
    assertNull(load(complete).oidc());
    assertNull(load(Map.of(ConfigKey.OIDC_ISSUER, "http://nas.example.invalid?canary")).oidc());
    assertNull(load(Map.of(ConfigKey.OIDC_ALLOWED_USERS, " ")).oidc());
  }

  // ---- who may sign in --------------------------------------------------------------------------

  @Test
  void aListAdmitsTheSubsItNamesKeepingTheirCase() throws Exception {
    Config c = with(ConfigKey.OIDC_ALLOWED_USERS, "CanarySub-A, canarysub-a,canary.sub.b");
    assertEquals(Set.of("CanarySub-A", "canarysub-a", "canary.sub.b"), c.oidc().allowedUsers());
  }

  @Test
  void aBlankListOrAStarAmongSubsIsRefused() {
    for (String value : List.of("", "   ", ",", "*,canary-sub", "canary-sub,*")) {
      assertInvalid(ConfigKey.OIDC_ALLOWED_USERS, value);
    }
  }

  // ---- the issuer and the secret file -----------------------------------------------------------

  @Test
  void anHttpsIssuerOrAnHttpOneOnLoopbackIsAccepted() throws Exception {
    for (String issuer :
        List.of(
            "https://id.example.invalid",
            "https://id.example.invalid:8443/realms/canary",
            "http://127.0.0.1:9000/canary",
            "http://localhost:9000",
            "http://[::1]:9000")) {
      assertEquals(issuer, with(ConfigKey.OIDC_ISSUER, issuer).oidc().issuer());
    }
  }

  @Test
  void anyOtherIssuerIsRefused() {
    for (String issuer :
        List.of(
            "",
            "   ",
            "canary issuer",
            "id.example.invalid",
            "ftp://id.example.invalid",
            "https:///canary",
            "http://id.example.invalid",
            "http://192.168.1.20:9000",
            "http://127.0.0.1.example.invalid",
            "https://id.example.invalid/?canary=1",
            "https://id.example.invalid/#canary",
            "https://canary-user:canary-pw@id.example.invalid")) {
      assertInvalid(ConfigKey.OIDC_ISSUER, issuer);
    }
  }

  @Test
  void aRelativeSecretPathIsTakenFromTheWorkingFolder() throws Exception {
    Config c = with(ConfigKey.OIDC_CLIENT_SECRET_FILE, "secrets/canary-secret-file");
    assertEquals(work.resolve("secrets/canary-secret-file"), c.oidc().clientSecretFile());
  }

  // ---- the client secret's file -----------------------------------------------------------------

  private Path secretFile(String content, String permissions) throws Exception {
    assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
    Path file = work.resolve("canary-secret-file");
    Files.deleteIfExists(file);
    Files.writeString(file, content);
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString(permissions));
    return file;
  }

  private void open(Path secretFile) throws ConfigException {
    OidcSettings settings = new OidcSettings("http://127.0.0.1:1/canary", CLIENT, secretFile, null);
    Oidc.open(settings, InstantSource.system());
  }

  private void assertRefused(Path file, ConfigException.Reason reason) {
    ConfigException e = assertThrows(ConfigException.class, () -> open(file));
    assertEquals(reason, e.reason());
    assertEquals(ConfigKey.OIDC_CLIENT_SECRET_FILE, e.key());
  }

  @Test
  void anOwnerOnlyOrReadOnlySecretFileIsAcceptedWithoutReachingTheProvider() throws Exception {
    // Nothing listens at the issuer's port, so a request would fail.
    open(secretFile(SECRET + "\n", "rw-------"));
    open(secretFile(SECRET, "r--------"));
    open(secretFile("c".repeat(4096), "rw-------"));
  }

  @Test
  void aMissingSecretFileOrAFolderIsRefused() throws Exception {
    ConfigException.Reason unusable = ConfigException.Reason.OIDC_SECRET_FILE_UNUSABLE;
    assertRefused(work.resolve("canary-secret-file"), unusable);
    assertRefused(Files.createDirectory(work.resolve("canary-folder")), unusable);
  }

  @Test
  void aBlankOrOversizedSecretFileIsRefused() throws Exception {
    for (String content : List.of("", "\n", "   \n", "c".repeat(4097))) {
      assertRefused(
          secretFile(content, "rw-------"), ConfigException.Reason.OIDC_SECRET_FILE_UNUSABLE);
    }
  }

  @Test
  void aSecretFileThatOthersCanReadOrWriteIsRefused() throws Exception {
    for (String permissions : List.of("rw-r-----", "rw--w----", "rw----r--", "rw-----w-")) {
      assertRefused(
          secretFile(SECRET, permissions), ConfigException.Reason.OIDC_SECRET_FILE_NOT_PRIVATE);
    }
  }
}
