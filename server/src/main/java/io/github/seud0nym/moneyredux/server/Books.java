package io.github.seud0nym.moneyredux.server;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.BookException;
import io.github.seud0nym.moneyredux.server.book.BookFiles;
import io.github.seud0nym.moneyredux.server.book.KeyFile;
import io.github.seud0nym.moneyredux.server.book.Uid;
import io.github.seud0nym.moneyredux.server.book.Users;
import io.github.seud0nym.moneyredux.server.imports.Extractor;
import io.github.seud0nym.moneyredux.server.imports.ImportTurn;
import io.github.seud0nym.moneyredux.server.imports.MnyExtractor;
import io.github.seud0nym.moneyredux.server.log.Code;
import io.github.seud0nym.moneyredux.server.log.Field;
import io.github.seud0nym.moneyredux.server.standalone.FileDialog;
import io.javalin.http.Context;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.text.Normalizer;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * The books the app serves (docs/architecture.md, Several books), each with a state, a lock, an
 * import and windows of its own ({@link ServedBook}), and which of them a request is for.
 *
 * <p>A server opens at start every book of its list that is in its data folder or named by {@code
 * book-file}; the encrypted ones stay locked, unless a machine key opens them. Standalone has one
 * open at a time: the one used last, or the one {@code book-file} names if that is set, until it is
 * closed or another opened.
 */
public final class Books implements AutoCloseable {

  /** The request header that names the book a request is for, by its id in the list. */
  static final String HEADER = "X-MoneyRedux-Book";

  /** The WebSocket's query parameter that does, as a browser cannot give an upgrade a header. */
  static final String SOCKET_PARAM = "book";

  /** In place of an id there: the window shows the list, and gets no book's news. */
  static final String SOCKET_NO_BOOK = "none";

  private final Config config;
  private final Log log;
  private final Locale locale;
  private final Extractor extractor;
  private final Path spoolDir;
  private final BookList list;
  private final ImportTurn turn = new ImportTurn();

  private final Supplier<UnlockThrottle> throttles;

  /**
   * By id, in the list's order, with those still to be made: the ones that requests can name. Never
   * changed, but replaced under {@code changing}, as a further book is made.
   */
  private volatile Map<String, ServedBook> books = Map.of();

  /** The one at the place {@code book-file} names; null if none is, or is to be made, there. */
  private ServedBook configured;

  /** Held while a book is opened, closed or added: one change at a time. */
  private final Object changing = new Object();

  /**
   * Those whose accounts are being removed, or were: they get no place for a book. {@link #add}
   * looks here after it has added one, and {@link #bar} looks for the books after it has put
   * someone here, so one of the two sees the other.
   */
  private final Set<String> barred = ConcurrentHashMap.newKeySet();

  /** Under {@code changing}: the app stops, and no book is added any more. */
  private boolean stopped;

  /** Standalone's; null on a server. */
  private volatile FileChoices choices;

  /** What {@link #connect} was given, for the books added later. */
  private Clock clock;

  private Log appLog;

  private Books(
      Config config,
      Log log,
      Locale locale,
      Supplier<UnlockThrottle> throttles,
      Extractor extractor,
      Path spoolDir,
      BookList list) {
    this.config = config;
    this.log = log;
    this.locale = locale;
    this.throttles = throttles;
    this.extractor = extractor;
    this.spoolDir = spoolDir;
    this.list = list;
  }

  /** {@link #start(Config, Log, Locale, Supplier)} with this machine's default locale. */
  public static Books start(Config config, Log log) {
    return start(config, log, Locale.getDefault(), UnlockThrottle::new);
  }

  /**
   * Reads the list and opens what the mode calls for. The caller has checked the machine key file
   * ({@link MachineKeyFile#check}) and holds the data folder's lock.
   *
   * @param locale see {@link BookStarter.Place}
   * @param throttles gives each book its own
   * @throws BookListException the list could not be read, or not be made at the first start
   * @throws BookException standalone: its only book could not be opened, and is not missing
   * @throws IllegalStateException if a book file is inside the import temp folder
   */
  static Books start(Config config, Log log, Locale locale, Supplier<UnlockThrottle> throttles) {
    return start(config, log, locale, throttles, new MnyExtractor(config.logDir()));
  }

  /** As above, with another reader of Money files, for the tests. */
  static Books start(
      Config config,
      Log log,
      Locale locale,
      Supplier<UnlockThrottle> throttles,
      Extractor extractor) {
    // Refused before anything is written.
    ImportStarter.check(config.dataDir(), config.bookFile());
    BookList list = BookList.read(config.dataDir(), log);
    String named = list.prepare(config.bookFile(), config.bookFileConfigured());
    boolean server = config.mode() == Mode.SERVER;
    List<BookList.Listed> served =
        list.books().stream()
            .filter(b -> !server || b.id().equals(named) || list.isInDataFolder(b.file()))
            .toList();
    // Before the temp folder is emptied, which could delete a book in it.
    served.forEach(b -> ImportStarter.check(config.dataDir(), b.file()));
    Path spool = ImportStarter.prepare(config.dataDir(), log);
    Books books = new Books(config, log, locale, throttles, extractor, spool, list);
    if (!server) {
      books.askWith(
          _ -> {
            throw new IOException();
          });
    }
    for (BookList.Listed b : served) {
      // By the path the operator gave now, where the list may have another to the same file.
      Path file = b.id().equals(named) ? config.bookFile() : b.file();
      books.put(new ServedBook(b.id(), file, throttles.get()));
    }
    if (named != null) {
      books.configured = books.books.get(named);
    } else if ((books.books.isEmpty() || config.bookFileConfigured())
        && !list.isKeptOut(config.bookFile())) {
      // Not made yet: the first book, or one the operator has named a new place for.
      String id = Uid.next();
      books.configured = new ServedBook(id, config.bookFile(), throttles.get());
      books.put(books.configured);
    }
    try {
      if (server) {
        books.openAll();
      } else {
        books.openFirst();
      }
      list.settle();
    } catch (Throwable e) {
      // Closes what was opened, and lets its lock go.
      books.close();
      throw e;
    }
    return books;
  }

