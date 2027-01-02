package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.db.Tables.BOOK;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Backup;
import io.github.seud0nym.moneyredux.server.book.BackupException;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.BookException;
import io.github.seud0nym.moneyredux.server.book.BookFiles;
import io.github.seud0nym.moneyredux.server.book.BookKeyException;
import io.github.seud0nym.moneyredux.server.book.BookLock;
import io.github.seud0nym.moneyredux.server.book.BookSetup;
import io.github.seud0nym.moneyredux.server.book.BookUnlock;
import io.github.seud0nym.moneyredux.server.book.KeyFile;
import io.github.seud0nym.moneyredux.server.book.MachineKey;
import io.github.seud0nym.moneyredux.server.book.RecoveryKey;
import io.github.seud0nym.moneyredux.server.book.RecoveryMark;
import io.github.seud0nym.moneyredux.server.book.Rekey;
import io.github.seud0nym.moneyredux.server.book.RekeyException;
import io.github.seud0nym.moneyredux.server.book.Users;
import io.github.seud0nym.moneyredux.server.imports.ImportService;
import io.github.seud0nym.moneyredux.server.imports.ImportStatus;
import io.github.seud0nym.moneyredux.server.imports.NewBookFile;
import io.github.seud0nym.moneyredux.server.log.Code;
import io.github.seud0nym.moneyredux.server.log.Field;
import io.javalin.http.Context;
import io.javalin.http.Handler;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import org.jooq.DSLContext;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;

/**
 * One book the server serves, and its state (docs/schema-design.md D18.4, D18.9): no book yet,
 * locked, damaged, unlocked, being re-keyed or, at its end, closed ({@link #closeBook}). Only an
 * unlocked book's routes are served ({@link #serve}); every other state answers them 423 {@code
 * BOOK_LOCKED}, {@code BOOK_CLOSED}, or {@code BOOK_DAMAGED}, which only a restore ends. {@link
 * Books} has one for each book it opens.
 *
 * <p>Unlocking opens the book with its data key, runs Flyway's migrate and {@link Users#ensure},
 * and only then lets a book route in. Locking closes the book, which zeroes the data key held in
 * the connection factory. Setup makes the book file, encrypted from its first byte or, when the
 * user confirms, plain.
 *
 * <p>Secrets: a password arrives as bytes the caller zeroes; a typed recovery key as characters the
 * caller zeroes. Between setup's two steps the new data key and its wraps are held here, and zeroed
 * when setup finishes, starts again, or the server stops. An import that makes the book holds the
 * same ({@link #beginImport}), and keeps the data key, which is the recovery key, until the user
 * confirms it, the book is locked, or the server stops. Nothing secret is logged: reasons and
 * counts only.
 *
 * <p>Unlock attempts, setup and showing the recovery key run one at a time ({@link #attempts}).
 * Whatever the number of books, one Argon2id runs at a time ({@link
 * io.github.seud0nym.moneyredux.server.book.PasswordKey#derive}). Book requests hold a read lock
 * for their whole run; a state change takes the write lock, so the book is never closed under a
 * request.
 */
public final class BookHolder implements AutoCloseable {

  /** The request attribute that carries the open book to a handler, set by {@link #serve}. */
  static final String BOOK_ATTR = "moneyredux.book";

  /** The request attribute that carries the open book's import service, set by {@link #serve}. */
  static final String IMPORTS_ATTR = "moneyredux.imports";

  /** How long {@link #lock} waits for book requests in flight (an upload, say) to end. */
  static final long LOCK_WAIT_SECONDS = 30;

  /**
   * How long a sign-in, or a change to an account, waits for a restore, a re-key or an unlock to
   * end: not longer, as no one else can sign in meanwhile.
   */
  private static final long SIGN_IN_WAIT_SECONDS = 10;

  private final Path file;
  private final Log log;
  private final Locale locale;
  private final Function<Book, ImportService> importsFor;
  private final Path spoolDir;
  private final UnlockThrottle throttle;

  private final ReentrantReadWriteLock rw = new ReentrantReadWriteLock();
  private final ReentrantLock attempts = new ReentrantLock(true);

  /** {@link #LOCK_WAIT_SECONDS} in milliseconds; only tests shorten it. */
  long lockWaitMillis = TimeUnit.SECONDS.toMillis(LOCK_WAIT_SECONDS);

  private final List<Consumer<BookStatus>> listeners = new CopyOnWriteArrayList<>();
  private final List<Consumer<ImportStatus>> importListeners = new CopyOnWriteArrayList<>();

  // Written under the write lock; read under the read lock or, for status(), as volatiles.
  private volatile BookState state;

  /** It was closed before there was a book, so there is none for the list. */
  private volatile boolean closedUnmade;

  private volatile boolean encrypted;
  private Book book;
  private ImportService imports;

  /**
   * How the last import into this book ended, while the book is not open: for its next import
   * service to report. In memory only, with no names; gone once a restore replaces the book.
   */
  private volatile ImportService.Outcome lastImport;

  private volatile boolean closed;
  private BookLock fileLock;

  /**
   * Its files are being deleted, or it was only opened for that: nothing else is to be cleaned up
   * beside them.
   */
  private volatile boolean toDelete;

  /**
   * While there is no book, the service whose run makes it (D18.10); null once there is one. Made
   * with the holder, not at the first import: a new service empties the folder uploads spool to.
   */
  private volatile ImportService newBookImports;

  /**
   * The user has not confirmed they saved the recovery key of the book an import made. Kept across
   * a lock and a restart by {@link RecoveryMark}.
   */
  private volatile boolean recoveryUnconfirmed;

  /**
   * The open book has no {@code book} row yet ({@link BookStatus}). Read when a book opens, and
   * false once {@link #setUpNewBook} or an import has made the row. An import clears it from its
   * own thread, so without the locks.
   */
  private volatile boolean newBook;

  /**
   * A copy at {@code <book>.rekey} may hold a book's contents unencrypted ({@link BookStatus}).
   * Read at start and by {@link #notePlainCopy}, under attempts: a copy being made is not one left.
   */
  private volatile boolean plainCopy;

  /** How many times a restore has replaced a book, in whatever state ({@link BookStatus}). */
  private volatile int replacements;

  /** How many times the book password has been changed ({@link BookStatus}). */
  private volatile int passwordChanges;

  /**
   * The number of the current state ({@link BookStatus}); written with it, by {@link #enter}. It
   * starts at the time, not at zero, so that a restart gives no number a window already knows: the
   * book closed with the server that stopped.
   */
  private volatile long stateNumber = System.currentTimeMillis();

  /**
   * Under attempts: the open book was opened with its recovery key, and nothing since has shown
   * that the key file beside it is its own. A backup would then carry a password that may not work.
   */
  private boolean keyFileUnchecked;

  // Guarded by attempts.
  private PendingSetup pending;

  /** Guarded by attempts: a plain setup made the book, which has not opened yet. */
  private boolean madePlain;

  /** Guarded by attempts: an encrypt or a rotation whose new recovery key is not yet confirmed. */
  private PendingRekey rekeyPending;

  /**
   * The second step of encrypting or rotating: the current data key (null for a plain book), the
   * new one, its wraps, the new recovery key's last group to type, and the issuance it confirms.
   */
  private record PendingRekey(
      boolean rotate,
      byte[] oldKey,
      byte[] newKey,
      KeyFile keys,
      char[] lastGroup,
      String issuanceId) {
    void zero() {
      if (oldKey != null) {
        Arrays.fill(oldKey, (byte) 0);
      }
      Arrays.fill(newKey, (byte) 0);
      Arrays.fill(lastGroup, '\0');
    }
  }

  /**
   * A new recovery key that is still to be confirmed: the key in its grouped form, which the caller
   * zeroes, and the id of this issuance. The second step gives the id back, so that it finishes the
   * change whose key was shown with it, never a later one (another window's). The id is random and
   * tells nothing of the key; it is never logged.
   */
  record Issued(char[] recoveryKey, String issuanceId) {}

  /**
   * The first step of a rotation: the new recovery key, whether the book's machine key stops
   * working once it is finished, and whether anyone's sign-in password then stops unlocking the
   * book.
   */
  record Rotation(Issued issued, boolean machineKeyDropped, boolean signInUnlockDropped) {}

  /** See {@link #machineKeysFrom}. Set once, before the holder is served. */
  private volatile Supplier<List<byte[]>> machineKeySource = List::of;

  /** See {@link #listIn}. Set once, before the holder is served, as is the book's id in it. */
  private volatile BookList list;

  private volatile String id;

  /**
   * Written under attempts: who was the last to ask for something that may make the book while
   * there is none, and so is on its list once it is made. Null in standalone.
   */
  private volatile String maker;

  /**
   * Written under attempts: whose accounts were removed since the start. A request that one of them
   * sent just before must not make a book that nobody could open.
   */
  private final Set<String> gone = ConcurrentHashMap.newKeySet();

  /** See {@link #makeIn}. Set once, before the holder is served; null for any other book. */
  private volatile UnfinishedBook place;

  /**
   * Whether the book has been seen to have its {@code book} row, and so its name. Only a book with
   * a {@link #place} is asked.
   */
  private volatile boolean finished;

  /** Held while the list is told of a change; whoever holds it never waits for the book's locks. */
  private final Object listing = new Object();

  /** The list was not told of a change, as another one was going on; see {@link #refreshList}. */
  private volatile boolean listBehind;

  /**
   * Written under attempts: the import that is making the book; setup waits until it ends. Read
   * without it by {@link #isOpenTo}, which never waits.
   */
  private volatile ImportedBook importing;

  /** Guarded by attempts: the recovery key the window that ran the import may claim. */
  private PendingClaim claim;

  /**
   * Guarded by attempts: while the recovery key is unconfirmed, its last group, once it has been
   * claimed or shown: what {@link #confirmRecoveryKey} compares.
   */
  private char[] shownGroup;

  /** The claim token (as sent, in ASCII) and the data key of the book an import made. */
  private record PendingClaim(byte[] token, byte[] dataKey) {
    void zero() {
      Arrays.fill(token, (byte) 0);
      Arrays.fill(dataKey, (byte) 0);
    }
  }

  /** A data key unwrapped from the key file, checked to open this book, with that key file. */
  private record Unwrapped(KeyFile keys, byte[] dataKey) {}

  /**
   * The second step of an encrypted setup: the new data key, its wraps, the group to type and the
   * issuance it confirms.
   */
  private record PendingSetup(byte[] dataKey, KeyFile keys, char[] lastGroup, String issuanceId) {
    void zero() {
      Arrays.fill(dataKey, (byte) 0);
      Arrays.fill(lastGroup, '\0');
    }
  }

  BookHolder(
      Path file,
      Log log,
      Locale locale,
      Function<Book, ImportService> importsFor,
      Path spoolDir,
      UnlockThrottle throttle,
      BookState state,
      boolean encrypted,
      Book book) {
    this.file = file;
    this.log = log;
    this.locale = locale;
    this.importsFor = importsFor;
    this.spoolDir = spoolDir;
    this.throttle = throttle;
    this.state = state;
    this.encrypted = encrypted;
    this.plainCopy = encrypted && Rekey.plainCopyLeft(file);
    if (book != null) {
      attach(book, importsFor == null ? null : importsFor.apply(book), isNew(book));
      hear(imports);
    } else if (state == BookState.NO_BOOK && importsFor != null) {
      newBookImports = importsFor.apply(null);
      hear(newBookImports);
    }
  }

  /**
   * How to read the server's machine keys ({@code book-key-file}) again when the recovery key is
   * replaced, so that the book's own keeps working ({@link #beginRotate}).
   *
   * @param source gives the keys, zeroed here after use, or none if there are none to be had, with
   *     the reason already logged
   */
  void machineKeysFrom(Supplier<List<byte[]>> source) {
    machineKeySource = source;
  }

  /**
   * Has the list of books follow this book: told of its name from now on, and of the book itself
   * once it is made. Called once, before the holder is served.
   *
   * @param bookId the book's id there, or the one it will have
   */
  void listIn(BookList books, String bookId) {
    id = bookId;
    list = books;
    updateList();
    // Before the app's own listeners, which answer windows that then read the list.
    onChange(_ -> updateList());
    onImportChange(
        status -> {
          if (ImportStatus.DONE.equals(status.state())) {
            // The import may have given the book its name.
            updateList();
          }
        });
  }

  /**
   * The book is a further one, still to be made in a folder of its own: until it has its name and
   * base currency it is in no list, and only for whoever asked for it. Called once, before {@link
   * #listIn}.
   *
   * @param person as {@link #isOpenTo}
   */
  void makeIn(UnfinishedBook folder, String person) {
    place = folder;
    maker = person;
  }

  /** Whether this is a further book whose setup is not finished. */
  boolean isUnfinished() {
    return place != null && !finished;
  }

  /** Whether this person is the one whose setup it is ({@link #isUnfinished}). */
  boolean isUnfinishedOf(String person) {
    return isUnfinished() && Objects.equals(person, maker);
  }

  /** The list this book is in; null for a book that was opened by the caller ({@link #of}). */
  BookList list() {
    return list;
  }

  /** The book's id in the list; null without one. */
  String id() {
    return id;
  }

  /** Where the book's file is; null for {@link #of}'s. */
  Path file() {
    return file;
  }

  /** Tells the list of a change it has missed, if any: before it is shown, or a book route runs. */
  void refreshList() {
    if (listBehind && list != null) {
      updateList();
    }
  }

  /** One at a time, so that what was read first is not written last. */
  void updateList() {
    synchronized (listing) {
      listBehind = false;
      Listed now = listed();
      if (now == null) {
        listBehind = true;
      } else {
        boolean further = now.made() && place != null;
        if (further && !place.finish()) {
          // Noted before the book was finished, unless a failed import took that back just then.
          listBehind = true;
        }
        if (list.update(id, file, now) && further && place.listed() && maker == null) {
          // Standalone: it is the open book from now on, so the next start opens it again.
          list.usedBy(Users.LOCAL, id);
        }
      }
    }
  }

  /**
   * What the list of books shows of this one.
   *
   * @param made whether there is a book to list; a further one, once its setup is finished
   * @param nameKnown whether the book is open and its name was read
   * @param name the open book's own name; null if it has none yet, or is not known
   * @param maker who made the book, if this app did since its start ({@link
   *     UserAccounts.User#person})
   * @param signIns everyone who has signed in to this book through OIDC, names by subject, if the
   *     list wants them ({@link BookList#wantsSignIns}) and the book is open; else null
   */
  record Listed(
      boolean made, boolean nameKnown, String name, String maker, Map<String, String> signIns) {}

