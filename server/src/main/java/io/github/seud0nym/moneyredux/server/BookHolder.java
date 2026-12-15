package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.BookException;
import io.github.seud0nym.moneyredux.server.book.BookKeyException;
import io.github.seud0nym.moneyredux.server.book.BookUnlock;
import io.github.seud0nym.moneyredux.server.book.KeyFile;
import io.github.seud0nym.moneyredux.server.book.RecoveryKey;
import io.github.seud0nym.moneyredux.server.book.Users;
import io.github.seud0nym.moneyredux.server.imports.ImportService;
import io.github.seud0nym.moneyredux.server.imports.ImportStatus;
import io.github.seud0nym.moneyredux.server.log.Code;
import io.github.seud0nym.moneyredux.server.log.Field;
import io.javalin.http.Context;
import io.javalin.http.Handler;
import java.io.IOException;
import java.nio.CharBuffer;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * The book the server serves, and its state (docs/schema-design.md D18.4, D18.9): no book yet,
 * locked, unlocked or being re-keyed. Only an unlocked book's routes are served ({@link #serve});
 * every other state answers them 423 {@code BOOK_LOCKED}.
 *
 * <p>Unlocking opens the book with its data key, runs Flyway's migrate and {@link Users#ensure},
 * and only then lets a book route in. Locking closes the book, which zeroes the data key held in
 * the connection factory. Setup makes the book file, encrypted from its first byte or, when the
 * user confirms, plain.
 *
 * <p>Secrets: a password arrives as bytes the caller zeroes; a typed recovery key as characters the
 * caller zeroes. Between setup's two steps the new data key and its wraps are held here, and zeroed
 * when setup finishes, starts again, or the server stops. Nothing secret is logged: reasons and
 * counts only.
 *
 * <p>Unlock attempts, setup and showing the recovery key run one at a time ({@link #attempts}), so
 * at most one Argon2id runs. Book requests hold a read lock for their whole run; a state change
 * takes the write lock, so the book is never closed under a request.
 */
public final class BookHolder implements AutoCloseable {

  /** The request attribute that carries the open book to a handler, set by {@link #serve}. */
  static final String BOOK_ATTR = "moneyredux.book";

  /** The request attribute that carries the open book's import service, set by {@link #serve}. */
  static final String IMPORTS_ATTR = "moneyredux.imports";

  /** How long {@link #lock} waits for book requests in flight (an upload, say) to end. */
  static final long LOCK_WAIT_SECONDS = 30;

  private final Path file;
  private final Log log;
  private final Locale locale;
  private final Function<Book, ImportService> importsFor;
  private final Path spoolDir;
  private final UnlockThrottle throttle;

  private final ReentrantReadWriteLock rw = new ReentrantReadWriteLock();
  private final ReentrantLock attempts = new ReentrantLock(true);
  private final List<Consumer<BookStatus>> listeners = new CopyOnWriteArrayList<>();
  private final List<Consumer<ImportStatus>> importListeners = new CopyOnWriteArrayList<>();

  // Written under the write lock; read under the read lock or, for status(), as volatiles.
  private volatile BookState state;
  private volatile boolean encrypted;
  private Book book;
  private ImportService imports;
  private boolean closed;

  // Guarded by attempts.
  private PendingSetup pending;

  /** Guarded by attempts: a plain setup made the book, which has not opened yet. */
  private boolean madePlain;

  /** The second step of an encrypted setup: the new data key, its wraps and the group to type. */
  private record PendingSetup(byte[] dataKey, KeyFile keys, char[] lastGroup) {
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
    if (book != null) {
      attach(book, importsFor == null ? null : importsFor.apply(book));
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
    h.attach(book, imports);
    return h;
  }

  /** The state and whether the book is encrypted. */
  public BookStatus status() {
    rw.readLock().lock();
    try {
      return new BookStatus(state, encrypted);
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
   * @throws ApiException 423 {@code BOOK_LOCKED} unless the book is unlocked
   */
  void serve(Context ctx, Handler handler) throws Exception {
    Lock read = rw.readLock();
    read.lock();
    try {
      if (state != BookState.UNLOCKED || book == null) {
        throw new ApiException(423, ErrorCode.BOOK_LOCKED, Map.of());
      }
      ctx.attribute(BOOK_ATTR, book);
      ctx.attribute(IMPORTS_ATTR, imports);
      handler.handle(ctx);
    } finally {
      read.unlock();
    }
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
   *     BOOK_LOCKED} while re-keying, 429 {@code UNLOCK_THROTTLED}, 500 {@code INTERNAL_ERROR}
   */
  BookStatus unlock(byte[] password, char[] recoveryKey, String client, boolean exempt) {
    attempts.lock();
    try {
      switch (state) {
        case UNLOCKED -> {
          return status();
        }
        case NO_BOOK -> throw conflict(ErrorCode.NO_BOOK);
        case REKEYING -> throw new ApiException(423, ErrorCode.BOOK_LOCKED, Map.of());
        case LOCKED -> {}
      }
      throttle(client, exempt);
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
      publish(opened, true);
      log.event(Code.BOOK_UNLOCKED).emit();
      return status();
    } finally {
      attempts.unlock();
    }
  }

  /**
   * Locks: closes the book, which zeroes its data key, and shows the unlock screen in every window.
   * Already locked: nothing changes.
   *
   * @throws ApiException 409 {@code NO_BOOK}, {@code BOOK_NOT_ENCRYPTED}, or {@code BOOK_BUSY}
   *     while an import runs or book requests do not end in time
   */
  BookStatus lock() {
    attempts.lock();
    try {
      BookState now = state;
      if (now == BookState.NO_BOOK) {
        throw conflict(ErrorCode.NO_BOOK);
      }
      if (!encrypted) {
        throw conflict(ErrorCode.BOOK_NOT_ENCRYPTED);
      }
      if (now != BookState.UNLOCKED) {
        return status();
      }
      Lock write = rw.writeLock();
      try {
        if (!write.tryLock(LOCK_WAIT_SECONDS, TimeUnit.SECONDS)) {
          throw conflict(ErrorCode.BOOK_BUSY);
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw conflict(ErrorCode.BOOK_BUSY);
      }
      boolean locked = false;
      try {
        if (imports != null && ImportStatus.RUNNING.equals(imports.status().state())) {
          throw conflict(ErrorCode.BOOK_BUSY);
        }
        state = BookState.LOCKED;
        locked = true;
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
   * both until {@link #finishEncryptedSetup}, and returns the recovery key in its grouped form,
   * which the caller zeroes. A setup already pending is replaced.
   *
   * @throws ApiException 409 {@code BOOK_EXISTS}
   */
  char[] beginEncryptedSetup(byte[] password) {
    attempts.lock();
    try {
      requireNoBook();
      dropPending();
      byte[] dataKey = BookUnlock.newDataKey();
      try {
        KeyFile keys = KeyFile.create(dataKey, password);
        char[] formatted = RecoveryKey.format(dataKey);
        char[] last = Arrays.copyOfRange(formatted, formatted.length - 4, formatted.length);
        pending = new PendingSetup(dataKey, keys, last);
        return formatted;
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
   * @throws ApiException 400 {@code RECOVERY_NOT_CONFIRMED} (the setup stays pending), 409 {@code
   *     BOOK_EXISTS} or {@code SETUP_NOT_STARTED}, 500 {@code INTERNAL_ERROR}
   */
  BookStatus finishEncryptedSetup(char[] lastGroup) {
    attempts.lock();
    try {
      requireNoBook();
      if (pending == null) {
        throw conflict(ErrorCode.SETUP_NOT_STARTED);
      }
      if (!sameGroup(lastGroup, pending.lastGroup())) {
        throw new ApiException(400, ErrorCode.RECOVERY_NOT_CONFIRMED, Map.of());
      }
      BookStarter.prepareFolder(file, log);
      try {
        // The wraps first: a book never exists without the file that opens it.
        pending.keys().write(file, log);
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
        BookStarter.prepareFolder(file, log);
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
    attempts.lock();
    try {
      switch (state) {
        case NO_BOOK -> throw conflict(ErrorCode.NO_BOOK);
        case LOCKED, REKEYING -> throw new ApiException(423, ErrorCode.BOOK_LOCKED, Map.of());
        case UNLOCKED -> {}
      }
      if (!encrypted) {
        throw conflict(ErrorCode.BOOK_NOT_ENCRYPTED);
      }
      throttle(client, exempt);
      byte[] dataKey;
      try {
        dataKey = KeyFile.read(file, log).unwrap(KeyFile.PASSWORD, password);
      } catch (BookKeyException e) {
        if (e.reason() == BookKeyException.Reason.UNLOCK_FAILED) {
          log.event(Code.BOOK_UNLOCK_FAILED).with(Field.BOOK_KEY_REASON, e.reason()).emit();
        }
        throw refused(e.reason(), client, exempt);
      }
      try {
        throttle.succeeded(client);
        // The key file could be another book's, paired with this one by a restore, with the same
        // password: its key would not open this book, so it must not be shown as this book's.
        boolean ours;
        try {
          ours = Book.keyOpens(file, dataKey);
        } catch (BookException e) {
          log.event(Code.BOOK_FAILED)
              .with(Field.BOOK_REASON, e.reason())
              .with(Field.EXCEPTION, e)
              .emit();
          throw internal();
        }
        if (!ours) {
          log.event(Code.BOOK_UNLOCK_FAILED)
              .with(Field.BOOK_KEY_REASON, BookKeyException.Reason.BOOK_KEY_FILE_INVALID)
              .emit();
          throw conflict(ErrorCode.BOOK_KEY_FILE_INVALID);
        }
        return new char[][] {RecoveryKey.format(dataKey), RecoveryKey.hex(dataKey)};
      } finally {
        Arrays.fill(dataKey, (byte) 0);
      }
    } finally {
      attempts.unlock();
    }
  }

  // ---- close -----------------------------------------------------------------------------------

  /**
   * Closes the book and its import service (which waits for a run in progress), and drops a pending
   * setup. Idempotent. Call after the HTTP server has stopped.
   */
  @Override
  public void close() {
    attempts.lock();
    try {
      dropPending();
    } finally {
      attempts.unlock();
    }
    rw.writeLock().lock();
    try {
      if (closed) {
        return;
      }
      closed = true;
      closeOpenBook();
    } finally {
      rw.writeLock().unlock();
    }
  }

  // ---- inside ----------------------------------------------------------------------------------

  /**
   * Makes a newly opened book ready (its user, its import service) and serves it. On failure the
   * book is closed and nothing changes.
   */
  private void publish(Book opened, boolean isEncrypted) {
    ImportService service;
    try {
      Users.ensure(opened.dsl(), Users.LOCAL, Users.LOCAL, locale.toLanguageTag());
      service = importsFor == null ? null : importsFor.apply(opened);
    } catch (RuntimeException e) {
      closeQuietly(opened);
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
      attach(opened, service);
      state = BookState.UNLOCKED;
      encrypted = isEncrypted;
    } finally {
      rw.writeLock().unlock();
    }
    notifyListeners(status());
  }

  private void attach(Book opened, ImportService service) {
    book = opened;
    imports = service;
    if (service != null) {
      service.onChange(s -> importListeners.forEach(l -> l.accept(s)));
    }
  }

  /** Under the write lock. The service first (it waits for a run), then the book, always both. */
  private void closeOpenBook() {
    ImportService service = imports;
    Book open = book;
    imports = null;
    book = null;
    try {
      if (service != null && file != null) {
        service.close();
      }
    } finally {
      if (open != null && file != null) {
        open.close();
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
      case BOOK_KEY_FILE_WRITE_FAILED, BOOK_KEY_FILE_SYNC_FAILED -> internal();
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
    if (state != BookState.NO_BOOK || closed) {
      throw conflict(ErrorCode.BOOK_EXISTS);
    }
  }

  /** After a setup made an encrypted book that did not open: show the unlock screen for it. */
  private void becomeLocked() {
    rw.writeLock().lock();
    try {
      if (closed) {
        return;
      }
      state = BookState.LOCKED;
      encrypted = true;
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

  private static ApiException conflict(ErrorCode code) {
    return new ApiException(409, code, Map.of());
  }

  private static ApiException internal() {
    return new ApiException(500, ErrorCode.INTERNAL_ERROR, Map.of());
  }
}
