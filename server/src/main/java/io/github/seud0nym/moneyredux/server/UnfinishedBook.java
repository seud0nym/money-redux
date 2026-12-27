package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.common.fs.OwnerOnly;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.BookLock;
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
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * The folder of a further book, {@code books/<id>/}, while the book is made (docs/architecture.md,
 * Several books). It is made just before the first file in it, with an empty file {@link #MARKER}
 * that stays until the book has its name and base currency. Whatever a setup made beside that file
 * was abandoned or interrupted, and is deleted: at once when the setup is given up, else by the
 * next start. An encrypted book could not be looked into to tell.
 *
 * <p>The file is then renamed {@link #FINISHED}, and goes once the list of books, with the book in
 * it, is on disk. If that cannot be written, the next start finds the book by that file.
 */
final class UnfinishedBook {

  static final String MARKER = "setup-unfinished";
  static final String FINISHED = "setup-finished";

  /** Of the book, or of one that a restore over it kept ({@code .replaced-}). */
  private static final String OWN_BOOK =
      Pattern.quote(Config.DEFAULT_BOOK_FILE) + "(\\.replaced-\\d{8}T\\d{9}Z)?";

  /**
   * The names of what a setup, an import or a restore makes: the book, its logs, its key file with
   * the copies and marks beside that, and unfinished copies. Not its lock file, which is deleted
   * once it is let go, nor a book set aside by a restore, which the app never deletes.
   */
  private static final Pattern OWN_FILE =
      Pattern.compile(
          OWN_BOOK
              + "(-wal|-shm|-journal|\\.keys(\\.(tmp|new|unsaved|unused(\\.\\d+)?))?)?"
              + "|"
              + Pattern.quote(Config.DEFAULT_BOOK_FILE)
              + "(\\.rekey(-wal|-shm|-journal)?|\\.kept\\.tmp)");

  private enum Stage {
    /** No marker: nothing is made yet, or the book is an ordinary one. */
    NONE,
    /** The folder is ours, and has {@link #MARKER}. */
    MAKING,
    /** It has {@link #FINISHED}. */
    UNLISTED
  }

  private final Path file;
  private final Log log;

  /** Guarded by this. */
  private Stage stage = Stage.NONE;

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
    if (stage != Stage.NONE) {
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
    stage = Stage.MAKING;
  }

  /**
   * The book is made, so nothing deletes it from now on.
   *
   * @return false if that could not be noted, which is logged and must be tried again
   */
  synchronized boolean finish() {
    if (stage == Stage.MAKING) {
      try {
        Path marker = file.resolveSibling(MARKER);
        if (Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) {
          Files.move(marker, file.resolveSibling(FINISHED), StandardCopyOption.ATOMIC_MOVE);
        }
        KeyFile.syncFolder(file);
        stage = Stage.UNLISTED;
      } catch (IOException | RuntimeException e) {
        cleanupFailed(log, e);
      }
    }
    return stage != Stage.MAKING;
  }

  /** The list on disk has the finished book. A marker that cannot be deleted now does no harm. */
  synchronized void listed() {
    if (stage == Stage.UNLISTED) {
      try {
        Files.deleteIfExists(file.resolveSibling(FINISHED));
      } catch (IOException | RuntimeException e) {
        cleanupFailed(log, e);
      }
      stage = Stage.NONE;
    }
  }

  /** The setup was given up, and the book is closed: deletes what it made. */
  synchronized void discard() {
    if (stage == Stage.MAKING) {
      delete(file, log);
      stage = Stage.NONE;
    }
  }

  /** Whether the book in this folder was not finished; not to be asked of one being made. */
  static boolean isUnfinished(Path folder) {
    return Files.isRegularFile(folder.resolve(MARKER), LinkOption.NOFOLLOW_LINKS);
  }

  /** Whether the book in this folder was finished, but perhaps not listed. */
  static boolean isFinished(Path folder) {
    return Files.isRegularFile(folder.resolve(FINISHED), LinkOption.NOFOLLOW_LINKS);
  }

  /**
   * At start, once the list is on disk: deletes what setups that did not finish left in the folder
   * for further books, and the markers of the books that the list has. Never fails; what cannot be
   * deleted is logged, and tried again by the next start.
   *
   * @param isListed whether the list has the book with this file
   */
  static void deleteLeftovers(Path books, Predicate<Path> isListed, Log log) {
    int deleted = 0;
    for (Path folder : foldersIn(books, log)) {
      Path file = folder.resolve(Config.DEFAULT_BOOK_FILE);
      try {
        if (isListed.test(file)) {
          Files.deleteIfExists(folder.resolve(MARKER));
          Files.deleteIfExists(folder.resolve(FINISHED));
        } else if (isUnfinished(folder) && delete(file, log)) {
          deleted++;
        }
      } catch (IOException | RuntimeException e) {
        cleanupFailed(log, e);
      }
    }
    if (deleted > 0) {
      log.event(Code.BOOKS_UNFINISHED_DELETED).with(Field.COUNT, deleted).emit();
    }
  }

  /** The folders that have a name the app gives them; never a link. */
  static List<Path> foldersIn(Path books, Log log) {
    List<Path> folders = new ArrayList<>();
    try (DirectoryStream<Path> entries = Files.newDirectoryStream(books)) {
      for (Path entry : entries) {
        if (Uid.isValid(entry.getFileName().toString())
            && Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) {
          folders.add(entry);
        }
      }
    } catch (IOException | RuntimeException e) {
      cleanupFailed(log, e);
    }
    return folders;
  }

  /**
   * Deletes the files that a setup makes, then the marker, then the folder if nothing else is in
   * it. Nothing if another app has the book open, as one that was given its file can.
   *
   * @return false if something is left to delete, which is logged
   */
  private static boolean delete(Path file, Log log) {
    Path folder = file.getParent();
    try {
      try (BookLock _ = BookLock.acquire(file, log)) {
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
      }
      Files.deleteIfExists(BookLock.pathFor(file));
      // Last, so that the next start goes on with what could not be deleted now.
      Files.deleteIfExists(folder.resolve(MARKER));
      try {
        Files.delete(folder);
      } catch (DirectoryNotEmptyException e) {
        // What is in it is not the app's to delete.
      }
      return true;
    } catch (IOException | RuntimeException e) {
      cleanupFailed(log, e);
      return false;
    }
  }

  private static boolean isMadeBySetup(String name) {
    return OWN_FILE.matcher(name).matches() || Book.isTemporaryName(name);
  }

  private static void cleanupFailed(Log log, Exception e) {
    log.event(Code.BOOK_CLEANUP_FAILED).with(Field.EXCEPTION, e).emit();
  }
}
