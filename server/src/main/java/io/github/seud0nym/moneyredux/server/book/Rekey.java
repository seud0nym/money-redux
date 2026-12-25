package io.github.seud0nym.moneyredux.server.book;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.log.Code;
import io.github.seud0nym.moneyredux.server.log.Field;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.function.Consumer;
import javax.sql.DataSource;

/**
 * Encrypts a plain book, removes a book's encryption, or rotates its data key, by copying the book
 * into a new file, verifying the copy and swapping it in (docs/schema-design.md D18.6). Also the
 * crash recovery at start that leaves a book that opens, whichever step a crash came after.
 *
 * <p>The book must be closed: every connection closed, its write-ahead log checkpointed. The caller
 * owns the keys it passes in and zeroes them.
 */
public final class Rekey {

  /** The steps after which a crash is simulated in the tests; {@link #run} reports each. */
  public enum Step {
    /** {@code <book>.rekey} is written (D18.6 step 3). */
    COPIED,
    /** The copy passed its check, and every connection to it is closed (step 4). */
    VERIFIED,
    /** {@code <book>.keys.new} is written (step 5.1); not when removing encryption. */
    NEW_KEY_FILE_WRITTEN,
    /**
     * Only when a restore takes a book's place: that book has its second name ({@link KeptBook}).
     */
    BOOK_KEPT,
    /**
     * Only when a restore takes an empty place: the book's name is a second link to {@code
     * <book>.rekey}, whose own name is still there.
     */
    BOOK_LINKED,
    /** {@code <book>.rekey} is renamed over the book (step 5.2). */
    BOOK_REPLACED,
    /** {@code <book>.keys.new} has the key file's name, or the key file is deleted (step 5.3). */
    KEY_FILE_REPLACED
  }

  /** What {@link #recover} found and did at start. */
  public enum Recovery {
    /** Nothing was left by a re-key. */
    NOTHING,
    /**
     * {@code <book>.rekey} was there (a crash before the book's rename): it, its sidecars and any
     * {@code <book>.keys.new} are deleted. The old book and key file are in use, unchanged.
     */
    COPY_DELETED,
    /**
     * {@code <book>.rekey} was a second link to the book itself (a restore into an empty place, a
     * crash before that name was dropped), or the book had the name it is kept under once a restore
     * has replaced it (a crash before it was): only that name is removed. Nothing else was left.
     */
    LINK_REMOVED,
    /**
     * No copy, but {@code <book>.keys.new} beside an encrypted book (a crash between the book's
     * rename and the key file's): it is renamed over the key file, which is the old book's. A file
     * that was not the old book's was set aside before the book's rename; one put there since
     * cannot be told from the old key file.
     */
    KEY_FILE_FINISHED,
    /**
     * A plain book with a key file (removing encryption, a crash after the book's rename), or a
     * {@code <book>.keys.new} beside a plain book: set aside as {@code <book>.keys.unused}, never
     * deleted.
     */
    KEY_FILE_SET_ASIDE
  }

  /** The folder's fsync, {@link KeyFile#syncFolder}; the tests pass one that fails. */
  @FunctionalInterface
  interface FolderSync {
    void sync(Path bookFile) throws IOException;
  }

  private Rekey() {}

  /** Where the copy is made: {@code <book file name>.rekey}, beside the book. */
  public static Path copyPathFor(Path bookFile) {
    return bookFile.resolveSibling(bookFile.getFileName() + ".rekey");
  }

  /** Where a re-key writes the new key file before renaming it over the old one. */
  public static Path newKeyFilePathFor(Path bookFile) {
    return bookFile.resolveSibling(bookFile.getFileName() + ".keys.new");
  }

  /** Where a key file that no longer belongs to the book is set aside: never deleted. */
  public static Path unusedKeyFilePathFor(Path bookFile) {
    return bookFile.resolveSibling(bookFile.getFileName() + ".keys.unused");
  }

  /**
   * Encrypts a plain book with {@code newKey}, whose wraps are {@code newKeys}.
   *
   * @throws RekeyException with its reason; logged as {@code book.rekey_failed}
   */
  public static void encrypt(Path bookFile, byte[] newKey, KeyFile newKeys, Log log) {
    run(bookFile, null, newKey, newKeys, log, step -> {});
  }

  /**
   * Re-encrypts an encrypted book under a new data key, whose wraps are {@code newKeys}.
   *
   * @throws RekeyException with its reason; logged as {@code book.rekey_failed}
   */
  public static void rotate(Path bookFile, byte[] oldKey, byte[] newKey, KeyFile newKeys, Log log) {
    run(bookFile, oldKey, newKey, newKeys, log, step -> {});
  }

