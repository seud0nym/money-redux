package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.seud0nym.moneyredux.server.standalone.InstanceLock;
import io.github.seud0nym.moneyredux.server.standalone.StandaloneException;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * The standalone process's exit status after SIGTERM (issue #225): 0 after a clean shutdown, 1 when
 * a step such as the book's checkpoint failed. Runs {@link Main} in a child JVM, as a service
 * manager or container runtime does. Not on Windows, where a process cannot be sent SIGTERM.
 */
@DisabledOnOs(OS.WINDOWS)
class StandaloneExitTest {

  private static final String CANARY_DIR = "CANARY_STANDALONE_EXIT_DIR_3c97";
  private static final long WAIT_SECONDS = 90;

  @TempDir Path tmp;

  private Process child;
  private Thread reader;
  private final StringBuilder output = new StringBuilder();

  /** Put ahead of the next child's class path, to shadow a resource; null for none. */
  private Path classPathFirst;

  /** The next child's port; 0 for a free one. */
  private int port;

  @AfterEach
  void tearDown() throws Exception {
    if (child != null && child.isAlive()) {
      child.destroyForcibly();
      child.waitFor(30, TimeUnit.SECONDS);
    }
    // The child's console output is console output too: no path, whatever else failed.
    assertFalse(output().contains(CANARY_DIR), "no path in the child's output");
    assertFalse(
        output().contains(ServerShutdownTest.CANARY_ROW), "no book data in the child's output");
  }

  private Path dataDir() {
    return tmp.resolve(CANARY_DIR);
  }

  /** Starts standalone mode on a free loopback port and waits until it has started. */
  private void startServer(String... jvmOptions) throws Exception {
    startChild(Main.class, "--open-window=false", jvmOptions);
    awaitOutput("event=server.started");
  }

  /** Starts a child JVM running standalone mode through {@code main}, on a book made for it. */
  private void startChild(Class<?> main, String openWindow, String... jvmOptions) throws Exception {
    // The server no longer makes a book at start (setup does): give it a plain one to open.
    Path book = dataDir().resolve("book.sqlite");
    if (!Files.exists(book)) {
      Files.createDirectories(dataDir());
      io.github.seud0nym.moneyredux.server.book.Book.create(
              book,
              io.github.seud0nym.moneyredux.common.log.Log.consoleOnly(
                  new java.io.PrintStream(java.io.OutputStream.nullOutputStream())))
          .close();
    }
    Path java = Path.of(System.getProperty("java.home"), "bin", "java");
    List<String> command = new ArrayList<>();
    command.add(java.toString());
    command.add("--enable-native-access=ALL-UNNAMED");
    command.addAll(List.of(jvmOptions));
    command.add(main.getName());
    command.add("--mode=standalone");
    command.add("--host=127.0.0.1");
    command.add("--port=" + port);
    command.add(openWindow);
    command.add("--data-dir=" + dataDir());
    ProcessBuilder pb = new ProcessBuilder(command).redirectErrorStream(true);
    // In the environment, not on the command line, which is short on Windows.
    String classPath = System.getProperty("java.class.path");
    pb.environment()
        .put(
            "CLASSPATH",
            classPathFirst == null ? classPath : classPathFirst + File.pathSeparator + classPath);
    pb.environment().keySet().removeIf(k -> k.startsWith("MONEYREDUX_"));
    child = pb.start();
    reader =
        new Thread(
            () -> {
              try (BufferedReader r = child.inputReader(StandardCharsets.UTF_8)) {
                String line;
                while ((line = r.readLine()) != null) {
                  synchronized (output) {
                    output.append(line).append('\n');
                  }
                }
              } catch (Exception e) {
                // The child has gone; what it wrote is already kept.
              }
            });
    reader.setDaemon(true);
    reader.start();
  }

  private String output() {
    synchronized (output) {
      return output.toString();
    }
  }

