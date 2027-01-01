package io.github.seud0nym.moneyredux.server.book;

import io.github.seud0nym.moneyredux.common.fs.OwnerOnly;
import io.github.seud0nym.moneyredux.common.log.FailureWrapper;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.db.Tables;
import io.github.seud0nym.moneyredux.server.log.Code;
import io.github.seud0nym.moneyredux.server.log.Field;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.GroupPrincipal;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.nio.file.attribute.UserPrincipalLookupService;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntPredicate;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationVersion;
import org.flywaydb.core.api.output.MigrateResult;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.jooq.tools.jdbc.SingleConnectionDataSource;

/**
 * One set of books: a SQLite file, migrated to the schema this build expects. The API layer opens
 * or creates one and closes it on shutdown; everything else reads and writes through {@link
 * #dsl()}.
 *
 * <p>Failures are {@link BookException}s with a reason only: library messages can echo file names
 * or values, so they are never read or logged (docs/privacy-and-logging.md).
 */
public final class Book implements AutoCloseable {

  /** SQLite library version supplied by the configured JDBC driver. */
  public static String sqliteVersion() throws SQLException {
    return ConnectionFactory.sqliteVersion();
  }

  static final String MIGRATIONS = "classpath:db/migration";

  /**
   * The temporary name a new book is built under: hidden on Linux and macOS, and not derived from
   * the book's name, which can hold a person's name.
   */
  static final String TEMP_PREFIX = ".money-redux-new-book-";

  static final String TEMP_SUFFIX = ".tmp";

  /**
   * Exactly a temporary name {@link #create} makes (a lower-case UUID), or one of its sidecars. The
   * whole name must match, so no other file in the folder is ever a candidate.
   */
  private static final Pattern LEFTOVER =
      Pattern.compile(
          Pattern.quote(TEMP_PREFIX)
              + "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
              + Pattern.quote(TEMP_SUFFIX)
              + "(-wal|-shm|-journal)?");

  /**
   * How old a leftover must be before it is removed: a create in another process takes seconds and
   * writes to its files throughout, so an hour-old file is not in use.
   */
  static final Duration LEFTOVER_MIN_AGE = Duration.ofHours(1);

  private final DataSource dataSource;
  private final DSLContext dsl;
  private final AtomicBoolean closed = new AtomicBoolean();
  private final Log log;

  /** The one connection of a book in memory, or null for a book in a file. */
  private final Connection memory;

  /** The book's file, or null for a book in memory. Never logged. */
  private final Path file;

  private Book(DataSource dataSource, Log log, Path file) {
    this(dataSource, log, null, file);
  }

  private Book(DataSource dataSource, Log log, Connection memory) {
    this(dataSource, log, memory, null);
  }

  private Book(DataSource dataSource, Log log, Connection memory, Path file) {
    this.dataSource = dataSource;
    this.dsl = DSL.using(dataSource, SQLDialect.SQLITE);
    this.log = log;
    this.memory = memory;
    this.file = file;
  }

  /**
   * A new, empty book in memory, migrated to the current schema: for work that needs the app schema
   * but must leave nothing behind, such as a re-import's fresh copy of a Money file. It is held in
   * memory only (temporary storage too), never in a file, so no copy of the user's data outlives
   * it; {@link #close()} discards it. Every use shares its one connection, so it is for one thread
   * at a time.
   *
   * @throws BookException {@code OPEN_FAILED} or {@code MIGRATION_FAILED}
   */
  public static Book inMemory(Log log) {
    Connection connection;
    try {
      connection = ConnectionFactory.inMemory();
    } catch (SQLException | RuntimeException e) {
      throw fail(log, new BookException(BookException.Reason.OPEN_FAILED, e));
    }
    Book book = new Book(new SingleConnectionDataSource(connection), log, connection);
    try {
      book.migrate(MIGRATIONS);
    } catch (BookException e) {
      book.close();
      throw e;
    }
    return book;
  }

  /**
   * Creates a new book. The file must not exist.
   *
   * <p>The book is built and migrated under a new temporary name in the same folder, then linked
   * into place, so the path only ever holds a complete book: a process that dies mid-create leaves
   * at most an unfinished book under a temporary name, which does not block the next start (issue
   * 165). It holds only the schema, never the user's data, which is written after the create.
   *
   * @throws BookException {@code ALREADY_EXISTS}, {@code OPEN_FAILED} or {@code MIGRATION_FAILED}
   */
  public static Book create(Path file, Log log) {
    return create(file, null, log, MIGRATIONS);
  }

  /**
   * Creates a new book, encrypted from its first byte with the given data key (SQLCipher 4,
   * docs/schema-design.md D18.1) when it is not null. The key is copied; the caller zeroes its own.
   *
   * @throws BookException as {@link #create(Path, Log)}
   */
  public static Book create(Path file, byte[] dataKey, Log log) {
    return create(file, dataKey, log, MIGRATIONS);
  }

  /** For tests: create with migrations from another classpath location. */
  static Book create(Path file, Log log, String migrations) {
    return create(file, null, log, migrations);
  }