  /**
   * Removes an encrypted book's encryption, and deletes its key file last.
   *
   * @throws RekeyException with its reason; logged as {@code book.rekey_failed}
   */
  public static void decrypt(Path bookFile, byte[] oldKey, Log log) {
    run(bookFile, oldKey, null, null, log, step -> {});
  }

  /**
   * The re-key, with {@code after} told of each {@link Step} as it is done. A test simulates a
   * crash by throwing an {@link Error} from it: nothing is then cleaned up, as after a real crash.
   *
   * @param oldKey null for a plain book
   * @param newKey null to remove encryption
   * @param newKeys the new key's wraps; null exactly when {@code newKey} is
   */
  static void run(
      Path bookFile, byte[] oldKey, byte[] newKey, KeyFile newKeys, Log log, Consumer<Step> after) {
    run(bookFile, oldKey, newKey, newKeys, log, KeyFile::syncFolder, after);
  }

  /** As above, with the swap's folder fsyncs made by {@code sync}. */
  static void run(
      Path bookFile,
      byte[] oldKey,
      byte[] newKey,
      KeyFile newKeys,
      Log log,
      FolderSync sync,
      Consumer<Step> after) {
    if ((newKey == null) != (newKeys == null) || (oldKey == null && newKey == null)) {
      throw new IllegalArgumentException("a re-key changes a key, with its wraps");
    }
    if (Files.isSymbolicLink(bookFile)) {
      throw fail(log, new RekeyException(RekeyException.Reason.COPY_FAILED));
    }
    Path copy = copyPathFor(bookFile);

    try {
      clearCopy(bookFile);
    } catch (IOException | RuntimeException e) {
      throw fail(log, new RekeyException(RekeyException.Reason.COPY_FAILED, e));
    }

    // Before anything is written: D11's account-number wraps would have to be wrapped again
    // inside the copy (D18.2), which needs D11's own code.
    try {
      if (holdsAccountKey(bookFile, oldKey)) {
        throw fail(log, new RekeyException(RekeyException.Reason.ACCOUNT_KEY_UNSUPPORTED));
      }
    } catch (SQLException | RuntimeException e) {
      if (e instanceof RekeyException r) {
        throw r;
      }
      throw fail(log, new RekeyException(RekeyException.Reason.COPY_FAILED, e));
    }

    // Step 3: the copy, owner-only before its first byte, through a read-only connection.
    try {
      Book.createRekeyFile(copy);
      ConnectionFactory.vacuumInto(bookFile, oldKey, copy, newKey);
    } catch (IOException | SQLException | RuntimeException e) {
      if (!(e instanceof FileAlreadyExistsException)) {
        removeCopy(copy, log);
      }
      throw fail(log, new RekeyException(RekeyException.Reason.COPY_FAILED, e));
    }
    after.accept(Step.COPIED);

    // Step 4: the copy's check, against the old book.
    try {
      verify(bookFile, oldKey, copy, newKey);
    } catch (SQLException | RuntimeException e) {
      removeCopy(copy, log);
      RekeyException r =
          e instanceof RekeyException k
              ? k
              : new RekeyException(RekeyException.Reason.VERIFY_FAILED, e);
      throw fail(log, r);
    }
    after.accept(Step.VERIFIED);

    swap(bookFile, newKeys, true, null, oldKey != null, log, sync, after);
  }

  /**
   * Puts the book a restore left at {@code <book>.rekey} ({@link Backup#stage}) in the live book's
   * place, with its key file, by the re-key's own swap (D18.6 step 5), so {@link #recover} covers a
   * crash at any step. The live book was open and must be closed. It is kept beside the new one
   * ({@link KeptBook}) until the next restore over an open book: see {@link #deleteEarlierKept}.
   *
   * @param newKeys the restored book's key file; null for a plain book
   * @return where the live book is kept
   * @throws RekeyException {@code SWAP_FAILED} (nothing is replaced; also when the live book cannot
   *     be kept), {@code KEY_FILE_PENDING} or {@code SYNC_FAILED}; logged as {@code
   *     book.rekey_failed}
   */
  public static Path replaceOpen(Path bookFile, KeyFile newKeys, Log log) {
    return putInPlace(bookFile, newKeys, KeptBook.Kind.OPEN, log, step -> {});
  }

