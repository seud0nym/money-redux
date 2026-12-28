package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.common.fs.OwnerOnly;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.BookException;
import io.github.seud0nym.moneyredux.server.book.BookFiles;
import io.github.seud0nym.moneyredux.server.book.BookKeyException;
import io.github.seud0nym.moneyredux.server.book.BookLock;
import io.github.seud0nym.moneyredux.server.book.KeyFile;
import io.github.seud0nym.moneyredux.server.book.MachineKey;
import io.github.seud0nym.moneyredux.server.book.Rekey;
import io.github.seud0nym.moneyredux.server.book.Users;
import io.github.seud0nym.moneyredux.server.imports.Extractor;
import io.github.seud0nym.moneyredux.server.imports.ImportService;
import io.github.seud0nym.moneyredux.server.imports.ImportTurn;
import io.github.seud0nym.moneyredux.server.log.Code;
import io.github.seud0nym.moneyredux.server.log.Field;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Opens a book at its place (docs/schema-design.md D18.4, D18.9) and returns the {@link BookHolder}
 * that serves it. It never makes a book: with no file the holder is {@code NO_BOOK}, and setup
 * makes it, encrypted from its first byte or plain. A plain book is opened at once and given its
 * user; an encrypted one starts {@code LOCKED} and is opened at unlock, or at once with the machine
 * key in server mode when {@code book-key-file} is set (D18.5). A plain book that is damaged, or a
 * file that is no book, starts {@code DAMAGED}, so that there is a screen to restore a backup from
 * (D13). {@link Books} says which books are opened.
 */
final class BookStarter {

  private BookStarter() {}

  /**
   * What a book is opened with.
   *
   * @param id its id in the list of books, or the one it will have
   * @param locale the defaults for the user's settings when they are made (now, or at unlock or
   *     setup); an existing user's settings are left as they are
   * @param extractor reads a Money file, for an import
   * @param turn shared by the books, so that one import runs at a time
   */
  record Place(
      String id,
      Path file,
      Locale locale,
      UnlockThrottle throttle,
      Extractor extractor,
      ImportTurn turn) {}

  /**
   * Looks at the book's file: absent, the holder is {@code NO_BOOK}; encrypted, {@code LOCKED},
   * unless the machine key in {@link Config#bookKeyFile()} unlocks it (the caller first makes
   * {@link MachineKeyFile#check}'s checks); plain, it is opened, migrated and given the {@link
   * Users#LOCAL} user (decision D17), then {@code UNLOCKED}, or {@code DAMAGED} if that shows that
   * it is ({@link Book#damaged}). Failures are logged with their reason, never a path or message.
   * The holder keeps the book's {@link BookLock} until it is closed.
   *
   * @throws BookException {@code IN_USE} if another app is running on the book, {@code LOCK_FAILED}
   *     if it cannot be locked, or, unless the book is damaged, the reason a plain book could not
   *     be opened or given its user, or the file could not be read
   * @throws IllegalStateException if the book file would be inside the import temp folder
   */
  static BookHolder start(Config config, Place place, Log log) {
    Path file = place.file();
    // Refused before anything is written beside the book.
    ImportStarter.check(config.dataDir(), file);
    // Before any cleanup: what it would remove may be a running app's write in progress. With no
    // folder there is no book, and none is made: nothing beside it is touched, even if another app
    // makes it meanwhile, and the holder locks when it makes the folder.
    Path parent = file.toAbsolutePath().getParent();
    BookLock lock = parent != null && Files.isDirectory(parent) ? lock(file, log) : null;
    try {
      BookHolder holder = start(config, place, log, lock != null);
      holder.machineKeyFrom(() -> MachineKeyFile.checkAndRead(config, log));
      if (lock != null) {
        holder.holdUntilClosed(lock);
      }
      return holder;
    } catch (Throwable e) {
      if (lock != null) {
        lock.close();
      }
      throw e;
    }
  }

  /**
   * For {@link BookHolder#delete} only: takes the lock of a book that the app does not have open,
   * without opening it. It need not be one that can be: it may be damaged, made by a newer version
   * of the app, or gone.
   *
   * @throws BookException {@code IN_USE} or {@code LOCK_FAILED}, or why the file could not be read:
   *     already logged
   */
  static BookHolder toDelete(Path file, UnlockThrottle throttle, Log log) {
    BookLock lock = Files.isDirectory(file.toAbsolutePath().getParent()) ? lock(file, log) : null;
    try {
      if (lock != null) {
        // Its key file is then the one that opens it (D18.6).
        Rekey.recover(file, log);
      }
      boolean encrypted;
      try {
        encrypted = BookFiles.needPassword(file, log);
      } catch (BookException e) {
        throw failed(log, e);
      }
      BookHolder holder =
          new BookHolder(
              file, log, Locale.ROOT, null, null, throttle, BookState.LOCKED, encrypted, null);
      if (lock != null) {
        holder.holdUntilClosed(lock);
      }
      return holder;
    } catch (Throwable e) {
      if (lock != null) {
        lock.close();
      }
      throw e;
    }
  }

