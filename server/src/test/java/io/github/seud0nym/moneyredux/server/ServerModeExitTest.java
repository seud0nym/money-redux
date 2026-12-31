package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.File;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * The server-mode process's exit status after SIGTERM (issue #166): 0 after a clean shutdown, 1
 * when a step such as the book's checkpoint failed. Runs {@link Main} in a child JVM, as a service
 * manager or container runtime does. Not on Windows, where a process cannot be sent SIGTERM.
 */
@DisabledOnOs(OS.WINDOWS)
class ServerModeExitTest {

  private static final String CANARY_DIR = "CANARY_SERVER_EXIT_DIR_8f21";
  private static final long WAIT_SECONDS = 90;

  @TempDir Path tmp;

  private Process child;
  private Thread reader;

  /** Further server arguments for the next start. */
  private final List<String> appArgs = new ArrayList<>();

  /** The next child's port; 0 for a free one. */
  private int port;

  private final StringBuilder output = new StringBuilder();

  /** Put ahead of the next child's class path, to shadow a resource; null for none. */
  private Path classPathFirst;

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

  /** Starts server mode on a free loopback port and waits until it has started. */
  private void startServer(String... jvmOptions) throws Exception {
    launch(jvmOptions);
    awaitOutput("event=server.started");
  }

  /** Starts server mode on a free loopback port, without waiting. */
  private void launch(String... jvmOptions) throws Exception {
    // The server no longer makes a book at start (setup does): give it a plain one to open.
    Path book = dataDir().resolve("book.sqlite");
    if (!java.nio.file.Files.exists(book)) {
      java.nio.file.Files.createDirectories(dataDir());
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
    command.add(Main.class.getName());
    command.add("--mode=server");
    command.add("--host=127.0.0.1");
    command.add("--port=" + port);
    command.add("--data-dir=" + dataDir());
    command.addAll(appArgs);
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
    // Through the handle: Process.destroy() also closes our end of the child's output, which would
    // lose what it logs while shutting down.
    assertTrue(child.toHandle().destroy(), "SIGTERM sent");
    assertTrue(child.waitFor(WAIT_SECONDS, TimeUnit.SECONDS), () -> "never exited:\n" + output());
    reader.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
    return child.exitValue();
  }

  @Test
  void aCrashFolderThatCannotBeMadeIsReportedAndTheServerStarts() throws Exception {
    java.nio.file.Files.createDirectories(dataDir());
    java.nio.file.Files.writeString(dataDir().resolve("crash"), "not a folder\n");

    startServer();

    String out = output();
    assertTrue(out.contains("event=server.crash_dir_unusable"), out);
    assertEquals(0, stop(), this::output);
  }

  @Test
  void unreadableBuildMetadataStopsTheStartBeforeTheListenerAndALaterStartWorks() throws Exception {
    classPathFirst = BrokenBuildMetadata.in(tmp);
    // The port is taken, so a start that got as far as listening would fail on that instead.
    try (ServerSocket taken = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      port = taken.getLocalPort();
      launch();

      assertTrue(child.waitFor(WAIT_SECONDS, TimeUnit.SECONDS), () -> "never exited:\n" + output());
      reader.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
    }
    assertEquals(1, child.exitValue(), this::output);
    BrokenBuildMetadata.assertStoppedTheStart(output(), "event=server.start_failed");

    classPathFirst = null;
    port = 0;
    synchronized (output) {
      output.setLength(0);
    }
    startServer();
    assertEquals(0, stop(), this::output);
  }

  @Test
  void aSecondStartWithAnotherBookEndsAndLeavesTheFilesOfTheRunningServer() throws Exception {
    startServer();
    Path codeFile = dataDir().resolve(SignIn.CODE_FILE);
    String code = java.nio.file.Files.readString(codeFile);
    Path upload = dataDir().resolve(ImportStarter.TEMP_DIR).resolve("canary-upload");
    java.nio.file.Files.createDirectories(upload.getParent());
    java.nio.file.Files.writeString(upload, "synthetic");
    Process running = child;
    // The book's own lock does not stop this one, as it has another book.
    appArgs.add("--book-file=" + dataDir().resolve("other").resolve("other.sqlite"));
    try {
      launch();
      assertTrue(child.waitFor(WAIT_SECONDS, TimeUnit.SECONDS), () -> "never exited:\n" + output());
      reader.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
      assertEquals(1, child.exitValue(), this::output);
      assertTrue(output().contains("event=server.data_dir_in_use"), this::output);
      assertFalse(output().contains(dataDir().toString()), "no path is logged");
      assertTrue(running.isAlive(), this::output);
      assertTrue(java.nio.file.Files.exists(upload), "the running import keeps its files");
      // Not in an assertion's message: the code is a secret.
      assertTrue(code.equals(java.nio.file.Files.readString(codeFile)), "the code is unchanged");
      assertFalse(output().contains(code.strip()), "the code is not logged");
    } finally {
      running.destroyForcibly();
      running.waitFor(30, TimeUnit.SECONDS);
    }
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

  @Test
  void allowPlainSecretsLogsAWarningAtStart() throws Exception {
    appArgs.add("--allow-plain-secrets=true");
    startServer();

    String out = output();
    assertTrue(out.contains("event=server.plain_secrets_allowed"), out);
    assertEquals(0, stop(), this::output);
  }

  @Test
  void aBookAtTheLockFilesPathStopsTheStartAndIsKept() throws Exception {
    Path book = dataDir().resolve("money-redux.lock");
    java.nio.file.Files.createDirectories(dataDir());
    java.nio.file.Files.writeString(book, "CANARY_BOOK");
    appArgs.add("--book-file=" + book);
    launch();

    assertTrue(child.waitFor(WAIT_SECONDS, TimeUnit.SECONDS), () -> "never exited:\n" + output());
    reader.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
    assertEquals(2, child.exitValue(), this::output);
    assertTrue(output().contains("BOOK_FILE_RESERVED"), this::output);
    assertFalse(output().contains("money-redux.lock"), "no file name is logged");
    assertEquals("CANARY_BOOK", java.nio.file.Files.readString(book));
  }

  @Test
  void aMachineKeyFileInsideTheDataFolderStopsTheStartWithConfigInvalid() throws Exception {
    Path keyFile = dataDir().resolve("machine.key");
    java.nio.file.Files.createDirectories(dataDir());
    java.nio.file.Files.writeString(keyFile, "not a key, never read\n");
    appArgs.add("--book-key-file=" + keyFile);
    launch();

    assertTrue(child.waitFor(WAIT_SECONDS, TimeUnit.SECONDS), () -> "never exited:\n" + output());
    reader.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
    assertEquals(2, child.exitValue(), this::output);
    String out = output();
    assertTrue(out.contains("event=config.invalid"), out);
    assertTrue(out.contains("BOOK_KEY_FILE_IN_DATA_DIR"), out);
    assertFalse(out.contains("event=server.started"), out);
    assertFalse(out.contains("machine.key"), out);
  }

  @Test
  void aMachineKeyFileBesideAListedBookOutsideTheDataFolderStopsTheStart() throws Exception {
    Path elsewhere = dataDir().resolveSibling("CANARY_ELSEWHERE");
    java.nio.file.Files.createDirectories(elsewhere);
    // Listed by standalone, say: a server does not open it, but a backup of its folder has it.
    Path list = dataDir().resolve("books.json");
    java.nio.file.Files.createDirectories(dataDir());
    java.nio.file.Files.writeString(
        list,
        new ObjectMapper()
            .writeValueAsString(
                Map.of(
                    "format",
                    1,
                    "books",
                    List.of(
                        Map.of(
                            "id",
                            "01900000-0000-7000-8000-00000000000a",
                            "place",
                            elsewhere.resolve("away.sqlite").toString())),
                    "lastUsed",
                    Map.of())));
    String before = java.nio.file.Files.readString(list);
    Path keyFile = elsewhere.resolve("machine.key");
    java.nio.file.Files.writeString(keyFile, "not a key, never read\n");
    appArgs.add("--book-key-file=" + keyFile);
    launch();

    assertTrue(child.waitFor(WAIT_SECONDS, TimeUnit.SECONDS), () -> "never exited:\n" + output());
    reader.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
    assertEquals(2, child.exitValue(), this::output);
    assertTrue(output().contains("BOOK_KEY_FILE_IN_DATA_DIR"), this::output);
    assertFalse(output().contains("CANARY_ELSEWHERE"), "no path is logged");
    assertEquals(before, java.nio.file.Files.readString(list));
  }

  @Test
  void aMachineKeyFileAtTheLockFilesPathIsRefusedAndKept() throws Exception {
    Path keyFile = dataDir().resolve("money-redux.lock");
    java.nio.file.Files.createDirectories(dataDir());
    java.nio.file.Files.writeString(keyFile, "not a key, never read\n");
    appArgs.add("--book-key-file=" + keyFile);
    launch();

    assertTrue(child.waitFor(WAIT_SECONDS, TimeUnit.SECONDS), () -> "never exited:\n" + output());
    reader.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
    assertEquals(2, child.exitValue(), this::output);
    assertTrue(output().contains("BOOK_KEY_FILE_IN_DATA_DIR"), this::output);
    assertEquals("not a key, never read\n", java.nio.file.Files.readString(keyFile));
  }
}
