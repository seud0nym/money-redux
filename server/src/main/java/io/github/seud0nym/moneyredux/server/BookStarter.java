package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.common.fs.OwnerOnly;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.BookException;
import io.github.seud0nym.moneyredux.server.book.KeyFile;
import io.github.seud0nym.moneyredux.server.book.Users;
import io.github.seud0nym.moneyredux.server.log.Code;
import io.github.seud0nym.moneyredux.server.log.Field;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Locale;
import java.util.Set;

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

  /**
   * Logs {@code book.location_shared} if group or others can write to the book's folder (they could
   * replace the book or its WAL) or read the book file or its key file (D18.2). Nothing is changed
   * or refused: the folder may be a shared location the user chose. Skipped where there are no
   * POSIX permissions.
   */
  private static void warnIfShared(Path file, Log log) {
    try {
      Path abs = file.toAbsolutePath();
      Path parent = abs.getParent();
      boolean shared = false;
      if (parent != null && posix(parent)) {
        Set<PosixFilePermission> dir = Files.getPosixFilePermissions(parent);
        shared |= dir.contains(PosixFilePermission.GROUP_WRITE);
        shared |= dir.contains(PosixFilePermission.OTHERS_WRITE);
      }
      if (Files.exists(abs)) {
        // The book may be a link: whoever can write to the real folder can replace the real file.
        Path real = abs.toRealPath().getParent();
        if (real != null && !real.equals(parent) && posix(real)) {
          Set<PosixFilePermission> dir = Files.getPosixFilePermissions(real);
          shared |= dir.contains(PosixFilePermission.GROUP_WRITE);
          shared |= dir.contains(PosixFilePermission.OTHERS_WRITE);
        }
      }
      // The book, and its key file if it has one: its wraps allow guessing the password offline.
      for (Path f : new Path[] {abs, KeyFile.pathFor(abs)}) {
        if (Files.exists(f) && posix(f)) {
          for (PosixFilePermission p : Files.getPosixFilePermissions(f)) {
            shared |= p.name().startsWith("GROUP_") || p.name().startsWith("OTHERS_");
          }
        }
      }
      if (shared) {
        log.event(Code.BOOK_LOCATION_SHARED).emit();
      }
    } catch (IOException | RuntimeException e) {
      // A check that cannot be made must not stop the start; Book reports any real failure.
    }
  }

  private static boolean posix(Path p) {
    return p.getFileSystem().supportedFileAttributeViews().contains("posix");
  }

  private static Book open(Config config, Log log) {
    Path file = config.bookFile();
    // A key file's temporary copy, left by a write that did not finish (D18.2).
    KeyFile.deleteLeftover(file, log);
    if (Files.exists(file)) {
      warnIfShared(file, log);
      return Book.open(file, log);
    }
    try {
      Path parent = file.toAbsolutePath().getParent();
      if (parent != null) {
        if (Files.isDirectory(parent)) {
          // Not ours to change: only reported.
          warnIfShared(file, log);
        } else {
          // Every folder made for the book is owner-only from the moment it exists.
          if (posix(parent)) {
            OwnerOnly.createDirectories(parent);
          } else {
            // Windows: the inherited ACL applies; no ACL is rewritten.
            Files.createDirectories(parent);
          }
        }
      }
    } catch (IOException | RuntimeException e) {
      // Not reported here: Book.create fails on the same path and logs it with its reason.
    }
    return Book.create(file, log);
  }
}
