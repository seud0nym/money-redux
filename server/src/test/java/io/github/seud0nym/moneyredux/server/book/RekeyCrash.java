package io.github.seud0nym.moneyredux.server.book;

import io.github.seud0nym.moneyredux.common.log.Log;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Test-only: runs a re-key and simulates a crash straight after one step, by throwing an {@link
 * Error} from the step hook, so nothing is cleaned up (as after a real crash). Public so tests
 * outside the book package can use {@code Rekey.run}, which is package-private.
 */
public final class RekeyCrash {

  /** The simulated crash. */
  public static final class Crash extends Error {
    private static final long serialVersionUID = 1L;

    Crash() {
      super("simulated crash", null, false, false);
    }
  }

  private RekeyCrash() {}

  /** Whether the test filesystem can confirm that rollback reached disk. */
  public static boolean canSyncDirectory(Path folder) {
    try (FileChannel dir = FileChannel.open(folder, StandardOpenOption.READ)) {
      dir.force(true);
      return true;
    } catch (IOException | UnsupportedOperationException e) {
      return false;
    }
  }

  /**
   * Runs the re-key and crashes after {@code crashAfter}.
   *
   * @param oldKey null for a plain book
   * @param newKey null to remove encryption
   * @param newKeys null exactly when {@code newKey} is
   * @throws AssertionError if the step was never reached (no crash happened)
   */
  public static void runAndCrashAfter(
      Path book, byte[] oldKey, byte[] newKey, KeyFile newKeys, Log log, Rekey.Step crashAfter) {
    try {
      Rekey.run(
          book,
          oldKey,
          newKey,
          newKeys,
          log,
          step -> {
            if (step == crashAfter) {
              throw new Crash();
            }
          });
    } catch (Crash expected) {
      return;
    }
    throw new AssertionError("the re-key finished without reaching " + crashAfter);
  }
}