  /**
   * As {@link #replaceOpen}, for a book that is locked or damaged and may never open: it is kept
   * for good, with what is in its write-ahead log.
   *
   * @throws RekeyException as {@link #replaceOpen}
   */
  public static void replaceUnopened(Path bookFile, KeyFile newKeys, Log log) {
    putInPlace(bookFile, newKeys, KeptBook.Kind.UNOPENED, log, step -> {});
  }

  /**
   * Once the restored book is open: only {@code kept}, which {@link #replaceOpen} answered, is left
   * of the open books that restores have replaced. A failure is logged, not thrown.
   */
  public static void deleteEarlierKept(Path bookFile, Path kept, Log log) {
    KeptBook.deleteEarlier(bookFile, kept, log);
  }

  /**
   * Before the live book is opened, or replaced: gives it back what a restore that did not replace
   * it had already moved, if undoing that failed. {@link #recover} does it too.
   *
   * @return false if it still cannot be given back, which is logged: opening the book would then
   *     lose what was in its write-ahead log
   */
  public static boolean settleKept(Path bookFile, Log log) {
    try {
      KeptBook.undoUnfinished(bookFile);
      return true;
    } catch (IOException | RuntimeException e) {
      log.event(Code.BOOK_CLEANUP_FAILED).with(Field.EXCEPTION, e).emit();
      return false;
    }
  }

  /**
   * As {@link #replaceOpen}, where there is no book: one that has appeared there meanwhile is never
   * replaced. A key file left without its book is set aside, never replaced either.
   *
   * @throws RekeyException as {@link #replaceOpen}, or {@code BOOK_EXISTS}
   */
  public static void publish(Path bookFile, KeyFile newKeys, Log log) {
    putInPlace(bookFile, newKeys, null, log, step -> {});
  }

  /**
   * All of the above, with {@code after} told of each step, as for {@link #run}.
   *
   * @param replaced what the live book is; null when there must be none
   * @return where the live book is kept; null when there was none
   */
  static Path putInPlace(
      Path bookFile, KeyFile newKeys, KeptBook.Kind replaced, Log log, Consumer<Step> after) {
    return putInPlace(bookFile, newKeys, replaced, log, KeyFile::syncFolder, after);
  }

  /** As above, with the swap's folder fsyncs made by {@code sync}. */
  static Path putInPlace(
      Path bookFile,
      KeyFile newKeys,
      KeptBook.Kind replaced,
      Log log,
      FolderSync sync,
      Consumer<Step> after) {
    boolean replaces = replaced != null;
    try {
      if (!replaces) {
        requireNoBook(bookFile);
      }
      if (Files.isSymbolicLink(bookFile)) {
        throw new IOException();
      }
    } catch (IOException | RuntimeException e) {
      removeCopy(copyPathFor(bookFile), log);
      throw fail(log, notSwapped(replaces, e));
    }
    // Only an encrypted book is ever locked, so its key file is known without reading a book that
    // may be too damaged by now to tell. One found damaged at the start may have been encrypted, so
    // a key file beside it is kept with it: nothing else would open it if it is ever repaired.
    boolean hadKeyFile = replaced == KeptBook.Kind.UNOPENED || (replaces && hasKeyFile(bookFile));
    return swap(bookFile, newKeys, replaces, replaced, hadKeyFile, log, sync, after);
  }

  /** An early answer, before anything of that book's is touched: the link refuses it too. */
  private static void requireNoBook(Path bookFile) throws FileAlreadyExistsException {
    if (Files.exists(bookFile, LinkOption.NOFOLLOW_LINKS)) {
      throw new FileAlreadyExistsException(null);
    }
  }

  /**
   * Whether a file at the key file's name is this book's: only an encrypted book has one. A book
   * that is gone, or cannot be told to be encrypted, is taken to have none, since a key file is
   * then set aside, not lost.
   */
  private static boolean hasKeyFile(Path bookFile) {
    try {
      return encrypted(bookFile);
    } catch (BookException e) {
      return false;
    }
  }

  private static RekeyException notSwapped(boolean replaces, Exception e) {
    return new RekeyException(
        !replaces && e instanceof FileAlreadyExistsException
            ? RekeyException.Reason.BOOK_EXISTS
            : RekeyException.Reason.SWAP_FAILED,
        e);
  }

  /**
   * Makes {@code <book>.rekey} free for a new copy. Finishes any earlier rollback before reusing
   * its marker. A pending promotion without a marker belongs to the live book and must be recovered
   * before another copy can be made.
   *
   * @throws IOException if it cannot be made free, or a promotion is pending
   */
  static void clearCopy(Path bookFile) throws IOException {
    Path copy = copyPathFor(bookFile);
    Path keysNew = newKeyFilePathFor(bookFile);
    if (!unlinkCopy(bookFile, copy, KeyFile::syncFolder)
        && Files.exists(copy, LinkOption.NOFOLLOW_LINKS)) {
      rollback(copy, keysNew);
    }
    if (!Files.notExists(keysNew, LinkOption.NOFOLLOW_LINKS)) {
      throw new IOException();
    }
    removeCopySidecars(copy);
  }