  /**
   * Takes the book's lock, in a folder that exists.
   *
   * @throws BookException {@code IN_USE} or {@code LOCK_FAILED}, already logged
   */
  static BookLock lock(Path file, Log log) {
    try {
      return BookLock.acquire(file, log);
    } catch (BookException e) {
      throw failed(log, e);
    }
  }

  private static BookHolder start(Config config, Place place, Log log, boolean haveLock) {
    Path file = place.file();
    Locale locale = place.locale();
    UnlockThrottle throttle = place.throttle();
    if (haveLock) {
      // What a re-key interrupted by a crash left: removed, or finished, so the book opens (D18.6).
      Rekey.recover(file, log);
      // A key file's temporary copy, left by a write that did not finish (D18.2).
      KeyFile.deleteLeftover(file, log);
    }
    Path spool = ImportStarter.spoolDir(config.dataDir(), place.id());
    Function<Book, ImportService> imports =
        b ->
            ImportStarter.open(
                config.dataDir(), file, place.id(), b, place.extractor(), place.turn(), log);
    // Not following a link: a link whose target is missing is not a vacant path, and setup could
    // not make the book there. Reading it below reports it.
    if (!haveLock || !Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
      warnIfShared(file, log);
      return new BookHolder(
          file, log, locale, imports, spool, throttle, BookState.NO_BOOK, false, null);
    }
    warnIfShared(file, log);
    Supplier<BookHolder> damaged =
        () ->
            new BookHolder(
                file, log, locale, imports, spool, throttle, BookState.DAMAGED, false, null);
    boolean encrypted;
    try {
      encrypted = Book.encryptedOnDisk(file);
    } catch (BookException e) {
      failed(log, e);
      if (Book.damaged(file, e)) {
        return damaged.get();
      }
      throw e;
    }
    if (encrypted) {
      BookHolder locked =
          new BookHolder(file, log, locale, imports, spool, throttle, BookState.LOCKED, true, null);
      if (config.bookKeyFile() != null) {
        unlockWithMachineKey(locked, config.bookKeyFile(), log);
      }
      return locked;
    }
    Book book;
    try {
      book = Book.open(file, log);
    } catch (BookException e) {
      // Logged by Book with its reason.
      if (Book.damaged(file, e)) {
        return damaged.get();
      }
      throw e;
    }
    try {
      Users.ensure(book.dsl(), Users.LOCAL, Users.LOCAL, locale.toLanguageTag());
      return new BookHolder(
          file, log, locale, imports, spool, throttle, BookState.UNLOCKED, false, book);
    } catch (RuntimeException e) {
      if (e instanceof BookException b) {
        failed(log, b);
      }
      // Logged by Book if it fails; the first failure is the one reported.
      book.closeForGood();
      if (e instanceof BookException b && Book.damaged(file, b)) {
        return damaged.get();
      }
      throw e;
    }
  }

  /**
   * Server mode with {@code book-key-file}: reads the machine key (the caller has already made
   * {@link MachineKeyFile#check}'s checks), unlocks the book with it, and zeroes it. If it cannot
   * be read or does not unwrap, the reason is logged ({@code book.unlock_failed}) and the book
   * stays locked: browser unlock still works.
   */
  private static void unlockWithMachineKey(BookHolder holder, Path keyFile, Log log) {
    byte[] machineKey;
    try {
      machineKey = MachineKey.read(keyFile, log);
    } catch (BookKeyException e) {
      // Logged by MachineKey with its reason.
      return;
    }
    try {
      holder.unlockWithMachineKey(machineKey);
    } finally {
      Arrays.fill(machineKey, (byte) 0);
    }
  }

  private static BookException failed(Log log, BookException e) {
    log.event(Code.BOOK_FAILED).with(Field.BOOK_REASON, e.reason()).with(Field.EXCEPTION, e).emit();
    return e;
  }

  /**
   * Before setup makes the book: its folder, owner-only from the moment it exists if it is made
   * here, or reported if group or others can write to an existing one. A failure is not reported
   * here: making the book fails on the same path and logs it with its reason.
   */
  static void prepareFolder(Path file, Log log) {
    try {
      Path parent = file.toAbsolutePath().getParent();
      if (parent == null) {
        return;
      }
      if (Files.isDirectory(parent)) {
        // Not ours to change: only reported.
        warnIfShared(file, log);
      } else if (posix(parent)) {
        // Every folder made for the book is owner-only from the moment it exists.
        OwnerOnly.createDirectories(parent);
      } else {
        // Windows: the inherited ACL applies; no ACL is rewritten.
        Files.createDirectories(parent);
      }
    } catch (IOException | RuntimeException e) {
      // Reported by the create that follows.
    }
  }

  /**
   * Logs {@code book.location_shared} if group or others can write to the book's folder (they could
   * replace the book or its WAL) or read the book file or its key file (D18.2). Nothing is changed
   * or refused: the folder may be a shared location the user chose. Skipped where there are no
   * POSIX permissions, and for a folder that does not exist yet.
   */
  private static void warnIfShared(Path file, Log log) {
    try {
      Path abs = file.toAbsolutePath();
      Path parent = abs.getParent();
      boolean shared = false;
      if (parent != null && Files.isDirectory(parent) && posix(parent)) {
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
}
