package io.github.seud0nym.moneyredux.server.book;

import io.github.seud0nym.moneyredux.common.fs.OwnerOnly;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.log.Code;
import io.github.seud0nym.moneyredux.server.log.Field;
import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The book a restore takes the place of, kept beside the new one (docs/schema-design.md D13): the
 * file {@code <book><kind><UTC time>}, with its key file at {@code .keys} after that name, so the
 * app opens the pair as it is when it is given that path.
 *
 * <p>It is kept before the restored book's rename, as a second link to the live book: the book's
 * own name is never vacant, and no space is needed. Until that rename the two names are one file,
 * which is how {@link #undoUnfinished} tells a restore that did not happen from one that did.
 */
final class KeptBook {

  /** What the replaced book was, which decides how long it is kept. */
  enum Kind {
    /**
     * The open book: kept until another restore over an open book has kept its own, or for good
     * once one over a locked book has been made ({@link #keepEarlierForGood}).
     */
    OPEN(".replaced-"),
    /** A book that could not be opened, whose contents nobody has seen: never deleted. */
    LOCKED(".set-aside-");

    private final String infix;

    Kind(String infix) {
      this.infix = infix;
    }
  }

  private static final DateTimeFormatter STAMP =
      DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmssSSS'Z'").withZone(ZoneOffset.UTC);

  private static final String STAMP_PATTERN = "\\d{8}T\\d{9}Z";

  /**
   * What SQLite may have left beside a book that was not closed: part of its contents, so they go
   * with it, and must not be left for the new book, into which SQLite would replay them. The
   * write-ahead log's index ({@code -shm}) is not: SQLite makes it again.
   */
  private static final List<String> LOGS = List.of("-wal", "-journal");

  private KeptBook() {}

  /**
   * Gives the closed live book, its key file and its logs their second names. On failure all of it
   * is undone.
   *
   * @param hasKeyFile whether the file at the key file's name is this book's
   * @return where the book is kept
   * @throws IOException if it cannot be kept, so must not be replaced
   */
  static Path keep(Path bookFile, Kind kind, boolean hasKeyFile, Rekey.FolderSync sync, Log log)
      throws IOException {
    if (kind == Kind.LOCKED) {
      keepEarlierForGood(bookFile);
    }
    Path kept = freeName(bookFile, kind);
    Path temp = tempPathFor(bookFile);
    boolean linked = linkOrCopy(bookFile, kept, temp);
    try {
      Path keys = KeyFile.pathFor(bookFile);
      if (hasKeyFile && Files.isRegularFile(keys, LinkOption.NOFOLLOW_LINKS)) {
        linkOrCopy(keys, KeyFile.pathFor(kept), temp);
      }
      sync.sync(bookFile);
      boolean moved = false;
      for (String suffix : LOGS) {
        Path from = sidecar(bookFile, suffix);
        if (!Files.exists(from, LinkOption.NOFOLLOW_LINKS)) {
          continue;
        }
        if (!Files.isRegularFile(from, LinkOption.NOFOLLOW_LINKS)) {
          throw new IOException();
        }
        if (Files.size(from) == 0) {
          Files.delete(from);
          continue;
        }
        if (!linked) {
          // After a crash nothing would tell that the log is to be given back to the live book.
          throw new IOException();
        }
        Files.move(from, sidecar(kept, suffix), StandardCopyOption.ATOMIC_MOVE);
        moved = true;
      }
      if (moved) {
        // Durable before the book's rename is.
        sync.sync(bookFile);
      }
      return kept;
    } catch (IOException | RuntimeException e) {
      releaseLogged(bookFile, kept, log);
      throw e;
    }
  }

  /**
   * A locked book is replaced without its password. If the book put there could then have another
   * restored over it, and with that delete the book an earlier restore kept, that one would be lost
   * to someone who never had its password. So it is kept for good too.
   */
  private static void keepEarlierForGood(Path bookFile) throws IOException {
    for (Path earlier : all(bookFile, Kind.OPEN)) {
      Path forGood = freeName(bookFile, Kind.LOCKED);
      // The book first: from then on nothing deletes it, or what is left at its old name.
      Files.move(earlier, forGood);
      for (String suffix : LOGS) {
        if (Files.exists(sidecar(earlier, suffix), LinkOption.NOFOLLOW_LINKS)) {
          Files.move(sidecar(earlier, suffix), sidecar(forGood, suffix));
        }
      }
      if (Files.exists(KeyFile.pathFor(earlier), LinkOption.NOFOLLOW_LINKS)) {
        Files.move(KeyFile.pathFor(earlier), KeyFile.pathFor(forGood));
      }
    }
  }

  /**
   * Undoes {@link #keep}, for a book that was not replaced after all; a failure is logged. What is
   * left is undone by {@link #undoUnfinished}.
   */
  static void releaseLogged(Path bookFile, Path kept, Log log) {
    try {
      release(bookFile, kept);
    } catch (IOException | RuntimeException e) {
      log.event(Code.BOOK_CLEANUP_FAILED).with(Field.EXCEPTION, e).emit();
    }
  }

  /** The logs go back first: while the kept name is there, a later call can still finish. */
  private static void release(Path bookFile, Path kept) throws IOException {
    for (String suffix : LOGS) {
      Path log = sidecar(kept, suffix);
      if (Files.exists(log, LinkOption.NOFOLLOW_LINKS)) {
        // Without REPLACE_EXISTING: a log that is there already is not this one's to replace.
        Files.move(log, sidecar(bookFile, suffix));
      }
    }
    KeyFile.syncFolder(bookFile);
    Files.deleteIfExists(KeyFile.pathFor(kept));
    Files.deleteIfExists(kept);
  }

  /**
   * After a crash before the book's rename: a kept book that is the live one under a second name is
   * given up, and the logs that went with it are given back. A copy, made where there are no hard
   * links, cannot be told from a book that was replaced, so it stays, as one.
   *
   * @return whether there was one
   */
  static boolean undoUnfinished(Path bookFile) throws IOException {
    Files.deleteIfExists(tempPathFor(bookFile));
    if (!Files.isRegularFile(bookFile, LinkOption.NOFOLLOW_LINKS)) {
      return false;
    }
    boolean any = false;
    for (Kind kind : Kind.values()) {
      for (Path kept : all(bookFile, kind)) {
        if (Files.isSameFile(kept, bookFile)) {
          release(bookFile, kept);
          any = true;
        }
      }
    }
    return any;
  }

  /**
   * Once the restored book is in place and open: deletes the open books that earlier restores
   * replaced, so that only {@code kept} is left. A failure is logged; the next restore tries again.
   */
  static void deleteEarlier(Path bookFile, Path kept, Log log) {
    int deleted = 0;
    try {
      for (Path earlier : all(bookFile, Kind.OPEN)) {
        if (!earlier.getFileName().equals(kept.getFileName())) {
          for (String suffix : LOGS) {
            Files.deleteIfExists(sidecar(earlier, suffix));
          }
          Files.deleteIfExists(sidecar(earlier, "-shm"));
          // The book before its key file: one without the other may be all that is left.
          Files.deleteIfExists(earlier);
          Files.deleteIfExists(KeyFile.pathFor(earlier));
          deleted++;
        }
      }
    } catch (IOException | RuntimeException e) {
      log.event(Code.BOOK_CLEANUP_FAILED).with(Field.EXCEPTION, e).emit();
    }
    if (deleted > 0) {
      log.event(Code.BOOK_KEPT_DELETED).with(Field.COUNT, deleted).emit();
    }
  }

  /** Every book kept as {@code kind}: only names this class makes, so a renamed one is not. */
  static List<Path> all(Path bookFile, Kind kind) throws IOException {
    Pattern name =
        Pattern.compile(Pattern.quote(bookFile.getFileName() + kind.infix) + STAMP_PATTERN);
    List<Path> found = new ArrayList<>();
    Path folder = bookFile.toAbsolutePath().getParent();
    try (DirectoryStream<Path> entries =
        Files.newDirectoryStream(
            folder,
            p ->
                name.matcher(p.getFileName().toString()).matches()
                    && Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))) {
      entries.forEach(found::add);
    } catch (DirectoryIteratorException e) {
      throw e.getCause();
    }
    return found;
  }

  private static Path freeName(Path bookFile, Kind kind) {
    Instant at = Instant.now();
    while (true) {
      Path kept = bookFile.resolveSibling(bookFile.getFileName() + kind.infix + STAMP.format(at));
      if (Files.notExists(kept, LinkOption.NOFOLLOW_LINKS)
          && Files.notExists(KeyFile.pathFor(kept), LinkOption.NOFOLLOW_LINKS)) {
        return kept;
      }
      at = at.plusMillis(1);
    }
  }

  /**
   * @return true for a link; false where the file system has none (FAT, exFAT) and it was copied
   */
  private static boolean linkOrCopy(Path file, Path to, Path temp) throws IOException {
    try {
      Files.createLink(to, file);
      return true;
    } catch (FileAlreadyExistsException e) {
      throw e;
    } catch (UnsupportedOperationException | FileSystemException e) {
      copy(file, to, temp);
      return false;
    }
  }

  /** Owner-only, whole and durable before it has its name. */
  static void copy(Path file, Path to, Path temp) throws IOException {
    Files.deleteIfExists(temp);
    try {
      try (WritableByteChannel out = OwnerOnly.createAndOpen(temp)) {
        Files.copy(file, Channels.newOutputStream(out));
        if (!(out instanceof FileChannel durable)) {
          throw new IOException();
        }
        durable.force(true);
      }
      Files.move(temp, to);
    } catch (IOException | RuntimeException e) {
      Files.deleteIfExists(temp);
      throw e;
    }
  }

  private static Path tempPathFor(Path bookFile) {
    return bookFile.resolveSibling(bookFile.getFileName() + ".kept.tmp");
  }

  private static Path sidecar(Path file, String suffix) {
    return file.resolveSibling(file.getFileName() + suffix);
  }
}
