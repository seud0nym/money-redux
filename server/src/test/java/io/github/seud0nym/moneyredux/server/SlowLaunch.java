package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.standalone.AppWindow;
import io.github.seud0nym.moneyredux.server.standalone.DataFolder;
import io.github.seud0nym.moneyredux.server.standalone.Standalone;
import java.io.IOException;
import java.nio.file.Path;

/**
 * A child process for {@link StandaloneExitTest}: standalone mode as {@link Main} runs it, with a
 * launch that lingers where the test sends its stop signal. It opens no browser. By default the
 * window takes a while to open, after {@code server.started}; with {@value #SLOW_PREPARE} set, the
 * profile takes a while to get ready, before the book is opened.
 */
public final class SlowLaunch {

  static final String SLOW_PREPARE = "moneyredux.test.slowPrepare";
  static final String OPENING = "TEST_OPENING_WINDOW";
  static final String PREPARING = "TEST_PREPARING";

  /** Longer than the test takes to send its signal; far longer for a launch that never ends. */
  private static final long OPEN_MILLIS = 5_000;

  static final long STUCK_MILLIS = 60_000;

  private SlowLaunch() {}

  public static void main(String[] args) throws Exception {
    Log.silenceLibraryLogging();
    Config config =
        Config.load(
            args,
            System.getenv(),
            Path.of("").toAbsolutePath(),
            System.getProperty("os.name"),
            Path.of(System.getProperty("user.home")));
    DataFolder.prepare(config);
    Log log = Log.toConsoleAndDir(System.out, config.logDir(), "server"); // lint-allow-console
    Main.runStandalone(
        config,
        log,
        new Standalone.WindowOpener() {
          @Override
          public void prepare() throws IOException {
            if (Boolean.getBoolean(SLOW_PREPARE)) {
              linger(PREPARING, STUCK_MILLIS);
            }
          }

          @Override
          public AppWindow.Browser open(String url) throws IOException {
            linger(OPENING, OPEN_MILLIS);
            return AppWindow.Browser.CHROME;
          }
        });
  }

  private static void linger(String marker, long millis) throws IOException {
    System.out.println(marker); // lint-allow-console
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      throw new IOException(e);
    }
  }
}