  /**
   * Over one book that is already open, for tests and callers that open the book themselves, which
   * also close it.
   */
  public static Books of(BookHolder holder) {
    Books books = new Books(null, null, null, null, null, holder.spoolDir(), holder.list());
    String id = holder.id() == null ? Uid.next() : holder.id();
    ServedBook only = new ServedBook(id, holder.file(), null);
    only.opened(holder);
    books.put(only);
    books.configured = only;
    return books;
  }

  /**
   * Standalone: has the user asked for files and folders with this dialog. Called before the first
   * request; without it every dialog fails.
   */
  public void askWith(FileDialog dialog) {
    choices = new FileChoices(dialog, log);
  }

  FileChoices choices() {
    return choices;
  }

  private void put(ServedBook book) {
    Map<String, ServedBook> next = new LinkedHashMap<>(books);
    next.put(book.id(), book);
    books = Collections.unmodifiableMap(next);
  }

  // ---- opening and closing ----------------------------------------------------------------------

  /** Server mode: a book that cannot be opened is listed with its problem, and stops nothing. */
  private void openAll() {
    try (MachineKeyFile.Keys machineKeys = new MachineKeyFile.Keys(config, log)) {
      for (ServedBook book : books.values()) {
        try {
          book.opened(holderOf(book, machineKeys::get));
        } catch (BookException e) {
          // Logged with its reason.
          book.failed(e);
        }
      }
    }
  }

  /**
   * Standalone: the book to begin with. One that {@code book-file} names comes before the one used
   * last: whoever started the app with it asked for that book. With none, or if the book cannot be
   * opened and there are others, the window shows the list.
   */
  private void openFirst() {
    ServedBook first;
    if (config.bookFileConfigured()) {
      first = configured;
    } else if (list.isClosedBy(Users.LOCAL)) {
      first = null;
    } else {
      String last = list.lastUsedBy(Users.LOCAL);
      first = last != null ? books.get(last) : configured;
      if (first == null && books.size() == 1) {
        first = books.values().iterator().next();
      }
    }
    if (first == null) {
      return;
    }
    try {
      first.opened(holderOf(first));
    } catch (BookException e) {
      // Logged with its reason.
      boolean gone = Files.notExists(first.file(), LinkOption.NOFOLLOW_LINKS);
      if (books.size() == 1 && !gone) {
        throw e;
      }
      first.failed(e);
    }
  }

  /**
   * @throws BookException as {@link BookStarter#start}, and {@code NOT_FOUND} for a book that is
   *     gone: only the place {@code book-file} names is offered for a new one
   */
  private BookHolder holderOf(ServedBook book) {
    return holderOf(book, List::of);
  }

  /** As above, for an encrypted book that one of these machine keys may open. */
  private BookHolder holderOf(ServedBook book, Supplier<List<byte[]>> machineKeys) {
    if (book != configured && !Files.exists(book.file(), LinkOption.NOFOLLOW_LINKS)) {
      // One that may not be looked at is not known to be gone.
      boolean gone = Files.notExists(book.file(), LinkOption.NOFOLLOW_LINKS);
      throw failed(gone ? BookException.Reason.NOT_FOUND : BookException.Reason.OPEN_FAILED, null);
    }
    BookHolder holder = started(book, machineKeys);
    holder.listIn(list, book.id());
    return holder;
  }

  private BookHolder started(ServedBook book, Supplier<List<byte[]>> machineKeys) {
    try {
      BookHolder holder =
          BookStarter.start(
              config,
              new BookStarter.Place(
                  book.id(), book.file(), locale, book.throttle(), extractor, turn, machineKeys),
              log);
      holder.machineKeysFrom(() -> MachineKeyFile.checkAndRead(config, list.files(), log));
      return holder;
    } catch (BookException e) {
      // Logged by BookStarter or Book.
      throw e;
    } catch (RuntimeException e) {
      // Such as a table that cannot be read, or an import folder that cannot be made.
      throw failed(BookException.Reason.OPEN_FAILED, e);
    }
  }

  private BookException failed(BookException.Reason reason, Throwable cause) {
    BookException e = new BookException(reason, cause);
    log.event(Code.BOOK_FAILED).with(Field.BOOK_REASON, reason).with(Field.EXCEPTION, e).emit();
    return e;
  }