  private void awaitOutput(String part) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
    while (!output().contains(part)) {
      assertTrue(child.isAlive() || output().contains(part), () -> "the child ended:\n" + output());
      assertTrue(System.nanoTime() < deadline, () -> "never logged " + part + ":\n" + output());
      Thread.sleep(50);
    }
  }

  /** Sends SIGTERM and returns the exit status, once all the child wrote has been read. */
  private int stop() throws InterruptedException {
    sendStop();
    return awaitExit();
  }

  private void sendStop() {
    // Through the handle: Process.destroy() also closes our end of the child's output, which would
    // lose what it logs while shutting down.
    assertTrue(child.toHandle().destroy(), "SIGTERM sent");
  }

  private int awaitExit() throws InterruptedException {
    assertTrue(child.waitFor(WAIT_SECONDS, TimeUnit.SECONDS), () -> "never exited:\n" + output());
    reader.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
    return child.exitValue();
  }

  @Test
  void aCleanShutdownExitsZero() throws Exception {
    startServer();

    assertEquals(0, stop(), this::output);

    String out = output();
    assertTrue(out.contains("event=book.closed"), out);
    assertTrue(out.contains("event=server.stopped"), out);
    assertFalse(out.contains("shutdown_step_failed"), out);
    assertFalse(out.contains("stop_signals_unhandled"), out);
  }

  @Test
  void unreadableBuildMetadataStopsTheStartBeforeTheListenerAndALaterLaunchWorks()
      throws Exception {
    classPathFirst = BrokenBuildMetadata.in(tmp);
    // The port is taken, so a start that got as far as listening would fail on that instead.
    try (ServerSocket taken = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      port = taken.getLocalPort();
      startChild(FailingLaunch.class, "--open-window=false");
      assertEquals(StandaloneException.Reason.START_FAILED.exitCode(), awaitExit(), this::output);
    }
    BrokenBuildMetadata.assertStoppedTheStart(output(), "reason=START_FAILED");
    assertFalse(output().contains("event=book.opened"), this::output);
    // Printed by the child while it still ran: exiting would have released the lock anyway.
    assertTrue(output().contains(FailingLaunch.LOCK_FREE), this::output);

    classPathFirst = null;
    port = 0;
    synchronized (output) {
      output.setLength(0);
    }
    startServer();
    assertEquals(0, stop(), this::output);
  }

  @Test
  void aStopWhileTheLaunchIsFinishingRunsTheShutdown() throws Exception {
    // server.started is logged, and the launch has not returned: it is still opening the window.
    Path release = dataDir().resolve("release");
    startChild(
        SlowLaunch.class, "--open-window=true", "-D" + SlowLaunch.RELEASE_FILE + "=" + release);
    awaitOutput(SlowLaunch.OPENING);
    assertTrue(output().contains("event=server.started"), this::output);

    sendStop();
    // The launch cannot return until it is released, so the signal arrives while it is running.
    assertFalse(
        child.waitFor(2, TimeUnit.SECONDS), () -> "did not wait to shut down:\n" + output());
    Files.createFile(release);
    assertEquals(0, awaitExit(), this::output);

    String out = output();
    assertTrue(out.contains("event=book.closed"), out);
    assertTrue(out.contains("event=server.stopped"), out);
    assertFalse(out.contains("shutdown_step_failed"), out);
    assertLockReleased();
  }

  @Test
  void aStopBeforeTheBookIsOpenEndsTheStartAtOnce() throws Exception {
    startChild(SlowLaunch.class, "--open-window=false", "-D" + SlowLaunch.SLOW_PREPARE + "=true");
    awaitOutput(SlowLaunch.PREPARING);

    long before = System.nanoTime();
    assertEquals(1, stop(), this::output);

    assertTrue(
        System.nanoTime() - before < TimeUnit.MILLISECONDS.toNanos(SlowLaunch.STUCK_MILLIS),
        "it did not wait for the launch");
    assertFalse(output().contains("event=server.started"), this::output);
    assertLockReleased();
  }

  /** The lock file is empty, and another instance can take it. */
  private void assertLockReleased() throws IOException {
    assertEquals(0, Files.size(dataDir().resolve(InstanceLock.FILE_NAME)));
    try (InstanceLock lock = InstanceLock.tryAcquire(dataDir()).orElse(null)) {
      assertNotNull(lock, "the lock is free");
    }
  }

  @Test
  void aBookWhoseCheckpointFailsExitsOneAfterEveryStepRan() throws Exception {
    startServer();
    Path book = dataDir().resolve("book.sqlite");
    try (Connection holder =
        ServerShutdownTest.holdReader(DriverManager.getConnection("jdbc:sqlite:" + book))) {

      assertEquals(1, stop(), this::output);

      holder.rollback();
    }
    String out = output();
    assertTrue(out.contains("CHECKPOINT_FAILED"), out);
    assertTrue(out.contains("event=server.shutdown_step_failed"), out);
    assertTrue(out.contains("event=server.stopped"), out);
    assertFalse(out.contains("event=book.closed"), out);
  }

  @Test
  void aJvmThatWillNotHandOverStopSignalsIsReported() throws Exception {
    // -Xrs: the JVM keeps no handler for SIGINT or SIGTERM, and lets the app install none.
    startServer("-Xrs");

    awaitOutput("event=server.stop_signals_unhandled");
  }
}