  /**
   * Null if the book is just being opened, closed or changed. Never waits: a lock or a stop may
   * hold the write lock while it waits for the import whose thread asks here.
   */
  private Listed listed() {
    Lock read = rw.readLock();
    if (!read.tryLock()) {
      return null;
    }
    try {
      boolean made = place == null ? state != BookState.NO_BOOK && !closedUnmade : finished;
      if (state != BookState.UNLOCKED || book == null) {
        return new Listed(made, false, null, maker, null);
      }
      try {
        return new Listed(
            made,
            true,
            book.dsl().fetchValue(BOOK.NAME),
            maker,
            list.wantsSignIns(id) ? Users.withSubjectsLike(book.dsl(), Oidc.SUBJECT_PREFIX) : null);
      } catch (DataAccessException e) {
        log.event(Code.BOOKS_NAME_NOT_READ).with(Field.EXCEPTION, e).emit();
        return new Listed(made, false, null, maker, null);
      }
    } finally {
      read.unlock();
    }
  }

  /**
   * Whether this person may use the book: they are on its list. Before there is a book, anyone may
   * make it; while an import makes it, only whoever started that, and a further book only whoever
   * asked for it. Never waits, as windows are told of the book under this check.
   *
   * @param person as {@link UserAccounts.User#person}; null in standalone, which has no people
   */
  boolean isOpenTo(String person) {
    if (person == null || list == null) {
      return true;
    }
    if (!list.isListed(id)) {
      if (state == BookState.NO_BOOK) {
        boolean anyones = importing == null && place == null;
        return !gone.contains(person) && (anyones || person.equals(maker));
      }
      // Made just now, by this person or by someone else while the first was asking.
      refreshList();
      if (!list.isListed(id)) {
        return !gone.contains(person) && person.equals(maker);
      }
    }
    return list.mayOpen(id, person);
  }

  /**
   * Runs what makes, replaces or copies the book, with attempts held, so that whether this person
   * may use it is still true when it runs: the book may have been made, or they been taken off its
   * list, while their request arrived. If it makes the book, they are the one person on its list.
   *
   * @throws ApiException 404 {@code NOT_FOUND}, or what {@code action} throws
   */
  <T> T runFor(String person, Supplier<T> action) {
    attempts.lock();
    try {
      requireOpenTo(person);
      if (state == BookState.NO_BOOK && importing == null) {
        maker = person;
      }
      return action.get();
    } finally {
      attempts.unlock();
    }
  }

  /** As for a book that does not exist. */
  private void requireOpenTo(String person) {
    if (!isOpenTo(person)) {
      throw new ApiException(404, ErrorCode.NOT_FOUND, Map.of());
    }
  }

  /**
   * For {@link BookStarter#toDelete}.
   *
   * @param lock as {@link #holdUntilClosed}; null if there is no folder to lock the book in
   */
  void holdToDelete(BookLock lock) {
    attempts.lock();
    try {
      toDelete = true;
      fileLock = lock;
    } finally {
      attempts.unlock();
    }
  }

  /** Has {@link #close} release the book's lock, once the book is closed. */
  void holdUntilClosed(BookLock lock) {
    attempts.lock();
    try {
      fileLock = lock;
    } finally {
      attempts.unlock();
    }
  }

  /**
   * Before the write that finishes a further book: has the next start keep it ({@link
   * UnfinishedBook#finish}). True for any other book.
   *
   * @return false if that could not be noted, which is logged: nothing may be written then
   */
  private boolean noteFinished() {
    return place == null || place.finish();
  }

  /** That write failed. */
  private void noteNotFinished() {
    if (isUnfinished()) {
      place.notFinished();
    }
  }