  /**
   * Standalone: opens a book, and closes the one that was open, in every window. If it cannot be
   * opened, or the other not be closed, nothing changes. Open already: nothing changes either.
   *
   * @throws ApiException 404 {@code NOT_FOUND}, 409 {@code BOOK_OPEN_FAILED}, or {@code BOOK_BUSY}
   *     as {@link BookHolder#closeBook}
   */
  BookStatus open(String id) {
    ServedBook book = known(id);
    synchronized (changing) {
      if (book.holderOrNull() == null) {
        BookHolder holder =
            inPlaceOfOpenOne(
                () -> {
                  try {
                    return holderOf(book);
                  } catch (BookException e) {
                    // The list shows why, until it is opened.
                    book.failed(e);
                    throw cannotOpen(e, book);
                  }
                });
        book.opened(holder);
      }
      list.usedBy(Users.LOCAL, id);
      return book.status();
    }
  }

  /**
   * Standalone: closes a book on purpose, in every window; the next start then opens none. Closed
   * already: nothing changes.
   *
   * @throws ApiException 404 {@code NOT_FOUND}, 409 {@code NO_BOOK} if it is still to be made
   *     ({@link #cancel} gives that up), or {@code BOOK_BUSY} as {@link BookHolder#closeBook}
   */
  BookStatus close(String id) {
    ServedBook book = known(id);
    synchronized (changing) {
      BookHolder holder = book.holderOrNull();
      if (holder != null) {
        if (holder.state() == BookState.NO_BOOK || holder.isUnfinished()) {
          throw new ApiException(409, ErrorCode.NO_BOOK, Map.of());
        }
        try {
          close(book);
        } finally {
          if (book.holderOrNull() == null) {
            // Also after a close that reported an error: the book is gone from every window.
            list.closedBy(Users.LOCAL);
          }
        }
      }
      return book.status();
    }
  }

  /**
   * On a server: notes that someone closed the book they used, so that their next window shows the
   * list. The book stays open, for the others and for the app's own work.
   *
   * @throws ApiException 404 {@code NOT_FOUND}: there is no such book, or not for this person; 409
   *     {@code NO_BOOK} as {@link #close(String)}
   */
  BookStatus closeFor(String id, Context ctx) {
    ServedBook book = known(id);
    requireOpenTo(book, SignIn.person(ctx));
    BookHolder holder = book.holderOrNull();
    if (holder != null && (holder.state() == BookState.NO_BOOK || holder.isUnfinished())) {
      throw new ApiException(409, ErrorCode.NO_BOOK, Map.of());
    }
    list.closedBy(SignIn.subject(ctx), id);
    return book.status();
  }

  private static void close(ServedBook book) {
    close(book, () -> {});
  }

  private static void close(ServedBook book, Runnable begin) {
    BookHolder holder = book.holder();
    try {
      holder.closeBook(begin);
    } finally {
      if (holder.state() == BookState.CLOSED) {
        book.closed();
      }
    }
  }

  // ---- a further book ---------------------------------------------------------------------------

  /**
   * Gives someone a place for a further book, in a folder of its own, which the routes of setup,
   * import and restore then make as they do the first. Nothing is on disk before they do, and until
   * the book is finished it is in no list, and only for them. In standalone it takes the place of
   * the open book, which is closed. Someone makes one book at a time: what they had not finished
   * before is given up.
   *
   * @param person as {@link UserAccounts.User#person}; null in standalone
   * @return its id
   * @throws ApiException 409 {@code BOOK_BUSY} as {@link BookHolder#closeBook}, 500 {@code
   *     INTERNAL_ERROR}, or 404 {@code NOT_FOUND} if their account is being removed: they have no
   *     place
   */
  String add(String person) {
    synchronized (changing) {
      requireNotStopped();
      String id = Uid.next();
      return add(id, list.placeFor(id), null, person);
    }
  }

  /**
   * Standalone: as {@link #add}, in a folder of its own in one that the user chose. Until the book
   * is finished the list notes where it is, as a start would not look there.
   *
   * @throws ApiException as {@link #add}, and 409 {@code PLACE_RESERVED} or {@code
   *     FOLDER_NOT_WRITABLE}
   */
  String addIn(Path chosen) {
    synchronized (changing) {
      requireNotStopped();
      if (BookFileCheck.isFolderReserved(chosen, list)) {
        throw new ApiException(409, ErrorCode.PLACE_RESERVED, Map.of());
      }
      requireWritable(chosen);
      String id = Uid.next();
      Path place = list.freePlaceIn(chosen);
      return add(
          id,
          place,
          new UnfinishedBook.Elsewhere() {
            @Override
            public String id() {
              return id;
            }

            @Override
            public void begin() {
              list.startMaking(id, place);
            }

            @Override
            public void done() {
              list.doneMaking(id);
            }
          },
          null);
    }
  }

  /** Tries it: neither permissions nor a drive's kind tell for sure. */
  private static void requireWritable(Path folder) {
    try {
      Files.delete(Files.createTempFile(folder, ".money-redux-", null));
    } catch (IOException | RuntimeException e) {
      throw new ApiException(409, ErrorCode.FOLDER_NOT_WRITABLE, Map.of());
    }
  }

  private void requireNotStopped() {
    if (stopped) {
      throw new ApiException(503, ErrorCode.SHUTTING_DOWN, Map.of());
    }
  }

