package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.db.Tables.BOOK;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.type.LogicalType;
import io.github.seud0nym.moneyredux.common.fs.OwnerOnly;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.BookException;
import io.github.seud0nym.moneyredux.server.book.BookLock;
import io.github.seud0nym.moneyredux.server.book.KeyFile;
import io.github.seud0nym.moneyredux.server.book.ReadOnlyFile;
import io.github.seud0nym.moneyredux.server.book.Uid;
import io.github.seud0nym.moneyredux.server.book.Users;
import io.github.seud0nym.moneyredux.server.log.Code;
import io.github.seud0nym.moneyredux.server.log.Field;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.jooq.SQLDialect;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;

/**
 * The list of books (docs/architecture.md, Several books), in one owner-only JSON file in the data
 * folder, apart from the books, so that it can be shown while they are locked:
 *
 * <pre>{@code
 * {"format":1,
 *  "books":[{"id":"<uid>","name":"...","place":"book.sqlite","people":["<person>"],"addSignIns":true}],
 *  "lastUsed":{"<app_user.subject>":"<a book's id>"},
 *  "oidcPeople":{"OIDC:<sub>":"<name>"},
 *  "deleting":[{"id":"<uid>","place":"books/<uid>/book.sqlite"}],
 *  "making":[{"id":"<uid>","place":"/home/me/Books/Money Redux/book.sqlite"}],
 *  "defaultBookOff":true}
 * }</pre>
 *
 * <p>In standalone the subject is {@link Users#LOCAL}, and null in place of an id means that the
 * book was closed on purpose, so the next start opens none.
 *
 * <p>Who may open a book on a server is in its {@code people}, each by {@link
 * UserAccounts.User#person}. They, and {@code oidcPeople} (everyone who has signed in through OIDC,
 * by name), are left out until a server has first kept the list ({@link #keepPeople}): the books
 * are then from before there were lists of people, or from standalone. {@code addSignIns} is there
 * while the people who signed in to such a book through OIDC are still to be read from it, and
 * {@code takenOff} then has those of them who were taken off its list meanwhile.
 *
 * <p>{@code deleting} is there while a book is being deleted: it is in no list any more, and a
 * start deletes what is left of its files. {@code making} is there while a book is being made in a
 * folder that the user chose, where a start would not look for what a setup left ({@link
 * UnfinishedBook}). {@code defaultBookOff} is there once the user has taken the book at the default
 * place off the list, where every start would find it again.
 *
 * <p>A book's name is left out until it is known: an encrypted book's is read when it is opened. A
 * place inside the data folder is relative to it, so that the folder can be moved; any other is
 * absolute. A file with anything else in it is refused, as writing it again would lose that.
 *
 * <p>{@link Books} opens the books in it. Nothing here logs or throws a name, an id, a subject or a
 * path, and nothing here says whether a person's account is still there: {@link SignIn} knows.
 */
final class BookList {

  static final String FILE = "books.json";

  /** Follows the file's name while a new one is written. */
  static final String TEMP_SUFFIX = ".tmp";

  /** The data folder's folder for further books: each is {@code <id>/book.sqlite} in it. */
  static final String FOLDER = "books";

  private static final int FORMAT = 1;
  private static final long MAX_FILE_BYTES = 1024 * 1024;

  /**
   * How many people from OIDC are remembered, those on a book's list aside: the operator may let
   * everyone sign in whom the provider knows, and the file has a limit.
   */
  static final int MAX_OIDC_PEOPLE = 1000;

