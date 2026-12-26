package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.common.log.Log;
import java.util.Locale;

/** Starts the book that {@code book-file} names, as the app does, for tests of a single book. */
public final class OneBook {

  private OneBook() {}

  public static BookHolder start(Config config, Log log) {
    return start(config, log, Locale.getDefault());
  }

  static BookHolder start(Config config, Log log, Locale locale) {
    return start(config, log, locale, new UnlockThrottle());
  }

  /**
   * The caller closes the holder. A server also opens the other books on the list, such as one that
   * the test started before: they are closed here, as Windows does not delete an open file.
   */
  static BookHolder start(Config config, Log log, Locale locale, UnlockThrottle throttle) {
    Books books = Books.start(config, log, locale, () -> throttle);
    ServedBook book = books.configured();
    books.holders().stream().filter(h -> h != book.holderOrNull()).forEach(BookHolder::close);
    if (book.failure() != null) {
      throw book.failure();
    }
    return book.holder();
  }
}
