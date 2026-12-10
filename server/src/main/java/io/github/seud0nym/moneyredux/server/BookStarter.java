package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.BookException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** Opens the configured book at startup, or creates it when the file does not exist yet. */
public final class BookStarter {

  private BookStarter() {}

  /**
   * Opens {@link Config#bookFile()}, or creates it (and its folder) if absent. Failures are logged
   * by {@link Book} with their reason, never a path or message.
   *
   * @throws BookException the reason it could not be opened or created
   */
  public static Book openConfigured(Config config, Log log) {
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