  /** For tests: create, encrypted or not, with migrations from another classpath location. */
  static Book create(Path file, byte[] dataKey, Log log, String migrations) {
    requireUsable(file, log);
    sweepLeftovers(file, log, LEFTOVER_MIN_AGE);
    // An early answer only: the link below is what refuses an existing file, atomically.
    if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
      throw fail(log, new BookException(BookException.Reason.ALREADY_EXISTS, null));
    }
    // A fresh name per create, so no other create (or a user's file) can be using it.
    Path temp = file.resolveSibling(TEMP_PREFIX + UUID.randomUUID() + TEMP_SUFFIX);
    try {
      createPrivately(temp);
    } catch (IOException | RuntimeException e) {
      throw fail(log, new BookException(BookException.Reason.OPEN_FAILED, e));
    }
    try {
      Book building = connect(temp, true, dataKey, ConnectionFactory.BOOK_CACHE_KIB, log);
      boolean built = false;
      try {
        building.migrate(migrations);
        // Everything into the main file, so the file alone is the whole book once linked.
        building.checkpoint();
        built = true;
      } finally {
        if (!built) {
          releaseAfter(building.dataSource, log);
        }
      }
      // Every connection closed before the file is published (see publish).
      release(building.dataSource, log);
    } catch (BookException e) {
      // The temporary file is ours alone, so a half-made book is removed, not left to clutter.
      remove(temp, log);
      throw e;
    }
    publish(temp, file, log);
    Book book = connect(file, false, dataKey, ConnectionFactory.BOOK_CACHE_KIB, log);
    log.event(Code.BOOK_CREATED).emit();
    return book;
  }

  /**
   * Creates the new book's temporary file owner-only from the first byte; the hard link made later
   * is the same file, so it keeps this. Without POSIX permissions (Windows), or where setting them
   * fails (a drive such as FAT or exFAT), the file is made with the folder's inherited permissions
   * instead, as documented in docs/architecture.md (Book files).
   */
  static void createPrivately(Path temp) throws IOException {
    if (!temp.getFileSystem().supportedFileAttributeViews().contains("posix")) {
      // Windows: the folder's inherited ACL applies; no ACL is rewritten.
      Files.createFile(temp);
      return;
    }
    try {
      OwnerOnly.createFile(temp);
    } catch (FileAlreadyExistsException e) {
      throw e;
    } catch (IOException | RuntimeException e) {
      // The name is fresh and ours alone, so a file left by the failed restrict is ours to redo.
      Files.deleteIfExists(temp);
      Files.createFile(temp);
    }
  }

  /**
   * Puts the finished book at its path without ever replacing a file there, then drops the
   * temporary name. Its connections are all closed and its write-ahead log is checkpointed, so its
   * sidecar files hold nothing the main file lacks.
   */
  private static void publish(Path temp, Path file, Log log) {
    removeSidecars(temp, log);
    try {
      link(temp, file);
    } catch (FileAlreadyExistsException e) {
      remove(temp, log);
      throw fail(log, new BookException(BookException.Reason.ALREADY_EXISTS, e));
    } catch (IOException | RuntimeException e) {
      remove(temp, log);
      throw fail(log, new BookException(BookException.Reason.OPEN_FAILED, e));
    }
    // The book is in place; the temporary name, if still there, is only a second link to it.
    deleteLogged(temp, log);
  }

  /**
   * A hard link is atomic and refuses an existing file, so only one create can claim the path. A
   * file system without hard links (FAT, exFAT), or any other link failure, gets {@link
   * #publishByClaim}, which is just as safe against another file but has a tiny window of its own.
   */
  static void link(Path temp, Path file) throws IOException {
    try {
      Files.createLink(file, temp);
    } catch (FileAlreadyExistsException e) {
      throw e;
    } catch (UnsupportedOperationException | FileSystemException e) {
      publishByClaim(temp, file);
    }
  }

  /**
   * Claims the path with an empty file (atomic: only one caller can), then renames the finished
   * book over that claim in one step. The rename replaces only the claim this call just made, never
   * another file. A process killed between the two steps leaves the empty claim at the path, so
   * this is the fallback, not the way: the hard link leaves nothing at the path that blocks a
   * start.
   *
   * @throws FileAlreadyExistsException if a file is already at the path; it is left untouched
   */
  static void publishByClaim(Path temp, Path file) throws IOException {
    // Only a claim, replaced by the finished book, so its own mode does not matter.
    Files.createFile(file);
    try {
      Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (IOException | RuntimeException e) {
      // The claim is ours and empty, so it is removed, not left to block a retry.
      try {
        Files.deleteIfExists(file);
      } catch (IOException | RuntimeException suppressed) {
        e.addSuppressed(suppressed);
      }
      throw e;
    }
  }

  /** The first 16 bytes of every plain SQLite file. An encrypted one begins with its salt. */
  private static final byte[] PLAIN_HEADER =
      "SQLite format 3\0".getBytes(java.nio.charset.StandardCharsets.US_ASCII);

  /**
   * Whether the book file is encrypted, decided by the file itself (docs/schema-design.md D18.6): a
   * plain SQLite file begins with {@code SQLite format 3\0}; an encrypted one does not. A file
   * shorter than that header is not called encrypted: {@link #open} then reports what it is.
   *
   * @throws BookException {@code NOT_FOUND} if there is no regular file, {@code OPEN_FAILED} if it
   *     cannot be read, {@code NOT_A_BOOK} if it is neither plain SQLite nor the size of any
   *     database
   */
  public static boolean encryptedOnDisk(Path file) {
    if (!Files.isRegularFile(file)) {
      throw new BookException(BookException.Reason.NOT_FOUND, null);
    }
    byte[] head = new byte[PLAIN_HEADER.length];
    int read = 0;
    try (var in = Files.newInputStream(file)) {
      while (read < head.length) {
        int n = in.read(head, read, head.length - read);
        if (n < 0) {
          break;
        }
        read += n;
      }
    } catch (IOException | RuntimeException e) {
      throw new BookException(BookException.Reason.OPEN_FAILED, e);
    }
    if (read < head.length || Arrays.equals(head, PLAIN_HEADER)) {
      return false;
    }
    // Without the key an encrypted file cannot be told from any other: only its shape can be
    // checked. An SQLCipher book, like any SQLite file, is a whole number of pages, each a power of
    // two of at least 512 bytes, so any other size is not a book at all.
    long size;
    try {
      size = Files.size(file);
    } catch (IOException | RuntimeException e) {
      throw new BookException(BookException.Reason.OPEN_FAILED, e);
    }
    if (size % MIN_PAGE_BYTES != 0) {
      throw new BookException(BookException.Reason.NOT_A_BOOK, null);
    }
    return true;
  }

  /**
   * Whether the book file is too short to say if it was encrypted: it ends before the first bytes
   * that tell ({@link #encryptedOnDisk} calls it not encrypted). It is damaged, whichever it was.
   */
  public static boolean tooShortToTell(Path file) throws IOException {
    return Files.size(file) < PLAIN_HEADER.length;
  }

  /** SQLite's smallest page; every database file is a whole number of pages. */
  private static final int MIN_PAGE_BYTES = 512;

  /**
   * Whether {@code dataKey} opens the encrypted book {@code file}: a read-only connection with it
   * reads the schema. For a key unwrapped from the key file while the book is open, to make sure
   * that key file is this book's. The key is only read.
   *
   * @throws BookException {@code OPEN_FAILED} for any failure other than the key being refused
   */
  public static boolean keyOpens(Path file, byte[] dataKey) {
    DataSource readOnly = null;
    try {
      readOnly = ConnectionFactory.readOnlyForFile(file, dataKey);
      DSL.using(readOnly, SQLDialect.SQLITE).fetchValue("select count(*) from sqlite_master");
      return true;
    } catch (RuntimeException e) {
      if (BookUnlock.keyRefused(e)) {
        return false;
      }
      throw new BookException(BookException.Reason.OPEN_FAILED, e);
    } finally {
      if (readOnly != null) {
        ConnectionFactory.forget(readOnly);
      }
    }
  }

  /** SQLite's result codes for a file that is damaged, or not a database at all. */
  private static final Set<Integer> DAMAGE_CODES = Set.of(11, 26);

  /**
   * Whether a plain book that failed to open is damaged, or is no book at all, so that a restore
   * may be offered in its place. Not for any other failure: a book in use, one that may not be
   * read, or one that was made by a newer version of the app is the user's to keep. Nor for a book
   * reached through a symbolic link, which a restore never replaces. Only the failure's reason and
   * SQLite's result code are looked at, never a message, and the file is only read.
   */
  public static boolean damaged(Path file, BookException failure) {
    if (Files.isSymbolicLink(file)) {
      return false;
    }
    if (failure.reason() == BookException.Reason.NOT_A_BOOK) {
      return !writtenByNewerSqlite(file);
    }
    return hasCode(failure, DAMAGE_CODES::contains) && !writtenByNewerSqlite(file);
  }

  /** SQLite's result codes for a file that another connection holds: busy, and locked. */
  private static final Set<Integer> BUSY_CODES = Set.of(5, 6);

  /** Whether a plain book could not be opened because another app has its file locked. */
  public static boolean busy(BookException failure) {
    // The low byte: SQLite's extended codes say more in the others.
    return hasCode(failure, code -> BUSY_CODES.contains(code & 0xff));
  }

  private static boolean hasCode(BookException failure, IntPredicate codes) {
    Throwable t = failure;
    for (int depth = 0; t != null && depth < 16; depth++) {
      if (t instanceof SQLException s && codes.test(s.getErrorCode())) {
        return true;
      }
      t = t instanceof FailureWrapper w ? w.original() : t.getCause();
    }
    return false;
  }

  /** Where a SQLite file's header holds the version of the library that last changed the file. */
  private static final int WRITER_VERSION_OFFSET = 96;

  /** SQLite's version number for 4.0.0: a header that claims more is damaged, not newer. */
  private static final int NO_SQLITE_YET = 4_000_000;

  /** The sizes of a write-ahead log's header, and of the header before each page in it. */
  private static final int WAL_HEADER_BYTES = 32;

  private static final int WAL_FRAME_HEADER_BYTES = 24;

  /** A write-ahead log's first four bytes, but for the last bit (its checksums' byte order). */
  private static final int WAL_MAGIC = 0x377f0682;

  /**
   * Whether a newer SQLite than this app's last changed the file. SQLite reports a schema it cannot
   * read as damage, so a later version of the app that uses newer SQL in its schema would otherwise
   * have its books taken for damaged ones. If that app was killed, its schema and its version may
   * be only in the write-ahead log, so the first page is looked for there too. Either is enough,
   * whatever was written after it: a book is offered for replacement only if nothing says so. A
   * file that does not begin as SQLite's do has no such version.
   */
  private static boolean writtenByNewerSqlite(Path file) {
    try {
      Integer writer;
      try (FileChannel in = FileChannel.open(file, StandardOpenOption.READ)) {
        ByteBuffer head = read(in, 0, PLAIN_HEADER.length);
        if (head == null || !Arrays.equals(head.array(), PLAIN_HEADER)) {
          return false;
        }
        writer = readInt(in, WRITER_VERSION_OFFSET);
      }
      String[] ours = sqliteVersion().split("\\.");
      int own =
          Integer.parseInt(ours[0]) * 1_000_000
              + Integer.parseInt(ours[1]) * 1_000
              + Integer.parseInt(ours[2]);
      return newer(writer, own)
          || newerInLog(file.resolveSibling(file.getFileName() + "-wal"), own);
    } catch (IOException | SQLException | RuntimeException e) {
      // It cannot be told, so the book is not offered for replacement.
      return true;
    }
  }

  private static boolean newer(Integer writer, int own) {
    return writer != null && writer > own && writer < NO_SQLITE_YET;
  }

  /**
   * Whether a newer SQLite wrote any copy of the first page in a write-ahead log: SQLite writes
   * that page whenever the schema changes. As SQLite does, it stops at the first frame whose salts
   * are not the log's own, which an earlier use of the log left. The checksums are not checked: at
   * worst, a frame that was not finished keeps a book from being offered for replacement.
   */
  private static boolean newerInLog(Path wal, int own) throws IOException {
    if (!Files.exists(wal)) {
      return false;
    }
    try (FileChannel in = FileChannel.open(wal, StandardOpenOption.READ)) {
      ByteBuffer header = read(in, 0, WAL_HEADER_BYTES);
      if (header == null || (header.getInt(0) & ~1) != WAL_MAGIC) {
        return false;
      }
      int pageBytes = header.getInt(8);
      if (pageBytes < MIN_PAGE_BYTES || pageBytes > 65_536 || Integer.bitCount(pageBytes) != 1) {
        return false;
      }
      long salts = header.getLong(16);
      long at = WAL_HEADER_BYTES;
      while (true) {
        ByteBuffer frame = read(in, at, WAL_FRAME_HEADER_BYTES);
        if (frame == null || frame.getLong(8) != salts) {
          return false;
        }
        if (frame.getInt(0) == 1
            && newer(readInt(in, at + WAL_FRAME_HEADER_BYTES + WRITER_VERSION_OFFSET), own)) {
          return true;
        }
        at += WAL_FRAME_HEADER_BYTES + pageBytes;
      }
    }
  }

  /** The big-endian number at {@code at}, or null if the file ends before it does. */
  private static Integer readInt(FileChannel in, long at) throws IOException {
    ByteBuffer bytes = read(in, at, Integer.BYTES);
    return bytes == null ? null : bytes.getInt(0);
  }

  /** {@code length} bytes from {@code at}, or null if the file ends before they do. */
  private static ByteBuffer read(FileChannel in, long at, int length) throws IOException {
    ByteBuffer bytes = ByteBuffer.allocate(length);
    while (bytes.hasRemaining()) {
      if (in.read(bytes, at + bytes.position()) < 0) {
        return null;
      }
    }
    return bytes;
  }

  /**
   * Makes the tables of an earlier schema version, or the current one, in the empty file at {@code
   * file}: for the restore of an export (D13), whose rows are of the schema it was made with. The
   * caller closes the book, and {@link #open} later brings it up to date.
   *
   * @param dataKey as for {@link #create(Path, byte[], Log)}
   * @throws BookException {@code OPEN_FAILED} or {@code MIGRATION_FAILED}
   */
  static Book createAt(Path file, byte[] dataKey, int schemaVersion, Log log) {
    requireUsable(file, log);
    Book book = connect(file, false, dataKey, ConnectionFactory.BOOK_CACHE_KIB, log);
    boolean migrated = false;
    try {
      book.migrate(MIGRATIONS, MigrationVersion.fromVersion(String.valueOf(schemaVersion)));
      migrated = true;
    } finally {
      if (!migrated) {
        releaseAfter(book.dataSource, log);
      }
    }
    return book;
  }

  /**
   * Opens an existing book and brings it up to the current schema. Never creates a file.
   *
   * @throws BookException {@code NOT_FOUND}, {@code NOT_A_BOOK}, {@code OPEN_FAILED} or {@code
   *     MIGRATION_FAILED}
   */
  public static Book open(Path file, Log log) {
    return open(file, null, log);
  }

  /**
   * Opens an existing book, encrypted with the given data key when it is not null, and brings it up
   * to the current schema. The key is copied; the caller zeroes its own. A wrong key fails as
   * {@code OPEN_FAILED}, with the SQLite result code and nothing else.
   *
   * @throws BookException as {@link #open(Path, Log)}
   */
  public static Book open(Path file, byte[] dataKey, Log log) {
    return open(file, dataKey, ConnectionFactory.BOOK_CACHE_KIB, log);
  }

  /**
   * For the performance check (D18.11): open with a page cache of the given size in KiB on every
   * connection, or SQLite's default for 0.
   */
  static Book open(Path file, byte[] dataKey, int cacheSizeKib, Log log) {
    requireUsable(file, log);
    // Before the book is opened: a leftover that is a second link to it is unlinked first.
    sweepLeftovers(file, log, LEFTOVER_MIN_AGE);
    if (!Files.isRegularFile(file)) {
      throw fail(log, new BookException(BookException.Reason.NOT_FOUND, null));
    }
    // Look before touching: the real connection switches the file to WAL, which writes to it.
    if (!looksLikeABook(file, dataKey, log)) {
      throw fail(log, new BookException(BookException.Reason.NOT_A_BOOK, null));
    }
    Book book = connect(file, false, dataKey, cacheSizeKib, log);
    boolean migrated = false;
    try {
      book.migrate(MIGRATIONS);
      migrated = true;
    } finally {
      if (!migrated) {
        // Never returned, so never closed: drop its connections and key here.
        releaseAfter(book.dataSource, log);
      }
    }
    log.event(Code.BOOK_OPENED).emit();
    return book;
  }

  /**
   * The jOOQ entry point. Each statement takes a connection from the book's pool and gives it back.
   */
  public DSLContext dsl() {
    return dsl;
  }

  /**
   * A connection with the book's settings, from its pool; the caller closes it, which gives it back
   * (see {@link PooledDataSource}).
   */
  public Connection connection() throws SQLException {
    return dataSource.getConnection();
  }

  /**
   * Copies the write-ahead log into the main file and truncates it ({@code PRAGMA
   * wal_checkpoint(TRUNCATE)}), so the file is complete on its own. Raw SQL: jOOQ has no PRAGMA.
   *
   * @throws BookException {@code CHECKPOINT_FAILED}, also when another connection kept it from
   *     finishing
   */
  public void checkpoint() {
    try (Connection c = dataSource.getConnection();
        Statement st = c.createStatement();
        ResultSet rs = st.executeQuery("pragma wal_checkpoint(TRUNCATE)")) {
      // One row: busy (1 if it could not finish), WAL pages, pages checkpointed.
      if (!rs.next() || rs.getInt(1) != 0) {
        throw fail(log, new BookException(BookException.Reason.CHECKPOINT_FAILED, null));
      }
    } catch (SQLException e) {
      throw fail(log, new BookException(BookException.Reason.CHECKPOINT_FAILED, e));
    }
  }

  /**
   * Copies the book's file, byte for byte, to a new file: the full backup's copy (D13, D18.11). The
   * file is already in its final form, encrypted or not, so nothing is decrypted or encrypted again
   * and nothing is rebuilt; the copy has the same cipher, key and salt, so the key file opens it,
   * and is not compacted (free pages travel with it).
   *
   * <p>One connection takes the write lock with a write that changes nothing, so no other commit
   * can happen; a second connection then copies the whole write-ahead log into the main file (a
   * passive checkpoint: a connection cannot checkpoint inside its own transaction). The main file
   * is then the whole book and stays so until the lock is released, after the copy. Readers carry
   * on; a writer waits for the copy, up to the busy timeout.
   *
   * <p>The target must not exist. Where the file system has POSIX permissions the copy must be
   * owner-only, or the copy fails: unlike a new, empty book, it holds the whole book. Without them
   * (Windows) the folder's inherited permissions apply, as for a new book. The copy is written
   * without following a link at the target. When {@code copyTo} throws, no copy it made is left,
   * even one complete before a later step failed. A target named like a new book's temporary file
   * is refused: opening a book in that folder would later sweep it away as a leftover.
   *
   * @throws BookException {@code INVALID_PATH} when the target's name begins with {@link
   *     #TEMP_PREFIX}; {@code ALREADY_EXISTS} when the target exists (it is left untouched); {@code
   *     CHECKPOINT_FAILED} when the log could not all be copied into the main file; {@code
   *     COPY_FAILED} otherwise
   */
  public void copyTo(Path target) {
    if (file == null) {
      throw new IllegalStateException("a book in memory has no file to copy");
    }
    Path name = target.getFileName();
    if (name != null && name.toString().startsWith(TEMP_PREFIX)) {
      throw fail(log, new BookException(BookException.Reason.INVALID_PATH, null));
    }
    boolean made = false;
    boolean done = false;
    try {
      try (Connection lock = dataSource.getConnection();
          Connection checkpointer = dataSource.getConnection()) {
        lock.setAutoCommit(false);
        try {
          try (Statement st = lock.createStatement()) {
            // Takes the write lock and changes nothing: no row matches, and no trigger fires.
            st.executeUpdate("update book set id = id where 0");
          }
          try (Statement st = checkpointer.createStatement();
              ResultSet rs = st.executeQuery("pragma wal_checkpoint(PASSIVE)")) {
            // busy, frames in the log, frames copied into the main file: every one must be copied.
            if (!rs.next() || rs.getInt(1) != 0 || rs.getInt(2) != rs.getInt(3)) {
              throw fail(log, new BookException(BookException.Reason.CHECKPOINT_FAILED, null));
            }
          }
          createCopyTarget(target);
          made = true;
          writeCopy(target);
        } finally {
          lock.rollback();
        }
      } catch (SQLException e) {
        throw fail(log, new BookException(BookException.Reason.COPY_FAILED, e));
      }
      done = true;
    } finally {
      if (made && !done) {
        // The target only: copyTo never makes sidecars, and any there are not its own.
        deleteLogged(target, log);
      }
    }
  }

  /**
   * For a backup's check of a copy {@link #copyTo} made, with this book's own key ({@link
   * ConnectionFactory#checkOf}). The caller calls {@link ConnectionFactory#forget}.
   */
  DataSource checkOfCopy(Path copy) {
    return ConnectionFactory.checkOf(copy, dataSource);
  }

  /** The schema version this build brings every book up to: its last migration's. */
  static int latestSchemaVersion() {
    try (Connection c = ConnectionFactory.inMemory()) {
      MigrationInfo[] pending =
          Flyway.configure()
              .dataSource(new SingleConnectionDataSource(c))
              .locations(MIGRATIONS)
              .load()
              .info()
              .pending();
      return Integer.parseInt(pending[pending.length - 1].getVersion().getVersion());
    } catch (SQLException e) {
      throw new BookException(BookException.Reason.OPEN_FAILED, e);
    }
  }

  /**
   * Makes the copy's file, new and owner-only (see {@link #copyTo}); removes it if it cannot be
   * made owner-only.
   */
  private void createCopyTarget(Path target) {
    try {
      createCopyFile(target);
    } catch (FileAlreadyExistsException e) {
      throw fail(log, new BookException(BookException.Reason.ALREADY_EXISTS, e));
    } catch (IOException | RuntimeException e) {
      throw fail(log, new BookException(BookException.Reason.COPY_FAILED, e));
    }
  }

  /**
   * Makes a new, empty file for a copy of the whole book: owner-only where the file system has
   * POSIX permissions, or the copy is refused and the file removed; elsewhere (Windows) the
   * folder's inherited permissions apply, as for a new book. For {@link #copyTo}.
   *
   * @throws FileAlreadyExistsException if something is at the path; it is left untouched
   * @throws IOException if the file cannot be made, or made owner-only
   */
  private static void createCopyFile(Path target) throws IOException {
    createPrivately(target);
    if (!target.getFileSystem().supportedFileAttributeViews().contains("posix")) {
      return;
    }
    restrictCopyFile(target);
  }

  /** Creates an empty staging file and verifies owner-only access before SQLite can write it. */
  static void createRekeyFile(Path target) throws IOException {
    var fs = target.getFileSystem();
    if (fs.supportedFileAttributeViews().contains("posix")) {
      Files.createFile(target, PosixFilePermissions.asFileAttribute(COPY_PERMISSIONS));
      restrictCopyFile(target);
      return;
    }
    if (!fs.supportedFileAttributeViews().contains("acl")) {
      throw new IOException();
    }
    // Windows gives the new file the folder's inherited entries. Keep this empty file exclusive
    // until its ACL has been set and verified.
    boolean created = false;
    try (var channel =
        Files.newByteChannel(
            target,
            Set.of(
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE,
                windowsShareOption("NOSHARE_READ"),
                windowsShareOption("NOSHARE_WRITE"),
                windowsShareOption("NOSHARE_DELETE")))) {
      created = true;
      if (channel.size() != 0) {
        throw new IOException();
      }
      AclFileAttributeView view =
          Files.getFileAttributeView(target, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
      if (view == null) {
        throw new IOException();
      }
      UserPrincipal account =
          processAccount(
              view.getOwner(),
              ProcessHandle.current().info().user(),
              fs.getUserPrincipalLookupService());
      List<AclEntry> acl =
          List.of(
              AclEntry.newBuilder()
                  .setType(AclEntryType.ALLOW)
                  .setPrincipal(account)
                  .setPermissions(EnumSet.allOf(AclEntryPermission.class))
                  .build());
      // The ACL first: as the file's owner we may always write it, and it then lets us change
      // the owner.
      view.setAcl(acl);
      if (!account.equals(view.getOwner())) {
        view.setOwner(account);
      }
      if (!account.equals(view.getOwner()) || !acl.equals(view.getAcl())) {
        throw new IOException();
      }
    } catch (IOException | RuntimeException e) {
      if (created) {
        removeFailedCopy(target, e);
      }
      throw e;
    }
  }

  /**
   * The Windows account this process runs as. That is the owner Windows gave a file the process has
   * just made, which needs no lookup by name. The owner is a group instead for an elevated process
   * (Administrators) and for the service accounts; granting to Administrators would shut the user
   * out once not elevated, so then the process's own account is looked up, by the domain-qualified
   * name the runtime reports for it. {@code user.name} is not used: it has no domain, and need not
   * resolve.
   *
   * @throws IOException if the owner is a group and the process's account cannot be found
   */
  static UserPrincipal processAccount(
      UserPrincipal newFileOwner, Optional<String> processUser, UserPrincipalLookupService accounts)
      throws IOException {
    if (!(newFileOwner instanceof GroupPrincipal)) {
      return newFileOwner;
    }
    String name = processUser.orElseThrow(IOException::new);
    return accounts.lookupPrincipalByName(name);
  }

  // The Windows provider exposes these options outside standard NIO. Refuse staging if the
  // runtime cannot supply them.
  private static OpenOption windowsShareOption(String name) throws IOException {
    try {
      return (OpenOption)
          Class.forName("com.sun.nio.file.ExtendedOpenOption").getField(name).get(null);
    } catch (ReflectiveOperationException | RuntimeException e) {
      throw new IOException(e);
    }
  }

  private static final Set<PosixFilePermission> COPY_PERMISSIONS =
      Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);

  private static void restrictCopyFile(Path target) throws IOException {
    try {
      if (!Files.getPosixFilePermissions(target, LinkOption.NOFOLLOW_LINKS)
          .equals(COPY_PERMISSIONS)) {
        Files.setPosixFilePermissions(target, COPY_PERMISSIONS);
      }
      if (!Files.getPosixFilePermissions(target, LinkOption.NOFOLLOW_LINKS)
          .equals(COPY_PERMISSIONS)) {
        throw new IOException();
      }
    } catch (IOException | RuntimeException e) {
      removeFailedCopy(target, e);
      throw e;
    }
  }

  private static void removeFailedCopy(Path target, Exception failure) {
    try {
      Files.deleteIfExists(target);
    } catch (IOException | RuntimeException suppressed) {
      failure.addSuppressed(suppressed);
    }
  }

  /** Writes the main file into the copy's file, never through a link swapped in for it. */
  private void writeCopy(Path target) {
    // Into the file made above, not a replacement of it, so it keeps its owner-only permissions.
    try (OutputStream out =
        Files.newOutputStream(
            target,
            StandardOpenOption.WRITE,
            StandardOpenOption.TRUNCATE_EXISTING,
            LinkOption.NOFOLLOW_LINKS)) {
      Files.copy(file, out);
    } catch (IOException | RuntimeException e) {
      throw fail(log, new BookException(BookException.Reason.COPY_FAILED, e));
    }
  }

  /**
   * Checkpoints (see {@link #checkpoint()}), then logs the close. When the checkpoint fails, the
   * failure is thrown. A plain book stays open, so the close can be retried. An encrypted book does
   * not keep its data key for a retry: the key is zeroed and the book is closed all the same
   * (D18.4). Its WAL, encrypted like the book, is replayed when the book is next opened. The close
   * also closes the pool's idle connections; callers must stop using the book (and any {@link
   * DSLContext} taken from it) before closing, and a connection still in use is really closed when
   * its user closes it.
   *
   * @throws BookException {@code CHECKPOINT_FAILED}, or {@code CLOSE_FAILED} when an idle
   *     connection fails to close (the book is closed and its key zeroed all the same)
   */
  @Override
  public synchronized void close() {
    if (closed.get()) {
      return;
    }
    if (memory != null) {
      // Nothing to checkpoint: closing the connection discards the database.
      closed.set(true);
      try {
        memory.close();
      } catch (SQLException e) {
        throw fail(log, new BookException(BookException.Reason.CLOSE_FAILED, e));
      }
      return;
    }
    // A plain book is closed only once the checkpoint has succeeded, so a close that threw can be
    // retried, its pool still open. An encrypted book's key is never kept past a close, even a
    // failed one, nor are the pooled connections that hold what the driver derived from it.
    boolean checkpointed = false;
    try {
      checkpoint();
      checkpointed = true;
    } finally {
      if (!checkpointed && ConnectionFactory.forget(dataSource)) {
        closed.set(true);
        releaseAfter(dataSource, log);
      }
    }
    closed.set(true);
    // An encrypted book's data key is held only until the book closes (D18.4).
    release(dataSource, log);
    log.event(Code.BOOK_CLOSED).emit();
  }

  /**
   * Closes a book that will not be used again, even if its log cannot be put in the main file: the
   * log then stays beside it for the next open. Failures are logged, not thrown.
   */
  public synchronized void closeForGood() {
    try {
      close();
    } catch (BookException e) {
      // Logged by close.
      if (!closed.getAndSet(true)) {
        releaseAfter(dataSource, log);
      }
    }
  }

  /**
   * Closes the pool's connections and zeroes the data key, if any. The key is zeroed even when a
   * connection fails to close.
   *
   * @throws BookException {@code CLOSE_FAILED} when a connection failed to close
   */
  private static void release(DataSource dataSource, Log log) {
    try {
      ConnectionFactory.closePool(dataSource);
    } catch (SQLException e) {
      throw fail(log, new BookException(BookException.Reason.CLOSE_FAILED, e));
    } finally {
      ConnectionFactory.forget(dataSource);
    }
  }

  /**
   * As {@link #release}, while another failure is already being thrown: a connection that fails to
   * close is logged as its own {@code CLOSE_FAILED}, not thrown, so it does not hide the first.
   */
  private static void releaseAfter(DataSource dataSource, Log log) {
    try {
      ConnectionFactory.closePool(dataSource);
    } catch (SQLException e) {
      fail(log, new BookException(BookException.Reason.CLOSE_FAILED, e));
    } finally {
      ConnectionFactory.forget(dataSource);
    }
  }

  private static Book connect(
      Path file, boolean create, byte[] dataKey, int cacheSizeKib, Log log) {
    DataSource dataSource;
    try {
      dataSource = ConnectionFactory.forFile(file, create, dataKey, cacheSizeKib);
    } catch (RuntimeException e) {
      throw fail(log, new BookException(BookException.Reason.OPEN_FAILED, e));
    }
    Book book = new Book(dataSource, log, file);
    // Opening one connection now makes an unusable file fail here, as OPEN_FAILED, not later.
    // Set only once the connection is back too: a failed close also fails the open.
    boolean usable = false;
    try {
      try (Connection c = book.dataSource.getConnection();
          Statement st = c.createStatement()) {
        st.execute("select 1 from sqlite_master limit 1");
      }
      usable = true;
    } catch (SQLException e) {
      throw fail(log, new BookException(BookException.Reason.OPEN_FAILED, e));
    } finally {
      if (!usable) {
        releaseAfter(dataSource, log);
      }
    }
    return book;
  }

  private static final String HISTORY = "flyway_schema_history";

  /** What opening a book that is up to date reads, whatever is asked of it later. */
  private static final Set<String> READ_AT_OPEN =
      Set.of(HISTORY, "app_user", "user_setting", "book");

  /**
   * Whether the file has a migration history. Read-only, and so is all of this look: the rows of
   * the tables that opening the book reads are read too, and those of every table if it is to be
   * migrated, so that a damaged book fails here, before anything is written to it. Damage elsewhere
   * is not looked for, since the rest of the book can still be used.
   */
  private static boolean looksLikeABook(Path file, byte[] dataKey, Log log) {
    return looksLikeABook(file, dataKey, Set.of(HISTORY), log);
  }

  /**
   * Whether a plain file that the app knows nothing of is one of its books: as every open looks,
   * and also for tables of its own, since other apps may keep a migration history of the same name.
   * The file is only read.
   *
   * @throws BookException {@code INVALID_PATH} or {@code OPEN_FAILED}, already logged
   */
  public static boolean isOurs(Path file, Log log) {
    requireUsable(file, log);
    return looksLikeABook(
        file, null, Set.of(HISTORY, Tables.BOOK.getName(), Tables.APP_USER.getName()), log);
  }

  // Raw SQL is deliberate and limited to this check: the jOOQ generator excludes
  // flyway_schema_history, and a book to be migrated has the tables of an earlier schema.
  private static boolean looksLikeABook(Path file, byte[] dataKey, Set<String> required, Log log) {
    DataSource readOnly = null;
    try {
      readOnly = ConnectionFactory.readOnlyForFile(file, dataKey);
      try (Connection c = readOnly.getConnection()) {
        DSLContext db = DSL.using(c, SQLDialect.SQLITE);
        List<String> tables =
            db.fetch("select name from sqlite_master where type = 'table'")
                .getValues(0, String.class);
        if (!tables.containsAll(required)) {
          return false;
        }
        Object version =
            db.fetchValue("select max(cast(version as integer)) from " + HISTORY + " not indexed");
        boolean current = version instanceof Number n && n.intValue() >= latestSchemaVersion();
        for (String table : tables) {
          if (!current || READ_AT_OPEN.contains(table)) {
            // Not through an index, which would leave the rows themselves unread.
            db.fetchValue(DSL.sql("select count(*) from {0} not indexed", DSL.name(table)));
          }
        }
        return true;
      }
    } catch (SQLException | RuntimeException e) {
      throw fail(log, new BookException(BookException.Reason.OPEN_FAILED, e));
    } finally {
      if (readOnly != null) {
        ConnectionFactory.forget(readOnly);
      }
    }
  }

  private void migrate(String migrations) {
    migrate(migrations, MigrationVersion.LATEST);
  }

  private void migrate(String migrations, MigrationVersion target) {
    try {
      MigrateResult result =
          Flyway.configure()
              .dataSource(dataSource)
              .locations(migrations)
              .target(target)
              .validateOnMigrate(true)
              .load()
              .migrate();
      log.event(Code.BOOK_MIGRATED).with(Field.MIGRATIONS, result.migrationsExecuted).emit();
    } catch (RuntimeException e) {
      throw fail(log, new BookException(BookException.Reason.MIGRATION_FAILED, e));
    }
  }

  private static void requireUsable(Path file, Log log) {
    if (!ConnectionFactory.isUsable(file)) {
      throw fail(log, new BookException(BookException.Reason.INVALID_PATH, null));
    }
  }

  /**
   * Removes what an interrupted create left in the book's folder: regular files whose whole name is
   * a temporary name (see {@link #LEFTOVER}). A leftover that is the same file as the book (the
   * process died, or the unlink failed, after the hard link) is unlinked whatever its age: that
   * removes one name and leaves the book and its data. Any other is removed only once older than
   * {@code minAge}, so a create running in another process is not disturbed. Failures are logged
   * without a path and never thrown, so the sweep cannot stop a start.
   */
  static void sweepLeftovers(Path file, Log log, Duration minAge) {
    Instant cutoff = Instant.now().minus(minAge);
    try {
      Path dir = file.toAbsolutePath().getParent();
      if (dir == null) {
        return;
      }
      try (DirectoryStream<Path> entries = Files.newDirectoryStream(dir)) {
        for (Path entry : entries) {
          if (LEFTOVER.matcher(entry.getFileName().toString()).matches()) {
            sweepOne(entry, file, cutoff, log);
          }
        }
      }
    } catch (IOException | RuntimeException e) {
      log.event(Code.BOOK_CLEANUP_FAILED).with(Field.EXCEPTION, e).emit();
    }
  }

  private static void sweepOne(Path leftover, Path book, Instant cutoff, Log log) {
    try {
      // A book may itself be named like a leftover (any valid name is allowed): its own name and
      // its sidecars are never leftovers, whether reached directly or through a symbolic link.
      if (isBookName(leftover, book)) {
        return;
      }
      BasicFileAttributes attrs =
          Files.readAttributes(leftover, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
      if (!attrs.isRegularFile()) {
        return;
      }
      // If this cannot be decided the file is kept: it might be the book.
      boolean isBook = Files.exists(book) && Files.isSameFile(leftover, book);
      if (isBook || attrs.lastModifiedTime().toInstant().isBefore(cutoff)) {
        deleteLogged(leftover, log);
      }
    } catch (IOException | RuntimeException e) {
      log.event(Code.BOOK_CLEANUP_FAILED).with(Field.EXCEPTION, e).emit();
    }
  }

  /** True if the path is the book's own pathname or one of its sidecars, as given or resolved. */
  private static boolean isBookName(Path candidate, Path book) throws IOException {
    Path name = candidate.toAbsolutePath().normalize();
    // The folder can itself be reached through a symbolic link to where the real file is.
    // Resolved before any normalising: a ".." after a link means the link's target's parent.
    Path resolved =
        candidate.toAbsolutePath().getParent().toRealPath().resolve(candidate.getFileName());
    java.util.List<Path> own = new java.util.ArrayList<>();
    own.add(book.toAbsolutePath().normalize());
    if (Files.exists(book)) {
      own.add(book.toRealPath());
    }
    for (Path p : own) {
      for (String suffix : new String[] {"", "-wal", "-shm", "-journal"}) {
        Path sibling = p.resolveSibling(p.getFileName() + suffix);
        if (name.equals(sibling) || resolved.equals(sibling)) {
          return true;
        }
      }
    }
    return false;
  }

  /** Whether a file name is one that {@link #create} builds a book under, or that of a sidecar. */
  public static boolean isTemporaryName(String name) {
    return LEFTOVER.matcher(name).matches();
  }

  /**
   * Deletes a book file, which must be closed, and its sidecar files. For a book just made that
   * nothing was kept in (an import that failed), never for a user's book. A failure is logged; the
   * caller checks whether the file is still there.
   */
  public static void discard(Path file, Log log) {
    remove(file, log);
  }

  /** Removes an unfinished book: sidecars first, the main file last. */
  private static void remove(Path file, Log log) {
    removeSidecars(file, log);
    deleteLogged(file, log);
  }

  private static void removeSidecars(Path file, Log log) {
    for (String suffix : new String[] {"-wal", "-shm", "-journal"}) {
      deleteLogged(file.resolveSibling(file.getFileName() + suffix), log);
    }
  }

  /** A failure is logged, not thrown: the caller's own result or failure is what it reports. */
  private static void deleteLogged(Path file, Log log) {
    try {
      Files.deleteIfExists(file);
    } catch (IOException | RuntimeException e) {
      log.event(Code.BOOK_CLEANUP_FAILED).with(Field.EXCEPTION, e).emit();
    }
  }

  private static BookException fail(Log log, BookException e) {
    log.event(Code.BOOK_FAILED).with(Field.BOOK_REASON, e.reason()).with(Field.EXCEPTION, e).emit();
    return e;
  }
}