  /** Under {@code changing}. */
  private String add(String id, Path place, UnfinishedBook.Elsewhere elsewhere, String person) {
    ServedBook book = new ServedBook(id, place, throttles.get());
    BookHolder holder;
    try {
      holder = started(book, List::of);
    } catch (BookException e) {
      // Logged with its reason.
      throw new ApiException(500, ErrorCode.INTERNAL_ERROR, Map.of());
    }
    holder.makeIn(new UnfinishedBook(place, log, elsewhere), person);
    holder.listIn(list, id);
    try {
      ServedBook before = isStandalone() ? openOne() : unfinishedOf(person);
      if (before != null) {
        leave(before);
      }
    } catch (RuntimeException e) {
      holder.close();
      throw e;
    }
    connect(book);
    book.opened(holder);
    put(book);
    if (person != null && barred.contains(person)) {
      drop(book);
      throw new ApiException(404, ErrorCode.NOT_FOUND, Map.of());
    }
    return id;
  }

  // ---- a book the user chose --------------------------------------------------------------------

  /**
   * Standalone: opens the book with this file, wherever it is, and puts it on the list; the book
   * that was open is closed, in every window. One of the list is opened as by {@link #open}.
   *
   * @param withoutKeyFile whether to go on with what may be an encrypted book without its key file
   * @return its id
   * @throws ApiException 409 as {@link #requireBook}, {@link #startedAt} and {@link #open}: nothing
   *     has changed
   */
  String openFile(Path file, boolean withoutKeyFile) {
    synchronized (changing) {
      requireNotStopped();
      ServedBook known = servedAt(file);
      if (known != null && isTaken(known)) {
        open(known.id());
        return known.id();
      }
      requireBook(file, withoutKeyFile);
      ServedBook book = new ServedBook(Uid.next(), file, throttles.get());
      BookHolder holder = startedInPlaceOf(known, book);
      connect(book);
      holder.listIn(list, book.id());
      book.opened(holder);
      put(book);
      list.usedBy(Users.LOCAL, book.id());
      log.event(Code.BOOKS_FILE_ADDED).emit();
      return book.id();
    }
  }

  /**
   * Standalone: a book of the list that is missing is at this place now. It is opened there, under
   * its id.
   *
   * @throws ApiException as {@link #listed} and {@link #openFile}, 409 {@code BOOK_EXISTS} if it is
   *     not missing, or {@code BOOK_FILE_LISTED} if the file is another book's: nothing has changed
   */
  void found(String id, Path file, boolean withoutKeyFile) {
    synchronized (changing) {
      requireNotStopped();
      ServedBook book = listed(id, null);
      if (!Files.notExists(book.file(), LinkOption.NOFOLLOW_LINKS)) {
        throw new ApiException(409, ErrorCode.BOOK_EXISTS, Map.of());
      }
      ServedBook other = servedAt(file);
      if (other != null && other != book && isTaken(other)) {
        throw new ApiException(409, ErrorCode.BOOK_FILE_LISTED, Map.of());
      }
      requireBook(file, withoutKeyFile);
      BookHolder holder =
          startedInPlaceOf(other == book ? null : other, new ServedBook(id, file, book.throttle()));
      if (book == configured) {
        configured = null;
      }
      book.moveTo(file);
      holder.listIn(list, id);
      book.opened(holder);
      list.usedBy(Users.LOCAL, id);
      log.event(Code.BOOKS_FOUND).emit();
    }
  }

  private ServedBook servedAt(Path file) {
    return books.values().stream()
        .filter(b -> BookList.isSame(b.file().toAbsolutePath(), file))
        .findFirst()
        .orElse(null);
  }

  /** Not so for the place of the first book, where there was none at the start. */
  private boolean isTaken(ServedBook book) {
    return list.isListed(book.id()) || book.isUnfinished();
  }

  /**
   * Starts a book that the user chose, in place of the open one, and has the list say where it is:
   * if that cannot be written, nothing has changed, and the choice can be tried again.
   *
   * @param vacant the place of the first book if the book is there, which is then no longer
   *     offered; else null
   * @throws ApiException as {@link #startedAt} and {@link #leave}, or 500 {@code INTERNAL_ERROR} if
   *     the list could not be written
   */
  private BookHolder startedInPlaceOf(ServedBook vacant, ServedBook book) {
    if (vacant != null && vacant.holderOrNull() != null) {
      // Before the start: it may hold the lock of the book's file.
      leave(vacant);
    }
    AtomicReference<Runnable> takeBack = new AtomicReference<>(() -> {});
    BookHolder holder;
    try {
      holder =
          inPlaceOfOpenOne(
              () -> {
                BookHolder started = startedAt(book);
                try {
                  takeBack.set(list.putAt(book.id(), book.file()));
                } catch (BookListException e) {
                  // Logged with its reason.
                  started.close();
                  throw new ApiException(500, ErrorCode.INTERNAL_ERROR, Map.of());
                }
                return started;
              });
    } catch (RuntimeException e) {
      takeBack.get().run();
      throw e;
    }
    if (vacant != null) {
      remove(vacant);
    }
    return holder;
  }

  /**
   * Starts a book, and closes the one that is open, if there is one. The start may change the
   * book's file, as when an older one is brought up to date: so it is made only once nothing stands
   * in the way of closing the other, which stays as it is if the start fails.
   *
   * @throws RuntimeException as {@code start} and {@link #leave}: no book was started
   */
  private BookHolder inPlaceOfOpenOne(Supplier<BookHolder> start) {
    ServedBook before = openOne();
    if (before == null) {
      return start.get();
    }
    AtomicReference<BookHolder> started = new AtomicReference<>();
    try {
      leave(before, () -> started.set(start.get()));
    } catch (RuntimeException e) {
      if (started.get() != null) {
        started.get().close();
      }
      throw e;
    }
    // None yet if the other was closed already.
    return started.get() != null ? started.get() : start.get();
  }