  /**
   * Before anything is made beside a book that does not exist yet: its folder, and the book's lock
   * if the start had no folder to take it in. The caller holds {@code attempts}.
   *
   * @throws ApiException 409 {@code BOOK_BUSY} if another app holds the book, 409 {@code
   *     BOOK_EXISTS} if one made it before the lock was taken, 500 {@code INTERNAL_ERROR} if it
   *     cannot be locked, or the folder of a further book not be made
   */
  private void prepareLockedFolder() {
    if (place == null) {
      BookStarter.prepareFolder(file, log);
    } else {
      try {
        place.begin();
      } catch (IOException | RuntimeException e) {
        log.event(Code.BOOK_FAILED)
            .with(Field.BOOK_REASON, BookException.Reason.OPEN_FAILED)
            .with(Field.EXCEPTION, e)
            .emit();
        throw internal();
      }
    }
    if (fileLock == null) {
      BookLock lock;
      try {
        lock = BookStarter.lock(file, log);
      } catch (BookException e) {
        throw e.reason() == BookException.Reason.IN_USE
            ? conflict(ErrorCode.BOOK_BUSY)
            : internal();
      }
      // Again, under the lock: an app that made the book and left since the caller looked must not
      // have its key file replaced.
      if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
        lock.close();
        throw conflict(ErrorCode.BOOK_EXISTS);
      }
      fileLock = lock;
    }
  }

  /**
   * A holder over a book that is already open: unlocked, with no file of its own to lock, set up or
   * unlock. For tests and callers that open the book themselves; the caller closes the book and the
   * service.
   *
   * @param imports the book's import service, or null for no import routes
   */
  public static BookHolder of(Book book, ImportService imports) {
    BookHolder h =
        new BookHolder(
            null,
            null,
            Locale.ROOT,
            imports == null ? null : b -> imports,
            imports == null ? null : imports.spoolDir(),
            new UnlockThrottle(),
            BookState.UNLOCKED,
            false,
            null);
    h.attach(book, imports, isNew(book));
    h.hear(imports);
    return h;
  }

  /** The state and whether the book is encrypted. */
  public BookStatus status() {
    rw.readLock().lock();
    try {
      return new BookStatus(
          state,
          encrypted,
          state == BookState.UNLOCKED && encrypted && recoveryUnconfirmed,
          replacements,
          stateNumber,
          passwordChanges,
          state == BookState.UNLOCKED && newBook,
          encrypted && plainCopy);
    } finally {
      rw.readLock().unlock();
    }
  }

  /** The state alone. Read without the lock, so it never waits. */
  BookState state() {
    return state;
  }

  /** Whether an encrypted book is open now. Read without the lock, so it never waits. */
  public boolean isUnlockedEncrypted() {
    return state == BookState.UNLOCKED && encrypted;
  }

  /**
   * Takes the write lock, which the caller unlocks, once the book requests in flight have ended.
   *
   * @throws ApiException 409 {@code BOOK_BUSY} if they do not end within {@link #LOCK_WAIT_SECONDS}
   */
  private Lock writeLockInTime() {
    Lock write = rw.writeLock();
    try {
      if (!write.tryLock(lockWaitMillis, TimeUnit.MILLISECONDS)) {
        throw conflict(ErrorCode.BOOK_BUSY);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw conflict(ErrorCode.BOOK_BUSY);
    }
    return write;
  }

  /** Under the write lock: the only way the state changes, so that its number does too. */
  private void enter(BookState next) {
    closedUnmade |= next == BookState.CLOSED && state == BookState.NO_BOOK;
    state = next;
    stateNumber++;
  }

  /** The current Flyway version, or null when no book is open. */
  public Integer schemaVersion() {
    rw.readLock().lock();
    try {
      if (state != BookState.UNLOCKED || book == null) {
        return null;
      }
      var history = DSL.table(DSL.name("flyway_schema_history"));
      var version = DSL.field(DSL.name("version"), String.class);
      var success = DSL.field(DSL.name("success"), Boolean.class);
      return book.dsl()
          .select(DSL.max(version.cast(Integer.class)))
          .from(history)
          .where(success.isTrue())
          .fetchOne(0, Integer.class);
    } finally {
      rw.readLock().unlock();
    }
  }

  /** Whether the import routes are served (once the book is unlocked). */
  boolean importsEnabled() {
    return importsFor != null;
  }

  /** Where an upload too big for memory is spooled; null without imports. */
  Path spoolDir() {
    return spoolDir;
  }

  /** Called with the new status after each change, from the thread that made it. */
  void onChange(Consumer<BookStatus> listener) {
    listeners.add(listener);
  }

  /** Called with each import status of whichever book is open. */
  void onImportChange(Consumer<ImportStatus> listener) {
    importListeners.add(listener);
  }

  /**
   * Runs a book route's handler with the open book (attributes {@link #BOOK_ATTR} and {@link
   * #IMPORTS_ATTR}), holding the read lock throughout, so the book cannot be closed under it.
   *
   * @throws ApiException 423 {@code BOOK_LOCKED} unless the book is unlocked, or {@code
   *     BOOK_DAMAGED} or {@code BOOK_CLOSED}; 404 {@code NOT_FOUND} if whoever is signed in may not
   *     open it
   */
  void serve(Context ctx, Handler handler) throws Exception {
    Lock read = rw.readLock();
    read.lock();
    try {
      // Here, where the book cannot be made any more by someone else meanwhile.
      requireOpenTo(SignIn.person(ctx));
      if (state != BookState.UNLOCKED || book == null) {
        throw switch (state) {
          case DAMAGED -> damaged();
          case CLOSED -> notOpen();
          default -> locked();
        };
      }
      ctx.attribute(BOOK_ATTR, book);
      ctx.attribute(IMPORTS_ATTR, imports);
      handler.handle(ctx);
    } finally {
      read.unlock();
    }
  }

  /**
   * Runs an import route's handler: as {@link #serve} with an open book, and also while there is no
   * book, with no {@link #BOOK_ATTR} and the service that makes one.
   *
   * @throws ApiException 423 {@code BOOK_LOCKED} while the book is locked or being re-keyed
   */
  void serveImport(Context ctx, Handler handler) throws Exception {
    ImportService making = newBookImports;
    if (state != BookState.NO_BOOK || making == null) {
      serve(ctx, handler);
      return;
    }
    // Without the read lock: there is no book to hold open, and starting the import takes attempts,
    // which a setup that is finishing holds while it waits for the readers to end.
    ctx.attribute(IMPORTS_ATTR, making);
    handler.handle(ctx);
  }

  /** The locale a new book is made with. */
  Locale locale() {
    return locale;
  }

  // ---- unlock and lock -------------------------------------------------------------------------

  /**
   * Unlocks with the book password ({@code password} as {@code PasswordKey.utf8Nfc}, which the
   * caller zeroes) or, when it is null, the typed recovery key. Already unlocked: nothing is
   * checked.
   *
   * @param client the client's address, for the throttle
   * @param exempt the client is loopback or the standalone window: not held by the global ceiling
   * @throws ApiException 401 {@code UNLOCK_FAILED}, 400 {@code RECOVERY_KEY_INVALID}, 409 {@code
   *     BOOK_KEY_FILE_MISSING}, {@code BOOK_KEY_FILE_INVALID} or {@code NO_BOOK}, 423 {@code
   *     BOOK_LOCKED} while re-keying or {@code BOOK_DAMAGED}, 429 {@code UNLOCK_THROTTLED}, 500
   *     {@code INTERNAL_ERROR}
   */
  BookStatus unlock(byte[] password, char[] recoveryKey, String client, boolean exempt) {
    if (state == BookState.REKEYING) {
      throw locked();
    }
    attempts.lock();
    try {
      switch (state) {
        case UNLOCKED -> {
          return status();
        }
        case NO_BOOK -> throw conflict(ErrorCode.NO_BOOK);
        case REKEYING -> throw locked();
        case DAMAGED -> throw damaged();
        case CLOSED -> throw notOpen();
        case LOCKED -> {}
      }
      throttle(client, exempt);
      if (!Rekey.settleKept(file, log)) {
        throw internal();
      }
      // The recovery key does not read the key file, so it unlocks even if this cannot finish.
      if (!finishPendingKeyFile() && password != null) {
        throw internal();
      }
      Book opened;
      try {
        opened =
            password != null
                ? BookUnlock.withPassword(file, password, log)
                : BookUnlock.withRecoveryKey(file, CharBuffer.wrap(recoveryKey), log);
      } catch (BookKeyException e) {
        // Logged by BookUnlock with its reason.
        throw refused(e.reason(), client, exempt);
      } catch (BookException e) {
        // Logged by Book with its reason.
        throw internal();
      }
      throttle.succeeded(client);
      if (password == null) {
        // Typed in full, so it was saved.
        RecoveryMark.clear(file, log);
      }
      publish(opened, true);
      keyFileUnchecked = password == null;
      log.event(Code.BOOK_UNLOCKED).emit();
      return status();
    } finally {
      attempts.unlock();
    }
  }

  /**
   * Opens a plain book that did not reopen after a re-key or a restore: it is {@code LOCKED} with
   * nothing to unlock it with. As at a start, one that now shows it is damaged becomes {@code
   * DAMAGED}. Already unlocked: nothing changes.
   *
   * @throws ApiException 409 {@code NO_BOOK}, 423 {@code BOOK_LOCKED} for an encrypted book (which
   *     is unlocked instead) or while re-keying, or {@code BOOK_DAMAGED} or {@code BOOK_CLOSED},
   *     500 {@code INTERNAL_ERROR} if it still does not open
   */
  BookStatus reopenPlain() {
    if (state == BookState.REKEYING) {
      throw locked();
    }
    attempts.lock();
    try {
      switch (state) {
        case UNLOCKED -> {
          return status();
        }
        case NO_BOOK -> throw conflict(ErrorCode.NO_BOOK);
        case REKEYING -> throw locked();
        case DAMAGED -> throw damaged();
        case CLOSED -> throw notOpen();
        case LOCKED -> {}
      }
      if (encrypted) {
        throw locked();
      }
      if (!Rekey.settleKept(file, log)) {
        throw internal();
      }
      // A plain book needs no key file, so it opens even if this cannot finish.
      finishPendingKeyFile();
      Book opened;
      try {
        opened = Book.open(file, log);
      } catch (BookException e) {
        // Logged by Book with its reason.
        if (Book.damaged(file, e)) {
          becomeDamaged();
          throw damaged();
        }
        throw internal();
      }
      publish(opened, false);
      return status();
    } finally {
      attempts.unlock();
    }
  }

  /**
   * At start, in server mode: unlocks a locked book with its own machine key, if that is among the
   * server's (D18.5). If none opens it, the book stays locked, the reason is logged once ({@code
   * book.unlock_failed}, by {@link BookUnlock}, or {@code book.failed} by the book), and browser
   * unlock still works.
   *
   * @param machineKeys not changed, the caller zeroes them
   * @return whether the book is now unlocked
   */
  boolean unlockWithMachineKey(List<byte[]> machineKeys) {
    attempts.lock();
    try {
      if (state != BookState.LOCKED) {
        return state == BookState.UNLOCKED;
      }
      if (!Rekey.settleKept(file, log)) {
        return false;
      }
      return open(() -> BookUnlock.withMachineKey(file, machineKeys, log));
    } finally {
      attempts.unlock();
    }
  }

  /**
   * After a sign-in: unlocks a locked book with the password just used, if that user has a wrap in
   * the key file (D18.5). Without one, or if the book cannot be opened or served (the reason is
   * logged), the book stays locked, and the unlock screen asks for its own password. It never
   * throws for that: the sign-in itself is good.
   *
   * @param holder the user's ({@link KeyFile#userHolder})
   * @param password as {@code PasswordKey.utf8Nfc}; not changed, the caller zeroes it
   */
  void unlockWithUserPassword(String holder, byte[] password) {
    if (state != BookState.LOCKED || !attemptsInTime()) {
      return;
    }
    try {
      if (state == BookState.LOCKED
          && Rekey.settleKept(file, log)
          && finishPendingKeyFile()
          && keyFileWith(holder) != null) {
        open(() -> BookUnlock.withSecret(file, holder, password, log));
      }
    } catch (RuntimeException e) {
      // Such as an import folder that cannot be written: no error handler sees it, so log it here.
      log.event(Code.BOOK_SIGN_IN_UNLOCK_FAILED).with(Field.EXCEPTION, e).emit();
    } finally {
      attempts.unlock();
    }
  }

  /**
   * Under attempts, with a locked book: opens it through its key file, and serves it.
   *
   * @return false if it stays locked; the reason is logged
   */
  private boolean open(Supplier<Book> unlock) {
    Book opened;
    try {
      opened = unlock.get();
    } catch (BookException | BookKeyException e) {
      // Logged with its reason by BookUnlock or Book.
      return false;
    }
    try {
      publish(opened, true);
      keyFileUnchecked = false;
    } catch (ApiException e) {
      // Logged by publish; the book was closed again.
      return false;
    }
    log.event(Code.BOOK_UNLOCKED).emit();
    return true;
  }

  /**
   * Locks: closes the book, which zeroes its data key, shows the unlock screen in every window, and
   * discards an encrypt or rotation not yet confirmed. Already locked: nothing changes. A refused
   * lock leaves the change pending.
   *
   * @throws ApiException 409 {@code NO_BOOK}, {@code BOOK_NOT_ENCRYPTED}, or {@code BOOK_BUSY}
   *     while an import runs or book requests do not end in time, 423 {@code BOOK_DAMAGED}
   */
  BookStatus lock() {
    attempts.lock();
    try {
      BookState now = state;
      if (now == BookState.NO_BOOK) {
        throw conflict(ErrorCode.NO_BOOK);
      }
      if (now == BookState.DAMAGED) {
        throw damaged();
      }
      if (now == BookState.CLOSED) {
        throw notOpen();
      }
      if (!encrypted) {
        throw conflict(ErrorCode.BOOK_NOT_ENCRYPTED);
      }
      retryLeftCopy();
      if (now != BookState.UNLOCKED) {
        return status();
      }
      Lock write = writeLockInTime();
      boolean locked = false;
      try {
        if (imports != null && ImportStatus.RUNNING.equals(imports.status().state())) {
          throw conflict(ErrorCode.BOOK_BUSY);
        }
        enter(BookState.LOCKED);
        locked = true;
        dropRekeyPending();
        dropClaim();
        closeOpenBook();
      } finally {
        write.unlock();
        if (locked) {
          // Even when closing reported an error, the book is gone from this holder and its key
          // with it: every window must show the unlock screen. The error still reaches the caller.
          log.event(Code.BOOK_LOCKED).emit();
          notifyListeners(status());
        }
      }
      return status();
    } finally {
      attempts.unlock();
    }
  }

  // ---- setup -----------------------------------------------------------------------------------

  /**
   * Setup's first step: makes the data key and wraps it with {@code password} (Argon2id), holds
   * both until {@link #finishEncryptedSetup}, and returns the recovery key, which the caller
   * zeroes. A setup already pending is replaced, and its issuance can no longer be confirmed.
   *
   * @throws ApiException 409 {@code BOOK_EXISTS}
   */
  Issued beginEncryptedSetup(byte[] password) {
    attempts.lock();
    try {
      requireNoBook();
      byte[] dataKey = BookUnlock.newDataKey();
      try {
        KeyFile keys = KeyFile.create(dataKey, password);
        char[] formatted = RecoveryKey.format(dataKey);
        char[] last = Arrays.copyOfRange(formatted, formatted.length - 4, formatted.length);
        String issuanceId = newIssuanceId();
        dropPending();
        pending = new PendingSetup(dataKey, keys, last, issuanceId);
        return new Issued(formatted, issuanceId);
      } catch (RuntimeException e) {
        Arrays.fill(dataKey, (byte) 0);
        throw e;
      }
    } finally {
      attempts.unlock();
    }
  }

  /**
   * Setup's second step: once the recovery key's last group is typed back, writes the key file and
   * makes the book, encrypted from its first byte, then opens it.
   *
   * @param issuanceId the one {@link #beginEncryptedSetup} returned with the key
   * @throws ApiException 400 {@code RECOVERY_NOT_CONFIRMED} (the setup stays pending), 409 {@code
   *     BOOK_EXISTS}, {@code SETUP_NOT_STARTED} or {@code RECOVERY_KEY_SUPERSEDED} (a later setup
   *     is pending, and stays so), 500 {@code INTERNAL_ERROR}
   */
  BookStatus finishEncryptedSetup(String issuanceId, char[] lastGroup) {
    attempts.lock();
    try {
      requireNoBook();
      if (pending == null) {
        throw conflict(ErrorCode.SETUP_NOT_STARTED);
      }
      requireConfirmed(issuanceId, lastGroup, pending.issuanceId(), pending.lastGroup());
      prepareLockedFolder();
      try {
        // The wraps first: a book never exists without the file that opens it.
        writeFirstKeyFile(pending.keys());
      } catch (BookKeyException e) {
        // Logged by KeyFile with its reason.
        throw internal();
      }
      Book made;
      try {
        made = Book.create(file, pending.dataKey(), log);
      } catch (BookException e) {
        // Logged by Book. If no book was made its wraps go too. If a file was left, the wraps stay
        // with it, since they may be all that opens it; and if it is this setup's book (made,
        // then not reopened), the window turns to the unlock screen for it, as when it does not
        // open below.
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
          deleteKeyFile();
        } else if (e.reason() != BookException.Reason.ALREADY_EXISTS) {
          dropPending();
          becomeLocked();
        }
        throw internal();
      }
      dropPending();
      // Confirmed above; a mark here could only be an earlier book's.
      RecoveryMark.clear(file, log);
      try {
        publish(made, true);
      } catch (RuntimeException e) {
        // The encrypted book and its key file exist: the password opens it from now on.
        becomeLocked();
        throw e;
      }
      return status();
    } finally {
      attempts.unlock();
    }
  }

  /**
   * Makes a plain book, once the user has confirmed it is not to be encrypted.
   *
   * @throws ApiException 409 {@code BOOK_EXISTS}, 500 {@code INTERNAL_ERROR}
   */
  BookStatus setupPlain() {
    attempts.lock();
    try {
      Book made;
      if (madePlain) {
        // A plain setup made the book but it did not open (its user, its import service): open it
        // again rather than make another, as a start would.
        requireNoBookState();
        try {
          made = Book.open(file, log);
        } catch (BookException e) {
          // Logged by Book.
          throw internal();
        }
      } else {
        requireNoBook();
        dropPending();
        prepareLockedFolder();
        try {
          made = Book.create(file, log);
        } catch (BookException e) {
          // Logged by Book. A file this setup made but did not reopen is its book: a retry opens
          // it rather than refuse it as one that exists.
          if (e.reason() != BookException.Reason.ALREADY_EXISTS
              && Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            madePlain = true;
          }
          throw internal();
        }
        madePlain = true;
      }
      publish(made, false);
      madePlain = false;
      return status();
    } finally {
      attempts.unlock();
    }
  }

  /**
   * Gives the open book, which has no {@code book} row, its name, its base currency and the starter
   * data ({@link BookSetup#create}), in the user's language.
   *
   * @param name the book's name, checked; never logged
   * @param baseCurrency a current currency, checked
   * @param localeOf the locale of the user who asks, read from the open book
   * @throws ApiException 409 {@code NO_BOOK}, {@code BOOK_EXISTS} if it has the row already, or
   *     {@code BOOK_BUSY} while an import runs or book requests do not end in time, 423 {@code
   *     BOOK_LOCKED}, or 500 {@code INTERNAL_ERROR} if a further book could not be noted as
   *     finished
   * @throws BookException {@code SETUP_FAILED}, with nothing changed
   */
  BookStatus setUpNewBook(String name, String baseCurrency, Function<DSLContext, String> localeOf) {
    attempts.lock();
    try {
      requireOpen();
      // Not the read lock: an import's upload holds that until its run has started, so a run that
      // is to fill this book cannot start between the check for one and the end of the setup.
      Lock write = writeLockInTime();
      try {
        if (!newBook) {
          throw conflict(ErrorCode.BOOK_EXISTS);
        }
        if (imports != null && ImportStatus.RUNNING.equals(imports.status().state())) {
          throw conflict(ErrorCode.BOOK_BUSY);
        }
        String userLocale = localeOf.apply(book.dsl());
        if (!noteFinished()) {
          throw internal();
        }
        try {
          BookSetup.create(book.dsl(), name, baseCurrency, userLocale);
          newBook = false;
          finished = true;
        } catch (BookException e) {
          if (e.reason() == BookException.Reason.ALREADY_SET_UP) {
            throw conflict(ErrorCode.BOOK_EXISTS);
          }
          throw e;
        } finally {
          noteNotFinished();
        }
      } finally {
        write.unlock();
      }
    } finally {
      attempts.unlock();
    }
    notifyListeners(status());
    return status();
  }

  /**
   * Gives the open book another name, inside a book route ({@link #serve}), and has the list of
   * books take it.
   *
   * @param name checked; never logged
   * @return the {@code uid} of the {@code book} row
   * @throws ApiException 409 {@code NO_BOOK} if the book has no name yet: setup gives it one
   */
  String rename(DSLContext dsl, String name) {
    String uid = dsl.update(BOOK).set(BOOK.NAME, name).returning(BOOK.UID).fetchOne(BOOK.UID);
    if (uid == null) {
      throw conflict(ErrorCode.NO_BOOK);
    }
    if (list != null) {
      updateList();
    }
    return uid;
  }

  // ---- a book made by an import (D18.10) -------------------------------------------------------

  /**
   * The book an import is to make, since there is none: its data key is made and wrapped with
   * {@code password} now (Argon2id), so the password itself is not kept for the run. No file is
   * made until the run has read the Money file. Until the run ends, setup and another import are
   * refused. A setup already pending is dropped.
   *
   * @param password as {@code PasswordKey.utf8Nfc}, which the caller zeroes; null for a plain book
   * @return for {@code ImportService.start}, which closes it
   * @throws ApiException 409 {@code BOOK_EXISTS}, or {@code BOOK_BUSY} while another import makes
   *     the book
   */
  ImportedBook beginImport(byte[] password) {
    attempts.lock();
    try {
      requireNoBook();
      dropPending();
      ImportedBook next;
      if (password == null) {
        next = new ImportedBook(null, null, null);
      } else {
        byte[] dataKey = BookUnlock.newDataKey();
        try {
          next = new ImportedBook(dataKey, KeyFile.create(dataKey, password), newClaimToken());
        } catch (RuntimeException e) {
          Arrays.fill(dataKey, (byte) 0);
          throw e;
        }
      }
      importing = next;
      return next;
    } finally {
      attempts.unlock();
    }
  }

  /** 32 random bytes in base64url, as ASCII bytes. */
  private static byte[] newClaimToken() {
    byte[] raw = new byte[32];
    new SecureRandom().nextBytes(raw);
    try {
      return Base64.getUrlEncoder().withoutPadding().encode(raw);
    } finally {
      Arrays.fill(raw, (byte) 0);
    }
  }

  /** See {@link #beginImport}. Its run calls it from the import's own thread. */
  final class ImportedBook implements NewBookFile {
    private final byte[] dataKey;
    private final KeyFile keys;
    private final byte[] token;

    // Guarded by attempts.
    private Book made;
    private boolean tried;
    private boolean anothers;
    private boolean kept;
    private boolean served;

    private ImportedBook(byte[] dataKey, KeyFile keys, byte[] token) {
      this.dataKey = dataKey;
      this.keys = keys;
      this.token = token;
    }

    /** What the window that started the import claims the recovery key with; null if plain. */
    String claimToken() {
      return token == null ? null : new String(token, StandardCharsets.US_ASCII);
    }

    @Override
    public Book create() {
      attempts.lock();
      try {
        if (closed) {
          throw new ApiException(503, ErrorCode.SHUTTING_DOWN, Map.of());
        }
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
          // Not made by this server: its key file, if it has one, must not be replaced.
          throw conflict(ErrorCode.BOOK_EXISTS);
        }
        prepareLockedFolder();
        if (keys != null) {
          // The wraps first, as in setup: a book never exists without the file that opens it.
          writeFirstKeyFile(keys);
          RecoveryMark.set(file, log);
        }
        tried = true;
        try {
          made = Book.create(file, dataKey, log);
        } catch (BookException e) {
          // Logged by Book. close() clears up: until then the state stays as it is, since an unlock
          // would wait, holding attempts, for this run, which needs attempts to end.
          anothers = e.reason() == BookException.Reason.ALREADY_EXISTS;
          throw e;
        }
        Users.ensure(made.dsl(), Users.LOCAL, Users.LOCAL, locale.toLanguageTag());
        return made;
      } finally {
        attempts.unlock();
      }
    }

    @Override
    public void keep() {
      attempts.lock();
      try {
        kept = true;
        finished = true;
        boolean isEncrypted = dataKey != null;
        rw.writeLock().lock();
        try {
          if (closed) {
            // The server stopped meanwhile: close() closes the book.
            return;
          }
          // Kept only once the import has filled it, its book row included.
          attach(made, newBookImports, false);
          enter(BookState.UNLOCKED);
          encrypted = isEncrypted;
          recoveryUnconfirmed = isEncrypted;
          if (isEncrypted) {
            claim = new PendingClaim(token.clone(), dataKey.clone());
          }
          served = true;
        } finally {
          rw.writeLock().unlock();
        }
      } finally {
        attempts.unlock();
      }
      notifyListeners(status());
    }

    @Override
    public void close() {
      attempts.lock();
      try {
        if (made != null && !served) {
          closeQuietly(made);
        }
        if (tried && !kept) {
          if (made != null) {
            Book.discard(file, log);
          }
          leaveOrDelete();
        }
        if (served) {
          newBookImports = null;
        }
      } finally {
        if (dataKey != null) {
          Arrays.fill(dataKey, (byte) 0);
          Arrays.fill(token, (byte) 0);
        }
        if (importing == this) {
          importing = null;
        }
        attempts.unlock();
      }
    }

    /**
     * After a run that kept no book: with no file at its path, its key file goes too. A file that
     * is there after all keeps the key file, which may be all that opens it, and is treated as
     * setup treats one: this run's own book, empty, is offered for unlock, or opened by a plain
     * setup. One that is another process's is left alone.
     */
    private void leaveOrDelete() {
      if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
        if (keys != null) {
          deleteKeyFile();
          RecoveryMark.clear(file, log);
        }
      } else if (!anothers) {
        if (keys != null) {
          becomeLocked();
        } else {
          madePlain = true;
        }
      }
    }
  }

  /**
   * The recovery key of the book an import made, in its grouped form, which the caller zeroes, for
   * the window that holds the import's claim token. It may be claimed again until it is confirmed.
   *
   * @throws ApiException 409 {@code RECOVERY_CLAIM_INVALID}: another token, or nothing to claim
   *     (the key was confirmed, or the book locked, since)
   */
  char[] claimRecoveryKey(char[] claimToken) {
    attempts.lock();
    try {
      if (claim == null || !sameToken(claimToken, claim.token())) {
        throw conflict(ErrorCode.RECOVERY_CLAIM_INVALID);
      }
      char[] formatted = RecoveryKey.format(claim.dataKey());
      rememberShown(formatted);
      return formatted;
    } finally {
      attempts.unlock();
    }
  }

  /** Compares in constant time. */
  private static boolean sameToken(char[] sent, byte[] expected) {
    ByteBuffer encoded = StandardCharsets.UTF_8.encode(CharBuffer.wrap(sent));
    byte[] bytes = new byte[encoded.remaining()];
    encoded.get(bytes);
    try {
      return MessageDigest.isEqual(bytes, expected);
    } finally {
      Arrays.fill(bytes, (byte) 0);
      Arrays.fill(encoded.array(), (byte) 0);
    }
  }

  /**
   * The user has saved the recovery key, which was claimed or shown: its last group typed back. The
   * claim is then void and the notice goes. Already confirmed: nothing is checked.
   *
   * @throws ApiException 400 {@code RECOVERY_NOT_CONFIRMED}, 409 {@code NO_BOOK}, {@code
   *     BOOK_NOT_ENCRYPTED} or {@code SETUP_NOT_STARTED} (the key was not shown since the book was
   *     opened), 423 {@code BOOK_LOCKED}
   */
  BookStatus confirmRecoveryKey(char[] lastGroup) {
    attempts.lock();
    try {
      requireOpen();
      if (!encrypted) {
        throw conflict(ErrorCode.BOOK_NOT_ENCRYPTED);
      }
      if (!recoveryUnconfirmed) {
        return status();
      }
      if (shownGroup == null) {
        throw conflict(ErrorCode.SETUP_NOT_STARTED);
      }
      if (!sameGroup(lastGroup, shownGroup)) {
        throw new ApiException(400, ErrorCode.RECOVERY_NOT_CONFIRMED, Map.of());
      }
      recoveryConfirmed();
    } finally {
      attempts.unlock();
    }
    notifyListeners(status());
    return status();
  }

  // Under attempts.
  private void rememberShown(char[] formatted) {
    if (recoveryUnconfirmed) {
      if (shownGroup != null) {
        Arrays.fill(shownGroup, '\0');
      }
      shownGroup = Arrays.copyOfRange(formatted, formatted.length - 4, formatted.length);
    }
  }

  /** Under attempts: the recovery key was confirmed, or replaced by one that was. */
  private void recoveryConfirmed() {
    recoveryUnconfirmed = false;
    dropClaim();
    RecoveryMark.clear(file, log);
  }

  /** Under attempts: the key a window could claim is dropped, and its claim token void. */
  private void dropClaim() {
    if (claim != null) {
      claim.zero();
      claim = null;
    }
    if (shownGroup != null) {
      Arrays.fill(shownGroup, '\0');
      shownGroup = null;
    }
  }

  // ---- show the recovery key -------------------------------------------------------------------

  /**
   * The recovery key of the unlocked book, after its password is typed again: {@code [grouped,
   * hex]}, which the caller zeroes. Throttled like an unlock.
   *
   * @throws ApiException 401 {@code UNLOCK_FAILED}, 409 {@code BOOK_NOT_ENCRYPTED}, {@code
   *     NO_BOOK}, {@code BOOK_KEY_FILE_MISSING} or {@code BOOK_KEY_FILE_INVALID}, 423 {@code
   *     BOOK_LOCKED}, 429 {@code UNLOCK_THROTTLED}
   */
  char[][] recoveryKey(byte[] password, String client, boolean exempt) {
    if (state == BookState.REKEYING) {
      throw locked();
    }
    attempts.lock();
    try {
      requireOpen();
      if (!encrypted) {
        throw conflict(ErrorCode.BOOK_NOT_ENCRYPTED);
      }
      throttle(client, exempt);
      byte[] dataKey = unwrapChecked(password, client, exempt).dataKey();
      try {
        char[] formatted = RecoveryKey.format(dataKey);
        rememberShown(formatted);
        return new char[][] {formatted, RecoveryKey.hex(dataKey)};
      } finally {
        Arrays.fill(dataKey, (byte) 0);
      }
    } finally {
      attempts.unlock();
    }
  }

  // ---- encrypt, rotate, remove encryption, change password (D18.6) -----------------------------

  /**
   * Encrypt this book, step 1: makes a new data key and wraps it with {@code password}, holds both
   * until {@link #finishEncrypt}, and returns the recovery key, which the caller zeroes. A change
   * already pending is replaced, and its issuance can no longer be confirmed.
   *
   * @throws ApiException 409 {@code BOOK_ENCRYPTED} or {@code NO_BOOK}, 423 {@code BOOK_LOCKED}
   */
  Issued beginEncrypt(byte[] password) {
    attempts.lock();
    try {
      requireOpen();
      if (encrypted) {
        throw conflict(ErrorCode.BOOK_ENCRYPTED);
      }
      byte[] newKey = BookUnlock.newDataKey();
      try {
        return pendRekey(false, null, newKey, KeyFile.create(newKey, password));
      } catch (RuntimeException e) {
        Arrays.fill(newKey, (byte) 0);
        throw e;
      }
    } finally {
      attempts.unlock();
    }
  }

  /**
   * Encrypt this book, step 2: once the recovery key's last group is typed back, copies the book
   * into an encrypted file, verifies it and swaps it in (state {@code REKEYING} meanwhile), then
   * opens it.
   *
   * @param issuanceId the one {@link #beginEncrypt} returned with the key
   * @throws ApiException 400 {@code RECOVERY_NOT_CONFIRMED} (the change stays pending), 409 {@code
   *     SETUP_NOT_STARTED}, {@code RECOVERY_KEY_SUPERSEDED} (a later change is pending, and stays
   *     so), {@code BOOK_ENCRYPTED}, {@code NO_BOOK} or {@code BOOK_BUSY} (an import is running),
   *     423 {@code BOOK_LOCKED}, 500 {@code BOOK_REKEY_FAILED} (the old book is open, unchanged),
   *     {@code BOOK_REKEY_KEY_FILE_PENDING} (the change is made and the book open) or {@code
   *     INTERNAL_ERROR}
   */
  BookStatus finishEncrypt(String issuanceId, char[] lastGroup) {
    return finishRekey(false, issuanceId, lastGroup);
  }

  /**
   * Replace the recovery key, step 1: the password typed again unwraps the current data key; a new
   * data key is made and wrapped with the same password, and held with the current one until {@link
   * #finishRotate}. A machine key's wrap (D18.5) is made again too, if the server's machine key
   * file holds the key that opens the current one; if not, the answer says that the machine key
   * will stop working, so the user knows before step 2. So it does if anyone's sign-in password
   * unlocks the book: their wraps can be made only from their passwords, so they go. Throttled like
   * an unlock. A rotation already pending is replaced, but only by a new one: a refused request
   * leaves it.
   *
   * @throws ApiException 401 {@code UNLOCK_FAILED}, 409 {@code BOOK_NOT_ENCRYPTED}, {@code
   *     NO_BOOK}, {@code BOOK_KEY_FILE_MISSING} or {@code BOOK_KEY_FILE_INVALID}, 423 {@code
   *     BOOK_LOCKED}, 429 {@code UNLOCK_THROTTLED}
   */
  Rotation beginRotate(byte[] password, String client, boolean exempt) {
    attempts.lock();
    try {
      requireOpen();
      if (!encrypted) {
        throw conflict(ErrorCode.BOOK_NOT_ENCRYPTED);
      }
      throttle(client, exempt);
      Unwrapped found = unwrapChecked(password, client, exempt);
      byte[] oldKey = found.dataKey();
      byte[] newKey = null;
      try {
        newKey = BookUnlock.newDataKey();
        // A new key file: its wraps are bound to the new key, so each is made again.
        KeyFile keys = KeyFile.create(newKey, password);
        boolean dropped = false;
        if (found.keys().holders().contains(KeyFile.MACHINE)) {
          KeyFile withMachine = rewrapMachineKey(found.keys(), keys, newKey);
          dropped = withMachine == null;
          keys = dropped ? keys : withMachine;
        }
        return new Rotation(
            pendRekey(true, oldKey, newKey, keys), dropped, found.keys().hasUsers());
      } catch (RuntimeException e) {
        Arrays.fill(oldKey, (byte) 0);
        if (newKey != null) {
          Arrays.fill(newKey, (byte) 0);
        }
        throw e;
      }
    } finally {
      attempts.unlock();
    }
  }

  /**
   * {@code to} with a wrap of {@code newKey} for the machine key that opens {@code from}'s machine
   * wrap, found in the server's machine key file; null if there is no key to be had from it, or it
   * holds only others, which must not start to open the book (logged as {@code book.unlock_failed},
   * as at start).
   */
  private KeyFile rewrapMachineKey(KeyFile from, KeyFile to, byte[] newKey) {
    List<byte[]> machineKeys = machineKeySource.get();
    if (machineKeys.isEmpty()) {
      return null;
    }
    try {
      return to.withMachineWrap(from.ownMachineKey(machineKeys), newKey);
    } catch (BookKeyException e) {
      // The file holds only other machine keys: the caller tells the user this one will stop
      // working.
      log.event(Code.BOOK_UNLOCK_FAILED)
          .with(Field.BOOK_KEY_REASON, e.reason())
          .with(Field.EXCEPTION, e)
          .emit();
      return null;
    } finally {
      MachineKey.zero(machineKeys);
    }
  }

  /**
   * Replace the recovery key, step 2: once the new key's last group is typed back, re-encrypts the
   * book under it, as {@link #finishEncrypt} does.
   *
   * @throws ApiException as {@link #finishEncrypt}, with {@code BOOK_NOT_ENCRYPTED} for {@code
   *     BOOK_ENCRYPTED}, and 500 {@code BOOK_REKEY_PLAIN_COPY_LEFT} (nothing was tried, and the
   *     change stays pending: a plain copy an earlier removal of encryption left could not be
   *     deleted)
   */
  BookStatus finishRotate(String issuanceId, char[] lastGroup) {
    return finishRekey(true, issuanceId, lastGroup);
  }

  /**
   * Removes the book's encryption: the password typed again unwraps the data key, the book is
   * copied into a plain file, verified and swapped in, and the key file is deleted last. Throttled
   * like an unlock. A pending rotation is dropped only if the book is no longer open and encrypted.
   *
   * @throws ApiException 401 {@code UNLOCK_FAILED}, 409 {@code BOOK_NOT_ENCRYPTED}, {@code
   *     NO_BOOK}, {@code BOOK_KEY_FILE_MISSING}, {@code BOOK_KEY_FILE_INVALID} or {@code
   *     BOOK_BUSY}, 423 {@code BOOK_LOCKED}, 429 {@code UNLOCK_THROTTLED}, 500 {@code
   *     BOOK_REKEY_FAILED}, {@code BOOK_REKEY_PLAIN_COPY_LEFT} (the same, but the plain copy could
   *     not be deleted), {@code BOOK_REKEY_KEY_FILE_PENDING} or {@code INTERNAL_ERROR}
   */
  BookStatus removeEncryption(byte[] password, String client, boolean exempt) {
    attempts.lock();
    try {
      requireOpen();
      if (!encrypted) {
        throw conflict(ErrorCode.BOOK_NOT_ENCRYPTED);
      }
      throttle(client, exempt);
      byte[] oldKey = unwrapChecked(password, client, exempt).dataKey();
      try {
        requireNoPlainCopyLeft();
        return rekey(oldKey, null, null, Code.BOOK_DECRYPTED);
      } finally {
        Arrays.fill(oldKey, (byte) 0);
        // Refused, or failed with the encrypted book open again: another window's rotation of it is
        // still good.
        if (state != BookState.UNLOCKED || !encrypted) {
          dropRekeyPending();
        }
      }
    } finally {
      attempts.unlock();
    }
  }

  /**
   * Changes the book password: the current password, or when it is null the typed recovery key,
   * gives the data key; the new password wraps it with a new salt; and the key file is replaced
   * through {@code <book>.keys.tmp}. The book is not touched. With the recovery key the key file is
   * made afresh, with the password's wrap only. Throttled like an unlock.
   *
   * @throws ApiException 400 {@code RECOVERY_KEY_INVALID}, 401 {@code UNLOCK_FAILED}, 409 {@code
   *     BOOK_NOT_ENCRYPTED}, {@code NO_BOOK}, {@code BOOK_KEY_FILE_MISSING} or {@code
   *     BOOK_KEY_FILE_INVALID} (with the password: use the recovery key), 423 {@code BOOK_LOCKED},
   *     429 {@code UNLOCK_THROTTLED}, 500 {@code INTERNAL_ERROR}
   */
  BookStatus changePassword(
      byte[] currentPassword,
      char[] recoveryKey,
      byte[] newPassword,
      String client,
      boolean exempt) {
    attempts.lock();
    try {
      requireOpen();
      if (!encrypted) {
        throw conflict(ErrorCode.BOOK_NOT_ENCRYPTED);
      }
      finishPendingKeyFile();
      if (file == null
          || !Files.notExists(Rekey.newKeyFilePathFor(file), LinkOption.NOFOLLOW_LINKS)) {
        // Startup recovery could otherwise replace the password wraps written here.
        throw internal();
      }
      throttle(client, exempt);
      KeyFile keys;
      byte[] dataKey;
      if (currentPassword != null) {
        Unwrapped found = unwrapChecked(currentPassword, client, exempt);
        dataKey = found.dataKey();
        keys = found.keys();
      } else {
        dataKey = recoveryKeyOpening(recoveryKey, client, exempt);
        // The key file may be missing or another book's: made afresh, the password's wrap only.
        keys = null;
      }
      try {
        if (keys == null) {
          writeKeyFileAfresh(KeyFile.create(dataKey, newPassword));
        } else {
          replaceKeyFile(keys, keys.withPasswordWrap(KeyFile.PASSWORD, newPassword, dataKey));
        }
        keyFileUnchecked = false;
        // A rotation's pending wraps were made with the password just replaced: it is dropped, but
        // only once the key file is written, so a refused request or a failed write leaves it.
        dropRekeyPending();
      } finally {
        Arrays.fill(dataKey, (byte) 0);
      }
      log.event(Code.BOOK_PASSWORD_CHANGED).emit();
      passwordChanges++;
      BookStatus changed = status();
      notifyListeners(changed);
      return changed;
    } finally {
      attempts.unlock();
    }
  }

  // ---- machine key (D18.5) ---------------------------------------------------------------------

  /**
   * Whether the unlocked book's key file has a machine key's wrap.
   *
   * @throws ApiException 409 {@code BOOK_NOT_ENCRYPTED}, {@code NO_BOOK}, {@code
   *     BOOK_KEY_FILE_MISSING} or {@code BOOK_KEY_FILE_INVALID}, 423 {@code BOOK_LOCKED}
   */
  boolean hasMachineKey() {
    return hasWrap(KeyFile.MACHINE);
  }

  private boolean hasWrap(String holder) {
    attempts.lock();
    try {
      requireOpen();
      if (!encrypted) {
        throw conflict(ErrorCode.BOOK_NOT_ENCRYPTED);
      }
      if (!finishPendingKeyFile() && !KeyFile.MACHINE.equals(holder)) {
        // The key file in place is the one before the re-key: no user's wrap in it opens the book,
        // and the pending one has none.
        return false;
      }
      try {
        return KeyFile.read(file, log).holders().contains(holder);
      } catch (BookKeyException e) {
        // Logged by KeyFile with its reason; no secret was tried, so nothing is counted.
        throw keyFileError(e.reason());
      }
    } finally {
      attempts.unlock();
    }
  }

  /**
   * Makes a new machine key, after the password is typed again: 32 random bytes whose own {@code
   * machine} wrap of the data key replaces any the key file had, so an earlier machine key stops
   * working. Returns the key in its grouped form, which the caller zeroes; it is never kept.
   * Throttled like an unlock.
   *
   * @throws ApiException 401 {@code UNLOCK_FAILED}, 409 {@code BOOK_NOT_ENCRYPTED}, {@code
   *     NO_BOOK}, {@code BOOK_KEY_FILE_MISSING} or {@code BOOK_KEY_FILE_INVALID}, 423 {@code
   *     BOOK_LOCKED}, 429 {@code UNLOCK_THROTTLED}, 500 {@code INTERNAL_ERROR}
   */
  char[] makeMachineKey(byte[] password, String client, boolean exempt) {
    attempts.lock();
    try {
      Unwrapped found = beginKeyFileChange(password, client, exempt);
      byte[] machineKey = MachineKey.create();
      try {
        replaceKeyFile(found.keys(), found.keys().withMachineWrap(machineKey, found.dataKey()));
        // A rotation's pending wraps would not carry the new key: it is dropped, but only once the
        // key file is written, so a refused request or a failed write leaves it.
        dropRekeyPending();
        log.event(Code.BOOK_MACHINE_KEY_MADE).emit();
        return MachineKey.format(machineKey);
      } finally {
        Arrays.fill(machineKey, (byte) 0);
        Arrays.fill(found.dataKey(), (byte) 0);
      }
    } finally {
      attempts.unlock();
    }
  }

  /**
   * Revokes the machine key, after the password is typed again: its wrap is removed from the key
   * file, so it no longer unlocks the book. Without one, nothing is written. Throttled like an
   * unlock.
   *
   * @throws ApiException as {@link #makeMachineKey}
   */
  BookStatus revokeMachineKey(byte[] password, String client, boolean exempt) {
    attempts.lock();
    try {
      Unwrapped found = beginKeyFileChange(password, client, exempt);
      try {
        if (found.keys().holders().contains(KeyFile.MACHINE)) {
          replaceKeyFile(found.keys(), found.keys().without(KeyFile.MACHINE));
          dropRekeyPending();
          log.event(Code.BOOK_MACHINE_KEY_REVOKED).emit();
        }
      } finally {
        Arrays.fill(found.dataKey(), (byte) 0);
      }
      return status();
    } finally {
      attempts.unlock();
    }
  }

  // ---- a user's own password (D18.5) -----------------------------------------------------------

  /**
   * Whether the unlocked book's key file has this user's wrap.
   *
   * @throws ApiException as {@link #hasMachineKey}
   */
  boolean hasUserWrap(String holder) {
    return hasWrap(holder);
  }

  /**
   * Adds a user's wrap, after the book's password is typed too: their sign-in password then unlocks
   * the book. It replaces any they had, and the wraps of accounts that are gone are dropped.
   * Throttled like an unlock.
   *
   * @param holder the user's ({@link KeyFile#userHolder})
   * @param userPassword their sign-in password, already checked
   * @param holders every account's holder
   * @param password the book's password; the caller zeroes both
   * @throws ApiException as {@link #makeMachineKey}, and 409 {@code BOOK_BUSY}
   */
  void addUserWrap(
      String holder,
      byte[] userPassword,
      Set<String> holders,
      byte[] password,
      String client,
      boolean exempt) {
    requireAttemptsInTime();
    try {
      Unwrapped found = beginKeyFileChange(password, client, exempt);
      try {
        replaceKeyFile(
            found.keys(),
            found
                .keys()
                .keepingUsers(holders)
                .withPasswordWrap(holder, userPassword, found.dataKey()));
        // As for a machine key: a rotation's pending wraps would not carry this one.
        dropRekeyPending();
        log.event(Code.BOOK_SIGN_IN_UNLOCK_ON).emit();
      } finally {
        Arrays.fill(found.dataKey(), (byte) 0);
      }
    } finally {
      attempts.unlock();
    }
  }

  /**
   * Removes a user's wrap, if they have one: their password no longer unlocks the book. Works
   * whatever the state of the book. Unlike {@link #changeUserWrap}, it fails if the key file cannot
   * be read, as the wrap may then still be there.
   *
   * @throws ApiException 409 {@code BOOK_BUSY} or 500 {@code INTERNAL_ERROR}: nothing is changed
   */
  void removeUserWrap(String holder) {
    requireAttemptsInTime();
    try {
      if (state == BookState.NO_BOOK
          || file == null
          || !finishPendingKeyFile()
          || Files.notExists(KeyFile.pathFor(file), LinkOption.NOFOLLOW_LINKS)) {
        // As in changeUserWrap, no wrap that opens the book is left while a key file is pending.
        return;
      }
      KeyFile keys;
      try {
        keys = KeyFile.read(file, log);
      } catch (BookKeyException e) {
        // Logged by KeyFile with its reason, which is not told: the user typed nothing wrong, and
        // what is wrong with the server's files is the operator's to know (D18.8).
        throw internal();
      }
      if (keys.holders().contains(holder)) {
        replaceKeyFile(keys, keys.without(holder));
        log.event(Code.BOOK_SIGN_IN_UNLOCK_OFF).emit();
      }
    } finally {
      attempts.unlock();
    }
  }

  /**
   * Makes a change to a user's account together with the one it needs to their wrap, if they have
   * one: the wrap is removed, or made again for a new password. The key file is written first, so a
   * failure there leaves the account as it was; if the account's change fails, the key file is put
   * back. Works whatever the state of the book: the wrap itself gives the key.
   *
   * <p>Someone whose wrap is removed can make no book here any more; a book they have just made is
   * in the list by the time {@code accountChange} runs.
   *
   * @param password the user's current password, already checked; null to remove the wrap
   * @param newPassword their new one; null to remove the wrap
   * @throws ApiException 409 {@code BOOK_BUSY}, also while an import they started makes the book,
   *     or 500 {@code INTERNAL_ERROR}: nothing is changed; or whatever {@code accountChange} throws
   */
  void changeUserWrap(String holder, byte[] password, byte[] newPassword, Runnable accountChange) {
    requireAttemptsInTime();
    try {
      if (newPassword == null) {
        if (holder.equals(maker)
            && (importing != null
                || (isUnfinished()
                    && imports != null
                    && ImportStatus.RUNNING.equals(imports.status().state())))) {
          throw conflict(ErrorCode.BOOK_BUSY);
        }
        if (list != null && state != BookState.NO_BOOK && !list.isListed(id)) {
          updateList();
        }
      }
      // A key file that still waits to take its place has no user's wraps, whether a rotation or a
      // restore made it, and the one it replaces no longer opens the book.
      KeyFile before =
          state != BookState.NO_BOOK && finishPendingKeyFile() ? keyFileWith(holder) : null;
      if (before == null) {
        accountChange.run();
        if (newPassword == null) {
          gone.add(holder);
        }
        return;
      }
      KeyFile after =
          newPassword == null
              ? before.without(holder)
              : rewrapUser(before, holder, password, newPassword);
      replaceKeyFile(before, after);
      try {
        accountChange.run();
      } catch (RuntimeException e) {
        try {
          replaceKeyFile(after, before);
        } catch (ApiException again) {
          // Logged by KeyFile. The user's password does not unlock the book until they turn that
          // on again.
          e.addSuppressed(again);
        }
        throw e;
      }
      if (newPassword == null) {
        gone.add(holder);
      }
      if (!after.holders().contains(holder)) {
        log.event(Code.BOOK_SIGN_IN_UNLOCK_OFF).emit();
      }
    } finally {
      attempts.unlock();
    }
  }

  /**
   * {@code keys} with the user's wrap made again for their new password. A wrap that their password
   * does not open is an old one (a key file copied back by hand, say), and goes.
   */
  private KeyFile rewrapUser(KeyFile keys, String holder, byte[] password, byte[] newPassword) {
    byte[] dataKey;
    try {
      dataKey = keys.unwrap(holder, password);
    } catch (BookKeyException e) {
      log.event(Code.BOOK_UNLOCK_FAILED)
          .with(Field.BOOK_KEY_REASON, e.reason())
          .with(Field.EXCEPTION, e)
          .emit();
      return keys.without(holder);
    }
    try {
      return keys.withPasswordWrap(holder, newPassword, dataKey);
    } finally {
      Arrays.fill(dataKey, (byte) 0);
    }
  }

  /**
   * Under attempts: the book's key file, if it has this holder's wrap; else null. One that cannot
   * be read is logged by {@link KeyFile}, and holds nobody up: it opens nothing.
   */
  private KeyFile keyFileWith(String holder) {
    if (file == null || Files.notExists(KeyFile.pathFor(file), LinkOption.NOFOLLOW_LINKS)) {
      return null;
    }
    try {
      KeyFile keys = KeyFile.read(file, log);
      return keys.holders().contains(holder) ? keys : null;
    } catch (BookKeyException e) {
      return null;
    }
  }

  /** Takes attempts, which the caller unlocks, unless it is held too long: then false. */
  private boolean attemptsInTime() {
    try {
      return attempts.tryLock(SIGN_IN_WAIT_SECONDS, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  private void requireAttemptsInTime() {
    if (!attemptsInTime()) {
      throw conflict(ErrorCode.BOOK_BUSY);
    }
  }

  /**
   * Under attempts: the checks before a change to the key file that leaves the book alone (a
   * pending key file is finished first), then the data key from the password, checked to open this
   * book. The caller zeroes the key, and drops a pending rotation only once it has written: a
   * refused request or a failed write leaves it.
   */
  private Unwrapped beginKeyFileChange(byte[] password, String client, boolean exempt) {
    requireOpen();
    if (!encrypted) {
      throw conflict(ErrorCode.BOOK_NOT_ENCRYPTED);
    }
    if (file == null || !finishPendingKeyFile()) {
      // Startup recovery could otherwise replace the wraps written here.
      throw internal();
    }
    throttle(client, exempt);
    return unwrapChecked(password, client, exempt);
  }

  /**
   * Under attempts, with no book: writes the first key file of the one to be made. A key file found
   * without its book (left by a crash or a moved book) is set aside, as a restore does (D13), never
   * replaced. On failure none of this write's is left.
   *
   * @throws BookKeyException with its reason, already logged
   */
  private void writeFirstKeyFile(KeyFile keys) {
    KeyFile.setAside(file, log);
    try {
      keys.writeFirst(file, log);
    } catch (BookKeyException e) {
      // In place, if only the folder's fsync failed. Otherwise what is there is not this write's.
      if (e.reason() == BookKeyException.Reason.BOOK_KEY_FILE_SYNC_FAILED) {
        deleteKeyFile();
      }
      throw e;
    }
  }

  /**
   * Under attempts: writes a key file made afresh, after the recovery key showed that the book is
   * the user's. It replaces a readable key file, so no earlier password keeps a wrap; one that
   * cannot be read is set aside, and there may be none.
   */
  private void writeKeyFileAfresh(KeyFile made) {
    KeyFile inPlace;
    try {
      inPlace = KeyFile.read(file, log);
    } catch (BookKeyException e) {
      // Logged by KeyFile with its reason.
      inPlace = null;
    }
    if (inPlace != null) {
      replaceKeyFile(inPlace, made);
      return;
    }
    try {
      KeyFile.setAside(file, log);
      made.writeFirst(file, log);
    } catch (BookKeyException e) {
      requireInPlace(e);
    }
  }

  /** Replaces the key file {@code from}, which this change was made from. */
  private void replaceKeyFile(KeyFile from, KeyFile to) {
    try {
      to.replace(file, from.fileKeyId(), log);
    } catch (BookKeyException e) {
      requireInPlace(e);
    }
  }

  /** A failed folder fsync after the rename leaves the new key file in place: not a failure. */
  private static void requireInPlace(BookKeyException e) {
    // Logged by KeyFile.
    if (e.reason() != BookKeyException.Reason.BOOK_KEY_FILE_SYNC_FAILED) {
      throw internal();
    }
  }

  // ---- backup and restore (D13) ----------------------------------------------------------------

  /**
   * The open book's password, typed again before the book leaves the server or is replaced.
   *
   * @param password as {@code PasswordKey.utf8Nfc}, which the caller zeroes; null if none was sent
   * @param needed the request is refused without it, if the book is encrypted (server mode, where
   *     whoever is signed in finds the book open)
   * @param client the client's address, for the throttle
   * @param exempt the client is loopback or the standalone window
   */
  record Retyped(byte[] password, boolean needed, String client, boolean exempt) {
    @Override
    public String toString() {
      return "Retyped[]";
    }
  }

  /**
   * Under attempts, with an open book: checks the password typed again, throttled like an unlock. A
   * plain book has none, so whatever was sent is ignored.
   *
   * @throws ApiException 400 {@code BOOK_PASSWORD_NEEDED}, or as {@link #recoveryKey}
   */
  private void requireRetyped(Retyped typed) {
    if (!encrypted) {
      return;
    }
    if (typed.password() == null) {
      if (typed.needed()) {
        throw new ApiException(400, ErrorCode.BOOK_PASSWORD_NEEDED, Map.of());
      }
      return;
    }
    throttle(typed.client(), typed.exempt());
    byte[] dataKey = unwrapChecked(typed.password(), typed.client(), typed.exempt()).dataKey();
    Arrays.fill(dataKey, (byte) 0);
  }

  /**
   * As {@link #requireRetyped}, for a restore, where {@code UNLOCK_FAILED} is about the book in the
   * backup. That the key file is the trouble is told to an exempt client only, as elsewhere
   * (D18.8).
   */
  private void requireRetypedToReplace(Retyped typed) {
    try {
      requireRetyped(typed);
    } catch (ApiException e) {
      boolean keyFile =
          e.code() == ErrorCode.BOOK_KEY_FILE_MISSING
              || e.code() == ErrorCode.BOOK_KEY_FILE_INVALID;
      if (e.code() == ErrorCode.UNLOCK_FAILED || (keyFile && !typed.exempt())) {
        throw new ApiException(401, ErrorCode.BOOK_PASSWORD_WRONG, Map.of());
      }
      throw e;
    }
  }

  /**
   * Makes a full backup of the open book, with its key file when it is encrypted, in the temp
   * folder.
   *
   * @param password the backup password, as {@code PasswordKey.utf8Nfc}, which the caller zeroes
   * @param typed the book's own password typed again
   * @return the backup's file, the caller's to delete
   * @throws ApiException 400 {@code BOOK_PASSWORD_NEEDED}, 401 {@code UNLOCK_FAILED}, 409 {@code
   *     NO_BOOK}, {@code BOOK_BUSY} (an import is running), {@code BOOK_KEY_FILE_MISSING} or {@code
   *     BOOK_KEY_FILE_INVALID} (the backup's book could not be opened with its password: change the
   *     password first, with the recovery key), {@code BACKUP_PASSWORD_UNCHECKED} (nor may it, for
   *     all that is known) or {@code BACKUP_TOO_LARGE}, 423 {@code BOOK_LOCKED}, 429 {@code
   *     UNLOCK_THROTTLED}, 500 {@code BACKUP_FAILED}
   */
  Path backup(byte[] password, Retyped typed) {
    return backup(password, typed, ServerApp.MAX_BACKUP_BYTES);
  }

  /** As above, with another limit on the backup's size, for the tests. */
  Path backup(byte[] password, Retyped typed, long maxBytes) {
    return make(Backup::make, password, typed, maxBytes);
  }

  /**
   * Makes a portable export of the open book, its rows as JSON, in the temp folder: as {@link
   * #backup}, with the export password. It carries the key file too, so what stops a backup stops
   * it as well.
   */
  Path export(byte[] password, Retyped typed) {
    return make(Backup::export, password, typed, ServerApp.MAX_BACKUP_BYTES);
  }

  /** {@link Backup#make} or {@link Backup#export}. */
  private interface Maker {
    Path make(Book book, KeyFile keys, byte[] password, long maxBytes, Path folder, Log log);
  }

  private Path make(Maker maker, byte[] password, Retyped typed, long maxBytes) {
    // attempts: at most one key derivation runs, and the book and its key file, which only change
    // under it, are a pair.
    attempts.lock();
    try {
      requireOpen();
      if (encrypted && !finishPendingKeyFile()) {
        // The key file in place is the one before the last re-key: it is not to be backed up.
        throw new ApiException(500, ErrorCode.BACKUP_FAILED, Map.of());
      }
      requireRetyped(typed);
      rw.readLock().lock();
      try {
        // Again: the server may have closed the book meanwhile.
        requireOpen();
        if (file == null || spoolDir == null || book == null) {
          throw new ApiException(500, ErrorCode.BACKUP_FAILED, Map.of());
        }
        requireNoImport();
        KeyFile keys = null;
        if (encrypted) {
          try {
            keys = KeyFile.read(file, log);
          } catch (BookKeyException e) {
            // Logged by KeyFile with its reason.
            throw keyFileError(e.reason());
          }
          if (keyFileUnchecked) {
            throw conflict(ErrorCode.BACKUP_PASSWORD_UNCHECKED);
          }
        }
        return maker.make(book, keys, password, maxBytes, spoolDir, log);
      } catch (BackupException e) {
        // Logged by Backup with its reason.
        if (e.reason() == BackupException.Reason.TOO_LARGE) {
          throw conflict(ErrorCode.BACKUP_TOO_LARGE);
        }
        throw new ApiException(500, ErrorCode.BACKUP_FAILED, Map.of());
      } finally {
        rw.readLock().unlock();
      }
    } finally {
      attempts.unlock();
    }
  }

  /** Deletes a backup or an export made here that could not be sent; a failure is logged. */
  void discardBackup(Path backup) {
    Backup.discard(backup, log);
  }

  /**
   * Restores a backup or an export: opens and checks all of it beside the live book, and only then
   * closes the live book, if there is one, puts the backup's book and key file in its place, and
   * opens it. The live book is kept beside it ({@link Rekey#replaceOpen}, {@link
   * Rekey#replaceUnopened}). What the backup is opened with is not throttled: what is guessed at is
   * the caller's own file, not this book.
   *
   * <p>A locked book is replaced without its password, which may be what was lost: nothing of it
   * is, since it is kept for good. So is a damaged one, or whatever else is at the book's place.
   *
   * @param source the backup; not opened when the restore is refused, and closed before the book is
   *     replaced
   * @param backupPassword as {@code PasswordKey.utf8Nfc}, as is {@code bookPassword}; the caller
   *     zeroes both, and the recovery key
   * @param bookPassword the password the book had when it was backed up, or null
   * @param recoveryKey its typed recovery key, or null
   * @param confirmed the state of the book the user has confirmed is replaced, {@code UNLOCKED},
   *     {@code LOCKED} or {@code DAMAGED}, which decides how long it is kept; null when none is. If
   *     the book is in another by now, it is not the one, or not the terms, that was confirmed
   * @param typed the open book's password typed again; looked at only with an open one
   * @throws ApiException 400 {@code BACKUP_INVALID}, {@code BACKUP_TOO_NEW}, {@code
   *     BACKUP_BOOK_SECRET_NEEDED}, {@code BACKUP_KEY_FILE_INVALID} (use the recovery key), {@code
   *     RECOVERY_KEY_INVALID} or {@code BOOK_PASSWORD_NEEDED}, 401 {@code BACKUP_PASSWORD_WRONG},
   *     {@code UNLOCK_FAILED} or {@code BOOK_PASSWORD_WRONG}, 409 {@code BOOK_EXISTS} (not
   *     confirmed, or one appeared meanwhile), {@code BOOK_BUSY}, {@code BOOK_KEY_FILE_MISSING} or
   *     {@code BOOK_KEY_FILE_INVALID} (the open book's), 423 {@code BOOK_LOCKED} (re-keying), 429
   *     {@code UNLOCK_THROTTLED} (the open book's password), 500 {@code RESTORE_FAILED}; the live
   *     book is then unchanged. Or 500 {@code RESTORE_KEY_FILE_PENDING}: the backup is restored,
   *     and the next unlock or start finishes its key file
   */
  BookStatus restore(
      Backup.Source source,
      byte[] backupPassword,
      byte[] bookPassword,
      char[] recoveryKey,
      BookState confirmed,
      Retyped typed) {
    attempts.lock();
    try {
      BookState was = state;
      requireRestorable(was, confirmed, typed);
      Backup.Staged staged = null;
      try {
        try {
          staged = Backup.stage(source, backupPassword, bookPassword, recoveryKey, file, log);
        } catch (BackupException e) {
          // Logged by Backup with its reason.
          throw notRestored(e.reason());
        }
        return putInPlace(staged, was, recoveryKey != null);
      } finally {
        if (staged != null && staged.dataKey() != null) {
          Arrays.fill(staged.dataKey(), (byte) 0);
        }
        // Its own copy uses the same name: one left before is gone, or another may be left.
        notePlainCopy();
      }
    } finally {
      attempts.unlock();
    }
  }

  /** Under attempts: what {@link #restore} checks before it reads the backup. */
  private void requireRestorable(BookState was, BookState confirmed, Retyped typed) {
    if (file == null) {
      throw new ApiException(500, ErrorCode.RESTORE_FAILED, Map.of());
    }
    if (was == BookState.NO_BOOK) {
      requireNoBook();
      prepareLockedFolder();
      return;
    }
    if (was != BookState.LOCKED && was != BookState.DAMAGED) {
      requireOpen();
    }
    if (was != confirmed) {
      throw conflict(ErrorCode.BOOK_EXISTS);
    }
    if (was == BookState.UNLOCKED) {
      requireNoImport();
      requireRetypedToReplace(typed);
    }
    // The book is kept with its own key file and logs, so they must be in place.
    if (!Rekey.settleKept(file, log) || !finishPendingKeyFile()) {
      throw new ApiException(500, ErrorCode.RESTORE_FAILED, Map.of());
    }
  }

  /**
   * Under attempts: the staged book replaces the open, locked or damaged one, which is kept, or
   * takes the empty place.
   *
   * @param was the state the restore began in
   * @param byRecoveryKey its recovery key opened it, so its key file is not known to be its own
   */
  private BookStatus putInPlace(Backup.Staged staged, BookState was, boolean byRecoveryKey) {
    boolean wasEncrypted = encrypted;
    boolean wasOpen = was == BookState.UNLOCKED;
    if (!noteFinished()) {
      Backup.unstage(file, log);
      throw new ApiException(500, ErrorCode.RESTORE_FAILED, Map.of());
    }
    if (wasOpen) {
      boolean closedCleanly;
      try {
        closedCleanly = closeToReplace(ErrorCode.RESTORE_FAILED);
      } catch (ApiException e) {
        noteNotFinished();
        Backup.unstage(file, log);
        throw e;
      }
      if (!closedCleanly) {
        noteNotFinished();
        Backup.unstage(file, log);
        openUnchanged(wasEncrypted);
        throw new ApiException(500, ErrorCode.RESTORE_FAILED, Map.of());
      }
    }
    RekeyException failed = null;
    Path kept = null;
    try {
      switch (was) {
        case UNLOCKED -> kept = Rekey.replaceOpen(file, staged.keys(), log);
        case LOCKED, DAMAGED -> Rekey.replaceUnopened(file, staged.keys(), log);
        default -> Rekey.publish(file, staged.keys(), log);
      }
    } catch (RekeyException e) {
      // Logged by Rekey with its reason.
      failed = e;
      if (!e.bookReplaced()) {
        noteNotFinished();
        if (wasOpen) {
          openUnchanged(wasEncrypted);
        }
        if (e.reason() == RekeyException.Reason.BOOK_EXISTS) {
          // One was made or copied there while the backup was checked.
          throw conflict(ErrorCode.BOOK_EXISTS);
        }
        throw new ApiException(500, ErrorCode.RESTORE_FAILED, Map.of());
      }
    }
    // What waited for the old book: its new keys, and its recovery key to be confirmed.
    dropPending();
    dropRekeyPending();
    recoveryConfirmed();
    // It was about the replaced book.
    lastImport = null;
    if (was != BookState.NO_BOOK) {
      replacements++;
    }
    reopen(staged.dataKey(), staged.dataKey() != null);
    keyFileUnchecked = byRecoveryKey && staged.dataKey() != null;
    log.event(Code.BOOK_RESTORED).emit();
    if (kept != null) {
      // Only now that the restored book is open, and only if every step was durable: otherwise the
      // earlier one stays until the next restore.
      Rekey.deleteEarlierKept(file, kept, log);
    }
    if (failed != null && failed.reason() == RekeyException.Reason.KEY_FILE_PENDING) {
      // The book is open; the next unlock or start finishes its key file.
      throw new ApiException(500, ErrorCode.RESTORE_KEY_FILE_PENDING, Map.of());
    }
    return status();
  }

  /**
   * After a restore that closed the live book and then could not replace it: a plain book is opened
   * again; an encrypted one, whose key went when it closed, waits for its password.
   */
  private void openUnchanged(boolean isEncrypted) {
    if (isEncrypted) {
      dropClaim();
      dropRekeyPending();
      becomeLocked(true);
    } else {
      reopen(null, false);
    }
  }

  private void requireNoImport() {
    if (imports != null && ImportStatus.RUNNING.equals(imports.status().state())) {
      throw conflict(ErrorCode.BOOK_BUSY);
    }
  }

  private static ApiException notRestored(BackupException.Reason reason) {
    return switch (reason) {
      case PASSWORD_WRONG -> new ApiException(401, ErrorCode.BACKUP_PASSWORD_WRONG, Map.of());
      case INVALID, CHECK_FAILED -> new ApiException(400, ErrorCode.BACKUP_INVALID, Map.of());
      case TOO_NEW -> new ApiException(400, ErrorCode.BACKUP_TOO_NEW, Map.of());
      case BOOK_SECRET_NEEDED ->
          new ApiException(400, ErrorCode.BACKUP_BOOK_SECRET_NEEDED, Map.of());
      case BOOK_SECRET_WRONG -> new ApiException(401, ErrorCode.UNLOCK_FAILED, Map.of());
      case RECOVERY_KEY_INVALID -> new ApiException(400, ErrorCode.RECOVERY_KEY_INVALID, Map.of());
      case KEY_FILE_INVALID -> new ApiException(400, ErrorCode.BACKUP_KEY_FILE_INVALID, Map.of());
      // TOO_LARGE is only for making a backup.
      case MIGRATION_FAILED, WRITE_FAILED, TOO_LARGE ->
          new ApiException(500, ErrorCode.RESTORE_FAILED, Map.of());
    };
  }

  // ---- re-key, inside --------------------------------------------------------------------------

  /**
   * Holds a new data key and its wraps until its recovery key is confirmed, in place of any change
   * already pending; returns the key.
   */
  private Issued pendRekey(boolean rotate, byte[] oldKey, byte[] newKey, KeyFile keys) {
    char[] formatted = RecoveryKey.format(newKey);
    char[] last = Arrays.copyOfRange(formatted, formatted.length - 4, formatted.length);
    String issuanceId = newIssuanceId();
    dropRekeyPending();
    rekeyPending = new PendingRekey(rotate, oldKey, newKey, keys, last, issuanceId);
    return new Issued(formatted, issuanceId);
  }

  /** Random, not counted, so that an id from before a restart never matches one made after it. */
  private static String newIssuanceId() {
    return UUID.randomUUID().toString();
  }

  /**
   * Step 2 of a setup, an encrypt or a rotation: the key it confirms is the pending one, and its
   * last group was typed back. The issuance is checked first: two keys can end in the same group.
   *
   * @throws ApiException 409 {@code RECOVERY_KEY_SUPERSEDED}, 400 {@code RECOVERY_NOT_CONFIRMED}
   */
  private static void requireConfirmed(
      String issuanceId, char[] typed, String pendingId, char[] pendingGroup) {
    if (!pendingId.equals(issuanceId)) {
      throw conflict(ErrorCode.RECOVERY_KEY_SUPERSEDED);
    }
    if (!sameGroup(typed, pendingGroup)) {
      throw new ApiException(400, ErrorCode.RECOVERY_NOT_CONFIRMED, Map.of());
    }
  }

  /** Step 2 of encrypting or rotating: the last group typed back, then the re-key. */
  private BookStatus finishRekey(boolean rotate, String issuanceId, char[] lastGroup) {
    attempts.lock();
    try {
      requireOpen();
      if (rotate != encrypted) {
        throw conflict(rotate ? ErrorCode.BOOK_NOT_ENCRYPTED : ErrorCode.BOOK_ENCRYPTED);
      }
      PendingRekey p = rekeyPending;
      if (p == null || p.rotate() != rotate) {
        throw conflict(ErrorCode.SETUP_NOT_STARTED);
      }
      requireConfirmed(issuanceId, lastGroup, p.issuanceId(), p.lastGroup());
      // Before anything is tried: the confirmed key stays pending, to be used again.
      requireNoPlainCopyLeft();
      BookStatus done;
      try {
        done =
            rekey(
                p.oldKey(),
                p.newKey(),
                p.keys(),
                rotate ? Code.BOOK_KEY_ROTATED : Code.BOOK_ENCRYPTED);
      } catch (ApiException e) {
        // Busy: nothing was tried, so the confirmed key can be used again in a moment.
        if (e.code() != ErrorCode.BOOK_BUSY) {
          dropRekeyPending();
        }
        throw e;
      }
      dropRekeyPending();
      return done;
    } finally {
      attempts.unlock();
    }
  }

  /**
   * The re-key itself (D18.6), under {@link #attempts}: the book enters {@code REKEYING} (new
   * requests get 423; a running import refuses it with 409 {@code BOOK_BUSY}), its write-ahead log
   * is checkpointed and every connection closed; {@link Rekey} copies, verifies and swaps; then the
   * book is opened again, with the new key if the swap happened and the old one if not.
   *
   * @param oldKey null for a plain book; only read
   * @param newKey null to remove encryption; only read
   * @param done the event logged once the book is replaced
   */
  private BookStatus rekey(byte[] oldKey, byte[] newKey, KeyFile newKeys, Code done) {
    if (file == null) {
      throw new ApiException(500, ErrorCode.BOOK_REKEY_FAILED, Map.of());
    }
    boolean wasEncrypted = oldKey != null;
    if (!closeToReplace(ErrorCode.BOOK_REKEY_FAILED)) {
      reopen(oldKey, wasEncrypted);
      throw new ApiException(500, ErrorCode.BOOK_REKEY_FAILED, Map.of());
    }

    RekeyException failed = null;
    try {
      if (newKey == null) {
        Rekey.decrypt(file, oldKey, log);
      } else if (oldKey == null) {
        Rekey.encrypt(file, newKey, newKeys, log);
      } else {
        Rekey.rotate(file, oldKey, newKey, newKeys, log);
      }
    } catch (RekeyException e) {
      // Logged by Rekey with its reason.
      failed = e;
    }
    boolean replaced = failed == null || failed.bookReplaced();
    // Opening the book again, or locking it, tells every window.
    plainCopy = Rekey.plainCopyLeft(file);
    if (!replaced) {
      boolean copyLeft = wasEncrypted && plainCopy;
      try {
        reopen(oldKey, wasEncrypted);
      } catch (RuntimeException e) {
        // The book is locked; what must still be told is the readable copy.
        if (!copyLeft) {
          throw e;
        }
        ApiException told = plainCopyLeft();
        if (!(e instanceof ApiException)) {
          // Not logged yet, as an ApiException's cause is: the app would log it, had it got there.
          log.event(Code.REQUEST_FAILED)
              .with(Field.STATUS, told.status())
              .with(Field.ERROR_CODE, told.code())
              .with(Field.EXCEPTION, e)
              .emit();
        }
        throw told;
      }
      throw copyLeft
          ? plainCopyLeft()
          : new ApiException(500, ErrorCode.BOOK_REKEY_FAILED, Map.of());
    }
    // The new recovery key was confirmed before the re-key, or there is none any more.
    recoveryConfirmed();
    reopen(newKey, newKey != null);
    log.event(done).emit();
    if (failed != null && failed.reason() == RekeyException.Reason.KEY_FILE_PENDING) {
      // The book is open with its new key; the next start (or unlock) finishes the key file.
      throw new ApiException(500, ErrorCode.BOOK_REKEY_KEY_FILE_PENDING, Map.of());
    }
    return status();
  }

  /**
   * Under attempts: enters {@code REKEYING} and closes the open book, checkpointed, so that its
   * file can be replaced. New requests then get 423.
   *
   * @param failed the error code when the book cannot be checkpointed; it is then still open
   * @return false if closing it failed: the book is closed, its file unchanged, and the caller
   *     opens it again
   * @throws ApiException 409 {@code BOOK_BUSY} while an import runs or requests do not end in time,
   *     423 {@code BOOK_LOCKED}, 500 {@code failed}; the state is unchanged
   */
  private boolean closeToReplace(ErrorCode failed) {
    Lock write = writeLockInTime();
    boolean closedBook = false;
    boolean closeFailed = false;
    try {
      if (state != BookState.UNLOCKED || book == null) {
        throw locked();
      }
      if (imports != null && ImportStatus.RUNNING.equals(imports.status().state())) {
        throw conflict(ErrorCode.BOOK_BUSY);
      }
      try {
        // A checkpoint that cannot finish fails here, with the book still open and unchanged.
        book.checkpoint();
      } catch (BookException e) {
        // Logged by Book.
        throw new ApiException(500, failed, Map.of());
      }
      enter(BookState.REKEYING);
      closedBook = true;
      closeOpenBook();
    } catch (BookException e) {
      // Closing failed (logged by Book): the book is reopened below, unchanged.
      closeFailed = true;
    } finally {
      write.unlock();
      if (closedBook) {
        notifyListeners(status());
      }
    }
    return !closeFailed;
  }

  /**
   * Opens the book again after a re-key and serves it. If it does not open, the window shows the
   * unlock screen, and the error is reported.
   */
  private void reopen(byte[] key, boolean isEncrypted) {
    Book opened;
    try {
      opened = Book.open(file, key, log);
    } catch (BookException e) {
      // Logged by Book.
      becomeLocked(isEncrypted);
      throw internal();
    }
    try {
      publish(opened, isEncrypted);
    } catch (RuntimeException e) {
      becomeLocked(isEncrypted);
      throw e;
    }
  }

  /**
   * Under attempts, so that no re-key or restore is running: puts in place the key file that one
   * could not rename over the old one ({@code KEY_FILE_PENDING}), as a start does.
   *
   * @return false if the book was replaced and its key file is still pending; {@link Rekey#recover}
   *     has logged why
   */
  private boolean finishPendingKeyFile() {
    if (file == null || Files.notExists(Rekey.newKeyFilePathFor(file), LinkOption.NOFOLLOW_LINKS)) {
      return true;
    }
    Rekey.recover(file, log);
    return !Rekey.keyFilePending(file);
  }

  /**
   * Under attempts, so that no re-key or restore is using it: tries again to delete the copy that
   * one could not, which may be a plain copy of an encrypted book. Before the next change of key
   * and at lock; a close and a start do it too.
   *
   * @return false if there is still a copy; {@link Rekey#recover} has logged why, by type only
   */
  private boolean retryLeftCopy() {
    if (!mayHoldCopy()) {
      return true;
    }
    boolean gone = Rekey.removeLeftCopy(file, log);
    notePlainCopy();
    return gone;
  }

  /** With no book yet, whatever is there is not touched: the book's lock may not be held. */
  private boolean mayHoldCopy() {
    return file != null && state != BookState.NO_BOOK && !toDelete;
  }

  /**
   * Under attempts, with no re-key or restore running: looks whether a plain copy is left, and
   * tells every window if that has changed.
   */
  private void notePlainCopy() {
    boolean left = file != null && Rekey.plainCopyLeft(file);
    if (left != plainCopy) {
      plainCopy = left;
      if (encrypted) {
        notifyListeners(status());
      }
    }
  }

  /**
   * Under attempts, before a change of key: a leftover copy is deleted if it now can be. The new
   * copy needs its name, so a plain one that still cannot be deleted refuses the change, with the
   * book still open.
   *
   * @throws ApiException 500 {@code BOOK_REKEY_PLAIN_COPY_LEFT}
   */
  private void requireNoPlainCopyLeft() {
    if (!retryLeftCopy() && encrypted && plainCopy) {
      throw plainCopyLeft();
    }
  }

  private static ApiException plainCopyLeft() {
    return new ApiException(500, ErrorCode.BOOK_REKEY_PLAIN_COPY_LEFT, Map.of());
  }

  /**
   * Under attempts, after the throttle's check: the data key from the key file with the password,
   * checked to open this book (the key file could be another book's, paired with this one by a
   * restore, with the same password). The caller zeroes the key.
   */
  private Unwrapped unwrapChecked(byte[] password, String client, boolean exempt) {
    if (!finishPendingKeyFile()) {
      // The key file in place is the one before the re-key: its password wrap is not to be tried.
      throw internal();
    }
    KeyFile keys;
    byte[] dataKey;
    try {
      keys = KeyFile.read(file, log);
      dataKey = keys.unwrap(KeyFile.PASSWORD, password);
    } catch (BookKeyException e) {
      if (e.reason() == BookKeyException.Reason.UNLOCK_FAILED) {
        log.event(Code.BOOK_UNLOCK_FAILED).with(Field.BOOK_KEY_REASON, e.reason()).emit();
      }
      throw refused(e.reason(), client, exempt);
    }
    try {
      throttle.succeeded(client);
      if (!opensThisBook(dataKey)) {
        log.event(Code.BOOK_UNLOCK_FAILED)
            .with(Field.BOOK_KEY_REASON, BookKeyException.Reason.BOOK_KEY_FILE_INVALID)
            .emit();
        throw conflict(ErrorCode.BOOK_KEY_FILE_INVALID);
      }
      keyFileUnchecked = false;
      return new Unwrapped(keys, dataKey);
    } catch (RuntimeException e) {
      Arrays.fill(dataKey, (byte) 0);
      throw e;
    }
  }

  /**
   * Under attempts, after the throttle's check: the data key a typed recovery key gives, checked to
   * open this book. A malformed one does not count as a failure; a wrong one does. The caller
   * zeroes the key.
   */
  private byte[] recoveryKeyOpening(char[] recoveryKey, String client, boolean exempt) {
    byte[] dataKey;
    try {
      dataKey = RecoveryKey.parse(CharBuffer.wrap(recoveryKey));
    } catch (BookKeyException e) {
      log.event(Code.BOOK_UNLOCK_FAILED).with(Field.BOOK_KEY_REASON, e.reason()).emit();
      throw refused(e.reason(), client, exempt);
    }
    try {
      if (!opensThisBook(dataKey)) {
        log.event(Code.BOOK_UNLOCK_FAILED)
            .with(Field.BOOK_KEY_REASON, BookKeyException.Reason.UNLOCK_FAILED)
            .emit();
        throw refused(BookKeyException.Reason.UNLOCK_FAILED, client, exempt);
      }
      throttle.succeeded(client);
      return dataKey;
    } catch (RuntimeException e) {
      Arrays.fill(dataKey, (byte) 0);
      throw e;
    }
  }

  private boolean opensThisBook(byte[] dataKey) {
    try {
      return Book.keyOpens(file, dataKey);
    } catch (BookException e) {
      log.event(Code.BOOK_FAILED)
          .with(Field.BOOK_REASON, e.reason())
          .with(Field.EXCEPTION, e)
          .emit();
      throw internal();
    }
  }

  /** An open book: 409 {@code NO_BOOK} without one, 423 while locked, damaged or re-keying. */
  private void requireOpen() {
    switch (state) {
      case NO_BOOK -> throw conflict(ErrorCode.NO_BOOK);
      case LOCKED, REKEYING -> throw locked();
      case DAMAGED -> throw damaged();
      case CLOSED -> throw notOpen();
      case UNLOCKED -> {}
    }
  }

  // Under attempts.
  private void dropRekeyPending() {
    if (rekeyPending != null) {
      rekeyPending.zero();
      rekeyPending = null;
    }
  }

  // ---- close -----------------------------------------------------------------------------------

  /**
   * Closes the book while the app runs on, and lets its file go: a secret held here is zeroed, the
   * data key with the book, and every window is told. For good: a book opened again has a new
   * holder. Closed already: nothing changes. If its write-ahead log cannot be put in the main file,
   * it stays beside it for the next open, which must not find the file still held here.
   *
   * @throws ApiException 409 {@code BOOK_BUSY} while an import, a re-key or a restore runs, or book
   *     requests do not end in time: nothing has changed
   */
  void closeBook() {
    closeBook(() -> {});
  }

  /**
   * As above.
   *
   * @param begin runs once nothing stands in the way any more, and before the book is closed: if it
   *     throws, nothing has changed
   */
  void closeBook(Runnable begin) {
    closeBook(begin, () -> {});
  }

  /** Whether {@link #delete} asks for a password; not under attempts, so only what to expect. */
  boolean needsPasswordToDelete() {
    return switch (state) {
      // The file is not to be read while SQLite has it open: that would drop its locks.
      case UNLOCKED, LOCKED, REKEYING, CLOSED -> encrypted;
      case NO_BOOK, DAMAGED -> {
        try {
          yield BookFiles.needPassword(file, log);
        } catch (BookException e) {
          log.event(Code.BOOK_FAILED)
              .with(Field.BOOK_REASON, e.reason())
              .with(Field.EXCEPTION, e)
              .emit();
          throw internal();
        }
      }
    };
  }

  /**
   * Checks the password of an encrypted book, throttled as an unlock is, closes the book as {@link
   * #closeBook} does, and has its files deleted before its lock is let go. The password only has to
   * open the key file, not the book: an encrypted book that is damaged can be deleted too.
   *
   * @param typed the book's password, or a user's own; needed, whatever {@link Retyped#needed} says
   * @param user the {@link KeyFile#userHolder} of the one whose own password it may be, or null
   * @param begin runs once nothing stands in the way any more, and before the book is closed: if it
   *     throws, nothing has changed
   * @param deleteFiles runs once the book is closed
   * @throws ApiException 400 {@code BOOK_PASSWORD_NEEDED}, 401 {@code UNLOCK_FAILED}, 409 {@code
   *     BOOK_BUSY} as {@link #closeBook}, {@code BOOK_KEY_FILE_MISSING} or {@code
   *     BOOK_KEY_FILE_INVALID}, 429 {@code UNLOCK_THROTTLED} or 500 {@code INTERNAL_ERROR}: nothing
   *     has changed
   */
  void delete(Retyped typed, String user, Runnable begin, Runnable deleteFiles) {
    if (state == BookState.REKEYING) {
      throw conflict(ErrorCode.BOOK_BUSY);
    }
    requireAttemptsInTime();
    try {
      if (importing != null) {
        throw conflict(ErrorCode.BOOK_BUSY);
      }
      requireNoImport();
      if (needsPasswordToDelete()) {
        requirePasswordToDelete(typed, user);
      }
      Runnable beginToDelete =
          () -> {
            begin.run();
            toDelete = true;
          };
      if (!closeBook(beginToDelete, deleteFiles)) {
        throw notOpen();
      }
    } finally {
      attempts.unlock();
    }
  }

  private void requirePasswordToDelete(Retyped typed, String user) {
    if (typed.password() == null) {
      throw new ApiException(400, ErrorCode.BOOK_PASSWORD_NEEDED, Map.of());
    }
    throttle(typed.client(), typed.exempt());
    byte[] dataKey;
    try {
      dataKey = unwrapAsEither(BookFiles.keyFile(file, log), typed.password(), user);
    } catch (BookKeyException e) {
      if (e.reason() == BookKeyException.Reason.UNLOCK_FAILED) {
        log.event(Code.BOOK_UNLOCK_FAILED).with(Field.BOOK_KEY_REASON, e.reason()).emit();
      }
      throw refused(e.reason(), typed.client(), typed.exempt());
    }
    Arrays.fill(dataKey, (byte) 0);
    throttle.succeeded(typed.client());
  }

  /** The data key, from the book's password or else, if they have a wrap, from the user's own. */
  private static byte[] unwrapAsEither(KeyFile keys, byte[] password, String user) {
    try {
      return keys.unwrap(KeyFile.PASSWORD, password);
    } catch (BookKeyException e) {
      if (e.reason() != BookKeyException.Reason.UNLOCK_FAILED
          || user == null
          || !keys.holders().contains(user)) {
        throw e;
      }
      return keys.unwrap(user, password);
    }
  }

  /**
   * As {@link #closeBook}, for a further book whose setup is given up; {@link #discardUnfinished}
   * then deletes it.
   *
   * @param begin as for {@link #closeBook(Runnable)}
   * @throws ApiException as {@link #closeBook}, and 409 {@code BOOK_EXISTS} if the setup is
   *     finished: nothing has changed
   */
  void closeUnfinished(Runnable begin) {
    closeBook(
        () -> {
          // The row itself too: an import is done a moment before it is heard here.
          if (finished || (book != null && !isNew(book))) {
            throw conflict(ErrorCode.BOOK_EXISTS);
          }
          begin.run();
        },
        () -> {});
  }

  /** Once the book is closed: deletes what its setup has made, unless it is finished. */
  void discardUnfinished() {
    if (isUnfinished()) {
      place.discard();
    }
  }

  /**
   * @param begin runs under the write lock, just before the book is closed for good; if it throws,
   *     nothing has changed
   * @param whenClosed runs with the book closed and its file still locked
   * @return false if it was closed already, and neither was run
   */
  private boolean closeBook(Runnable begin, Runnable whenClosed) {
    if (state == BookState.REKEYING) {
      throw conflict(ErrorCode.BOOK_BUSY);
    }
    requireAttemptsInTime();
    try {
      if (importing != null) {
        throw conflict(ErrorCode.BOOK_BUSY);
      }
      Lock write = writeLockInTime();
      boolean mayHoldCopy;
      boolean done = false;
      try {
        if (closed) {
          return false;
        }
        requireNoImport();
        begin.run();
        mayHoldCopy = mayHoldCopy();
        closed = true;
        enter(BookState.CLOSED);
        done = true;
        dropPending();
        dropRekeyPending();
        dropClaim();
        ImportService making = newBookImports;
        newBookImports = null;
        try {
          if (making != null) {
            making.close();
          }
        } finally {
          closeOpenBook(Book::closeForGood);
        }
      } finally {
        write.unlock();
        if (done) {
          // As in lock(): even when closing reported an error, the book is gone from this holder.
          notifyListeners(status());
        }
      }
      if (mayHoldCopy) {
        Rekey.removeLeftCopy(file, log);
      }
      whenClosed.run();
      // Reached unless an import would not stop, as in close().
      releaseLock();
      return true;
    } finally {
      attempts.unlock();
    }
  }

  /**
   * Closes the book and its import service (which waits for a run in progress), and drops a pending
   * setup. Idempotent. Call after the HTTP server has stopped.
   */
  @Override
  public void close() {
    if (closed) {
      return;
    }
    ImportService making;
    attempts.lock();
    try {
      dropPending();
      dropRekeyPending();
      if (mayHoldCopy()) {
        Rekey.removeLeftCopy(file, log);
      }
      making = newBookImports;
    } finally {
      attempts.unlock();
    }
    try {
      if (making != null) {
        // First, and with no lock held: a run that is making the book needs them to finish.
        making.close();
      }
    } finally {
      rw.writeLock().lock();
      try {
        if (!closed) {
          closed = true;
          closeOpenBook();
        }
      } finally {
        rw.writeLock().unlock();
        attempts.lock();
        try {
          dropClaim();
        } finally {
          attempts.unlock();
        }
      }
    }
    if (place != null) {
      // An import may have finished the book as the server stopped, and nobody was told.
      updateList();
    }
    // Reached only if everything closed: an import that would not stop, or a book that did not
    // close, keeps the lock until the process ends.
    releaseLock();
  }

  private void releaseLock() {
    attempts.lock();
    try {
      if (fileLock != null) {
        fileLock.close();
      }
    } finally {
      attempts.unlock();
    }
  }

  // ---- inside ----------------------------------------------------------------------------------

  /**
   * Makes a newly opened book ready (its user, its import service) and serves it. On failure the
   * book is closed and nothing changes.
   */
  private void publish(Book opened, boolean isEncrypted) {
    ImportService service = null;
    boolean isNew;
    try {
      isNew = isNew(opened);
      Users.ensure(opened.dsl(), Users.LOCAL, Users.LOCAL, locale.toLanguageTag());
      service = importsFor == null ? null : importsFor.apply(opened);
      ImportService.Outcome earlier = lastImport;
      if (service != null && earlier != null) {
        service.restore(earlier);
      }
    } catch (RuntimeException e) {
      closeQuietly(service, opened);
      if (e instanceof BookException b) {
        log.event(Code.BOOK_FAILED)
            .with(Field.BOOK_REASON, b.reason())
            .with(Field.EXCEPTION, b)
            .emit();
        throw internal();
      }
      // Logged with its class by the app's error handler.
      throw e;
    }
    rw.writeLock().lock();
    try {
      if (closed) {
        // The server stopped meanwhile.
        closeQuietly(service, opened);
        throw new ApiException(503, ErrorCode.SHUTTING_DOWN, Map.of());
      }
      attach(opened, service, isNew);
      hear(service);
      enter(BookState.UNLOCKED);
      encrypted = isEncrypted;
      recoveryUnconfirmed = isEncrypted && RecoveryMark.present(file);
    } finally {
      rw.writeLock().unlock();
    }
    // The service that would have made the book, if there was none: no run of it is going.
    ImportService unused = newBookImports;
    newBookImports = null;
    if (unused != null) {
      unused.close();
    }
    notifyListeners(status());
  }

  private void attach(Book opened, ImportService service, boolean isNew) {
    book = opened;
    imports = service;
    newBook = isNew;
    if (!isNew) {
      finished = true;
    }
  }

  private static boolean isNew(Book opened) {
    return !opened.dsl().fetchExists(BOOK);
  }

  /** Passes a service's news on to {@link #onImportChange}'s listeners; once per service. */
  private void hear(ImportService service) {
    if (service != null) {
      service.beforeNewBook(this::noteFinished);
      service.onChange(
          s -> {
            if (ImportStatus.DONE.equals(s.state())) {
              newBook = false;
              finished = true;
            } else if (ImportStatus.FAILED.equals(s.state())) {
              noteNotFinished();
            }
            importListeners.forEach(l -> l.accept(s));
          });
    }
  }

  /** Under the write lock. The service first (it waits for a run), then the book, always both. */
  private void closeOpenBook() {
    closeOpenBook(Book::close);
  }

  private void closeOpenBook(Consumer<Book> how) {
    ImportService service = imports;
    Book open = book;
    imports = null;
    book = null;
    try {
      if (service != null && file != null) {
        service.close();
        // After it has closed, so that a run it waited for is the one kept.
        lastImport = service.outcome();
      }
    } finally {
      if (open != null && file != null) {
        how.accept(open);
      }
    }
  }

  private void closeQuietly(ImportService service, Book opened) {
    try {
      if (service != null) {
        service.close();
      }
    } catch (RuntimeException e) {
      // Logged by the service.
    }
    closeQuietly(opened);
  }

  private static void closeQuietly(Book opened) {
    try {
      opened.close();
    } catch (BookException e) {
      // Logged by Book; the first failure is the one reported.
    }
  }

  private void throttle(String client, boolean exempt) {
    try {
      throttle.check(client, exempt);
    } catch (ApiException e) {
      log.event(Code.BOOK_UNLOCK_THROTTLED)
          .with(Field.SECONDS, Long.parseLong(e.params().get("retryAfterSeconds")))
          .emit();
      throw e;
    }
  }

  /** The API error for a key file that could not be read: no secret was tried. */
  private static ApiException keyFileError(BookKeyException.Reason reason) {
    return switch (reason) {
      case BOOK_KEY_FILE_NOT_FOUND -> conflict(ErrorCode.BOOK_KEY_FILE_MISSING);
      case BOOK_KEY_FILE_INVALID -> conflict(ErrorCode.BOOK_KEY_FILE_INVALID);
      default -> internal();
    };
  }

  /** The API error for a key that did not open the book; a wrong secret counts as a failure. */
  private ApiException refused(BookKeyException.Reason reason, String client, boolean exempt) {
    return switch (reason) {
      case UNLOCK_FAILED -> {
        int failures = throttle.failed(client, exempt);
        log.event(Code.BOOK_UNLOCK_FAILURES).with(Field.FAILURES, failures).emit();
        yield new ApiException(401, ErrorCode.UNLOCK_FAILED, Map.of());
      }
      case RECOVERY_KEY_INVALID -> new ApiException(400, ErrorCode.RECOVERY_KEY_INVALID, Map.of());
      case BOOK_KEY_FILE_NOT_FOUND -> conflict(ErrorCode.BOOK_KEY_FILE_MISSING);
      case BOOK_KEY_FILE_INVALID -> conflict(ErrorCode.BOOK_KEY_FILE_INVALID);
      case BOOK_KEY_FILE_WRITE_FAILED,
          BOOK_KEY_FILE_EXISTS,
          BOOK_KEY_FILE_CHANGED,
          BOOK_KEY_FILE_SYNC_FAILED,
          MACHINE_KEY_INVALID ->
          internal();
    };
  }

  /**
   * Setup only while there is no book: not in this holder, and no file on disk either, so a setup
   * never writes a key file over the wraps of a book that exists (a setup whose book was made but
   * did not open, for example).
   */
  private void requireNoBook() {
    requireNoBookState();
    if (madePlain || Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
      throw conflict(ErrorCode.BOOK_EXISTS);
    }
  }

  private void requireNoBookState() {
    if (state == BookState.CLOSED) {
      throw notOpen();
    }
    if (state != BookState.NO_BOOK || closed) {
      throw conflict(ErrorCode.BOOK_EXISTS);
    }
    if (importing != null) {
      // An import is making the book, or will find it cannot (D18.10).
      throw conflict(ErrorCode.BOOK_BUSY);
    }
  }

  /** After a setup made an encrypted book that did not open: show the unlock screen for it. */
  private void becomeLocked() {
    becomeLocked(true);
  }

  /**
   * After a book that did not open: an encrypted one waits on the unlock screen, and a plain one to
   * be opened again ({@link #reopenPlain}).
   */
  private void becomeLocked(boolean isEncrypted) {
    rw.writeLock().lock();
    try {
      if (closed) {
        return;
      }
      enter(BookState.LOCKED);
      encrypted = isEncrypted;
    } finally {
      rw.writeLock().unlock();
    }
    notifyListeners(status());
  }

  /** Under attempts: a locked plain book showed that it is damaged. */
  private void becomeDamaged() {
    rw.writeLock().lock();
    try {
      if (closed) {
        return;
      }
      enter(BookState.DAMAGED);
    } finally {
      rw.writeLock().unlock();
    }
    notifyListeners(status());
  }

  // Under attempts.
  private void dropPending() {
    if (pending != null) {
      pending.zero();
      pending = null;
    }
  }

  private void deleteKeyFile() {
    try {
      Files.deleteIfExists(KeyFile.pathFor(file));
    } catch (IOException | RuntimeException e) {
      log.event(Code.BOOK_CLEANUP_FAILED).with(Field.EXCEPTION, e).emit();
    }
  }

  /**
   * Whether the typed group is the recovery key's last group, read as the recovery key is read: any
   * case, spaces and hyphens ignored, I and L as 1, O as 0.
   */
  static boolean sameGroup(char[] typed, char[] expected) {
    char[] norm = new char[expected.length];
    int n = 0;
    try {
      for (char c : typed) {
        if (c == ' ' || c == '-') {
          continue;
        }
        char u = Character.toUpperCase(c);
        u =
            switch (u) {
              case 'I', 'L' -> '1';
              case 'O' -> '0';
              default -> u;
            };
        if (n == norm.length) {
          return false;
        }
        norm[n++] = u;
      }
      return n == norm.length && Arrays.equals(norm, expected);
    } finally {
      Arrays.fill(norm, '\0');
    }
  }

  private void notifyListeners(BookStatus s) {
    for (Consumer<BookStatus> l : listeners) {
      l.accept(s);
    }
  }

  private static ApiException locked() {
    return new ApiException(423, ErrorCode.BOOK_LOCKED, Map.of());
  }

  private static ApiException notOpen() {
    return new ApiException(423, ErrorCode.BOOK_CLOSED, Map.of());
  }

  private static ApiException damaged() {
    return new ApiException(423, ErrorCode.BOOK_DAMAGED, Map.of());
  }

  private static ApiException conflict(ErrorCode code) {
    return new ApiException(409, code, Map.of());
  }

  private static ApiException internal() {
    return new ApiException(500, ErrorCode.INTERNAL_ERROR, Map.of());
  }
}
