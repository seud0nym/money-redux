package io.github.seud0nym.moneyredux.server.standalone;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * Opens the app window: Edge in app mode on Windows ({@code msedge --app=<url>}), Chrome or
 * Chromium in app mode on Linux and macOS, else the default browser. Edge and Chrome each get their
 * own profile ({@code --user-data-dir}) under the profiles folder.
 */
public final class AppWindow implements Standalone.WindowOpener {

  public enum Browser {
    EDGE,
    CHROME,
    DEFAULT
  }

  /** The program and its arguments. */
  public record Command(Browser browser, List<String> args) {}

  /**
   * @param profilesDir the folder holding one profile folder per browser ({@code edge}, {@code
   *     chrome})
   */
  public AppWindow(Path profilesDir) {
    throw new UnsupportedOperationException("stub");
  }

  /**
   * Chooses the command. Pure: it looks for browsers only through {@code isExecutable}. STUB.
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
    throw new UnsupportedOperationException("stub");
  }

  @Override
  public Browser open(String url) throws IOException {
    throw new UnsupportedOperationException("stub");
  }
}