  /**
   * Before a file that the user chose is locked, or anything beside it cleaned up: whether it is a
   * book, as far as that can be told. It is only read.
   *
   * @throws ApiException 409 {@code PLACE_RESERVED}, {@code BOOK_FILE_NO_KEYS}, or as {@link
   *     #refused}
   */
  private void requireBook(Path file, boolean withoutKeyFile) {
    if (BookFileCheck.isReservedForApp(file, config.dataDir(), list)) {
      throw new ApiException(409, ErrorCode.PLACE_RESERVED, Map.of());
    }
    boolean isBook;
    try {
      isBook =
          !BookFileCheck.isMoneyFile(file)
              && (Book.encryptedOnDisk(file) || Book.isOurs(file, log));
      if (isBook && !withoutKeyFile && Book.encryptedOnDisk(file) && !BookFiles.hasKeyFile(file)) {
        throw new ApiException(409, ErrorCode.BOOK_FILE_NO_KEYS, Map.of());
      }
    } catch (BookException e) {
      throw refused(e, file);
    } catch (IOException e) {
      throw refused(failed(BookException.Reason.OPEN_FAILED, e), file);
    }
    if (!isBook) {
      throw new ApiException(409, ErrorCode.BOOK_FILE_NOT_A_BOOK, Map.of());
    }
  }

  /**
   * @throws ApiException as {@link #refused}
   */
  private BookHolder startedAt(ServedBook book) {
    BookHolder holder;
    try {
      holder = started(book, List::of);
    } catch (BookException e) {
      // Logged with its reason.
      throw refused(e, book.file());
    }
    BookState state = holder.state();
    if (state == BookState.DAMAGED || state == BookState.NO_BOOK) {
      // Changed since it was looked at, or damaged where that does not look.
      holder.close();
      throw new ApiException(
          409,
          state == BookState.DAMAGED
              ? ErrorCode.BOOK_FILE_NOT_A_BOOK
              : ErrorCode.BOOK_FILE_UNREADABLE,
          Map.of());
    }
    return holder;
  }

  /** 409 {@code BOOK_FILE_IN_USE}, {@code _NOT_A_BOOK} or {@code _UNREADABLE}. */
  private static ApiException refused(BookException e, Path file) {
    ErrorCode code;
    if (e.reason() == BookException.Reason.IN_USE || Book.busy(e)) {
      code = ErrorCode.BOOK_FILE_IN_USE;
    } else if (e.reason() == BookException.Reason.NOT_A_BOOK || Book.damaged(file, e)) {
      code = ErrorCode.BOOK_FILE_NOT_A_BOOK;
    } else {
      code = ErrorCode.BOOK_FILE_UNREADABLE;
    }
    return new ApiException(409, code, Map.of());
  }

  /**
   * Before an account is removed: its person is given no place for a book from now on, so that the
   * change to it reaches every book they could be making.
   *
   * @return {@link #holders}
   */
  List<BookHolder> bar(String person) {
    barred.add(person);
    return holders();
  }

  /** The account was not removed after all. */
  void unbar(String person) {
    barred.remove(person);
  }

  /**
   * Gives up a further book that is not finished, and deletes what its setup has made.
   *
   * @throws ApiException 404 {@code NOT_FOUND}: there is no such book, or not for this person; 409
   *     {@code NO_BOOK} for the place of the first book, which stays, {@code BOOK_EXISTS} if the
   *     book is finished, or {@code BOOK_BUSY} as {@link BookHolder#closeBook}: nothing has changed
   */
  void cancel(String id, String person) {
    synchronized (changing) {
      ServedBook book = known(id);
      requireOpenTo(book, person);
      if (!book.isUnfinished()) {
        BookHolder holder = book.holderOrNull();
        boolean noBook = holder != null && holder.state() == BookState.NO_BOOK;
        throw new ApiException(409, noBook ? ErrorCode.NO_BOOK : ErrorCode.BOOK_EXISTS, Map.of());
      }
      drop(book);
    }
  }

  /**
   * The account of this person was removed: nobody else could finish the book they were making. If
   * it cannot be closed now, it stays until the app stops, and the next start deletes it.
   */
  void cancelFor(String person) {
    synchronized (changing) {
      ServedBook book = unfinishedOf(person);
      if (book != null) {
        try {
          drop(book);
        } catch (ApiException e) {
          // Refused, or its close failed, which is logged.
        }
      }
    }
  }

  private ServedBook unfinishedOf(String person) {
    return books.values().stream()
        .filter(b -> b.holderOrNull() instanceof BookHolder h && h.isUnfinishedOf(person))
        .findFirst()
        .orElse(null);
  }

  /** Closes a book for another to take its place; one that is not finished is given up. */
  private void leave(ServedBook book) {
    leave(book, () -> {});
  }

  /**
   * As above.
   *
   * @param begin runs once nothing stands in the way any more: if it throws, nothing has changed
   */
  private void leave(ServedBook book, Runnable begin) {
    if (book.isUnfinished()) {
      try {
        drop(book, begin);
        return;
      } catch (ApiException e) {
        if (e.code() != ErrorCode.BOOK_EXISTS) {
          throw e;
        }
        // Finished just now.
      }
    }
    if (isStandalone()) {
      close(book, begin);
    }
  }

