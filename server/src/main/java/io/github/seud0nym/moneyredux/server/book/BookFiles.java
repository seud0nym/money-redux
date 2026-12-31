package io.github.seud0nym.moneyredux.server.book;

import io.github.seud0nym.moneyredux.common.log.Log;
import java.io.IOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * The files the app makes for a book, beside it, and their deletion with it (docs/architecture.md,
 * Several books). A new kind of file is to be added to {@link #namesOf}.
 */
public final class BookFiles {

  private BookFiles() {}

  /**
   * The names of what goes with a book: the book, its logs, its key file with the copies and marks
   * beside that, unfinished copies, and the open book that a restore replaced. Not a book set aside
   * by a restore or a key file that is not the book's ({@code .keys.unused}), which the app never
   * deletes, nor the lock file, which is deleted once it is let go.
   *
   * @param book the file name of the book
   */
  public static Predicate<String> namesOf(String book) {
    String own = Pattern.quote(book);
    return Pattern.compile(
            own
                + "(\\.replaced-"
                + KeptBook.STAMP_PATTERN
                + ")?(-wal|-shm|-journal|\\.keys(\\.(tmp|new|unsaved))?)?"
                + "|"
                + own
                + "(\\.rekey(-wal|-shm|-journal|-ids)?|\\.kept\\.tmp)")
        .asMatchPredicate();
  }

  /**
   * Whether a book that is not open goes with a password: it is encrypted, or was, as far as can be
   * told. One too damaged to tell, or gone, was if it has a key file, for which a wrong password
   * can still be told from a right one; if that cannot be read either, nothing can be asked for.
   *
   * @throws BookException {@code OPEN_FAILED} if the file cannot be read
   */
  public static boolean needPassword(Path bookFile, Log log) {
    try {
      if (Book.encryptedOnDisk(bookFile)) {
        return true;
      }
      if (!Book.tooShortToTell(bookFile)) {
        return false;
      }
    } catch (BookException e) {
      if (e.reason() == BookException.Reason.OPEN_FAILED) {
        throw e;
      }
    } catch (IOException e) {
      throw new BookException(BookException.Reason.OPEN_FAILED, e);
    }
    if (!hasKeyFile(bookFile)) {
      return false;
    }
    try {
      keyFile(bookFile, log);
      return true;
    } catch (BookKeyException e) {
      // Logged by KeyFile with its reason.
      return false;
    }
  }

  /**
   * Whether the app or SQLite may itself delete or replace a file named like this beside a book: a
   * replaced book that a restore kept, or an unfinished copy, which may hold a whole book all the
   * same; or a book's log, key file or lock file, which is none.
   */
  public static boolean isPassing(String name) {
    return PASSING.test(name) || Book.isTemporaryName(name);
  }

  private static final Predicate<String> PASSING =
      Pattern.compile(
              ".+(\\.replaced-"
                  + KeptBook.STAMP_PATTERN
                  + "|\\.rekey|\\.kept\\.tmp|-wal|-shm|-journal|\\.keys(\\..*)?|\\.in-use)")
          .asMatchPredicate();

  /**
   * Whether the book has a key file, whose content is not looked at. The file is only looked for.
   */
  public static boolean hasKeyFile(Path bookFile) {
    return Files.isRegularFile(keyFilePathFor(bookFile));
  }

  /**
   * The key file that opens the book now, read without finishing a re-key that was interrupted
   * ({@link Rekey#recover}), which would tidy up beside the book.
   *
   * @throws BookKeyException as {@link KeyFile#read}
   */
  public static KeyFile keyFile(Path bookFile, Log log) {
    return KeyFile.readAt(keyFilePathFor(bookFile), log);
  }

  private static Path keyFilePathFor(Path bookFile) {
    return Rekey.keyFilePending(bookFile)
        ? Rekey.newKeyFilePathFor(bookFile)
        : KeyFile.pathFor(bookFile);
  }

  /**
   * How many books that a restore set aside are beside this one. They stay when it is deleted.
   *
   * @throws IOException if the folder cannot be read
   */
  public static int countSetAside(Path bookFile) throws IOException {
    if (Files.notExists(folderOf(bookFile))) {
      return 0;
    }
    int count = 0;
    for (Path kept : KeptBook.all(bookFile, KeptBook.Kind.UNOPENED)) {
      // One that is the book itself is left by a restore that did not replace it.
      if (!Files.exists(bookFile) || !Files.isSameFile(kept, bookFile)) {
        count++;
      }
    }
    return count;
  }

  /**
   * Deletes a book that is closed, and locked by the caller ({@link BookLock}), with all that goes
   * with it ({@link #namesOf}), the book first. Only regular files: a link is neither followed nor
   * deleted. Called again after it failed or was interrupted, it goes on.
   *
   * @param others the files of the other books the app knows: one of them can lie beside this book
   *     under a name like that of this one's files, and stays with all of its own
   * @throws IOException if something could not be deleted; the rest may be
   */
  public static void delete(Path bookFile, Collection<Path> others) throws IOException {
    delete(bookFile, others, Files::deleteIfExists);
  }

  /** How one file is deleted. */
  @FunctionalInterface
  interface Deleter {
    void delete(Path file) throws IOException;
  }

  /** As above, with each file deleted by {@code deleter}, for the tests. */
  static void delete(Path bookFile, Collection<Path> others, Deleter deleter) throws IOException {
    if (Files.notExists(folderOf(bookFile))) {
      return;
    }
    // What an interrupted restore left under the names deleted here can be a set-aside book's.
    KeptBook.finishForGood(bookFile);
    String book = bookFile.getFileName().toString();
    Predicate<String> own = namesOf(book).and(ofOthers(bookFile, others).negate());
    // The book under a second name goes before it, and only if that can be deleted does the book:
    // with either gone, nothing tells what is left from another book that was set aside.
    List<Path> secondNames = KeptBook.secondNames(bookFile);
    for (Path file : secondNames) {
      deleter.delete(file);
    }
    if (!secondNames.isEmpty()) {
      // Also after a power cut.
      KeyFile.syncFolder(bookFile);
    }
    List<Path> files = new ArrayList<>();
    try (DirectoryStream<Path> entries = Files.newDirectoryStream(folderOf(bookFile))) {
      for (Path entry : entries) {
        String name = entry.getFileName().toString();
        if (own.test(name) && Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
          // The book first: whatever is left without it is no book.
          files.add(name.equals(book) ? 0 : files.size(), entry);
        }
      }
    } catch (DirectoryIteratorException e) {
      throw e.getCause();
    }
    IOException failed = null;
    for (Path file : files) {
      try {
        deleter.delete(file);
      } catch (IOException e) {
        // The others go all the same.
        failed = e;
      }
    }
    if (failed != null) {
      throw failed;
    }
    KeyFile.syncFolder(bookFile);
  }

  /** The names that go with another book in the folder, whose own name is longer. */
  private static Predicate<String> ofOthers(Path bookFile, Collection<Path> others) {
    Predicate<String> names = _ -> false;
    String book = bookFile.getFileName().toString();
    for (Path other : others) {
      String name = other.getFileName().toString();
      if (name.length() > book.length() && isSameFolder(folderOf(other), folderOf(bookFile))) {
        names = names.or(namesOf(name));
      }
    }
    return names;
  }

  private static boolean isSameFolder(Path a, Path b) {
    try {
      return a.equals(b) || Files.isSameFile(a, b);
    } catch (IOException e) {
      // One of them is missing or cannot be reached; the book's own can.
      return false;
    }
  }

  private static Path folderOf(Path bookFile) {
    return bookFile.toAbsolutePath().getParent();
  }
}