  /**
   * Step 5: the checked copy takes the book's name, then its key file the key file's. Up to the
   * book's rename, any failure leaves the old book as it was.
   *
   * <p>The key file is changed only once the book's rename is durable. If the folder's fsync after
   * it fails, the swap stops there: a power cut may still undo the rename, and the old book would
   * come back beside the new key file, or none. As it is, {@link #recover} finds either book with
   * all it needs to open.
   *
   * @param replaces false when there must be no book: the copy is then linked to the name, which
   *     refuses one that is there, and its own name dropped
   * @param keep how the old book is kept, with its key file, before anything takes its name; null
   *     for a re-key, whose old book holds nothing the new one does not
   * @param hadKeyFile whether the old book is encrypted, so that the key file is its own, to be
   *     replaced or deleted with it. Otherwise whatever is at that name is set aside: before the
   *     book's rename, since {@link #recover} could not tell it from an old book's key file, and
   *     again after it, for one that appeared meanwhile
   * @return where the old book is kept, or null
   */
  private static Path swap(
      Path bookFile,
      KeyFile newKeys,
      boolean replaces,
      KeptBook.Kind keep,
      boolean hadKeyFile,
      Log log,
      FolderSync sync,
      Consumer<Step> after) {
    Path copy = copyPathFor(bookFile);
    Path keysNew = newKeyFilePathFor(bookFile);
    boolean keyWriteAttempted = false;
    try {
      if (keep != KeptBook.Kind.UNOPENED) {
        // A book that was not open was perhaps not closed either, and its log cannot be put in it
        // here (without its key, or since it is damaged): the log is kept with it below.
        requireNoWal(bookFile);
      }
      force(copy);
      if (newKeys != null) {
        keyWriteAttempted = true;
        newKeys.writeNew(keysNew);
      }
    } catch (IOException | RuntimeException e) {
      rollbackLogged(copy, keysNew, keyWriteAttempted, log);
      throw fail(log, new RekeyException(RekeyException.Reason.SWAP_FAILED, e));
    }
    if (newKeys != null) {
      after.accept(Step.NEW_KEY_FILE_WRITTEN);
    }
    Path kept = null;
    try {
      if (!replaces) {
        requireNoBook(bookFile);
      }
      if (keep != null) {
        kept = KeptBook.keep(bookFile, keep, hadKeyFile, sync, log);
        requireNoWal(bookFile);
        after.accept(Step.BOOK_KEPT);
      }
      if (!hadKeyFile && setAsideStray(bookFile, log, sync)) {
        // Durable before the book's rename is.
        sync.sync(bookFile);
      }
      if (replaces) {
        Files.move(
            copy, bookFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      } else {
        Book.link(copy, bookFile);
      }
    } catch (IOException | RuntimeException e) {
      if (kept != null) {
        KeptBook.releaseLogged(bookFile, kept, log);
      }
      rollbackLogged(copy, keysNew, keyWriteAttempted, log);
      throw fail(log, notSwapped(replaces, e));
    }
    if (kept != null) {
      log.event(Code.BOOK_KEPT).emit();
    }
    // From here the change has happened: the new key opens the book.
    boolean bookSynced = syncFolder(bookFile, log, sync);
    boolean synced = bookSynced;
    if (!replaces) {
      after.accept(Step.BOOK_LINKED);
      if (bookSynced) {
        // Only once the book's own name is durable. If it stays, recover sees that it is the book.
        deleteLogged(copy, log);
        synced = syncFolder(bookFile, log, sync);
      }
    }
    after.accept(Step.BOOK_REPLACED);
    // The old book's key file is still at its name, if it had one: it was kept under a second one.
    boolean oldKeys =
        hadKeyFile && !Files.notExists(KeyFile.pathFor(bookFile), LinkOption.NOFOLLOW_LINKS);
    if (!bookSynced && (newKeys != null || oldKeys)) {
      throw fail(log, new RekeyException(RekeyException.Reason.KEY_FILE_PENDING));
    }
    try {
      synchronized (KeyFile.WRITES) {
        if (!hadKeyFile) {
          setAsideStray(bookFile, log, sync);
          if (newKeys != null) {
            linkFirstKeyFile(keysNew, bookFile, log, sync);
          }
        } else if (newKeys != null) {
          Files.move(
              keysNew,
              KeyFile.pathFor(bookFile),
              StandardCopyOption.ATOMIC_MOVE,
              StandardCopyOption.REPLACE_EXISTING);
        } else {
          Files.deleteIfExists(KeyFile.pathFor(bookFile));
        }
      }
    } catch (IOException | RuntimeException e) {
      throw fail(log, new RekeyException(RekeyException.Reason.KEY_FILE_PENDING, e));
    }
    synced &= syncFolder(bookFile, log, sync);
    after.accept(Step.KEY_FILE_REPLACED);
    if (!synced) {
      throw fail(log, new RekeyException(RekeyException.Reason.SYNC_FAILED));
    }
    return kept;
  }

  /**
   * Whether the book was replaced and its new key file is still to take its place. A copy beside it
   * that is another file means the book was not replaced, so the key file in place is its own; a
   * copy that is a second link to the book (a restore into an empty place) means it was.
   */
  public static boolean keyFilePending(Path bookFile) {
    if (Files.notExists(newKeyFilePathFor(bookFile), LinkOption.NOFOLLOW_LINKS)) {
      return false;
    }
    Path copy = copyPathFor(bookFile);
    if (Files.notExists(copy, LinkOption.NOFOLLOW_LINKS)) {
      return true;
    }
    try {
      return Files.isSameFile(copy, bookFile);
    } catch (IOException e) {
      // It cannot be told: the key file in place is not to be trusted.
      return true;
    }
  }

  /**
   * Crash recovery at start, before the book is looked at (D18.6): decided by what a re-key left
   * and by the book file itself. Failures are logged, not thrown.
   *
   * <p>As in the swap, the key file is changed only once the book's rename is durable: after a
   * crash of the app alone, it may not be yet. If the folder's fsync fails, what the re-key left
   * stays for the next call.
   */
  public static Recovery recover(Path bookFile, Log log) {
    return recover(bookFile, log, KeyFile::syncFolder);
  }

  /** As above, with the folder's fsyncs made by {@code sync}. */
  static Recovery recover(Path bookFile, Log log, FolderSync sync) {
    Path copy = copyPathFor(bookFile);
    Path keysNew = newKeyFilePathFor(bookFile);
    Recovery done;
    boolean unlinked = false;
    KeptBook.finishForGoodLogged(bookFile, log);
    try {
      unlinked = KeptBook.undoUnfinished(bookFile);
      unlinked |= unlinkCopy(bookFile, copy, sync);
      if (Files.exists(copy, LinkOption.NOFOLLOW_LINKS)) {
        rollback(copy, keysNew);
        done = Recovery.COPY_DELETED;
      } else if (Files.exists(keysNew, LinkOption.NOFOLLOW_LINKS)) {
        sync.sync(bookFile);
        if (encrypted(bookFile)) {
          // Between the book's rename and the key file's: finish the last step.
          Files.move(
              keysNew,
              KeyFile.pathFor(bookFile),
              StandardCopyOption.ATOMIC_MOVE,
              StandardCopyOption.REPLACE_EXISTING);
          // Still there if it was a second link to the key file: a rename then does nothing.
          Files.deleteIfExists(keysNew);
          sync.sync(bookFile);
          done = Recovery.KEY_FILE_FINISHED;
        } else {
          setAside(keysNew, bookFile, log);
          done = Recovery.KEY_FILE_SET_ASIDE;
        }
      } else if (Files.exists(KeyFile.pathFor(bookFile), LinkOption.NOFOLLOW_LINKS)
          && Files.isRegularFile(bookFile, LinkOption.NOFOLLOW_LINKS)
          && !Book.tooShortToTell(bookFile)
          && !encrypted(bookFile)) {
        // Removing encryption, after the book's rename: the removal is complete. A file cut short
        // may be an encrypted book's, so its key file stays, to be kept with it.
        sync.sync(bookFile);
        setAside(KeyFile.pathFor(bookFile), bookFile, log);
        done = Recovery.KEY_FILE_SET_ASIDE;
      } else if (unlinked) {
        done = Recovery.LINK_REMOVED;
      } else {
        return Recovery.NOTHING;
      }
    } catch (IOException | RuntimeException e) {
      log.event(Code.BOOK_CLEANUP_FAILED).with(Field.EXCEPTION, e).emit();
      return Recovery.NOTHING;
    }
    log.event(Code.BOOK_REKEY_RECOVERED).with(Field.REKEY_RECOVERY, done).emit();
    return done;
  }

  /**
   * Tries again to delete a copy that a failed re-key could not ({@link #recover}, which logs a
   * failure by its type only). With no copy there, nothing is touched.
   *
   * @return whether there is no copy now
   */
  public static boolean removeLeftCopy(Path bookFile, Log log) {
    Path copy = copyPathFor(bookFile);
    if (Files.notExists(copy, LinkOption.NOFOLLOW_LINKS)) {
      return true;
    }
    recover(bookFile, log);
    return Files.notExists(copy, LinkOption.NOFOLLOW_LINKS);
  }

  /**
   * Whether a copy is left at {@code <book>.rekey} that may hold a book's contents unencrypted. One
   * that cannot be read is taken to, and so is one that begins with zeros: SQLite can write other
   * pages before the first, so a copy that was not finished may hold plain ones after a hole.
   */
  public static boolean plainCopyLeft(Path bookFile) {
    Path copy = copyPathFor(bookFile);
    if (Files.notExists(copy, LinkOption.NOFOLLOW_LINKS)) {
      return false;
    }
    try {
      byte[] head;
      try (InputStream in = Files.newInputStream(copy, LinkOption.NOFOLLOW_LINKS)) {
        head = in.readNBytes(16);
      }
      return head.length > 0 && (Arrays.equals(head, new byte[head.length]) || !encrypted(copy));
    } catch (IOException | RuntimeException e) {
      return true;
    }
  }

  // ---- inside ----------------------------------------------------------------------------------

  /** The names D11's account-number key and its wraps are kept under, inside the book. */
  private static final List<String> ACCOUNT_KEY_TABLES = List.of("book_key", "book_key_wrap");

  /** The table whose rows a re-key changes on purpose (D18.2); compared on its own. */
  private static final String WRAP_TABLE = "book_key_wrap";

  /** Whether the book has D11's account-number key: a row in either of its tables. */
  private static boolean holdsAccountKey(Path bookFile, byte[] key) throws SQLException {
    DataSource readOnly = ConnectionFactory.readOnlyForFile(bookFile, key);
    try (Connection c = readOnly.getConnection()) {
      for (String table : ACCOUNT_KEY_TABLES) {
        if (tableExists(c, table) && count(c, table) > 0) {
          return true;
        }
      }
      return false;
    } finally {
      ConnectionFactory.forget(readOnly);
    }
  }

  /**
   * Step 4: the copy is encrypted as asked, passes {@code integrity_check}, is in journal mode
   * {@code DELETE}, and holds what the old book holds: the same schema, every table's row count and
   * every {@code v_chk_*} view's rows. {@code book_key_wrap} holds no rows, since a book with D11's
   * key was refused before the copy. Every connection to the copy is then closed, and it must have
   * left no {@code -wal}.
   */
  private static void verify(Path bookFile, byte[] oldKey, Path copy, byte[] newKey)
      throws SQLException {
    if (encrypted(copy) != (newKey != null)) {
      // A driver without the cipher writes a plain copy whatever the URI asks.
      throw new RekeyException(RekeyException.Reason.VERIFY_FAILED);
    }
    DataSource readOnly = ConnectionFactory.readOnlyForFile(bookFile, oldKey);
    try (Connection now = ConnectionFactory.forCheck(copy, newKey);
        Connection was = readOnly.getConnection()) {
      if (!List.of(List.of("ok")).equals(rows(now, "pragma integrity_check"))
          || !"delete".equalsIgnoreCase(single(now, "pragma journal_mode"))) {
        throw new RekeyException(RekeyException.Reason.VERIFY_FAILED);
      }
      String schema = "select type, name, tbl_name, sql from sqlite_master order by type, name";
      List<List<String>> tables = rows(was, schema);
      if (!tables.equals(rows(now, schema))) {
        throw new RekeyException(RekeyException.Reason.VERIFY_FAILED);
      }
      for (List<String> entry : tables) {
        String type = entry.get(0);
        String name = entry.get(1);
        boolean same;
        if ("table".equals(type) && WRAP_TABLE.equals(name)) {
          same = count(now, name) == 0;
        } else if ("table".equals(type)) {
          same = count(was, name) == count(now, name);
        } else if ("view".equals(type) && name.startsWith("v_chk_")) {
          String all = "select * from " + quote(name);
          same = sorted(rows(was, all)).equals(sorted(rows(now, all)));
        } else {
          same = true;
        }
        if (!same) {
          throw new RekeyException(RekeyException.Reason.VERIFY_FAILED);
        }
      }
    } finally {
      ConnectionFactory.forget(readOnly);
    }
    if (Files.exists(sidecar(copy, "-wal"), LinkOption.NOFOLLOW_LINKS)) {
      throw new RekeyException(RekeyException.Reason.VERIFY_FAILED);
    }
  }

  /**
   * The closed book must have nothing in a write-ahead log: the copy was made from the main file,
   * and a log left beside the book would be replayed into the new one. An empty log and the index
   * of a closed book are removed.
   */
  private static void requireNoWal(Path bookFile) throws IOException {
    Path wal = sidecar(bookFile, "-wal");
    if (Files.exists(wal, LinkOption.NOFOLLOW_LINKS)) {
      if (!Files.isRegularFile(wal, LinkOption.NOFOLLOW_LINKS) || Files.size(wal) != 0) {
        throw new IOException();
      }
      Files.delete(wal);
    }
    Files.deleteIfExists(sidecar(bookFile, "-shm"));
  }

  /** Makes the copy's bytes durable before it takes the book's name. */
  private static void force(Path file) throws IOException {
    try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
      channel.force(true);
    }
  }

