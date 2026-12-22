package io.github.seud0nym.moneyredux.server.book;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * One running app per book: an OS lock on {@code <book file name>.in-use}, beside the book, held
 * from before start cleans up after an interrupted write until the book is closed. Without it, a
 * second process would delete or finish what the first is still writing: the key file's temporary
 * copy (D18.2), or a re-key (D18.6). The file is empty and stays; a process that dies holds no
 * lock.
 */
public final class BookLock implements AutoCloseable {

  /**
   * The books locked by this JVM. A second channel on a locked file is never opened: on POSIX,
   * closing it would release the first one's OS lock.
   */
  private static final Set<Path> HELD = ConcurrentHashMap.newKeySet();

  private final Path key;
  private final FileChannel channel;
  private boolean closed;

  private BookLock(Path key, FileChannel channel) {
    this.key = key;
    this.channel = channel;
  }

  /** The lock file of a book. */
  public static Path pathFor(Path bookFile) {
    return bookFile.resolveSibling(bookFile.getFileName() + ".in-use");
  }

  /**
   * Takes the book's lock. The book's folder must exist.
   *
   * @throws BookException {@code IN_USE} if it is held, by this process or another; {@code
   *     LOCK_FAILED} if the lock file cannot be opened or locked
   */
  public static BookLock acquire(Path bookFile) {
    Path file = pathFor(bookFile.toAbsolutePath());
    Path key;
    try {
      // The folder may be reached through links: one book, one entry.
      key = file.getParent().toRealPath().resolve(file.getFileName());
    } catch (IOException | RuntimeException e) {
      throw new BookException(BookException.Reason.LOCK_FAILED, e);
    }
    if (!HELD.add(key)) {
      throw new BookException(BookException.Reason.IN_USE, null);
    }
    FileChannel channel = null;
    FileLock lock = null;
    try {
      channel = open(key);
      lock = channel.tryLock();
    } catch (OverlappingFileLockException e) {
      // Held in this JVM under another name of the file.
      lock = null;
    } catch (IOException | RuntimeException e) {
      release(key, channel);
      throw new BookException(BookException.Reason.LOCK_FAILED, e);
    }
    if (lock == null) {
      release(key, channel);
      throw new BookException(BookException.Reason.IN_USE, null);
    }
    return new BookLock(key, channel);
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

  /** Closing the channel releases the OS lock. */
  private static void release(Path key, FileChannel channel) {
    try {
      if (channel != null) {
        channel.close();
      }
    } catch (IOException e) {
      // Nothing more to release.
    } finally {
      HELD.remove(key);
    }
  }

  @Override
  public synchronized void close() {
    if (!closed) {
      closed = true;
      release(key, channel);
    }
  }
}
