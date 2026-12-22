package io.github.seud0nym.moneyredux.server.book;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.log.Code;
import io.github.seud0nym.moneyredux.server.log.Field;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * One running app per book: an OS lock on {@code <book file name>.in-use}, beside the book, held
 * from before start cleans up after an interrupted write until the book is closed. Without it, a
 * second process would delete or finish what the first is still writing: the key file's temporary
 * copy (D18.2), or a re-key (D18.6). A book that is a link is locked beside the link and beside the
 * file it leads to, so both names meet. The files are empty and stay; a process that dies holds no
 * lock.
 */
public final class BookLock implements AutoCloseable {

  /**
   * The lock files held by this JVM. A second channel on a locked file is never opened: on POSIX,
   * closing it would release the first one's OS lock.
   */
  private static final Set<Path> HELD = ConcurrentHashMap.newKeySet();

  private final Log log;
  private final Map<Path, FileChannel> held = new LinkedHashMap<>();

  private BookLock(Log log) {
    this.log = log;
  }

  /** The lock file of a book. */
  public static Path pathFor(Path bookFile) {
    return bookFile.resolveSibling(bookFile.getFileName() + ".in-use");
  }

  /**
   * Takes the book's lock. The book's folder must exist.
   *
   * @throws BookException {@code IN_USE} if it is held, by this process or another; {@code
   *     LOCK_FAILED} if a lock file cannot be opened or locked
   */
  public static BookLock acquire(Path bookFile, Log log) {
    Path book = bookFile.toAbsolutePath();
    BookLock lock = new BookLock(log);
    try {
      lock.take(pathFor(book));
      if (Files.isSymbolicLink(book) && Files.exists(book)) {
        lock.take(pathFor(book.toRealPath()));
      }
      return lock;
    } catch (BookException e) {
      lock.close();
      throw e;
    } catch (IOException | RuntimeException e) {
      lock.close();
      throw new BookException(BookException.Reason.LOCK_FAILED, e);
    }
  }

  private void take(Path file) throws IOException {
    // The folder may be reached through links: one file, one entry.
    Path key = file.getParent().toRealPath().resolve(file.getFileName());
    if (held.containsKey(key)) {
      return;
    }
    if (!HELD.add(key)) {
      throw new BookException(BookException.Reason.IN_USE, null);
    }
    FileChannel channel = null;
    boolean taken = false;
    try {
      channel = open(key);
      try {
        taken = channel.tryLock() != null;
      } catch (OverlappingFileLockException e) {
        // Held in this JVM under another name of the file.
        taken = false;
      }
      if (!taken) {
        throw new BookException(BookException.Reason.IN_USE, null);
      }
      held.put(key, channel);
    } finally {
      if (!taken) {
        release(key, channel);
      }
    }
  }

  private static FileChannel open(Path file) throws IOException {
    Set<OpenOption> options =
        Set.of(StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
    FileAttribute<?>[] attributes =
        FileSystems.getDefault().supportedFileAttributeViews().contains("posix")
            ? new FileAttribute<?>[] {
              PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
            }
            : new FileAttribute<?>[0];
    if (Files.isDirectory(file)) {
      throw new IOException();
    }
    return FileChannel.open(file, options, attributes);
  }

  /** Closing the channel releases the OS lock. A failure is logged: there is nothing to retry. */
  private void release(Path key, FileChannel channel) {
    try {
      if (channel != null) {
        channel.close();
      }
    } catch (IOException e) {
      log.event(Code.BOOK_FAILED)
          .with(Field.BOOK_REASON, BookException.Reason.CLOSE_FAILED)
          .with(Field.EXCEPTION, new BookException(BookException.Reason.CLOSE_FAILED, e))
          .emit();
    } finally {
      HELD.remove(key);
    }
  }

  @Override
  public synchronized void close() {
    held.forEach(this::release);
    held.clear();
  }
}