  private static final ObjectMapper JSON =
      JsonMapper.builder()
          .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
          // Nothing is turned into the type it should have been.
          .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
          .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
          .withCoercionConfig(
              LogicalType.Textual,
              c ->
                  c.setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                      .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                      .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail))
          .build();

  @JsonInclude(JsonInclude.Include.NON_NULL)
  private record Content(
      int format,
      List<Entry> books,
      Map<String, String> lastUsed,
      Map<String, String> oidcPeople,
      List<Noted> deleting,
      List<Noted> making,
      @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean defaultBookOff) {}

  /**
   * A book that is in no list, as it is being deleted or made.
   *
   * @param chosen what tells the folder the user chose for a book being made from another at its
   *     place ({@link #identityOf}); else null
   */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  private record Noted(String id, String place, String chosen) {
    @Override
    public String toString() {
      return "Noted[]"; // Never a place in a log or an error, even by accident.
    }
  }

  /**
   * @param people null exactly while the list keeps none
   * @param takenOff whom {@code addSignIns} is not to add; null if there is nobody
   */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  private record Entry(
      String id,
      String name,
      String place,
      List<String> people,
      @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean addSignIns,
      List<String> takenOff) {

    @Override
    public String toString() {
      return "Entry[]"; // As Noted.
    }

    Entry at(String now) {
      return new Entry(id, name, now, people, addSignIns, takenOff);
    }

    Entry named(String now) {
      return new Entry(id, now, place, people, addSignIns, takenOff);
    }

    Entry openTo(List<String> now) {
      Set<String> off = new LinkedHashSet<>();
      if (addSignIns) {
        off.addAll(takenOff == null ? List.of() : takenOff);
        people.stream().filter(UserAccounts.User::isFromOidc).forEach(off::add);
        now.forEach(off::remove);
      }
      return new Entry(
          id, name, place, List.copyOf(now), addSignIns, off.isEmpty() ? null : List.copyOf(off));
    }
  }

  /**
   * A book of the list, with its file, whose name no answer may hold.
   *
   * @param folder the file's folder if that is outside the data folder; else null
   */
  record Listed(String id, String name, Path file, Path folder) {
    @Override
    public String toString() {
      return "Listed[]"; // As Noted.
    }
  }

  private final Path dataDir;
  private final Path file;
  private final Log log;

  /** No file was found at start: {@link #settle} makes it. */
  private final boolean missing;

  // All below: guarded by this.

  /** By id, in the order added. */
  private final Map<String, Entry> books = new LinkedHashMap<>();

  private final Map<String, String> lastUsed = new LinkedHashMap<>();

  /**
   * Names by {@code app_user.subject}, the earliest sign-in first; null while no people are kept.
   */
  private Map<String, String> oidcPeople;

  /** By id: the books being deleted, or whose files could not all be. */
  private final Map<String, Noted> deleting = new LinkedHashMap<>();

  /** By id: the books being made in folders that the user chose. */
  private final Map<String, Noted> making = new LinkedHashMap<>();

  /** The files of the books taken in from {@link #making} by this start. */
  private final List<Path> takenIn = new ArrayList<>();

  /**
   * The books that left the list since the start. Whoever served one can still tell of a change to
   * it, such as its closing, which must not bring it back.
   */
  private final Set<String> left = new HashSet<>();

  private boolean defaultBookOff;

  /**
   * The start has finished a deletion: that must be on disk before the app goes on. Else a later
   * start would delete a book that has been put at that place since.
   */
  private boolean deletionsFinished;

  /** The list was lost: it is made again from the books found ({@link #prepare}). */
  private boolean remade;

  /** Someone else could read the file found at start, put back from a copy, say. */
  private boolean exposed;

  /** Something is still to be written: the last write failed, or might not survive a power cut. */
  private boolean unsaved;

  /** {@link #settle} has been reached; nothing is written before it. */
  private boolean settled;

  private BookList(Path dataDir, Log log, Content content) {
    this.dataDir = dataDir.toAbsolutePath();
    this.file = this.dataDir.resolve(FILE);
    this.log = log;
    this.missing = content == null;
    if (content != null) {
      content.books().forEach(b -> books.put(b.id(), b));
      lastUsed.putAll(content.lastUsed());
      oidcPeople = content.oidcPeople() == null ? null : new LinkedHashMap<>(content.oidcPeople());
      if (content.deleting() != null) {
        content.deleting().forEach(d -> deleting.put(d.id(), d));
      }
      if (content.making() != null) {
        content.making().forEach(m -> making.put(m.id(), m));
      }
      defaultBookOff = content.defaultBookOff();
    }
  }

  /**
   * Reads the list; nothing is written before {@link #settle}.
   *
   * @throws BookListException the file is there but cannot be read as a list: already logged
   */
  static BookList read(Path dataDir, Log log) {
    Path file = dataDir.resolve(FILE);
    try {
      if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
        return new BookList(dataDir, log, null);
      }
      BookList list = new BookList(dataDir, log, content(file));
      list.exposed = !OwnerOnly.isPrivateFile(file);
      return list;
    } catch (IOException e) {
      throw failed(log, new BookListException(BookListException.Reason.UNREADABLE, e));
    } catch (BookListException e) {
      throw failed(log, e);
    }
  }

  /**
   * At start, before any book is opened: finishes the deletions that were not, and deletes what
   * setups left in folders the user chose. Takes in the book that {@code book-file} names, if it is
   * there, and, if there was no file, every book in {@link #FOLDER}: that folder's being there
   * means that the file was lost, and with it who might open them: nobody may until they are put on
   * the lists again. Nor may anyone open a book added to a list that keeps people. A book that was
   * finished when the list could not be written is added too. The list is not written yet.
   *
   * @param bookFile the file that {@code book-file} names, whether or not it exists
   * @param isSet whether that is a setting: a book the user has taken off the list is taken in
   *     again only then
   * @return its book's id; null if it is not in the list, as it is not made yet
   * @throws BookListException the folder could not be read: already logged
   */
  synchronized String prepare(Path bookFile, boolean isSet) {
    Path folder = dataDir.resolve(FOLDER);
    try {
      boolean hasFolder = isThere(folder);
      if (missing && hasFolder) {
        // Before a book is added, so that none is taken for one from before there were people.
        remade = true;
        oidcPeople = new LinkedHashMap<>();
      }
      finishDeletions();
      finishMakings();
      if (defaultBookOff && (isSet && isDefault(bookFile) || Files.notExists(defaultBook()))) {
        defaultBookOff = false;
        unsaved = true;
      }
      Entry named = find(bookFile.toAbsolutePath());
      // Not following a link, as BookStarter: one whose target is missing is no vacant place.
      if (named == null
          && !isKeptOut(bookFile)
          && Files.exists(bookFile, LinkOption.NOFOLLOW_LINKS)) {
        named = add(Uid.next(), null, bookFile.toAbsolutePath(), null);
        unsaved = true;
      }
      if (remade) {
        addFound(folder);
      } else if (hasFolder) {
        addFinished(folder);
      }
      return named == null ? null : named.id();
    } catch (BookListException e) {
      throw failed(log, e);
    }
  }

  /**
   * At start, once the books are open, and so their names known: makes the file if it was missing,
   * and one that others could read owner-only, and the folder for further books. Deletes from that
   * folder what setups that did not finish left.
   *
   * @throws BookListException the file or the folder could not be made, or the file not be made
   *     owner-only, or not be written after a deletion was finished: already logged
   */
  synchronized void settle() {
    Path folder = dataDir.resolve(FOLDER);
    try {
      settled = true;
      if (missing || exposed || deletionsFinished) {
        // Before the folder: with only the folder there, the next start would take the list for
        // lost.
        write();
        if (deletionsFinished && unsaved) {
          // After a power cut the note of the deletion could be back.
          throw new BookListException(BookListException.Reason.WRITE_FAILED, null);
        }
        if (remade) {
          log.event(Code.BOOKS_LIST_REMADE).with(Field.COUNT, books.size()).emit();
        }
      } else if (unsaved) {
        save();
      }
      if (!isThere(folder)) {
        makeFolder(folder);
      }
      if (!unsaved) {
        // Not before: a later start would no longer find them.
        takenIn.forEach(this::deleteMarkers);
        takenIn.clear();
        UnfinishedBook.deleteLeftovers(folder, book -> find(book) != null, log);
      }
    } catch (BookListException e) {
      throw failed(log, e);
    }
  }

  /**
   * A book the app opened has changed: it is added if it is new, and its name corrected if it is
   * open. A failed write is logged; the list in use has the change, and the next change writes it.
   *
   * @return whether the file has all that the list has
   */
  synchronized boolean update(String id, Path bookFile, BookHolder.Listed now) {
    if ((!left.contains(id) && take(id, bookFile.toAbsolutePath(), now)) || unsaved) {
      save();
    }
    return !unsaved;
  }

  /** Notes the book someone uses; written only when it was not their last already. */
  synchronized void usedBy(String subject, String id) {
    // One that is still to be made has no place in the list.
    if (books.containsKey(id) && !id.equals(lastUsed.put(subject, id))) {
      save();
    }
  }

  /** Notes that someone closed the book they used, so that the next start opens none. */
  synchronized void closedBy(String subject) {
    if (!isClosedBy(subject)) {
      lastUsed.put(subject, null);
      save();
    }
  }

  /** As above, for one of several books: only if it is the one they used last. */
  synchronized void closedBy(String subject, String id) {
    if (id.equals(lastUsed.get(subject))) {
      closedBy(subject);
    }
  }

  /** The id of the book someone used last; null if there is none, or they closed it. */
  synchronized String lastUsedBy(String subject) {
    return lastUsed.get(subject);
  }

  /** Whether someone closed the book they used last. */
  synchronized boolean isClosedBy(String subject) {
    return lastUsed.containsKey(subject) && lastUsed.get(subject) == null;
  }

  /** Every book, in the order added. */
  synchronized List<Listed> books() {
    return books.values().stream()
        .map(
            b -> {
              Path at = fileOf(b);
              // One in the data folder has a relative place: nothing is looked up for the list.
              boolean isOutside = Path.of(b.place()).isAbsolute();
              return new Listed(b.id(), b.name(), at, isOutside ? at.getParent() : null);
            })
        .toList();
  }

  /**
   * Where each book's file is, also of those a server does not open, and of those being made in a
   * folder the user chose, which {@link #prepare} may find finished.
   */
  synchronized List<Path> files() {
    return Stream.concat(
            books.values().stream().map(Entry::place), making.values().stream().map(Noted::place))
        .map(dataDir::resolve)
        .toList();
  }

  /** Where a further book with this id is to be made: in a folder of its own. */
  Path placeFor(String id) {
    return dataDir.resolve(FOLDER).resolve(id).resolve(Config.DEFAULT_BOOK_FILE);
  }

  /** Whether the file is in the data folder, wherever the links on its path lead. */
  boolean isInDataFolder(Path bookFile) {
    try {
      Path real = dataDir.toRealPath();
      Path target =
          Files.exists(bookFile)
              ? bookFile.toRealPath()
              : bookFile.getParent().toRealPath().resolve(bookFile.getFileName());
      return target.startsWith(real);
    } catch (IOException | RuntimeException e) {
      // Its folder is gone. Nothing can be opened there; which side it is on decides what is shown.
      return bookFile.normalize().startsWith(dataDir.normalize());
    }
  }

  // ---- making a book in a chosen folder, and finding one ----------------------------------------

  /** The name of the folder made for a book in one the user chose; a further one has a number. */
  static final String CHOSEN_FOLDER = "Money Redux";

  /** Where a further book is to be made in a folder the user chose: in one of its own there. */
  synchronized Path freePlaceIn(Path chosen) {
    for (int n = 1; ; n++) {
      Path folder = chosen.resolve(n == 1 ? CHOSEN_FOLDER : CHOSEN_FOLDER + " " + n);
      Path file = folder.resolve(Config.DEFAULT_BOOK_FILE);
      // Not where a book is missing either: it may come back.
      if (!Files.exists(folder, LinkOption.NOFOLLOW_LINKS)
          && find(file) == null
          && !isNoted(deleting, file)
          && !isNoted(making, file)) {
        return file;
      }
    }
  }

  /**
   * Before the first file of a book in a chosen folder: notes where it is, so that the next start
   * deletes it if its setup does not finish. The note goes when the book is listed, or with {@link
   * #doneMaking}.
   *
   * @throws BookListException the file could not be written, and nothing is changed: already logged
   */
  synchronized void startMaking(String id, Path bookFile) {
    Path chosen = bookFile.toAbsolutePath().getParent().getParent();
    making.put(id, new Noted(id, placeOf(bookFile), identityOf(chosen)));
    writeForSure(() -> making.remove(id));
  }

  /** What the setup had made is gone. A failed write is logged: the next start finds nothing. */
  synchronized void doneMaking(String id) {
    if (making.remove(id) != null) {
      save();
    }
  }

  /** At start: takes in the books that were finished, and deletes what is left of the others. */
  private void finishMakings() {
    for (Noted m : List.copyOf(making.values())) {
      Path book = dataDir.resolve(m.place());
      Path folder = book.getParent();
      if (find(book) != null) {
        dropMaking(m);
      } else if (Files.notExists(folder, LinkOption.NOFOLLOW_LINKS)) {
        if (m.chosen() != null && m.chosen().equals(identityOf(folder.getParent()))) {
          // Not begun, or gone already: a start that deleted it stopped before that was written.
          dropMaking(m);
        }
        // Else its drive may only not be there now: the folder it is mounted on stays behind.
      } else {
        switch (UnfinishedBook.markOf(folder, m.id())) {
          // Something else has the place now.
          case NONE, OTHER -> dropMaking(m);
          case OURS -> finishMaking(m, book);
          case UNKNOWN -> {
            // A later start may be able to tell.
          }
        }
      }
    }
  }

  private void finishMaking(Noted m, Path book) {
    if (UnfinishedBook.isUnfinishedElsewhere(book.getParent(), log)) {
      if (UnfinishedBook.deleteElsewhere(book, log)) {
        dropMaking(m);
      }
    } else if (Files.isRegularFile(book, LinkOption.NOFOLLOW_LINKS)) {
      add(m.id(), nameIn(book), book, null);
      takenIn.add(book);
      unsaved = true;
    }
  }

  /**
   * What tells a folder from another one that is at the same path at another time, such as that of
   * another drive, or the one a drive is mounted on: on Windows the volume's serial number,
   * elsewhere the folder's inode. Null if there is no folder, or it cannot be told.
   */
  private static String identityOf(Path folder) {
    try {
      Object identity =
          folder.getFileSystem().supportedFileAttributeViews().contains("unix")
              ? Files.getAttribute(folder, "unix:ino")
              : Files.getFileStore(folder).getAttribute("volume:vsn");
      return String.valueOf(identity);
    } catch (IOException | RuntimeException e) {
      return null;
    }
  }

  private void dropMaking(Noted m) {
    making.remove(m.id());
    unsaved = true;
  }

  private void deleteMarkers(Path book) {
    try {
      UnfinishedBook.unmark(book);
    } catch (IOException | RuntimeException e) {
      log.event(Code.BOOK_CLEANUP_FAILED).with(Field.EXCEPTION, e).emit();
    }
  }

  /** Whether a book at this place is being deleted, or was not finished: the app deletes it. */
  synchronized boolean isToBeDeleted(Path bookFile) {
    return isNoted(deleting, bookFile) || isNoted(making, bookFile);
  }

  private boolean isNoted(Map<String, Noted> books, Path bookFile) {
    return books.values().stream()
        .anyMatch(n -> isSame(dataDir.resolve(n.place()), bookFile.toAbsolutePath()));
  }

  /**
   * A book is at this place: one that was missing, or else one that the list did not have. That is
   * on disk before the user is told, who has no other way to find a book lost from the list.
   *
   * @return what takes it back, if the book is not opened after all; a failed write is then logged
   * @throws BookListException the file could not be written, and nothing is changed: already logged
   */
  synchronized Runnable putAt(String id, Path bookFile) {
    Entry before = books.get(id);
    boolean off = defaultBookOff;
    if (before == null) {
      add(id, null, bookFile, null);
    } else {
      books.put(id, before.at(placeOf(bookFile)));
      if (isDefault(bookFile)) {
        defaultBookOff = false;
      }
    }
    Runnable undo =
        () -> {
          if (before == null) {
            books.remove(id);
          } else {
            books.put(id, before);
          }
          defaultBookOff = off;
        };
    writeForSure(undo);
    return () -> {
      synchronized (this) {
        undo.run();
        save();
      }
    };
  }

  // ---- taking a book off, or deleting it --------------------------------------------------------

  /**
   * Takes a book off the list, and leaves its files alone.
   *
   * @throws BookListException the file could not be written, and nothing is changed: already logged
   */
  synchronized void forget(String id) {
    Entry b = books.get(id);
    boolean off = defaultBookOff;
    defaultBookOff |= isDefault(fileOf(b));
    try {
      leave(b);
    } catch (BookListException e) {
      defaultBookOff = off;
      throw e;
    }
    unmark(fileOf(b));
  }

  /**
   * Before the first of a book's files is deleted: takes it off the list, and notes that it is
   * being deleted, so that the next start goes on if the app stops. {@link #finishDeleting} ends
   * it.
   *
   * @param person who deletes it; null in standalone
   * @param gone those on its list who are known to be there no more
   * @return false, with nothing changed, if someone else is on its list
   * @throws BookListException as {@link #forget(String)}
   */
  synchronized boolean startDeleting(String id, String person, Set<String> gone) {
    Entry b = books.get(id);
    if (peopleOf(id).stream().anyMatch(p -> !p.equals(person) && !gone.contains(p))) {
      return false;
    }
    deleting.put(id, new Noted(id, b.place(), null));
    try {
      leave(b);
    } catch (BookListException e) {
      deleting.remove(id);
      throw e;
    }
    return true;
  }

  /**
   * Deletes the files of a book that {@link #startDeleting} has noted.
   *
   * @return false if something is left of them, which is logged
   */
  boolean deleteFiles(String id) {
    Path book;
    List<Path> others;
    synchronized (this) {
      book = dataDir.resolve(deleting.get(id).place());
      others = books.values().stream().map(this::fileOf).toList();
    }
    try {
      UnfinishedBook.deleteBook(book, others, hasOwnFolder(book));
      return true;
    } catch (IOException | RuntimeException e) {
      log.event(Code.BOOK_CLEANUP_FAILED).with(Field.EXCEPTION, e).emit();
      return false;
    }
  }

  /**
   * Once the book's files are gone and its lock let go: deletes the rest, and the note.
   *
   * @return false if that could not be done, or not be written, which is logged: the next start
   *     goes on with it
   */
  synchronized boolean finishDeleting(String id) {
    if (!deleteRest(dataDir.resolve(deleting.get(id).place()))) {
      return false;
    }
    Noted done = deleting.remove(id);
    save();
    if (unsaved) {
      // As long as the note may be on disk, no other book is to be made at that place.
      deleting.put(id, done);
      return false;
    }
    return true;
  }

  /** At start: goes on with the deletions noted; one that fails stays for the next start. */
  private void finishDeletions() {
    int finished = 0;
    for (Noted d : List.copyOf(deleting.values())) {
      Path book = dataDir.resolve(d.place());
      if (deleteAgain(d.id(), book)) {
        deleting.remove(d.id());
        finished++;
      } else {
        log.event(Code.BOOKS_DELETION_PENDING).emit();
      }
    }
    if (finished > 0) {
      deletionsFinished = true;
      log.event(Code.BOOKS_DELETIONS_FINISHED).with(Field.COUNT, finished).emit();
    }
  }

  private boolean deleteAgain(String id, Path book) {
    Path folder = book.toAbsolutePath().getParent();
    if (Files.notExists(folder)) {
      // In the data folder it went with the book. Elsewhere, its drive may not be there now.
      return isInDataFolder(book);
    }
    try (BookLock _ = BookLock.acquire(book, log)) {
      if (!deleteFiles(id)) {
        return false;
      }
    } catch (BookException e) {
      log.event(Code.BOOK_FAILED)
          .with(Field.BOOK_REASON, e.reason())
          .with(Field.EXCEPTION, e)
          .emit();
      return false;
    }
    return deleteRest(book);
  }

  private boolean deleteRest(Path book) {
    if (!hasOwnFolder(book)) {
      return true;
    }
    try {
      UnfinishedBook.deleteFolder(book);
      return true;
    } catch (IOException | RuntimeException e) {
      log.event(Code.BOOK_CLEANUP_FAILED).with(Field.EXCEPTION, e).emit();
      return false;
    }
  }

  /**
   * Whether the user, or a deletion or a setup that is not finished, keeps the book at this place
   * out of the list, so that it is not to be opened, nor another made there.
   */
  synchronized boolean isKeptOut(Path bookFile) {
    return (defaultBookOff && isDefault(bookFile)) || isToBeDeleted(bookFile);
  }

  /**
   * Under this: takes a book off the list on disk. Whoever used it last is shown the list next; if
   * it was the only one, the next start shows setup, as if there had been none.
   */
  private void leave(Entry b) {
    Map<String, Entry> before = new LinkedHashMap<>(books);
    Map<String, String> lastBefore = new LinkedHashMap<>(lastUsed);
    books.remove(b.id());
    if (books.isEmpty()) {
      lastUsed.clear();
    } else {
      lastUsed.replaceAll((_, last) -> b.id().equals(last) ? null : last);
    }
    try {
      write();
    } catch (BookListException e) {
      // In the order they were in.
      books.clear();
      books.putAll(before);
      lastUsed.clear();
      lastUsed.putAll(lastBefore);
      throw failed(log, e);
    }
    left.add(b.id());
  }

  private void unmark(Path book) {
    if (hasOwnFolder(book)) {
      deleteMarkers(book);
    }
  }

  /** Whether the book is where the app makes a further one: in a folder of its own. */
  private boolean hasOwnFolder(Path book) {
    Path folder = book.getParent().getFileName();
    return folder != null
        && Uid.isValid(folder.toString())
        && book.equals(placeFor(folder.toString()));
  }

  private Path defaultBook() {
    return dataDir.resolve(Config.DEFAULT_BOOK_FILE);
  }

  private boolean isDefault(Path bookFile) {
    return isSame(defaultBook(), bookFile.toAbsolutePath());
  }

  /**
   * By their paths, by any other path to the file or, as it may be gone, by any other path to its
   * folder.
   */
  static boolean isSame(Path a, Path b) {
    return a.equals(b)
        || isSameFile(a, b)
        || (a.getParent() != null
            && b.getParent() != null
            && Objects.equals(a.getFileName(), b.getFileName())
            && isSameFile(a.getParent(), b.getParent()));
  }

  private static boolean isSameFile(Path a, Path b) {
    try {
      return Files.isSameFile(a, b);
    } catch (IOException | SecurityException e) {
      // One of them is missing or cannot be reached: not known to be the same.
      return false;
    }
  }

  // ---- who may open them (server mode) ----------------------------------------------------------

  /** Whether a server has kept this list, so that each book has its people. */
  synchronized boolean keepsPeople() {
    return oidcPeople != null;
  }

  /**
   * The first time a server keeps the list: everyone with an account may open each book in it, as
   * they could before. Those who signed in to one through OIDC are added once it is open ({@link
   * #wantsSignIns}).
   *
   * @throws BookListException the file could not be written, and nothing is changed: already logged
   */
  synchronized void keepPeople(List<String> accounts) {
    Map<String, Entry> before = Map.copyOf(books);
    oidcPeople = new LinkedHashMap<>();
    books.replaceAll(
        (_, b) -> new Entry(b.id(), b.name(), b.place(), List.copyOf(accounts), true, null));
    try {
      write();
    } catch (BookListException e) {
      oidcPeople = null;
      books.replaceAll((id, _) -> before.get(id));
      throw failed(log, e);
    }
  }

  /** Whether the OIDC sign-ins in this book are still to be read from it, once it is open. */
  synchronized boolean wantsSignIns(String id) {
    Entry b = books.get(id);
    return b != null && b.addSignIns();
  }

  synchronized boolean isListed(String id) {
    return books.containsKey(id);
  }

  /** Whether this person is on the book's list. */
  synchronized boolean mayOpen(String id, String person) {
    return peopleOf(id).contains(person);
  }

  /** Everyone on the book's list; none for a book that is not listed. */
  synchronized List<String> peopleOf(String id) {
    Entry b = books.get(id);
    return b == null || b.people() == null ? List.of() : b.people();
  }

  /** Everyone who has signed in through OIDC, as far as they are remembered: names by subject. */
  synchronized Map<String, String> oidcPeople() {
    return oidcPeople == null ? Map.of() : new LinkedHashMap<>(oidcPeople);
  }

  /**
   * The books that nobody may open.
   *
   * @param isThere whether a person can still sign in: someone whose account is gone cannot
   */
  synchronized List<String> withNobody(Predicate<String> isThere) {
    return books.values().stream()
        .filter(b -> peopleOf(b.id()).stream().noneMatch(isThere))
        .map(Entry::id)
        .toList();
  }

  /** Whether some book would be left with nobody without this person. */
  synchronized boolean isLastOnSome(String person, Predicate<String> isThere) {
    return books.keySet().stream().anyMatch(id -> isLastOn(id, person, isThere));
  }

  synchronized boolean isLastOn(String id, String person, Predicate<String> isThere) {
    List<String> people = peopleOf(id);
    return people.contains(person)
        && people.stream().noneMatch(p -> !p.equals(person) && isThere.test(p));
  }

  /**
   * Puts someone on these books' lists.
   *
   * @throws BookListException the file could not be written, and nothing is changed: already logged
   */
  void add(List<String> ids, String person) {
    changePeople(
        ids,
        people -> {
          Set<String> now = new LinkedHashSet<>(people);
          now.add(person);
          return List.copyOf(now);
        });
  }

  /**
   * Takes someone off a book's list.
   *
   * @throws BookListException as {@link #add}: a removal that a restart would undo is none
   */
  void remove(String id, String person) {
    changePeople(List.of(id), people -> people.stream().filter(p -> !p.equals(person)).toList());
  }

  private synchronized void changePeople(List<String> ids, UnaryOperator<List<String>> change) {
    Map<String, Entry> before = new LinkedHashMap<>(books);
    for (String id : ids) {
      books.computeIfPresent(id, (_, b) -> b.openTo(change.apply(b.people())));
    }
    if (books.equals(before)) {
      return;
    }
    try {
      write();
    } catch (BookListException e) {
      books.putAll(before);
      throw failed(log, e);
    }
  }

  /**
   * Someone made the first account with the server's code: they may open every book. People who are
   * not there any more, as the accounts before were deleted, are dropped. A failed write is logged,
   * as for {@link #update}: the account is made, and a start that finds a book with nobody helps.
   */
  synchronized void openAllTo(String person, Predicate<String> isThere) {
    books.replaceAll(
        (_, b) -> {
          Set<String> people = new LinkedHashSet<>(b.people());
          people.removeIf(p -> !isThere.test(p));
          people.add(person);
          return b.openTo(List.copyOf(people));
        });
    save();
  }

  /**
   * Takes someone whose account is gone off every list. A failed write is logged only: nobody can
   * be that person again, as a later account has another {@link UserAccounts.User#person}.
   */
  synchronized void forget(String person, String subject) {
    books.replaceAll(
        (_, b) -> b.openTo(b.people().stream().filter(p -> !p.equals(person)).toList()));
    lastUsed.remove(subject);
    save();
  }

  /** Notes someone's sign-in through OIDC, and the name the provider has for them now. */
  synchronized void remember(String subject, String name) {
    if (oidcPeople == null || name.equals(oidcPeople.put(subject, name))) {
      return;
    }
    Set<String> onAList = new HashSet<>();
    books.values().forEach(b -> onAList.addAll(b.people()));
    var others = oidcPeople.keySet().iterator();
    for (int over = oidcPeople.size() - MAX_OIDC_PEOPLE; over > 0 && others.hasNext(); ) {
      String other = others.next();
      if (!other.equals(subject) && !onAList.contains(other)) {
        others.remove();
        over--;
      }
    }
    save();
  }

  // ---- what is in the list ----------------------------------------------------------------------

  /** Whether the list changed. */
  private boolean take(String id, Path bookFile, BookHolder.Listed now) {
    Entry known = books.get(id);
    if (known == null) {
      if (!now.made()) {
        // Listed once it is made. One listed before is missing: it keeps its place in the list.
        return false;
      }
      add(id, now.name(), bookFile, now.maker());
      return true;
    }
    boolean signInsRead = known.addSignIns() && now.signIns() != null;
    if (signInsRead) {
      addSignIns(known, now.signIns());
    }
    if (!now.nameKnown() || Objects.equals(known.name(), now.name())) {
      return signInsRead;
    }
    books.put(id, books.get(id).named(now.name()));
    return true;
  }

  private void addSignIns(Entry known, Map<String, String> signIns) {
    Set<String> people = new LinkedHashSet<>(known.people());
    people.addAll(signIns.keySet());
    if (known.takenOff() != null) {
      known.takenOff().forEach(people::remove);
    }
    signIns.forEach(oidcPeople::putIfAbsent);
    books.put(
        known.id(),
        new Entry(known.id(), known.name(), known.place(), List.copyOf(people), false, null));
  }

  /**
   * @param maker the only person on its list, if it keeps people; null for nobody
   */
  private Entry add(String id, String name, Path bookFile, String maker) {
    List<String> people = null;
    if (keepsPeople()) {
      people = maker == null ? List.of() : List.of(maker);
    }
    Entry entry = new Entry(id, name, placeOf(bookFile), people, false, null);
    books.put(id, entry);
    making.remove(id);
    if (isDefault(bookFile)) {
      // Opened again after it was taken off the list.
      defaultBookOff = false;
    }
    return entry;
  }

  /** The book with this file, by its path or by any other path to it. */
  private Entry find(Path bookFile) {
    for (Entry b : books.values()) {
      if (fileOf(b).equals(bookFile)) {
        return b;
      }
    }
    for (Entry b : books.values()) {
      if (isSame(fileOf(b), bookFile)) {
        return b;
      }
    }
    return null;
  }

  private Path fileOf(Entry b) {
    return dataDir.resolve(b.place());
  }

  /** Not normalized: removing ".." before following a link can name another folder. */
  private String placeOf(Path bookFile) {
    Path inside = insideDataDir(bookFile);
    if (inside == null) {
      return bookFile.toString();
    }
    for (Path part : inside) {
      if (part.toString().equals("..")) {
        return bookFile.toString();
      }
    }
    return inside.toString().replace(inside.getFileSystem().getSeparator(), "/");
  }

  /** The file's path from the data folder, whichever way each is spelled; null if it is outside. */
  private Path insideDataDir(Path bookFile) {
    if (bookFile.startsWith(dataDir)) {
      return dataDir.relativize(bookFile);
    }
    try {
      Path parent = bookFile.getParent().toRealPath();
      Path real = dataDir.toRealPath();
      return parent.startsWith(real)
          ? real.relativize(parent.resolve(bookFile.getFileName()))
          : null;
    } catch (IOException e) {
      return null;
    }
  }

  /**
   * Whether there is a folder for books.
   *
   * @throws BookListException {@code UNREADABLE} if that cannot be told, or something else is there
   */
  private static boolean isThere(Path folder) {
    if (Files.notExists(folder, LinkOption.NOFOLLOW_LINKS)) {
      return false;
    }
    if (!Files.isDirectory(folder)) {
      throw new BookListException(BookListException.Reason.UNREADABLE, null);
    }
    return true;
  }

  /** Adds the further books that the list on disk does not have, as it could not be written. */
  private void addFinished(Path folder) {
    for (Path own : UnfinishedBook.foldersIn(folder, log)) {
      Path book = own.resolve(Config.DEFAULT_BOOK_FILE);
      String id = own.getFileName().toString();
      if (UnfinishedBook.isFinished(own, log)
          && Files.isRegularFile(book, LinkOption.NOFOLLOW_LINKS)
          && !books.containsKey(id)
          && !deleting.containsKey(id)
          && find(book) == null) {
        add(id, nameIn(book), book, null);
        unsaved = true;
      }
    }
  }

  /**
   * Adds each book in a folder of its own; links, files and other folders are passed over, and so
   * is what a setup did not finish.
   */
  private void addFound(Path folder) {
    List<Path> own = new ArrayList<>();
    try (DirectoryStream<Path> entries = Files.newDirectoryStream(folder)) {
      for (Path entry : entries) {
        Path book = entry.resolve(Config.DEFAULT_BOOK_FILE);
        if (attributes(entry).isDirectory()
            && isFile(book)
            && !UnfinishedBook.isUnfinished(entry, log)) {
          own.add(book);
        }
      }
    } catch (IOException | RuntimeException e) {
      // Not made without them: a book left out now would never be found again.
      throw new BookListException(BookListException.Reason.UNREADABLE, e);
    }
    own.sort(null);
    for (Path book : own) {
      if (find(book) == null) {
        String id = book.getParent().getFileName().toString();
        add(Uid.isValid(id) && !books.containsKey(id) ? id : Uid.next(), nameIn(book), book, null);
      }
    }
  }

  private static boolean isFile(Path book) throws IOException {
    try {
      return attributes(book).isRegularFile();
    } catch (NoSuchFileException e) {
      return false;
    }
  }

  /** Unlike {@link Files#isDirectory}, fails if it cannot tell: a book must not go unnoticed. */
  private static BasicFileAttributes attributes(Path path) throws IOException {
    return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
  }

  /**
   * The name in a book that is not open; null if it is encrypted, has none, or, which is logged,
   * cannot be read: it is then known once the book is opened.
   */
  private String nameIn(Path book) {
    try {
      if (Book.encryptedOnDisk(book)) {
        return null;
      }
      if (!ReadOnlyFile.isUsable(book)) {
        log.event(Code.BOOKS_NAME_NOT_READ).emit();
        return null;
      }
      try (Connection c = ReadOnlyFile.connect(book)) {
        return DSL.using(c, SQLDialect.SQLITE).fetchValue(BOOK.NAME);
      }
    } catch (BookException | SQLException | DataAccessException e) {
      log.event(Code.BOOKS_NAME_NOT_READ).with(Field.EXCEPTION, e).emit();
      return null;
    }
  }

  // ---- the file ---------------------------------------------------------------------------------

  private static Content content(Path file) {
    try {
      if (!Files.isRegularFile(file)) {
        throw new BookListException(BookListException.Reason.UNREADABLE, null);
      }
      if (Files.size(file) > MAX_FILE_BYTES) {
        throw invalid(null);
      }
      Content content = JSON.readValue(Files.readAllBytes(file), Content.class);
      check(content);
      return content;
    } catch (BookListException e) {
      throw e;
    } catch (JsonProcessingException e) {
      // A parser's message can quote the file.
      throw invalid(e);
    } catch (IOException e) {
      throw new BookListException(BookListException.Reason.UNREADABLE, e);
    } catch (RuntimeException e) {
      // Such as a place that is no path here.
      throw invalid(e);
    }
  }

  private static void check(Content content) {
    if (content == null
        || content.format() != FORMAT
        || content.books() == null
        || content.lastUsed() == null) {
      throw invalid(null);
    }
    Set<String> ids = new HashSet<>();
    Set<Path> places = new HashSet<>();
    for (Entry b : content.books()) {
      if (b == null
          || b.id() == null
          || !Uid.isValid(b.id())
          || !ids.add(b.id())
          || b.place() == null
          || b.place().isEmpty()
          || !places.add(Path.of(b.place()))) {
        throw invalid(null);
      }
    }
    for (String last : content.lastUsed().values()) {
      if (last != null && !ids.contains(last)) {
        throw invalid(null);
      }
    }
    List<Noted> toDelete = new ArrayList<>();
    if (content.deleting() != null) {
      toDelete.addAll(content.deleting());
    }
    if (content.making() != null) {
      toDelete.addAll(content.making());
    }
    for (Noted d : toDelete) {
      // Never one that is listed: its files are to be deleted.
      if (d == null
          || d.id() == null
          || !Uid.isValid(d.id())
          || !ids.add(d.id())
          || d.place() == null
          || d.place().isEmpty()
          || !places.add(Path.of(d.place()))) {
        throw invalid(null);
      }
    }
    checkPeople(content);
  }

  /** Someone from OIDC who is on a list has a name; a list is kept for every book, or for none. */
  private static void checkPeople(Content content) {
    Map<String, String> oidc = content.oidcPeople();
    if (oidc != null) {
      oidc.forEach(
          (subject, name) -> {
            if (!UserAccounts.User.isFromOidc(subject) || name == null || name.isEmpty()) {
              throw invalid(null);
            }
          });
    }
    for (Entry b : content.books()) {
      if ((b.people() == null) != (oidc == null) || (b.addSignIns() && oidc == null)) {
        throw invalid(null);
      }
      if (b.takenOff() != null
          && (!b.addSignIns()
              || b.takenOff().stream()
                  .anyMatch(
                      p ->
                          p == null
                              || !UserAccounts.User.isFromOidc(p)
                              || b.people().contains(p)))) {
        throw invalid(null);
      }
      if (oidc != null) {
        Set<String> once = new HashSet<>();
        for (String person : b.people()) {
          if (person == null
              || !once.add(person)
              || !(UserAccounts.User.isFromOidc(person)
                  ? oidc.containsKey(person)
                  : Uid.isValid(person))) {
            throw invalid(null);
          }
        }
      }
    }
  }

  private static BookListException invalid(Throwable e) {
    return new BookListException(BookListException.Reason.INVALID, e);
  }

  /**
   * {@link #write}, with a failure logged and tried again at the next change. Until the start has
   * settled, it only notes that there is something to write.
   */
  private void save() {
    if (!settled) {
      unsaved = true;
      return;
    }
    try {
      write();
    } catch (BookListException e) {
      unsaved = true;
      failed(log, e);
    }
  }

  /**
   * {@link #write}, for a change that must not be lost in a power cut either.
   *
   * @param undo takes the change back if it may not be on disk for good
   * @throws BookListException it may not be: already logged
   */
  private void writeForSure(Runnable undo) {
    try {
      write();
      if (unsaved) {
        throw new BookListException(BookListException.Reason.WRITE_FAILED, null);
      }
    } catch (BookListException e) {
      undo.run();
      if (unsaved) {
        // The file may have the change already.
        save();
      }
      throw failed(log, e);
    }
  }

  /** Writes a new file and puts it in place of the old in one step, as {@link UserAccounts}. */
  private void write() {
    Path temp = file.resolveSibling(FILE + TEMP_SUFFIX);
    try {
      byte[] json =
          JSON.writerWithDefaultPrettyPrinter()
              .writeValueAsBytes(
                  new Content(
                      FORMAT,
                      List.copyOf(books.values()),
                      lastUsed,
                      oidcPeople,
                      deleting.isEmpty() ? null : List.copyOf(deleting.values()),
                      making.isEmpty() ? null : List.copyOf(making.values()),
                      defaultBookOff));
      if (json.length > MAX_FILE_BYTES) {
        // It could not be read again.
        throw new IOException();
      }
      UserAccounts.writeNew(temp, json);
      Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (IOException | RuntimeException e) {
      throw new BookListException(BookListException.Reason.WRITE_FAILED, e);
    }
    try {
      KeyFile.syncFolder(file);
      unsaved = false;
    } catch (IOException | RuntimeException e) {
      unsaved = true;
      log.event(Code.BOOKS_FILE_NOT_SYNCED).with(Field.EXCEPTION, e).emit();
    }
  }

  private static void makeFolder(Path folder) {
    try {
      OwnerOnly.createDirectory(folder);
    } catch (IOException | RuntimeException e) {
      throw new BookListException(BookListException.Reason.WRITE_FAILED, e);
    }
  }

  private static BookListException failed(Log log, BookListException e) {
    log.event(Code.BOOKS_FILE_FAILED)
        .with(Field.BOOK_LIST_REASON, e.reason())
        .with(Field.EXCEPTION, e)
        .emit();
    return e;
  }
}
