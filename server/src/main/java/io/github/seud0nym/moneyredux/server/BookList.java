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
import io.github.seud0nym.moneyredux.server.book.KeyFile;
import io.github.seud0nym.moneyredux.server.book.ReadOnlyFile;
import io.github.seud0nym.moneyredux.server.book.Uid;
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
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.jooq.SQLDialect;
import org.jooq.exception.DataAccessException;
import org.jooq.impl.DSL;

/**
 * The list of books (docs/architecture.md, Several books), in one owner-only JSON file in the data
 * folder, apart from the books, so that it can be shown while they are locked:
 *
 * <pre>{@code
 * {"format":1,"books":[{"id":"<uid>","name":"...","place":"book.sqlite"}],
 *  "lastUsed":{"<app_user.subject>":"<a book's id>"}}
 * }</pre>
 *
 * <p>A book's name is left out until it is known: an encrypted book's is read when it is opened. A
 * place inside the data folder is relative to it, so that the folder can be moved; any other is
 * absolute. A file with anything else in it is refused, as writing it again would lose that.
 *
 * <p>The app opens one book so far, the one {@code book-file} names; the list follows it. Nothing
 * here logs or throws a name, an id, a subject or a path.
 */
final class BookList {

  static final String FILE = "books.json";

  /** Follows the file's name while a new one is written. */
  static final String TEMP_SUFFIX = ".tmp";

  /** The data folder's folder for further books: each is {@code <id>/book.sqlite} in it. */
  static final String FOLDER = "books";

  private static final int FORMAT = 1;
  private static final long MAX_FILE_BYTES = 1024 * 1024;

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

  private record Content(int format, List<Entry> books, Map<String, String> lastUsed) {}

  @JsonInclude(JsonInclude.Include.NON_NULL)
  private record Entry(String id, String name, String place) {}

  /** A book of the list, with its file, which no answer may hold. */
  record Listed(String id, String name, Path file) {}

  /**
   * @param servedId the id of the book the app serves; null while there is none
   */
  record Snapshot(List<Listed> books, String servedId) {}

  private final Path dataDir;
  private final Path file;
  private final Log log;

  /** No file was found at start: {@link #follow} makes it. */
  private final boolean missing;

  // All below: guarded by this.

  /** By id, in the order added. */
  private final Map<String, Entry> books = new LinkedHashMap<>();

  private final Map<String, String> lastUsed = new LinkedHashMap<>();

  /** The book the app serves: its file, and its id once it is in the list. */
  private Path served;

  private String servedId;

  /** Someone else could read the file found at start, put back from a copy, say. */
  private boolean exposed;

  /** The last write failed, or might not survive a power cut. */
  private boolean unsaved;

  private BookList(Path dataDir, Log log, Content content) {
    this.dataDir = dataDir.toAbsolutePath();
    this.file = this.dataDir.resolve(FILE);
    this.log = log;
    this.missing = content == null;
    if (content != null) {
      content.books().forEach(b -> books.put(b.id(), b));
      lastUsed.putAll(content.lastUsed());
    }
  }

  /**
   * Reads the list; nothing is written before {@link #follow}.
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
   * Takes in the book the app serves and, if there was no file, makes it, with every book found:
   * the served one, and those in {@link #FOLDER} if that is there, which means that the file was
   * lost. Makes that folder if it is missing, and a file that others could read owner-only.
   *
   * @param bookFile the served book's file, whether or not it exists
   * @param now the served book as it is now
   * @throws BookListException the file or the folder could not be made, the folder not be read, or
   *     the file not be made owner-only: already logged
   */
  synchronized void follow(Path bookFile, BookHolder.Listed now) {
    served = bookFile.toAbsolutePath();
    Path folder = dataDir.resolve(FOLDER);
    try {
      // Before anything is written: a list made without the books in it would stay without them.
      boolean hasFolder = isThere(folder);
      if (missing) {
        take(now);
        if (hasFolder) {
          addFound(folder);
        }
        // Before the folder: with only the folder there, the next start would take the list for
        // lost.
        write();
        if (hasFolder) {
          log.event(Code.BOOKS_LIST_REMADE).with(Field.COUNT, books.size()).emit();
        }
      } else if (exposed) {
        take(now);
        write();
      } else {
        update(now);
      }
      if (!hasFolder) {
        makeFolder(folder);
      }
    } catch (BookListException e) {
      throw failed(log, e);
    }
  }