  /** The folder's fsync after a rename; a failure is logged and reported, not thrown. */
  private static boolean syncFolder(Path bookFile, Log log, FolderSync sync) {
    try {
      sync.sync(bookFile);
      return true;
    } catch (IOException | RuntimeException e) {
      log.event(Code.BOOK_CLEANUP_FAILED).with(Field.EXCEPTION, e).emit();
      return false;
    }
  }

  /**
   * {@code <book>.keys.new} takes the key file's name, for a book that had no key file: never over
   * a file that appears there, which is set aside instead.
   */
  private static void linkFirstKeyFile(Path keysNew, Path bookFile, Log log, FolderSync sync)
      throws IOException {
    for (int tries = 1; ; tries++) {
      try {
        Book.link(keysNew, KeyFile.pathFor(bookFile));
        break;
      } catch (FileAlreadyExistsException e) {
        if (tries == 10) {
          throw e;
        }
        setAsideStray(bookFile, log, sync);
      }
    }
    // Only a second link by now, if it is there at all.
    Files.deleteIfExists(keysNew);
  }

  /**
   * Makes the key file's name free, when what is there is not the book's: see {@link #setAside}.
   * The folder is synced first: what is there may be the key file of the book that a removal of
   * encryption replaced, whose rename was not yet durable.
   *
   * @return whether anything was there
   */
  private static boolean setAsideStray(Path bookFile, Log log, FolderSync sync) throws IOException {
    Path keys = KeyFile.pathFor(bookFile);
    synchronized (KeyFile.WRITES) {
      if (!Files.exists(keys, LinkOption.NOFOLLOW_LINKS)) {
        return false;
      }
      sync.sync(bookFile);
      setAside(keys, bookFile, log);
      return true;
    }
  }

