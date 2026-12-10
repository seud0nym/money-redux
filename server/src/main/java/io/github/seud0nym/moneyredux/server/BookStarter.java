package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.BookException;
import io.github.seud0nym.moneyredux.server.book.Users;
import io.github.seud0nym.moneyredux.server.log.Code;
import io.github.seud0nym.moneyredux.server.log.Field;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/**
 * Opens the configured book at startup, or creates it when the file does not exist yet, and makes
 * sure it has its user.
 */
public final class BookStarter {

  private BookStarter() {}

  /** {@link #openConfigured(Config, Log, Locale)} with this machine's default locale. */
  public static Book openConfigured(Config config, Log log) {
    return openConfigured(config, log, Locale.getDefault());
  }

  /**
   * Opens {@link Config#bookFile()}, or creates it (and its folder) if absent, then ensures the
   * {@link Users#LOCAL} user and its settings (decision D17: v0.1 has no login, so every book has
   * that one user). Failures are logged with their reason, never a path or message.
   *
   * @param locale the defaults for the user's settings if this call makes them; an existing user's
   *     settings are left as they are
   * @throws BookException the reason it could not be opened, created or given its user
   */
  public static Book openConfigured(Config config, Log log, Locale locale) {
    Book book = open(config, log);
    try {
      Users.ensure(book.dsl(), Users.LOCAL, Users.LOCAL, locale.toLanguageTag());
      return book;
    } catch (BookException e) {
      log.event(Code.BOOK_FAILED)
          .with(Field.BOOK_REASON, e.reason())
          .with(Field.EXCEPTION, e)
          .emit();
      try {
        book.close();
      } catch (BookException closing) {
        // Logged by Book; the user failure is the one reported.
      }
      throw e;
    }
  }

  private static Book open(Config config, Log log) {
    Path file = config.bookFile();
    if (Files.exists(file)) {
      return Book.open(file, log);
    }
    try {
      Path parent = file.toAbsolutePath().getParent();
      if (parent != null) {
        Files.createDirectories(parent);
      }
    } catch (IOException | RuntimeException e) {
      // Not reported here: Book.create fails on the same path and logs it with its reason.
    }
    return Book.create(file, log);
  }
}
