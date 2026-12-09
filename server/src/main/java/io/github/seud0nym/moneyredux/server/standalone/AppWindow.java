package io.github.seud0nym.moneyredux.server.standalone;

import io.github.seud0nym.moneyredux.common.fs.OwnerOnly;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;

/**
 * Opens the app window: Edge in app mode on Windows ({@code msedge --app=<url>}), Chrome or
 * Chromium in app mode on Linux and macOS, else the default browser. Edge and Chrome each get their
 * own profile ({@code --user-data-dir}) under the profiles folder (owner-only), so the window is a
 * separate browser process with its own cookies; the default browser opens an ordinary tab.
 */
public final class AppWindow implements Standalone.WindowOpener {

  public enum Browser {
    EDGE,
    CHROME,
    DEFAULT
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

  private final Path profilesDir;

  /**
   * @param profilesDir the folder holding one profile folder per browser ({@code edge}, {@code
   *     chrome})
   */
  public AppWindow(Path profilesDir) {
    this.profilesDir = profilesDir;
  }

  /**
   * Chooses the command. Pure: it looks for browsers only through {@code isExecutable}.
   *
   * @param osName {@code os.name}
   * @param env the environment: {@code PATH}, and on Windows {@code ProgramFiles}, {@code
   *     ProgramFiles(x86)} and {@code LOCALAPPDATA}
   * @param home the user's home folder (for macOS {@code ~/Applications})
   * @param isExecutable whether a candidate browser executable exists
   * @param profilesDir Edge uses {@code profilesDir/edge}, Chrome and Chromium {@code
   *     profilesDir/chrome}
   */
  public static Command command(
      String osName,
      Map<String, String> env,
      Path home,
      Predicate<Path> isExecutable,
      String url,
      Path profilesDir) {
    String os = osName == null ? "" : osName.toLowerCase(Locale.ROOT);
    if (os.contains("win")) {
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
          return appMode(Browser.EDGE, edge, url, profilesDir.resolve("edge"));
        }
      }
      // A file: URI is percent-encoded, so the handler needs no shell quoting.
      return new Command(Browser.DEFAULT, List.of("rundll32", "url.dll,FileProtocolHandler", url));
    }
    List<Path> candidates = new ArrayList<>();
    if (os.contains("mac")) {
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
        return appMode(Browser.CHROME, chrome, url, profilesDir.resolve("chrome"));
      }
    }
    return new Command(Browser.DEFAULT, List.of(os.contains("mac") ? "open" : "xdg-open", url));
  }

  private static Command appMode(Browser browser, Path exe, String url, Path profile) {
    return new Command(
        browser,
        List.of(
            exe.toString(),
            "--app=" + url,
            "--user-data-dir=" + profile,
            "--no-first-run",
            "--no-default-browser-check"));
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

  /**
   * Starts the browser; its output is discarded and the server never waits for it. The browser is
   * given the {@code file:} URL of an owner-only launch page, never {@code url} itself: a command
   * line is visible to other local users, and {@code url} holds a launch code.
   */
  @Override
  public Browser open(String url) throws IOException {
    OwnerOnly.directory(profilesDir);
    removeOldLaunchPages(profilesDir);
    Path page = writeLaunchPage(profilesDir, url);
    Command command =
        command(
            System.getProperty("os.name"),
            System.getenv(),
            Path.of(System.getProperty("user.home")),
            p -> Files.isRegularFile(p) && Files.isExecutable(p),
            page.toUri().toString(),
            profilesDir);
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