  /**
   * Renames a key file that no longer belongs to the book to {@code <book>.keys.unused}, or the
   * first {@code .unused.<n>} free: never over another, and never deleted.
   */
  static void setAside(Path keys, Path bookFile, Log log) throws IOException {
    Path target = unusedKeyFilePathFor(bookFile);
    for (int n = 2; Files.exists(target, LinkOption.NOFOLLOW_LINKS); n++) {
      if (n > 1_000) {
        throw new IOException();
      }
      target = bookFile.resolveSibling(unusedKeyFilePathFor(bookFile).getFileName() + "." + n);
    }
    // Without REPLACE_EXISTING: a file that appeared at the name meanwhile is not replaced.
    Files.move(keys, target);
    log.event(Code.BOOK_KEY_FILE_UNUSED).emit();
  }

  /** Whether the file is encrypted, as {@link Book#encryptedOnDisk} decides it. */
  private static boolean encrypted(Path file) {
    return Book.encryptedOnDisk(file);
  }

  private static void rollbackLogged(Path copy, Path keysNew, boolean keyWriteAttempted, Log log) {
    try {
      if (!keyWriteAttempted && Files.notExists(keysNew, LinkOption.NOFOLLOW_LINKS)) {
        // This run confirmed the name was absent before staging and never wrote it.
        removeCopy(copy, log);
      } else {
        rollback(copy, keysNew);
      }
    } catch (IOException | RuntimeException e) {
      log.event(Code.BOOK_CLEANUP_FAILED).with(Field.EXCEPTION, e).emit();
    }
  }

