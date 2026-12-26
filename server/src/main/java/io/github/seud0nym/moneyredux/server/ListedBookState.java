package io.github.seud0nym.moneyredux.server;

/** Where a book in the list of books stands ({@link BooksHandler}). */
public enum ListedBookState {
  /** The app has it open. */
  OPEN,
  /** The app is copying it under a new key (docs/schema-design.md D18.6). */
  REKEYING,
  /** Encrypted, and not open: it needs its password. */
  LOCKED,
  /** Not encrypted, and not open. */
  CLOSED,
  /** The file is damaged or no book at all. */
  DAMAGED,
  /** There is no file where the book was. */
  MISSING,
  /** There is a file, but the app could not read or open it; the log says why. */
  UNREADABLE,
  /** Another app has it open. */
  IN_USE,
  /** On a server: it is outside the data folder and {@code book-file} does not name it. */
  NOT_SERVED,
  /** There is no book yet at the place {@code book-file} names: setup makes it. */
  NOT_MADE
}
