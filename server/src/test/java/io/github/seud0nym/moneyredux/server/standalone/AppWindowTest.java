package io.github.seud0nym.moneyredux.server.standalone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AppWindowTest {

  private static final String URL = "http://127.0.0.1:45678/launch?code=CANARY_CODE_0001";
  private static final Path PROFILES = Path.of("canary-profiles");
  private static final Path HOME = Path.of("/home/canary-user");

  /** Matches candidates by their path ending, whatever the host OS path syntax. */
  private static Predicate<Path> exists(String... endings) {
    return p -> {
      String s = p.toString().replace('\\', '/');
      for (String e : endings) {
        if (s.endsWith(e)) {
          return true;
        }
      }
      return false;
    };
  }

  private static String norm(String s) {
    return s.replace('\\', '/');
  }

  private static void assertAppModeWithProfile(AppWindow.Command c, String profileName) {
    assertTrue(c.args().contains("--app=" + URL), "args: app mode with the url");
    String expected = "--user-data-dir=" + PROFILES.resolve(profileName);
    assertTrue(
        c.args().stream().anyMatch(a -> norm(a).equals(norm(expected))),
        "args: user-data-dir at profilesDir/" + profileName);
  }

  @Test
  void windowsWithEdgeInProgramFilesX86UsesEdgeInAppModeWithItsOwnProfile() {
    Map<String, String> env =
        Map.of(
            "ProgramFiles(x86)", "C:\\Program Files (x86)",
            "ProgramFiles", "C:\\Program Files",
            "LOCALAPPDATA", "C:\\Users\\canary\\AppData\\Local",
            "PATH", "C:\\Windows");
    AppWindow.Command c =
        AppWindow.command(
                "Windows 11",
                env,
                HOME,
                exists("Microsoft/Edge/Application/msedge.exe"),
                URL,
                PROFILES)
            .orElseThrow();
    assertEquals(AppWindow.Browser.EDGE, c.browser());
    assertTrue(norm(c.args().get(0)).endsWith("Microsoft/Edge/Application/msedge.exe"));
    assertAppModeWithProfile(c, "edge");
  }

  @Test
  void windowsWithEdgeInProgramFilesUsesEdge() {
    Map<String, String> env = Map.of("ProgramFiles", "C:\\Program Files", "PATH", "C:\\Windows");
    AppWindow.Command c =
        AppWindow.command(
                "Windows 10",
                env,
                HOME,
                exists("Microsoft/Edge/Application/msedge.exe"),
                URL,
                PROFILES)
            .orElseThrow();
    assertEquals(AppWindow.Browser.EDGE, c.browser());
    assertAppModeWithProfile(c, "edge");
  }

  @Test
  void linuxWithChromiumOnPathUsesChromeProfileInAppMode() {
    AppWindow.Command c =
        AppWindow.command(
                "Linux",
                Map.of("PATH", "/canary/bin:/usr/bin"),
                HOME,
                exists("/usr/bin/chromium"),
                URL,
                PROFILES)
            .orElseThrow();
    assertEquals(AppWindow.Browser.CHROME, c.browser());
    assertTrue(norm(c.args().get(0)).endsWith("/usr/bin/chromium"));
    assertAppModeWithProfile(c, "chrome");
  }

  @Test
  void linuxWithGoogleChromeOnPathUsesChrome() {
    AppWindow.Command c =
        AppWindow.command(
                "Linux",
                Map.of("PATH", "/usr/local/bin:/usr/bin"),
                HOME,
                exists("/usr/local/bin/google-chrome"),
                URL,
                PROFILES)
            .orElseThrow();
    assertEquals(AppWindow.Browser.CHROME, c.browser());
    assertAppModeWithProfile(c, "chrome");
  }

  @Test
  void macWithChromeInApplicationsUsesChrome() {
    AppWindow.Command c =
        AppWindow.command(
                "Mac OS X",
                Map.of("PATH", "/usr/bin"),
                HOME,
                exists("/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"),
                URL,
                PROFILES)
            .orElseThrow();
    assertEquals(AppWindow.Browser.CHROME, c.browser());
    assertTrue(norm(c.args().get(0)).endsWith("Google Chrome.app/Contents/MacOS/Google Chrome"));
    assertAppModeWithProfile(c, "chrome");
  }

  // No default-browser fallback (issue #60): the token cookie is scoped by host, not port, so it
  // must never reach a browser profile that also visits other sites.

  @Test
  void linuxWithNoBrowserGivesNoCommand() {
    assertTrue(
        AppWindow.command("Linux", Map.of("PATH", "/usr/bin"), HOME, p -> false, URL, PROFILES)
            .isEmpty());
  }

  @Test
  void macWithNoBrowserGivesNoCommand() {
    assertTrue(
        AppWindow.command("Mac OS X", Map.of("PATH", "/usr/bin"), HOME, p -> false, URL, PROFILES)
            .isEmpty());
  }

  @Test
  void windowsWithNoEdgeGivesNoCommand() {
    assertTrue(
        AppWindow.command(
                "Windows 11",
                Map.of("ProgramFiles", "C:\\Program Files", "PATH", "C:\\Windows"),
                HOME,
                p -> false,
                URL,
                PROFILES)
            .isEmpty());
  }

  @Test
  void anEmptyEnvironmentWithNoBrowserGivesNoCommand() {
    assertTrue(AppWindow.command("Linux", Map.of(), HOME, p -> false, URL, PROFILES).isEmpty());
  }

  @Test
  void theDefaultBrowserOpenersAreNeverTried() {
    // Even when xdg-open, open or rundll32 exist, they are not used.
    Predicate<Path> openers = exists("/xdg-open", "/open", "rundll32", "rundll32.exe");
    assertTrue(
        AppWindow.command("Linux", Map.of("PATH", "/usr/bin"), HOME, openers, URL, PROFILES)
            .isEmpty());
    assertTrue(
        AppWindow.command("Mac OS X", Map.of("PATH", "/usr/bin"), HOME, openers, URL, PROFILES)
            .isEmpty());
    assertTrue(
        AppWindow.command(
                "Windows 11", Map.of("PATH", "C:\\Windows\\System32"), HOME, openers, URL, PROFILES)
            .isEmpty());
  }

  @Test
  void openWithNoBrowserThrowsNoBrowserAndLeavesNoLaunchPage(@TempDir Path temp)
      throws IOException {
    Path profiles = temp.resolve("browser");
    AppWindow window = new AppWindow(profiles);
    assertThrows(
        AppWindow.NoBrowserException.class,
        () -> window.open(URL, "Linux", Map.of("PATH", "/usr/bin"), HOME, p -> false));
    try (Stream<Path> files = Files.list(profiles)) {
      assertEquals(List.of(), files.toList(), "no launch page is left behind");
    }
  }

  @Test
  void canOpenIsTrueOnlyWhenAnAppModeBrowserIsFound() {
    AppWindow window = new AppWindow(PROFILES);
    Map<String, String> env = Map.of("PATH", "/usr/bin");
    assertTrue(window.canOpen("Linux", env, HOME, exists("/usr/bin/chromium")));
    assertFalse(window.canOpen("Linux", env, HOME, p -> false));
    assertFalse(window.canOpen("Linux", env, HOME, exists("/xdg-open")));
  }

  @Test
  void noBrowserExceptionCarriesNoMessage() {
    assertNull(new AppWindow.NoBrowserException().getMessage());
  }

  @Test
  void everyBrowserCommandTurnsExtensionsAndSyncOff() {
    AppWindow.Command edge =
        AppWindow.command(
                "Windows 11",
                Map.of("ProgramFiles", "C:\\Program Files", "PATH", "C:\\Windows"),
                HOME,
                exists("Microsoft/Edge/Application/msedge.exe"),
                URL,
                PROFILES)
            .orElseThrow();
    AppWindow.Command linux =
        AppWindow.command(
                "Linux",
                Map.of("PATH", "/usr/bin"),
                HOME,
                exists("/usr/bin/chromium"),
                URL,
                PROFILES)
            .orElseThrow();
    AppWindow.Command mac =
        AppWindow.command(
                "Mac OS X",
                Map.of("PATH", "/usr/bin"),
                HOME,
                exists("Google Chrome.app/Contents/MacOS/Google Chrome"),
                URL,
                PROFILES)
            .orElseThrow();
    for (AppWindow.Command c : List.of(edge, linux, mac)) {
      assertTrue(c.args().contains("--disable-extensions"), c.browser() + ": extensions off");
      assertTrue(c.args().contains("--disable-sync"), c.browser() + ": sync off");
      assertTrue(c.args().contains("--no-first-run"));
      assertTrue(c.args().contains("--no-default-browser-check"));
    }
  }

  @Test
  void aProfileWithoutTheCurrentMarkerIsReplacedAndMarked(@TempDir Path temp) throws IOException {
    Path profile = temp.resolve("edge");
    Files.createDirectories(profile.resolve("Default/Extensions"));
    Files.writeString(profile.resolve("Default/Cookies"), "CANARY_OLD_PROFILE");
    AppWindow.resetStaleProfile(profile);
    assertFalse(Files.exists(profile.resolve("Default/Extensions")), "old content removed");
    assertFalse(Files.exists(profile.resolve("Default/Cookies")), "old content removed");
    assertTrue(Files.isRegularFile(profile.resolve(AppWindow.SETTINGS_MARKER)));
    assertEquals(
        AppWindow.SETTINGS_VERSION,
        Files.readString(profile.resolve(AppWindow.SETTINGS_MARKER)).strip());
  }

  @Test
  void aMadeProfileHasThePasswordManagerOffAndOwnerOnly(@TempDir Path temp) throws IOException {
    for (String name : List.of("edge", "chrome")) {
      Path profile = temp.resolve(name);
      AppWindow.resetStaleProfile(profile);
      Path prefs = profile.resolve("Default").resolve("Preferences");
      assertTrue(Files.isRegularFile(prefs), name);
      String json = Files.readString(prefs);
      assertEquals(
          "{\"credentials_enable_service\":false,"
              + "\"profile\":{\"password_manager_enabled\":false}}",
          json.strip());
      assertFalse(json.contains(temp.toString()), "no path written");
      if (Files.getFileStore(prefs).supportsFileAttributeView("posix")) {
        assertEquals(
            java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"),
            Files.getPosixFilePermissions(prefs));
        assertEquals(
            java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"),
            Files.getPosixFilePermissions(prefs.getParent()));
      }
    }
  }

  @Test
  void aProfileMadeBeforeThePasswordManagerSettingIsReplaced(@TempDir Path temp)
      throws IOException {
    Path profile = temp.resolve("edge");
    Files.createDirectories(profile);
    Files.writeString(profile.resolve(AppWindow.SETTINGS_MARKER), "1\n");
    Files.writeString(profile.resolve("old.txt"), "CANARY_OLD");
    AppWindow.resetStaleProfile(profile);
    assertFalse(Files.exists(profile.resolve("old.txt")));
    assertTrue(Files.isRegularFile(profile.resolve("Default/Preferences")));
  }

  @Test
  void aProfileWithTheCurrentMarkerIsKept(@TempDir Path temp) throws IOException {
    Path profile = temp.resolve("chrome");
    AppWindow.resetStaleProfile(profile);
    Files.writeString(profile.resolve("keep.txt"), "CANARY_KEPT");
    AppWindow.resetStaleProfile(profile);
    assertTrue(Files.isRegularFile(profile.resolve("keep.txt")), "kept");
  }

  @Test
  void aProfileWithAnOlderMarkerIsReplaced(@TempDir Path temp) throws IOException {
    Path profile = temp.resolve("edge");
    Files.createDirectories(profile);
    Files.writeString(profile.resolve(AppWindow.SETTINGS_MARKER), "0\n");
    Files.writeString(profile.resolve("old.txt"), "CANARY_OLD");
    AppWindow.resetStaleProfile(profile);
    assertFalse(Files.exists(profile.resolve("old.txt")));
  }

  @Test
  void prepareResetsTheProfileOfThisSystemsBrowserWithoutLookingForOne(@TempDir Path temp)
      throws IOException {
    Path profiles = temp.resolve("browser");
    Files.createDirectories(profiles.resolve("chrome"));
    Files.writeString(profiles.resolve("chrome/old.txt"), "CANARY_OLD");
    AppWindow window = new AppWindow(profiles);
    window.prepare("Linux");
    assertFalse(Files.exists(profiles.resolve("chrome/old.txt")));
    assertTrue(Files.isRegularFile(profiles.resolve("chrome").resolve(AppWindow.SETTINGS_MARKER)));
  }

  @Test
  void prepareMakesTheProfileTheCommandUsesOnEverySystem(@TempDir Path temp) throws IOException {
    for (String os : List.of("Windows 11", "Mac OS X", "Linux")) {
      Path profiles = temp.resolve(os.replace(' ', '-'));
      AppWindow window = new AppWindow(profiles);
      assertFalse(window.isPrepared(os), os);
      window.prepare(os);
      assertTrue(window.isPrepared(os), os);
      AppWindow.Command c =
          AppWindow.command(
                  os,
                  Map.of("ProgramFiles", "C:\\Program Files", "PATH", "/usr/bin"),
                  HOME,
                  exists("msedge.exe", "/Google Chrome", "/chromium"),
                  URL,
                  profiles)
              .orElseThrow();
      String profile =
          c.args().stream()
              .filter(a -> a.startsWith("--user-data-dir="))
              .map(a -> a.substring("--user-data-dir=".length()))
              .findFirst()
              .orElseThrow();
      assertTrue(Files.isRegularFile(Path.of(profile, AppWindow.SETTINGS_MARKER)), os);
    }
  }

  // Issue #264: open checks the profile and never makes or resets it. The browser found in these
  // tests does not exist, so an attempt to start it would fail with another exception.

  private static void assertNotPrepared(Path profiles) throws IOException {
    AppWindow window = new AppWindow(profiles);
    assertThrows(
        AppWindow.ProfileNotPreparedException.class,
        () ->
            window.open(
                URL,
                "Linux",
                Map.of("PATH", "/canary-missing"),
                HOME,
                exists("/canary-missing/chromium")));
    try (Stream<Path> files = Files.list(profiles)) {
      assertTrue(
          files.noneMatch(f -> f.getFileName().toString().startsWith(AppWindow.LAUNCH_PAGE_PREFIX)),
          "no launch page is left behind");
    }
  }

  @Test
  void openWithoutAProfileOpensNothingAndMakesNone(@TempDir Path temp) throws IOException {
    Path profiles = temp.resolve("browser");
    assertNotPrepared(profiles);
    assertFalse(Files.exists(profiles.resolve("chrome")));
  }

  @Test
  void openOnAProfileOfOtherSettingsOpensNothingAndLeavesItAlone(@TempDir Path temp)
      throws IOException {
    Path profiles = temp.resolve("browser");
    Path profile = Files.createDirectories(profiles.resolve("chrome"));
    Files.writeString(profile.resolve("old.txt"), "CANARY_OLD");
    assertNotPrepared(profiles);
    Files.writeString(profile.resolve(AppWindow.SETTINGS_MARKER), "1\n");
    assertNotPrepared(profiles);
    assertEquals("CANARY_OLD", Files.readString(profile.resolve("old.txt")));
    assertEquals("1\n", Files.readString(profile.resolve(AppWindow.SETTINGS_MARKER)));
  }

  @Test
  void profileNotPreparedExceptionCarriesNoMessage() {
    assertNull(new AppWindow.ProfileNotPreparedException().getMessage());
  }
}