  /**
   * Undoes an attempt that stopped before the book's rename: {@code .keys.new} goes first, and the
   * copy, which tells a start that the book was not replaced, only once that deletion is durable.
   * The folder is synced as {@link KeyFile#syncFolder} does it: on POSIX, where a failure keeps the
   * copy; elsewhere (Windows) a folder cannot be opened, and the step is skipped, as for every
   * other rename here.
   */
  private static void rollback(Path copy, Path keysNew) throws IOException {
    Files.deleteIfExists(keysNew);
    // Even if the name is already absent, a previous rollback may not have synced its deletion.
    KeyFile.syncFolder(keysNew);
    removeCopySidecars(copy);
    Files.deleteIfExists(copy);
  }

  /**
   * When the copy is a second link to the book itself, the book was put in place: only the copy's
   * name is removed, once the book's own is durable, and a pending key file is left to be finished,
   * not rolled back.
   *
   * @return whether it was
   */
  private static boolean unlinkCopy(Path bookFile, Path copy, FolderSync sync) throws IOException {
    if (!Files.isRegularFile(copy, LinkOption.NOFOLLOW_LINKS)
        || !Files.isRegularFile(bookFile, LinkOption.NOFOLLOW_LINKS)
        || !Files.isSameFile(copy, bookFile)) {
      return false;
    }
    sync.sync(bookFile);
    Files.delete(copy);
    sync.sync(bookFile);
    return true;
  }

