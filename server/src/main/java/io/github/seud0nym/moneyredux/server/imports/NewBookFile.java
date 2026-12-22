package io.github.seud0nym.moneyredux.server.imports;

import io.github.seud0nym.moneyredux.server.book.Book;

/**
 * The book file an import makes when there is no book yet (docs/schema-design.md D18.10). The run
 * calls {@link #create} only once the Money file has been read, which proves its password; {@link
 * #keep} once the import has committed; and {@link #close} always, last. A run that fails before
 * {@link #keep} leaves no book and no key file.
 */
public interface NewBookFile extends AutoCloseable {

  /** Makes the book file, encrypted from its first byte or plain, and returns the open book. */
  Book create();

  /** The import has committed into the book: it is served from now on, and never deleted. */
  void keep();

  /** Ends the run: a book that was not kept is deleted, and the secrets held for it are zeroed. */
  @Override
  void close();
}
