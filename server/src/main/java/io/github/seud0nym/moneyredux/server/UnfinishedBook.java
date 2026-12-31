package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.db.Tables.BOOK;

import io.github.seud0nym.moneyredux.common.fs.OwnerOnly;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.BookException;
import io.github.seud0nym.moneyredux.server.book.BookFiles;
import io.github.seud0nym.moneyredux.server.book.BookLock;
import io.github.seud0nym.moneyredux.server.book.KeyFile;
import io.github.seud0nym.moneyredux.server.book.ReadOnlyFile;
import io.github.seud0nym.moneyredux.server.book.Uid;
import io.github.seud0nym.moneyredux.server.log.Code;
import io.github.seud0nym.moneyredux.server.log.Field;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import org.jooq.SQLDialect;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;

/**
 * The folder of a further book, {@code books/<id>/} or, in standalone, one of its own in a folder
 * the user chose, while the book is made (docs/architecture.md, Several books). It is made just
 * before the first file in it, with an empty file {@link #MARKER} that stays until the book gets
 * its name and base currency. Whatever a setup made beside that file was abandoned or interrupted,
 * and is deleted: at once when the setup is given up, else by the next start. An encrypted book
 * could not be looked into to tell.
 *
 * <p>Just before the write that finishes the book, the file is renamed {@link #FINISHED}; if it
 * cannot be, the book is not finished either. So a finished book never has {@link #MARKER}, and a
 * crash between the two is told by the book, or, if it is encrypted, taken for a finished one. The
 * file goes once the list of books, with the book in it, is on disk. If that cannot be written, the
 * next start finds the book by that file.
 *
 * <p>A start only looks into {@code books/} by itself: a folder elsewhere is noted in the list of
 * books, before it is made and until it is gone or its book is listed ({@link Elsewhere}). The
 * drive there can be another one by then, or the folder be put back from a copy: so {@link #MARKER}
 * holds the id of the note, and nothing is deleted or listed without it ({@link #markOf}).
 */
final class UnfinishedBook {

  static final String MARKER = "setup-unfinished";
  static final String FINISHED = "setup-finished";

  /**
   * The names of what a setup, an import or a restore makes: what goes with a book ({@link
   * BookFiles#namesOf}), and a key file of an earlier try, set aside. Not its lock file, which is
   * deleted once it is let go.
   */
  private static final Predicate<String> OWN_FILE =
      BookFiles.namesOf(Config.DEFAULT_BOOK_FILE)
          .or(
              Pattern.compile(
                      "("
                          + Pattern.quote(Config.DEFAULT_BOOK_FILE)
                          + ")(\\.replaced-\\d{8}T\\d{9}Z)?\\.keys\\.unused(\\.\\d+)?")
                  .asMatchPredicate());

  /** For a folder that is not in {@code books/}: the note by which the next start finds it. */
  interface Elsewhere {
    /** The note's id. */
    String id();

    /**
     * @throws BookListException it could not be written: already logged
     */
    void begin();

    /** The folder is gone, or was not made. */
    void done();
  }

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

  /** Null in {@code books/}. */
  private final Elsewhere elsewhere;

  /** Guarded by this. */
  private Stage stage = Stage.NONE;

  /**
   * @param file where the book will be, in a folder that does not exist yet
   */
  UnfinishedBook(Path file, Log log) {
    this(file, log, null);
  }

  /** As above, for a folder that is not in {@code books/}. */
  UnfinishedBook(Path file, Log log, Elsewhere elsewhere) {
    this.file = file;
    this.log = log;
    this.elsewhere = elsewhere;
  }

  /**
   * Makes the folder, unless it was made here before: owner-only, but for one in a folder the user
   * chose on Windows, which has the permissions of that folder.
   *
   * @throws IOException also if there is something at its place already, which is left alone
   */
  synchronized void begin() throws IOException {
    if (stage != Stage.NONE) {
      return;
    }
    if (elsewhere == null) {
      OwnerOnly.createDirectory(file.getParent());
      mark(OwnerOnly::createFile);
    } else {
      elsewhere.begin();
      try {
        createIn(file.getParent());
        mark(marker -> writeId(marker, elsewhere.id()));
      } catch (IOException | RuntimeException e) {
        elsewhere.done();
        throw e;
      }
    }
    stage = Stage.MAKING;
  }

