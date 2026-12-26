package io.github.seud0nym.moneyredux.server;

/** Where the served book stands (docs/schema-design.md D18.4, D18.9). */
public enum BookState {
  /** No book file yet: the first screen sets one up. */
  NO_BOOK,
  /** An encrypted book, not open: the unlock screen asks for its password. */
  LOCKED,
  /**
   * A file is at the book's place that is damaged or no book at all, so it cannot be opened: the
   * screen offers to restore a backup in its place (D13).
   */
  DAMAGED,
  /** The book is open and its routes are served. */
  UNLOCKED,
  /** The book is being copied under a new key (D18.6): its routes wait. */
  REKEYING,
  /**
   * The app does not have the book open (docs/architecture.md, Several books): in standalone it was
   * closed or another is open, and a server could not open it. The screen shows the list of books.
   */
  CLOSED
}
