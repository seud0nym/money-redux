package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.standalone.AppWindow;
import io.github.seud0nym.moneyredux.server.standalone.DataFolder;
import io.github.seud0nym.moneyredux.server.standalone.Standalone;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

/**
 * A child process for {@link StandaloneExitTest}: standalone mode as {@link Main} runs it, with a
 * launch that lingers where the test sends its stop signal. It opens no browser. By default the
 * window does not finish opening, after {@code server.started}, until the test makes the file named
 * by {@value #RELEASE_FILE}; with {@value #SLOW_PREPARE} set, the profile takes a while to get
 * ready, before the book is opened.
 */
public final class SlowLaunch {

  static final String SLOW_PREPARE = "moneyredux.test.slowPrepare";
  static final String RELEASE_FILE = "moneyredux.test.releaseFile";
  static final String OPENING = "TEST_OPENING_WINDOW";
  static final String PREPARING = "TEST_PREPARING";

  /**
   * Far longer than a test takes, so only the test ends the wait; a child left behind still ends.
   */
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
              mark(PREPARING);
              pause(STUCK_MILLIS);
            }
          }

          @Override
          public AppWindow.Browser open(String url) throws IOException {
            mark(OPENING);
            Path release = Path.of(System.getProperty(RELEASE_FILE));
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(STUCK_MILLIS);
            while (!Files.exists(release) && System.nanoTime() - deadline < 0) {
              pause(20);
            }
            return AppWindow.Browser.CHROME;
          }
        });
  }

  private static void mark(String marker) {
    System.out.println(marker); // lint-allow-console
  }

  private static void pause(long millis) throws IOException {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      throw new IOException(e);
    }
  }
}