  private void drop(ServedBook book) {
    drop(book, () -> {});
  }

  private void drop(ServedBook book, Runnable begin) {
    BookHolder holder = book.holder();
    try {
      holder.closeUnfinished(begin);
    } finally {
      if (holder.state() == BookState.CLOSED) {
        // Also after a close that reported an error: the book is gone from every window.
        holder.discardUnfinished();
        remove(book);
      }
    }
  }

  // ---- taking a book off the list, and deleting it ----------------------------------------------

  /**
   * A book of the list, for whoever may open it.
   *
   * @throws ApiException 404 {@code NOT_FOUND}: there is no such book here, or not for this person;
   *     409 {@code NO_BOOK}: it is still to be made ({@link #cancel} gives that up)
   */
  ServedBook listed(String id, String person) {
    ServedBook book = known(id);
    requireOpenTo(book, person);
    if (!list.isListed(id)) {
      throw new ApiException(409, ErrorCode.NO_BOOK, Map.of());
    }
    return book;
  }

  /**
   * Standalone: takes a book off the list, and leaves its files alone. It is closed first, in every
   * window.
   *
   * @throws ApiException as {@link #listed}, 409 {@code BOOK_BUSY} as {@link BookHolder#closeBook},
   *     or 500 {@code INTERNAL_ERROR}: it is still in the list
   */
  void forget(String id) {
    synchronized (changing) {
      ServedBook book = listed(id, null);
      if (book.holderOrNull() != null) {
        close(book);
      }
      try {
        list.forget(id);
      } catch (BookListException e) {
        // Logged with its reason.
        throw new ApiException(500, ErrorCode.INTERNAL_ERROR, Map.of());
      }
      log.event(Code.BOOKS_FORGOTTEN).emit();
      remove(book);
    }
  }

  /**
   * What a deletion will ask for, and what it will leave.
   *
   * @throws ApiException as {@link #listed} and {@link #requireDeletable}
   */
  BookDeletion deletion(String id, String person, boolean secretsAllowed) {
    // Not while the book is being opened: see BookHolder.needsPasswordToDelete.
    synchronized (changing) {
      ServedBook book = listed(id, person);
      requireDeletable(book);
      BookHolder open = book.holderOrNull();
      try {
        return new BookDeletion(
            open != null ? open.needsPasswordToDelete() : BookFiles.needPassword(book.file(), log),
            BookFiles.countSetAside(book.file()),
            secretsAllowed);
      } catch (IOException e) {
        throw cannotOpen(failed(BookException.Reason.OPEN_FAILED, e), book);
      } catch (BookException e) {
        throw cannotOpen(e, book);
      }
    }
  }

  /**
   * Deletes a book for good, with all of its files that {@link BookFiles#namesOf} has, whether or
   * not it is open or can be. It is off the list before the first of them goes, and is closed for
   * everyone.
   *
   * @param name as typed
   * @param typed the book's password, or their own
   * @param user the {@link KeyFile#userHolder} of the one who deletes it, or null
   * @param person as {@link UserAccounts.User#person}; null in standalone
   * @param gone those on its list who cannot sign in any more
   * @throws ApiException as {@link #listed}, {@link #requireDeletable} and {@link
   *     BookHolder#delete}, 400 {@code BOOK_NAME_WRONG}, 409 {@code BOOK_SHARED} or 500 {@code
   *     INTERNAL_ERROR}: nothing has changed; or 500 {@code BOOK_DELETE_PENDING}: it is off the
   *     list, but some of its files could not be deleted
   */
  void delete(
      String id,
      String name,
      BookHolder.Retyped typed,
      String user,
      String person,
      Set<String> gone) {
    synchronized (changing) {
      requireNotStopped();
      ServedBook book = listed(id, person);
      requireDeletable(book);
      requireName(book, name);
      BookHolder open = book.holderOrNull();
      BookHolder holder;
      try {
        holder = open != null ? open : BookStarter.toDelete(book.file(), book.throttle(), log);
      } catch (BookException e) {
        // Logged with its reason.
        throw cannotOpen(e, book);
      }
      AtomicBoolean deleted = new AtomicBoolean();
      try {
        holder.delete(
            typed,
            user,
            () -> {
              // Again: a restore that has ended since can have put another book there.
              requireName(book, name);
              begin(id, person, gone);
            },
            () -> deleted.set(list.deleteFiles(id)));
      } catch (RuntimeException e) {
        if (list.isListed(id)) {
          throw e;
        }
        // It did not close cleanly, so its files are left to the next start.
        log.event(Code.BOOK_CLEANUP_FAILED).with(Field.EXCEPTION, e).emit();
      } finally {
        if (open == null) {
          holder.close();
        }
        if (!list.isListed(id)) {
          // Also after a close that reported an error: the book is gone from every window.
          remove(book);
        }
      }
      if (!deleted.get() || !list.finishDeleting(id)) {
        log.event(Code.BOOKS_DELETION_PENDING).emit();
        throw new ApiException(500, ErrorCode.BOOK_DELETE_PENDING, Map.of());
      }
      log.event(Code.BOOKS_DELETED).emit();
    }
  }