  /**
   * The served book has changed: it is added if it is new, and its name corrected if it is open. A
   * failed write is logged; the list in use has the change, and the next change writes it.
   */
  synchronized void update(BookHolder.Listed now) {
    if (take(now) || unsaved) {
      save();
    }
  }

  /** Notes that someone uses the served book; written only when it was not their last already. */
  synchronized void usedBy(String subject) {
    if (servedId != null && !servedId.equals(lastUsed.put(subject, servedId))) {
      save();
    }
  }

  synchronized Snapshot snapshot() {
    return new Snapshot(
        books.values().stream().map(b -> new Listed(b.id(), b.name(), fileOf(b))).toList(),
        servedId);
  }

  // ---- what is in the list ----------------------------------------------------------------------

  /** Whether the list changed. */
  private boolean take(BookHolder.Listed now) {
    Entry known = find(served);
    if (now.state() == BookState.NO_BOOK) {
      // Listed once it is made. One listed before is missing: it keeps its place in the list.
      servedId = known == null ? null : known.id();
      return false;
    }
    if (known == null) {
      known = add(Uid.next(), now.name(), served);
      servedId = known.id();
      return true;
    }
    servedId = known.id();
    if (!now.nameKnown() || Objects.equals(known.name(), now.name())) {
      return false;
    }
    books.put(known.id(), new Entry(known.id(), now.name(), known.place()));
    return true;
  }

  private Entry add(String id, String name, Path bookFile) {
    Entry entry = new Entry(id, name, placeOf(bookFile));
    books.put(id, entry);
    return entry;
  }

  /** The book with this file, by its path or, if both are there, by any other path to it. */
  private Entry find(Path bookFile) {
    for (Entry b : books.values()) {
      if (fileOf(b).equals(bookFile)) {
        return b;
      }
    }
    for (Entry b : books.values()) {
      try {
        if (Files.isSameFile(fileOf(b), bookFile)) {
          return b;
        }
      } catch (IOException | SecurityException e) {
        // One of them is missing or cannot be reached: not known to be the same.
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

  /** Adds each book in a folder of its own; links, files and other folders are passed over. */
  private void addFound(Path folder) {
    List<Path> own = new ArrayList<>();
    try (DirectoryStream<Path> entries = Files.newDirectoryStream(folder)) {
      for (Path entry : entries) {
        Path book = entry.resolve(Config.DEFAULT_BOOK_FILE);
        if (attributes(entry).isDirectory() && isFile(book)) {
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
        add(Uid.isValid(id) && !books.containsKey(id) ? id : Uid.next(), nameIn(book), book);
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
    if (!ids.containsAll(content.lastUsed().values())) {
      throw invalid(null);
    }
  }

  private static BookListException invalid(Throwable e) {
    return new BookListException(BookListException.Reason.INVALID, e);
  }

  /** {@link #write}, with a failure logged and tried again at the next change. */
  private void save() {
    try {
      write();
    } catch (BookListException e) {
      unsaved = true;
      failed(log, e);
    }
  }

  /** Writes a new file and puts it in place of the old in one step, as {@link UserAccounts}. */
  private void write() {
    Path temp = file.resolveSibling(FILE + TEMP_SUFFIX);
    try {
      byte[] json =
          JSON.writerWithDefaultPrettyPrinter()
              .writeValueAsBytes(new Content(FORMAT, List.copyOf(books.values()), lastUsed));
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
