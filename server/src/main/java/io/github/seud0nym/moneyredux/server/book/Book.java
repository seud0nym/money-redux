package io.github.seud0nym.moneyredux.server.book;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.log.Code;
import io.github.seud0nym.moneyredux.server.log.Field;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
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

  static final String MIGRATIONS = "classpath:db/migration";

  private final DataSource dataSource;
  private final DSLContext dsl;
  private final AtomicBoolean closed = new AtomicBoolean();
  private final Log log;

  /** The one connection of a book in memory, or null for a book in a file. */
  private final Connection memory;

  private Book(DataSource dataSource, Log log) {
    this(dataSource, log, null);
  }

  private Book(DataSource dataSource, Log log, Connection memory) {
    this.dataSource = dataSource;
    this.dsl = DSL.using(dataSource, SQLDialect.SQLITE);
    this.log = log;
    this.memory = memory;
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
   * @throws BookException {@code ALREADY_EXISTS}, {@code OPEN_FAILED} or {@code MIGRATION_FAILED}
   */
  public static Book create(Path file, Log log) {
    return create(file, log, MIGRATIONS);
  }

  /** For tests: create with migrations from another classpath location. */
  static Book create(Path file, Log log, String migrations) {
    requireUsable(file, log);
    try {
      // Atomic: only one caller can claim the path.
      Files.createFile(file);
    } catch (FileAlreadyExistsException e) {
      throw fail(log, new BookException(BookException.Reason.ALREADY_EXISTS, e));
    } catch (IOException | RuntimeException e) {
      throw fail(log, new BookException(BookException.Reason.OPEN_FAILED, e));
    }
    try {
      Book book = connect(file, true, log);
      book.migrate(migrations);
      log.event(Code.BOOK_CREATED).emit();
      return book;
    } catch (BookException e) {
      // The file is ours alone (we just claimed it), so a half-made book is removed, not left to
      // confuse a retry.
      removeQuietly(file);
      throw e;
    }
  }

  /**
   * Opens an existing book and brings it up to the current schema. Never creates a file.
   *
   * @throws BookException {@code NOT_FOUND}, {@code NOT_A_BOOK}, {@code OPEN_FAILED} or {@code
   *     MIGRATION_FAILED}
   */
  public static Book open(Path file, Log log) {
    requireUsable(file, log);
    if (!Files.isRegularFile(file)) {
      throw fail(log, new BookException(BookException.Reason.NOT_FOUND, null));
    }
    // Look before touching: the real connection switches the file to WAL, which writes to it.
    if (!hasMigrationHistory(file, log)) {
      throw fail(log, new BookException(BookException.Reason.NOT_A_BOOK, null));
    }
    Book book = connect(file, false, log);
    book.migrate(MIGRATIONS);
    log.event(Code.BOOK_OPENED).emit();
    return book;
  }

  /** The jOOQ entry point. Each statement takes a connection from the data source. */
  public DSLContext dsl() {
    return dsl;
  }

  /** A new connection with the book's settings; the caller closes it. */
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
   * Checkpoints (see {@link #checkpoint()}; a failure is thrown and the book stays open, so the
   * close can be retried), then logs the close. The data source opens a connection per use and
   * holds none, so there is nothing to release; callers must stop using the book (and any {@link
   * DSLContext} taken from it) before closing.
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
    // The data source opens a connection per use and keeps none, so nothing is held open here.
    // Closed only once the checkpoint has succeeded: a close that threw can be retried.
    checkpoint();
    closed.set(true);
    log.event(Code.BOOK_CLOSED).emit();
  }

  private static Book connect(Path file, boolean create, Log log) {
    Book book = new Book(ConnectionFactory.forFile(file, create), log);
    // Opening one connection now makes an unusable file fail here, as OPEN_FAILED, not later.
    try (Connection c = book.dataSource.getConnection();
        Statement st = c.createStatement()) {
      st.execute("select 1 from sqlite_master limit 1");
    } catch (SQLException e) {
      throw fail(log, new BookException(BookException.Reason.OPEN_FAILED, e));
    }
    return book;
  }

  // Raw SQL is deliberate and limited to this check: the jOOQ generator excludes
  // flyway_schema_history.
  private static boolean hasMigrationHistory(Path file, Log log) {
    try {
      Object count =
          DSL.using(ConnectionFactory.readOnlyForFile(file), SQLDialect.SQLITE)
              .fetchValue(
                  "select count(*) from sqlite_master where type = 'table'"
                      + " and name = 'flyway_schema_history'");
      return count instanceof Number n && n.intValue() > 0;
    } catch (RuntimeException e) {
      throw fail(log, new BookException(BookException.Reason.OPEN_FAILED, e));
    }
  }

  private void migrate(String migrations) {
    try {
      MigrateResult result =
          Flyway.configure()
              .dataSource(dataSource)
              .locations(migrations)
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

  private static void removeQuietly(Path file) {
    // Sidecars first, the main file last, so the path stays claimed until cleanup is done.
    for (String suffix : new String[] {"-wal", "-shm", "-journal", ""}) {
      try {
        Files.deleteIfExists(file.resolveSibling(file.getFileName() + suffix));
      } catch (IOException | RuntimeException e) {
        // Best effort: the original failure is what the caller needs to see.
      }
    }
  }

  private static BookException fail(Log log, BookException e) {
    log.event(Code.BOOK_FAILED).with(Field.BOOK_REASON, e.reason()).with(Field.EXCEPTION, e).emit();
    return e;
  }
}
