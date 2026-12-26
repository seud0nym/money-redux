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

  /** The caller closes the holder, which is all that this opens unless the list has other books. */
  static BookHolder start(Config config, Log log, Locale locale, UnlockThrottle throttle) {
    ServedBook book = Books.start(config, log, locale, () -> throttle).configured();
    if (book.failure() != null) {
      throw book.failure();
    }
    return book.holder();
  }
}