  private void begin(String id, String person, Set<String> gone) {
    try {
      if (!list.startDeleting(id, person, gone)) {
        throw new ApiException(409, ErrorCode.BOOK_SHARED, Map.of());
      }
    } catch (BookListException e) {
      // Logged with its reason.
      throw new ApiException(500, ErrorCode.INTERNAL_ERROR, Map.of());
    }
  }

  /**
   * Whether what is at the book's place is the app's to delete.
   *
   * @throws ApiException 409 {@code BOOK_IS_LINK}, as what it leads to would stay; or {@code
   *     BOOK_OPEN_FAILED} for something that is no file, or cannot be looked at, and for a book
   *     that is gone from a place outside the data folder: its drive may only not be there now
   */
  private void requireDeletable(ServedBook book) {
    Path file = book.file();
    if (Files.isSymbolicLink(file)) {
      throw new ApiException(409, ErrorCode.BOOK_IS_LINK, Map.of());
    }
    boolean isGone = Files.notExists(file, LinkOption.NOFOLLOW_LINKS);
    if (isGone ? !list.isInDataFolder(file) : !Files.isRegularFile(file)) {
      throw openFailed(isGone ? ListedBookState.MISSING : ListedBookState.UNREADABLE);
    }
  }

  /**
   * @throws ApiException 400 {@code BOOK_NAME_WRONG}, unless the app does not know the name either
   */
  private void requireName(ServedBook book, String typed) {
    if (book.holderOrNull() instanceof BookHolder open) {
      // Also if the list has not heard yet of the book's last change.
      open.updateList();
    }
    String name =
        list.books().stream()
            .filter(b -> b.id().equals(book.id()) && b.name() != null)
            .map(BookList.Listed::name)
            .findFirst()
            .orElse(null);
    if (name != null && (typed == null || !plain(name).equals(plain(typed)))) {
      throw new ApiException(400, ErrorCode.BOOK_NAME_WRONG, Map.of());
    }
  }

  /** Letters with accents can be typed in two ways that look the same. */
  private static String plain(String name) {
    return Normalizer.normalize(name.strip(), Normalizer.Form.NFC);
  }

  private static ApiException cannotOpen(BookException e, ServedBook book) {
    return openFailed(BooksHandler.problem(e, book.file()));
  }

  private static ApiException openFailed(ListedBookState problem) {
    return new ApiException(409, ErrorCode.BOOK_OPEN_FAILED, Map.of("problem", problem.name()));
  }

  /** A book that is closed, and in the list no more: whoever still names it is told so. */
  private void remove(ServedBook book) {
    book.drop();
    Map<String, ServedBook> rest = new LinkedHashMap<>(books);
    rest.remove(book.id());
    books = Collections.unmodifiableMap(rest);
    if (book == configured) {
      configured = null;
    }
    book.windows().closeOthers();
  }

  private ServedBook openOne() {
    return books.values().stream().filter(b -> b.holderOrNull() != null).findFirst().orElse(null);
  }

  /**
   * Standalone: whether a window opened now would show a book other than the one in {@code file}.
   * False when no book is open, as the window then shows the list. Waits while one is being opened
   * or closed: part way through, none may look open.
   */
  public boolean isShowingOtherThan(Path file) {
    synchronized (changing) {
      ServedBook open = openOne();
      return open != null && !BookList.isSame(open.file().toAbsolutePath(), file.toAbsolutePath());
    }
  }

  // ---- which book -------------------------------------------------------------------------------

  /**
   * The book a request is for.
   *
   * @throws ApiException 404 {@code NOT_FOUND}: there is no such book, or whoever is signed in may
   *     not open it; 400 {@code BOOK_NOT_NAMED}: none is named, and there is not exactly one they
   *     may open
   */
  ServedBook of(Context ctx) {
    return named(ctx.header(HEADER), SignIn.person(ctx));
  }

  /** As above for a WebSocket's upgrade; null for a window that shows the list. */
  ServedBook ofSocket(Context ctx) {
    String id = ctx.queryParam(SOCKET_PARAM);
    requireNotClosed(id, ctx);
    return SOCKET_NO_BOOK.equals(id) ? null : named(id, SignIn.person(ctx));
  }

  /**
   * On a server, for what a new window asks before it knows its book: one that names none is not
   * for the only book there is, if whoever is signed in closed that on purpose. The window then
   * shows the list.
   *
   * @throws ApiException 400 {@code BOOK_NOT_NAMED}
   */
  void requireNotClosed(String id, Context ctx) {
    if (id == null && !isStandalone() && list != null && list.isClosedBy(SignIn.subject(ctx))) {
      throw new ApiException(400, ErrorCode.BOOK_NOT_NAMED, Map.of());
    }
  }

  private ServedBook named(String id, String person) {
    if (id != null) {
      ServedBook book = known(id);
      requireOpenTo(book, person);
      return book;
    }
    ServedBook only = only(person);
    if (only == null) {
      throw new ApiException(400, ErrorCode.BOOK_NOT_NAMED, Map.of());
    }
    return only;
  }

  private ServedBook known(String id) {
    ServedBook book = books.get(id);
    if (book == null) {
      throw new ApiException(404, ErrorCode.NOT_FOUND, Map.of());
    }
    return book;
  }