  /** Removes the copy and its sidecars; failures are logged, not thrown. */
  static void removeCopy(Path copy, Log log) {
    try {
      removeCopySidecars(copy);
    } catch (IOException | RuntimeException e) {
      log.event(Code.BOOK_CLEANUP_FAILED).with(Field.EXCEPTION, e).emit();
    }
    deleteLogged(copy, log);
  }

  /** After the copy's name: what a restore of an export looks the rows' ids up in. */
  private static final String IDS = "-ids";

  static Path idsPathFor(Path copy) {
    return sidecar(copy, IDS);
  }

  static void removeCopySidecars(Path copy) throws IOException {
    for (String suffix : new String[] {"-wal", "-shm", "-journal", IDS}) {
      Files.deleteIfExists(sidecar(copy, suffix));
    }
  }

  private static void deleteLogged(Path file, Log log) {
    try {
      Files.deleteIfExists(file);
    } catch (IOException | RuntimeException e) {
      log.event(Code.BOOK_CLEANUP_FAILED).with(Field.EXCEPTION, e).emit();
    }
  }

  private static Path sidecar(Path file, String suffix) {
    return file.resolveSibling(file.getFileName() + suffix);
  }

  private static boolean tableExists(Connection c, String table) throws SQLException {
    return !rows(
            c, "select name from sqlite_master where type = 'table' and name = " + literal(table))
        .isEmpty();
  }

  private static long count(Connection c, String table) throws SQLException {
    return Long.parseLong(single(c, "select count(*) from " + quote(table)));
  }

  private static String single(Connection c, String sql) throws SQLException {
    List<List<String>> rows = rows(c, sql);
    if (rows.size() != 1 || rows.get(0).size() != 1) {
      throw new SQLException();
    }
    return rows.get(0).get(0);
  }

  /**
   * Every row, each value as text: blobs in hex, null as null. Compared in memory only, never
   * logged. Raw SQL on a plain {@code Statement}: the schema's names are not jOOQ's to know.
   */
  private static List<List<String>> rows(Connection c, String sql) throws SQLException {
    List<List<String>> out = new ArrayList<>();
    try (Statement st = c.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      ResultSetMetaData meta = rs.getMetaData();
      int n = meta.getColumnCount();
      while (rs.next()) {
        List<String> row = new ArrayList<>(n);
        for (int i = 1; i <= n; i++) {
          Object v = rs.getObject(i);
          row.add(
              v instanceof byte[] b
                  ? HexFormat.of().formatHex(b)
                  : v == null ? null : v.toString());
        }
        out.add(row);
      }
    }
    return out;
  }

  private static List<List<String>> sorted(List<List<String>> rows) {
    List<List<String>> copy = new ArrayList<>(rows);
    copy.sort((a, b) -> Arrays.toString(a.toArray()).compareTo(Arrays.toString(b.toArray())));
    return copy;
  }

  private static String quote(String name) {
    return '"' + name.replace("\"", "\"\"") + '"';
  }

  private static String literal(String s) {
    return "'" + s.replace("'", "''") + "'";
  }

  private static RekeyException fail(Log log, RekeyException e) {
    log.event(Code.BOOK_REKEY_FAILED)
        .with(Field.REKEY_REASON, e.reason())
        .with(Field.EXCEPTION, e)
        .emit();
    return e;
  }
}
