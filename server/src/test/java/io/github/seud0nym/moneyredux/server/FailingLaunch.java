package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.standalone.DataFolder;
import io.github.seud0nym.moneyredux.server.standalone.InstanceLock;
import io.github.seud0nym.moneyredux.server.standalone.Standalone;
import io.github.seud0nym.moneyredux.server.standalone.StandaloneException;
import java.nio.file.Path;

/**
 * A child process for {@link StandaloneExitTest}: a standalone launch that is expected to fail.
 * Before the JVM exits, which would release any lock, it reports whether the failed launch let the
 * instance lock go.
 */
public final class FailingLaunch {

  static final String LOCK_FREE = "TEST_LOCK_FREE";

  private FailingLaunch() {}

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
    try {
      Standalone.launch(
          config,
          log,
          url -> {
            throw new IllegalStateException("no window expected");
          },
          Standalone.Timing.of(config.shutdownGrace()),
          code -> {},
          null);
    } catch (StandaloneException e) {
      try (InstanceLock lock = InstanceLock.tryAcquire(config.dataDir()).orElse(null)) {
        if (lock != null) {
          System.out.println(LOCK_FREE); // lint-allow-console
        }
      }
      System.exit(e.reason().exitCode()); // lint-allow-console
    }
    System.exit(0); // lint-allow-console
  }
}
