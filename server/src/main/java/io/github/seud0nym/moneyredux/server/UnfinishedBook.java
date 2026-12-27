package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.common.fs.OwnerOnly;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.KeyFile;
import io.github.seud0nym.moneyredux.server.book.Uid;
import io.github.seud0nym.moneyredux.server.log.Code;
import io.github.seud0nym.moneyredux.server.log.Field;
import java.io.IOException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/**
 * The folder of a further book, {@code books/<id>/}, while the book is made (docs/architecture.md,
 * Several books). It is made just before the first file in it, with an empty file {@link #MARKER}
 * that stays until the book is finished: it has its name and base currency, and is in the list.
 * Whatever is beside that file is what an abandoned or interrupted setup left, and is deleted: at
 * once when the setup is given up, else by the next start. An encrypted book could not be looked
 * into to tell.
 */
final class UnfinishedBook {

  static final String MARKER = "setup-unfinished";

  private final Path file;
  private final Log log;

  /** Guarded by this: the folder is ours, and has the marker. */
  private boolean begun;

  /**
   * @param file where the book will be, in a folder that does not exist yet
   */
  UnfinishedBook(Path file, Log log) {
    this.file = file;
    this.log = log;
  }

  /**
   * Makes the folder, owner-only, unless it was made here before.
   *
   * @throws IOException also if there is something at its place already, which is left alone
   */
  synchronized void begin() throws IOException {
    if (begun) {
      return;
    }
    Path folder = file.getParent();
    OwnerOnly.createDirectory(folder);
    try {
      OwnerOnly.createFile(folder.resolve(MARKER));
    } catch (IOException | RuntimeException e) {
      try {
        Files.deleteIfExists(folder.resolve(MARKER));
        Files.delete(folder);
      } catch (IOException | RuntimeException suppressed) {
        e.addSuppressed(suppressed);
      }
      throw e;
    }
    begun = true;
  }

  /**
   * The book is made, so nothing deletes it from now on.
   *
   * @return false if the marker could not be deleted, which is logged and must be tried again
   */
  synchronized boolean finish() {
    if (begun) {
      try {
        Files.deleteIfExists(file.resolveSibling(MARKER));
        KeyFile.syncFolder(file);
        begun = false;
      } catch (IOException | RuntimeException e) {
        cleanupFailed(log, e);
      }
    }
    return !begun;
  }

  /** The setup was given up, and the book is closed: deletes what it made. */
  synchronized void discard() {
    if (begun) {
      delete(file.getParent(), log);
      begun = false;
    }
  }

  /**
   * At start: deletes what setups that did not finish left in the folder for further books. Never
   * fails; what cannot be deleted is logged, and tried again by the next start.
   *
   * @param isListed whether the list has the book with this file: it was finished
   */
  static void deleteLeftovers(Path books, Predicate<Path> isListed, Log log) {
    List<Path> folders = new ArrayList<>();
    try (DirectoryStream<Path> entries = Files.newDirectoryStream(books)) {
      for (Path entry : entries) {
        // Only folders the app names, and never through a link.
        if (Uid.isValid(entry.getFileName().toString())
            && Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) {
          folders.add(entry);
        }
      }
    } catch (IOException | RuntimeException e) {
      cleanupFailed(log, e);
    }
    int deleted = 0;
    for (Path folder : folders) {
      Path marker = folder.resolve(MARKER);
      boolean marked = Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS);
      try {
        if (isListed.test(folder.resolve(Config.DEFAULT_BOOK_FILE))) {
          if (marked) {
            Files.delete(marker);
          }
        } else if (marked) {
          delete(folder, log);
          deleted++;
        } else {
          // One that stopped between making the folder and marking it.
          deleteIfEmpty(folder);
        }
      } catch (IOException | RuntimeException e) {
        cleanupFailed(log, e);
      }
    }
    if (deleted > 0) {
      log.event(Code.BOOKS_UNFINISHED_DELETED).with(Field.COUNT, deleted).emit();
    }
  }

  /** The files that a setup makes, then the marker, then the folder if nothing else is in it. */
  private static void delete(Path folder, Log log) {
    try {
      List<Path> own = new ArrayList<>();
      try (DirectoryStream<Path> entries = Files.newDirectoryStream(folder)) {
        for (Path entry : entries) {
          if (isMadeBySetup(entry.getFileName().toString())
              && Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
            own.add(entry);
          }
        }
      }
      for (Path entry : own) {
        Files.deleteIfExists(entry);
      }
      // Last, so that the next start goes on with what could not be deleted now.
      Files.deleteIfExists(folder.resolve(MARKER));
      deleteIfEmpty(folder);
    } catch (IOException | RuntimeException e) {
      cleanupFailed(log, e);
    }
  }

  /** The book, or a file named after it: its logs, key file, lock file and unfinished copies. */
  private static boolean isMadeBySetup(String name) {
    return name.equals(Config.DEFAULT_BOOK_FILE)
        || name.startsWith(Config.DEFAULT_BOOK_FILE + ".")
        || name.startsWith(Config.DEFAULT_BOOK_FILE + "-")
        || Book.isTemporaryName(name);
  }

  private static void deleteIfEmpty(Path folder) throws IOException {
    try {
      Files.delete(folder);
    } catch (DirectoryNotEmptyException e) {
      // What is in it is not the app's to delete.
    }
  }

  private static void cleanupFailed(Log log, Exception e) {
    log.event(Code.BOOK_CLEANUP_FAILED).with(Field.EXCEPTION, e).emit();
  }
}