  /**
   * Whether this person may use a book: always in standalone, where nobody signs in, and else if
   * they are on its list ({@link BookHolder#isOpenTo}).
   *
   * @param person as {@link UserAccounts.User#person}, or null
   */
  boolean isOpenTo(ServedBook book, String person) {
    if (book.isDropped()) {
      return false;
    }
    BookHolder holder = book.holderOrNull();
    if (holder != null) {
      return holder.isOpenTo(person);
    }
    // One that is not listed and not open is still to be made.
    return person == null
        || list == null
        || !list.isListed(book.id())
        || list.mayOpen(book.id(), person);
  }

  /** Answered as a book that does not exist, so that nobody learns that it does. */
  void requireOpenTo(ServedBook book, String person) {
    if (!isOpenTo(book, person)) {
      throw new ApiException(404, ErrorCode.NOT_FOUND, Map.of());
    }
  }

  /**
   * The one book this person may open; null if there are more, or none. One that is not finished
   * has to be named: a request that names none is not for it just because someone is making it.
   */
  private ServedBook only(String person) {
    List<ServedBook> open =
        books.values().stream()
            .filter(b -> !b.isUnfinished() && !isVacant(b) && isOpenTo(b, person))
            .toList();
    return open.size() == 1 ? open.getFirst() : null;
  }

  /**
   * Whether this is only the place of the first book, which was never made there, as the user made
   * or opened one elsewhere instead: it is not offered beside that one. Unlike a place that the
   * {@code book-file} setting names.
   */
  boolean isVacant(ServedBook book) {
    return book == configured
        && isStandalone()
        && !config.bookFileConfigured()
        && book.holderOrNull() == null
        && !list.isListed(book.id())
        && !list.books().isEmpty();
  }

  /**
   * The book a sign-in may unlock: the one this person used last. Whoever has used none yet, as
   * before there was a list, has the only book they may open.
   *
   * @return null if there is none, they may not open it any more, or the app does not have it open
   */
  BookHolder forSignIn(UserAccounts.User user) {
    String last = list == null ? null : list.lastUsedBy(user.subject());
    ServedBook book = last == null ? only(user.person()) : books.get(last);
    return book == null || !isOpenTo(book, user.person()) ? null : book.holderOrNull();
  }

  /** The id of the book a new window shows ({@link ListedBooks}); null for the list. */
  String current(Context ctx) {
    if (isStandalone()) {
      ServedBook open = openOne();
      return open == null ? null : open.id();
    }
    String last = list.lastUsedBy(SignIn.subject(ctx));
    ServedBook book = last == null ? null : books.get(last);
    return book != null && isOpenTo(book, SignIn.person(ctx)) ? last : null;
  }

  boolean isStandalone() {
    return config != null && config.mode() == Mode.STANDALONE;
  }

  /**
   * The schema version of the book the request names, or of the only one; null if there is no such
   * book, whoever is signed in may not open it, or it is not open.
   */
  Integer schemaVersion(Context ctx) {
    String id = ctx.header(HEADER);
    String person = SignIn.person(ctx);
    ServedBook book = id == null ? only(person) : books.get(id);
    BookHolder holder = book == null || !isOpenTo(book, person) ? null : book.holderOrNull();
    return holder == null ? null : holder.schemaVersion();
  }

  // ---- all of them ------------------------------------------------------------------------------

  Collection<ServedBook> all() {
    return books.values();
  }

  /** The one with this id; null if the server serves none, whether or not the list has one. */
  ServedBook served(String id) {
    return books.get(id);
  }

  /** The one at the place {@code book-file} names, or null. */
  ServedBook configured() {
    return configured;
  }

  /** Those that are open: the ones whose key files a change to an account may need changed. */
  List<BookHolder> holders() {
    List<BookHolder> out = new ArrayList<>();
    for (ServedBook b : books.values()) {
      BookHolder holder = b.holderOrNull();
      if (holder != null) {
        out.add(holder);
      }
    }
    return out;
  }

  /** Null for {@link #of}, if its book has none. */
  BookList list() {
    return list;
  }

  /** Whether an encrypted book is open and unlocked. */
  public boolean isUnlockedEncrypted() {
    return holders().stream().anyMatch(BookHolder::isUnlockedEncrypted);
  }

  /** Whether the import routes are served. */
  boolean importsEnabled() {
    return spoolDir != null;
  }

  /** Where an upload too big for memory is spooled, whichever book it is for. */
  Path spoolDir() {
    return spoolDir;
  }

  /** Has the running app's windows told of the books from now on. */
  void connect(Clock clock, Log appLog) {
    synchronized (changing) {
      this.clock = clock;
      this.appLog = appLog;
      books.values().forEach(this::connect);
    }
  }

  private void connect(ServedBook book) {
    book.connect(clock, appLog, person -> isOpenTo(book, person));
  }

  /**
   * Closes every book ({@link BookHolder#close}), whether or not one fails; the first failure is
   * thrown. A further book that is not finished is given up. Idempotent. Call after the HTTP server
   * has stopped.
   */
  @Override
  public void close() {
    if (choices != null) {
      // First: it leaves the app's window usable again.
      choices.close();
    }
    RuntimeException first = null;
    synchronized (changing) {
      stopped = true;
      for (BookHolder holder : holders()) {
        try {
          holder.close();
          holder.discardUnfinished();
        } catch (RuntimeException e) {
          if (first == null) {
            first = e;
          } else {
            first.addSuppressed(e);
          }
        }
      }
    }
    if (first != null) {
      throw first;
    }
  }
}