  /**
   * Unlike {@link OwnerOnly}, changes no permissions: a drive such as a USB stick may have none,
   * and on Windows what the user chose for the folder applies, as for a {@code book-file}.
   */
  private static void createIn(Path folder) throws IOException {
    if (folder.getFileSystem().supportedFileAttributeViews().contains("posix")) {
      Files.createDirectory(
          folder,
          PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    } else {
      Files.createDirectory(folder);
    }
  }

  @FunctionalInterface
  private interface Creator {
    void create(Path file) throws IOException;
  }

  /** On disk before the first file of the book, which is not deleted without it. */
  private static void writeId(Path marker, String id) throws IOException {
    try (FileChannel out =
        FileChannel.open(marker, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
      ByteBuffer bytes = ByteBuffer.wrap(id.getBytes(StandardCharsets.US_ASCII));
      while (bytes.hasRemaining()) {
        out.write(bytes);
      }
      out.force(true);
    }
    KeyFile.syncFolder(marker);
  }

  /** Makes the marker in the folder just made, or takes that away again. */
  private void mark(Creator creator) throws IOException {
    Path folder = file.getParent();
    try {
      creator.create(folder.resolve(MARKER));
    } catch (IOException | RuntimeException e) {
      try {
        Files.deleteIfExists(folder.resolve(MARKER));
        Files.delete(folder);
      } catch (IOException | RuntimeException suppressed) {
        e.addSuppressed(suppressed);
      }
      throw e;
    }
  }

  /**
   * Before the write that finishes the book: nothing deletes it from now on. Nothing to do if that
   * is noted already.
   *
   * @return false if that could not be noted, which is logged: the book must not be finished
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

  /** The write after {@link #finish} failed: the book is to be deleted again if it is given up. */
  synchronized void notFinished() {
    if (stage == Stage.UNLISTED) {
      try {
        Files.move(
            file.resolveSibling(FINISHED),
            file.resolveSibling(MARKER),
            StandardCopyOption.ATOMIC_MOVE);
        stage = Stage.MAKING;
      } catch (IOException | RuntimeException e) {
        // The next start then takes it in unless it can tell.
        cleanupFailed(log, e);
      }
    }
  }

  /**
   * The list on disk has the finished book. A marker that cannot be deleted now does no harm.
   *
   * @return whether that is news
   */
  synchronized boolean listed() {
    if (stage != Stage.UNLISTED) {
      return false;
    }
    try {
      Files.deleteIfExists(file.resolveSibling(FINISHED));
    } catch (IOException | RuntimeException e) {
      cleanupFailed(log, e);
    }
    stage = Stage.NONE;
    return true;
  }

  /** The setup was given up, and the book is closed: deletes what it made. */
  synchronized void discard() {
    if (stage == Stage.NONE) {
      return;
    }
    if (elsewhere == null) {
      delete(file, log);
    } else if (markOf(file.getParent(), elsewhere.id()) != Mark.OURS) {
      // Another drive has its place, or none. The next start finds out what became of it.
      log.event(Code.BOOK_CLEANUP_FAILED).emit();
    } else if (delete(file, log)) {
      elsewhere.done();
    }
    stage = Stage.NONE;
  }

  /** What the markers in a folder that is not in {@code books/} say of a setup. */
  enum Mark {
    /** There is none: no setup has left anything to finish or delete. */
    NONE,
    /** That setup made the folder. */
    OURS,
    /** Another one did. */
    OTHER,
    /** That cannot be told, such as for a folder that may not be looked into. */
    UNKNOWN
  }

  /**
   * Whether the setup with this id made the folder. Its files are only to be deleted or listed if
   * it did.
   */
  static Mark markOf(Path folder, String id) {
    for (String name : List.of(MARKER, FINISHED)) {
      Path marker = folder.resolve(name);
      if (Files.notExists(marker, LinkOption.NOFOLLOW_LINKS)) {
        continue;
      }
      if (!isMarked(folder, name)) {
        return Mark.UNKNOWN;
      }
      try (InputStream in = Files.newInputStream(marker, LinkOption.NOFOLLOW_LINKS)) {
        // One more than an id has, so that nothing longer is taken for it.
        String held = new String(in.readNBytes(id.length() + 1), StandardCharsets.US_ASCII);
        // Cut off before the id was written, it is the only file: there is nothing else to lose.
        boolean isOurs = held.equals(id) || (held.isEmpty() && isOnlyFile(marker));
        return isOurs ? Mark.OURS : Mark.OTHER;
      } catch (IOException | RuntimeException e) {
        return Mark.UNKNOWN;
      }
    }
    return Mark.NONE;
  }

  private static boolean isOnlyFile(Path file) throws IOException {
    try (DirectoryStream<Path> entries = Files.newDirectoryStream(file.getParent())) {
      for (Path entry : entries) {
        if (!entry.getFileName().equals(file.getFileName())) {
          return false;
        }
      }
    }
    return true;
  }

  /**
   * At start: whether the book in this folder was not finished. One that may have been is taken for
   * finished.
   */
  static boolean isUnfinished(Path folder, Log log) {
    if (isMarked(folder, MARKER)) {
      return true;
    }
    Path book = folder.resolve(Config.DEFAULT_BOOK_FILE);
    return isMarked(folder, FINISHED) && hasName(book, log) == HasName.NO;
  }

  /** At start: whether the book in this folder was finished, but perhaps not listed. */
  static boolean isFinished(Path folder, Log log) {
    return isMarked(folder, FINISHED) && !isUnfinished(folder, log);
  }

  /**
   * As {@link #isUnfinished}, for a folder that is not in {@code books/}. There a marker can have
   * been put back from a copy, beside the book as it is now: one that has its name was finished.
   */
  static boolean isUnfinishedElsewhere(Path folder, Log log) {
    return isUnfinished(folder, log)
        && hasName(folder.resolve(Config.DEFAULT_BOOK_FILE), log) != HasName.YES;
  }

  /** Whether a setup has begun a book in this folder, and it is not known to be finished. */
  static boolean isBegun(Path folder) {
    return isMarked(folder, MARKER);
  }

  /**
   * At start: deletes what a setup that did not finish left in a folder that is not in {@code
   * books/}.
   *
   * @return false if something is left to delete, which is logged
   */
  static boolean deleteElsewhere(Path file, Log log) {
    if (!delete(file, log)) {
      return false;
    }
    log.event(Code.BOOKS_UNFINISHED_DELETED).with(Field.COUNT, 1).emit();
    return true;
  }

  private static boolean isMarked(Path folder, String marker) {
    return Files.isRegularFile(folder.resolve(marker), LinkOption.NOFOLLOW_LINKS);
  }

  private enum HasName {
    YES,
    NO,
    /** As for an encrypted book. */
    UNKNOWN
  }

  /** Whether a book has a {@code book} row. */
  private static HasName hasName(Path book, Log log) {
    try {
      if (Files.notExists(book, LinkOption.NOFOLLOW_LINKS)) {
        return HasName.NO;
      }
      if (Book.encryptedOnDisk(book) || !ReadOnlyFile.isUsable(book)) {
        return HasName.UNKNOWN;
      }
      try (Connection c = ReadOnlyFile.connect(book)) {
        return DSL.using(c, SQLDialect.SQLITE).fetchExists(BOOK) ? HasName.YES : HasName.NO;
      }
    } catch (BookException | SQLException | DataAccessException e) {
      log.event(Code.BOOKS_NAME_NOT_READ).with(Field.EXCEPTION, e).emit();
      return HasName.UNKNOWN;
    }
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
        } else if (isUnfinished(folder, log) && delete(file, log)) {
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
      Files.deleteIfExists(folder.resolve(FINISHED));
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

  /**
   * The list on disk no longer has this book: deletes the markers in its folder, so that no start
   * takes it in again.
   */
  static void unmark(Path file) throws IOException {
    for (String marker : List.of(FINISHED, MARKER)) {
      if (isMarked(file.getParent(), marker)) {
        Files.deleteIfExists(file.resolveSibling(marker));
      }
    }
  }

  /**
   * Deletes a listed book, closed and locked by the caller, with its markers. Its lock file and its
   * own folder are left for {@link #deleteFolder}.
   *
   * @param isOwnFolder whether it has a folder for itself, so that the markers there are its own
   * @throws IOException if something could not be deleted
   */
  static void deleteBook(Path file, Collection<Path> others, boolean isOwnFolder)
      throws IOException {
    BookFiles.delete(file, others);
    if (isOwnFolder) {
      unmark(file);
    }
  }

  /**
   * Once the lock of a deleted book that had a folder for itself is let go: deletes the lock file,
   * and the folder if it is empty. Elsewhere the lock file stays, as {@link BookLock} has it: an
   * app that has taken the lock by now would lose it to the next one, and both write to a book put
   * there. No other book is ever put in this folder, whose name is the book's id.
   */
  static void deleteFolder(Path file) throws IOException {
    Path lock = BookLock.pathFor(file);
    // It is empty, if it is a lock file.
    if (Files.isRegularFile(lock, LinkOption.NOFOLLOW_LINKS) && Files.size(lock) == 0) {
      Files.deleteIfExists(lock);
    }
    Path folder = file.getParent();
    if (Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) {
      try {
        Files.delete(folder);
      } catch (DirectoryNotEmptyException e) {
        // What is in it stays: a book set aside, or what is not the app's.
      }
    }
  }

  private static boolean isMadeBySetup(String name) {
    return OWN_FILE.test(name) || Book.isTemporaryName(name);
  }

  private static void cleanupFailed(Log log, Exception e) {
    log.event(Code.BOOK_CLEANUP_FAILED).with(Field.EXCEPTION, e).emit();
  }
}
