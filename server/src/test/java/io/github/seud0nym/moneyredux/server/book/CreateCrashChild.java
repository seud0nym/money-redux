package io.github.seud0nym.moneyredux.server.book;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.probe.V1__Probe;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

/**
 * Run in its own process by {@link BookTest}: starts creating a book, prints {@link #READY} in the
 * middle of the migration, then waits to be killed. The test sees what a process that dies
 * mid-create leaves behind: nothing in this process gets the chance to clean up.
 */
final class CreateCrashChild {

  static final String READY = "CREATE_CRASH_CHILD_READY";

  private CreateCrashChild() {}

  public static void main(String[] args) {
    PrintStream out = new PrintStream(System.out, true, StandardCharsets.UTF_8);
    V1__Probe.during =
        () -> {
          out.println(READY);
          try {
            Thread.sleep(Long.MAX_VALUE);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        };
    Book.create(Path.of(args[0]), Log.consoleOnly(out), BookTest.PROBE_MIGRATIONS);
  }
}
