package io.github.seud0nym.moneyredux.server.standalone;

import java.io.IOException;
import java.nio.file.Path;

/**
 * Asks the user for a file or a folder on this PC with the system's own dialog, which the app shows
 * itself: a browser's dialog gives a page a copy of a file, never its place (docs/architecture.md,
 * Several books). Standalone only: elsewhere the user does not sit at this machine.
 */
public interface FileDialog {

  /** What is asked for. */
  enum Kind {
    /** An existing book. */
    BOOK,
    /** An existing folder. */
    FOLDER
  }

  /**
   * Shows the dialog and waits for the answer, however long that takes.
   *
   * @return the absolute path chosen; null if the user cancelled
   * @throws IOException if there is no dialog to show, or it failed; without a message
   */
  Path ask(Kind kind) throws IOException;

  /**
   * Closes a dialog that is open, as if cancelled. May be called at any time, and again: one that
   * is still on its way has no window to close yet. Does not wait for it to be gone.
   */
  default void dismiss() {}

  /** What a book's file is named, which a dialog shows first. */
  String BOOK_PATTERN = "*.sqlite";
}
