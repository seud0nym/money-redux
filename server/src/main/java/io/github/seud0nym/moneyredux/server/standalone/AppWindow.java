package io.github.seud0nym.moneyredux.server.standalone;

import io.github.seud0nym.moneyredux.common.fs.OwnerOnly;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * Opens the app window: Edge in app mode on Windows ({@code msedge --app=<url>}), Chrome or
 * Chromium in app mode on Linux and macOS. Edge and Chrome each get their own profile ({@code
 * --user-data-dir}) under the profiles folder (owner-only), so the window is a separate browser
 * process with its own cookies. There is no default-browser fallback (docs/architecture.md,
 * Standalone security): the token cookie is scoped by host, not port, so a profile that also visits
 * other sites would send it to any other service on loopback. {@link #canOpen} says whether one is
 * installed; with neither found, {@link #open} throws {@link NoBrowserException} and starts
 * nothing.
 *
 * <p>On Windows it also brings an open window forward, and gives the windows of the installed app
 * the taskbar identity its shortcuts have ({@link #APP_ID}), so they share the pinned icon.
 */
public final class AppWindow implements Standalone.WindowOpener {

  public enum Browser {
    EDGE,
    CHROME
  }

  /** Neither Edge nor Chrome or Chromium was found. Carries no message. */
  public static final class NoBrowserException extends IOException {

    private static final long serialVersionUID = 1L;

    public NoBrowserException() {
      super((String) null);
    }
  }

  /** The window's browser profile could not be replaced. Carries no message and no path. */
  public static final class ProfileResetException extends IOException {

    private static final long serialVersionUID = 1L;

    /** The cause is dropped: its message is normally the profile path. */
    public ProfileResetException() {
      super((String) null);
    }
  }

  /**
   * The window's browser profile was not made with the current launch settings, so no window was
   * opened on it. Carries no message and no path.
   */
  public static final class ProfileNotPreparedException extends IOException {

    private static final long serialVersionUID = 1L;

    public ProfileNotPreparedException() {
      super((String) null);
    }
  }

  /** The program and its arguments. */
  public record Command(Browser browser, List<String> args) {}

  private static final List<String> LINUX_CHROMES =
      List.of("google-chrome", "google-chrome-stable", "chromium", "chromium-browser");
  private static final List<String> MAC_CHROMES =
      List.of(
          "Google Chrome.app/Contents/MacOS/Google Chrome", "Chromium.app/Contents/MacOS/Chromium");
  private static final String EDGE_EXE = "msedge.exe";
  private static final List<String> EDGE_BASES =
      List.of("ProgramFiles(x86)", "ProgramFiles", "LOCALAPPDATA");

  /**
   * The app's AppUserModelID. The installer gives the shortcuts the same one
   * (packaging/windows/build-installer.ps1): never change one without the other.
   */
  static final String APP_ID = "MoneyRedux.MoneyRedux";

  /** The app window's title ({@code app.name} in the web app's en.json), and the app's name. */
  static final String TITLE = "Money Redux";

  /** The folder in the data folder for the browsers' profiles. */
  public static final String PROFILES_DIR = "browser";

  /** Set by the installed app's launcher (jpackage) to its own path; unset for the plain jar. */
  public static final String LAUNCHER_PROPERTY = "jpackage.app-path";

  private final Path profilesDir;
  private final List<String> bookFlags;

  // Guarded by this. Made on first use, on Windows only.
  private WindowsDesktop desktop;

  /**
   * @param profilesDir the folder holding one profile folder per browser ({@code edge}, {@code
   *     chrome})
   */
  public AppWindow(Path profilesDir) {
    this(profilesDir, List.of());
  }

  /**
   * As {@link #AppWindow(Path)}.
   *
   * @param bookFlags the flags with which the app opens this window's book again, for a pin that is
   *     made from the window
   */
  public AppWindow(Path profilesDir, List<String> bookFlags) {
    this.profilesDir = profilesDir;
    this.bookFlags = List.copyOf(bookFlags);
  }

  /** A Windows command line: each word quoted, as {@code CommandLineToArgvW} reads it. */
  static String commandLine(String program, List<String> args) {
    StringBuilder line = new StringBuilder("\"").append(program).append('"');
    for (String arg : args) {
      // A path has no quotes, but may end in a backslash (a drive's root), which would escape the
      // closing quote.
      String trailing = arg.endsWith("\\") ? "\\" : "";
      line.append(" \"").append(arg).append(trailing).append('"');
    }
    return line.toString();
  }

  private synchronized WindowsDesktop desktop() {
    if (desktop == null) {
      desktop = new WindowsDesktop();
    }
    return desktop;
  }

  private static boolean onWindows() {
    return browserFor(System.getProperty("os.name")) == Browser.EDGE;
  }

  /** On Windows only. */
  @Override
  public boolean canBringForward() {
    return onWindows();
  }

  /** Finds the window by its browser profile and title, so never another app's. */
  @Override
  public boolean bringForward() {
    return onWindows() && desktop().bringForward(profileOf(Browser.EDGE, profilesDir), TITLE);
  }

  /** On Windows, for the installed app: the plain jar has no launcher or shortcut to pin. */
  @Override
  public boolean labelsWindows() {
    return onWindows() && System.getProperty(LAUNCHER_PROPERTY) != null;
  }

  @Override
  public void labelWindows() {
    String launcher = System.getProperty(LAUNCHER_PROPERTY);
    desktop()
        .label(
            profileOf(Browser.EDGE, profilesDir),
            new WindowsDesktop.Identity(
                APP_ID, commandLine(launcher, bookFlags), launcher + ",0", TITLE));
  }

  /** On Windows the system's, in front of the app's window; elsewhere Java's. */
  @Override
  public FileDialog fileDialog() {
    if (!onWindows()) {
      return new SwingFileDialog();
    }
    // Made when it is first needed: a system it does not work on fails then, not at the start.
    return new FileDialog() {
      private volatile WindowsFileDialog made;

      @Override
      public Path ask(Kind kind) throws IOException {
        if (made == null) {
          made =
              new WindowsFileDialog(
                  () -> desktop().topmost(profileOf(Browser.EDGE, profilesDir), TITLE));
        }
        return made.ask(kind);
      }

      @Override
      public void dismiss() {
        if (made != null) {
          made.dismiss();
        }
      }
    };
  }

  /**
   * Chooses the command, or empty when no app-mode browser is found. Pure: it looks for browsers
   * only through {@code isExecutable}.
   *
   * @param osName {@code os.name}
   * @param env the environment: {@code PATH}, and on Windows {@code ProgramFiles}, {@code
   *     ProgramFiles(x86)} and {@code LOCALAPPDATA}
   * @param home the user's home folder (for macOS {@code ~/Applications})
   * @param isExecutable whether a candidate browser executable exists
   * @param profilesDir Edge uses {@code profilesDir/edge}, Chrome and Chromium {@code
   *     profilesDir/chrome}
   */
  public static Optional<Command> command(
      String osName,
      Map<String, String> env,
      Path home,
      Predicate<Path> isExecutable,
      String url,
      Path profilesDir) {
    Browser browser = browserFor(osName);
    Path profile = profileOf(browser, profilesDir);
    if (browser == Browser.EDGE) {
      List<Path> candidates = new ArrayList<>();
      for (String base : EDGE_BASES) {
        String dir = env.get(base);
        if (dir != null && !dir.isBlank()) {
          addQuietly(candidates, dir, "Microsoft", "Edge", "Application", EDGE_EXE);
        }
      }
      candidates.addAll(onPath(env, ";", List.of(EDGE_EXE)));
      for (Path edge : candidates) {
        if (isExecutable.test(edge)) {
          return Optional.of(appMode(browser, edge, url, profile));
        }
      }
      return Optional.empty();
    }
    List<Path> candidates = new ArrayList<>();
    if (osName != null && osName.toLowerCase(Locale.ROOT).contains("mac")) {
      for (String app : MAC_CHROMES) {
        addQuietly(candidates, "/Applications", app);
        if (home != null) {
          candidates.add(home.resolve("Applications").resolve(app));
        }
      }
    }
    candidates.addAll(onPath(env, ":", LINUX_CHROMES));
    for (Path chrome : candidates) {
      if (isExecutable.test(chrome)) {
        return Optional.of(appMode(browser, chrome, url, profile));
      }
    }
    return Optional.empty();
  }

  /** The kind of browser a window uses on this OS, whether or not one is installed. */
  private static Browser browserFor(String osName) {
    return osName != null && osName.toLowerCase(Locale.ROOT).contains("win")
        ? Browser.EDGE
        : Browser.CHROME;
  }

  private static Path profileOf(Browser browser, Path profilesDir) {
    return profilesDir.resolve(browser == Browser.EDGE ? "edge" : "chrome");
  }

  private static Command appMode(Browser browser, Path exe, String url, Path profile) {
    return new Command(
        browser,
        List.of(
            exe.toString(),
            "--app=" + url,
            "--user-data-dir=" + profile,
            "--no-first-run",
            "--no-default-browser-check",
            // The window loads only this app: no extensions (their welcome pages open ordinary
            // browser windows) and no sign-in sync (it would install the user's extensions).
            "--disable-extensions",
            "--disable-sync"));
  }

  private static List<Path> onPath(Map<String, String> env, String separator, List<String> names) {
    String path = env.get("PATH");
    if (path == null) {
      // Windows keeps the case it was given: "Path" is common.
      path = env.get("Path");
    }
    List<Path> found = new ArrayList<>();
    if (path == null) {
      return found;
    }
    for (String dir : path.split(separator)) {
      if (dir.isBlank()) {
        continue;
      }
      for (String name : names) {
        addQuietly(found, dir, name);
      }
    }
    return found;
  }

  private static void addQuietly(List<Path> to, String first, String... more) {
    try {
      to.add(Path.of(first, more));
    } catch (InvalidPathException e) {
      // A malformed PATH entry: skip it.
    }
  }

  /** Whether Edge, Chrome or Chromium is installed, by the same search as {@link #open}. */
  @Override
  public boolean canOpen() {
    return canOpen(
        System.getProperty("os.name"),
        System.getenv(),
        Path.of(System.getProperty("user.home")),
        p -> Files.isRegularFile(p) && Files.isExecutable(p));
  }

  /**
   * Replaces a stale profile of the browser this OS's windows use. It does not matter whether that
   * browser is installed: one installed while the server runs is opened by a second launch, which
   * must find the profile ready and may not make it ready itself.
   */
  @Override
  public void prepare() throws IOException {
    prepare(System.getProperty("os.name"));
  }

  /** {@link #prepare()} for the OS {@code osName}. */
  void prepare(String osName) throws IOException {
    OwnerOnly.directory(profilesDir);
    try {
      resetStaleProfile(profileOf(browserFor(osName), profilesDir));
    } catch (IOException e) {
      throw new ProfileResetException();
    }
  }

  /** Whether the profile {@link #open} would use was made with the current launch settings. */
  @Override
  public boolean isPrepared() {
    return isPrepared(System.getProperty("os.name"));
  }

  /** {@link #isPrepared()} for the OS {@code osName}. */
  boolean isPrepared(String osName) {
    return isPrepared(profileOf(browserFor(osName), profilesDir));
  }

  /** {@link #canOpen()} with the browser search of {@link #command}. */
  boolean canOpen(String osName, Map<String, String> env, Path home, Predicate<Path> isExecutable) {
    return command(osName, env, home, isExecutable, "about:blank", profilesDir).isPresent();
  }

  /**
   * Starts the browser; its output is discarded and the server never waits for it. The browser is
   * given the {@code file:} URL of an owner-only launch page, never {@code url} itself: a command
   * line is visible to other local users, and {@code url} holds a launch code.
   *
   * @throws NoBrowserException when neither Edge nor Chrome or Chromium is found: nothing is
   *     started and no launch page is left
   * @throws ProfileNotPreparedException when the browser's profile was not made with the current
   *     launch settings: nothing is started, the profile is left as it is and no launch page is
   *     left
   */
  @Override
  public Browser open(String url) throws IOException {
    return open(
        url,
        System.getProperty("os.name"),
        System.getenv(),
        Path.of(System.getProperty("user.home")),
        p -> Files.isRegularFile(p) && Files.isExecutable(p));
  }

  /** {@link #open(String)} with the browser search of {@link #command}. */
  Browser open(
      String url, String osName, Map<String, String> env, Path home, Predicate<Path> isExecutable)
      throws IOException {
    OwnerOnly.directory(profilesDir);
    removeOldLaunchPages(profilesDir);
    Path page = writeLaunchPage(profilesDir, url);
    Optional<Command> found =
        command(osName, env, home, isExecutable, page.toUri().toString(), profilesDir);
    if (found.isEmpty()) {
      discard(page);
      throw new NoBrowserException();
    }
    Command command = found.get();
    // The profile is checked but not reset here: a launch that opens a window on a running instance
    // may share the profile with a browser still using it. It is reset once, by prepare(), in the
    // launch that holds the instance lock. It can still be unprepared if that launch was of a build
    // with other settings, or if the profile was removed since.
    if (!isPrepared(profileOf(command.browser(), profilesDir))) {
      discard(page);
      throw new ProfileNotPreparedException();
    }
    new ProcessBuilder(command.args())
        .redirectInput(ProcessBuilder.Redirect.from(nullFile()))
        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
        .redirectError(ProcessBuilder.Redirect.DISCARD)
        .start();
    // The code is spent or expired by then. A page this process cannot remove (it exits first, as
    // a second launch does) is removed by a later open.
    Thread.ofVirtual()
        .start(
            () -> {
              try {
                Thread.sleep(Guard.LAUNCH_CODE_LIFETIME);
                Files.deleteIfExists(page);
              } catch (IOException | InterruptedException e) {
                // Left for the next open to remove.
              }
            });
    return command.browser();
  }

  /** The launch settings a profile was made with; bump it when the switches change. */
  static final String SETTINGS_VERSION = "2";

  static final String SETTINGS_MARKER = "money-redux-launch-settings";

  /** Removes the launch page of a window that is not opened after all. */
  private static void discard(Path page) {
    try {
      Files.deleteIfExists(page);
    } catch (IOException e) {
      // Left for the next open to remove; why no window opened is what to report.
    }
  }

  /** Whether {@code profile} was made with the current settings; a marker it cannot read is not. */
  private static boolean isPrepared(Path profile) {
    try {
      return hasCurrentMarker(profile);
    } catch (IOException e) {
      return false;
    }
  }

  private static boolean hasCurrentMarker(Path profile) throws IOException {
    Path marker = profile.resolve(SETTINGS_MARKER);
    return Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)
        && SETTINGS_VERSION.equals(Files.readString(marker, StandardCharsets.UTF_8).strip());
  }

  /**
   * Makes sure {@code profile} was made with the current launch settings. A profile without the
   * current marker (made before extensions, sync and the password manager were turned off, so it
   * may hold the user's synced extensions) is deleted and made again owner-only, with the marker.
   * Called before the window starts; the instance lock means no window of this app is using the
   * profile.
   */
  static void resetStaleProfile(Path profile) throws IOException {
    if (hasCurrentMarker(profile)) {
      return;
    }
    if (Files.exists(profile, LinkOption.NOFOLLOW_LINKS)) {
      deleteTree(profile);
    }
    OwnerOnly.directory(profile);
    writePreferences(profile);
    // Last, so a profile that was only partly made is never taken for a prepared one.
    Files.writeString(
        profile.resolve(SETTINGS_MARKER), SETTINGS_VERSION + "\n", StandardCharsets.UTF_8);
  }

  /**
   * The seeded {@code Default/Preferences}: the browser's password manager is off, so the window
   * never offers to save a Money file's password. Edge and Chrome/Chromium read the same keys. No
   * command-line switch does this reliably in current Chromium.
   */
  static final String PREFERENCES =
      "{\"credentials_enable_service\":false,"
          + "\"profile\":{\"password_manager_enabled\":false}}\n";

  private static void writePreferences(Path profile) throws IOException {
    Path dir = profile.resolve("Default");
    OwnerOnly.directory(dir);
    Path prefs = dir.resolve("Preferences");
    OwnerOnly.createFile(prefs);
    Files.writeString(prefs, PREFERENCES, StandardCharsets.UTF_8);
  }

  /** Deletes {@code root} and what is under it, never following a symbolic link. */
  private static void deleteTree(Path root) throws IOException {
    Files.walkFileTree(
        root,
        new SimpleFileVisitor<>() {
          @Override
          public FileVisitResult visitFile(Path file, BasicFileAttributes attrs)
              throws IOException {
            Files.delete(file);
            return FileVisitResult.CONTINUE;
          }

          @Override
          public FileVisitResult postVisitDirectory(Path dir, IOException e) throws IOException {
            if (e != null) {
              throw e;
            }
            Files.delete(dir);
            return FileVisitResult.CONTINUE;
          }
        });
  }

  static final String LAUNCH_PAGE_PREFIX = "launch-";
  static final String LAUNCH_PAGE_SUFFIX = ".html";

  /**
   * Writes an owner-only page in {@code dir} that sends the browser on to {@code url}, and returns
   * its path.
   */
  static Path writeLaunchPage(Path dir, String url) throws IOException {
    Path page = Files.createTempFile(dir, LAUNCH_PAGE_PREFIX, LAUNCH_PAGE_SUFFIX);
    OwnerOnly.restrict(page);
    String target = escapeHtml(url);
    String html =
        "<!doctype html><html><head><meta charset=\"utf-8\">"
            + "<meta name=\"referrer\" content=\"no-referrer\">"
            + "<meta http-equiv=\"refresh\" content=\"0;url="
            + target
            + "\"></head><body></body></html>\n";
    Files.writeString(page, html, StandardCharsets.UTF_8);
    return page;
  }

  /** Removes launch pages older than a launch code's lifetime: their codes are dead. */
  static void removeOldLaunchPages(Path dir) {
    long cutoff = System.currentTimeMillis() - Guard.LAUNCH_CODE_LIFETIME.toMillis();
    try (DirectoryStream<Path> pages =
        Files.newDirectoryStream(dir, LAUNCH_PAGE_PREFIX + "*" + LAUNCH_PAGE_SUFFIX)) {
      for (Path page : pages) {
        try {
          if (Files.getLastModifiedTime(page).toMillis() < cutoff) {
            Files.deleteIfExists(page);
          }
        } catch (IOException e) {
          // Try again next time.
        }
      }
    } catch (IOException e) {
      // Try again next time.
    }
  }

  private static String escapeHtml(String s) {
    return s.replace("&", "&amp;")
        .replace("\"", "&quot;")
        .replace("<", "&lt;")
        .replace(">", "&gt;");
  }

  private static File nullFile() {
    return new File(
        System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")
            ? "NUL"
            : "/dev/null");
  }
}
