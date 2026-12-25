package io.github.seud0nym.moneyredux.server.book;

import java.io.PrintWriter;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Properties;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.sqlite.JDBC;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteConnection;
import org.sqlite.SQLiteDataSource;
import org.sqlite.SQLiteOpenMode;

/**
 * The only place that touches the JDBC driver's own classes ({@code org.sqlite}), so that swapping
 * the driver or the way the book's data key is set is a change here alone (docs/schema-design.md,
 * D18.1). Every connection, including Flyway's, comes from a data source made here and so gets the
 * same settings, {@code temp_store = MEMORY} among them.
 *
 * <p>The driver is sqlite-jdbc-crypt (SQLite3 Multiple Ciphers). An encrypted book is in the
 * SQLCipher 4 format ({@code cipher=sqlcipher}, {@code legacy=4}) with a raw 256-bit data key. The
 * key is set through the driver's config, which runs {@code PRAGMA key} as the connection's first
 * statement, on a plain JDBC {@code Statement}: never in the JDBC URL and never through jOOQ. The
 * driver reads its config again for every connection, before any statement of ours can run, so the
 * key cannot be set later by a statement here. Once the connection is open, the key's text in that
 * config is overwritten (issue #282). A plain book needs no key and opens as it always has, also on
 * xerial's driver (the non-blocking CI job).
 */
final class ConnectionFactory {

  static final int BUSY_TIMEOUT_MS = 5_000;

  /** The data key's length: a raw 256-bit SQLCipher key. */
  static final int DATA_KEY_BYTES = 32;

  /** The cipher SQLite3 Multiple Ciphers reports for the SQLCipher scheme. */
  static final String CIPHER = "sqlcipher";

  /** SQLCipher 4's settings: AES-256-CBC, HMAC-SHA512, 4 KiB pages. */
  static final String CIPHER_LEGACY = "4";

  /**
   * A book connection's page cache, in KiB: 64 MiB, filled only as pages are read. Kept open in the
   * pool, it holds the pages a screen reads again, so an encrypted book decrypts them once (D18.11,
   * issue #280).
   */
  static final int BOOK_CACHE_KIB = 65_536;

  /**
   * How many idle connections a book keeps open. Requests mostly come one at a time, so the first
   * is the one in use and keeps the warm cache; the rest serve requests that overlap. At most this
   * many page caches stay in memory while idle.
   */
  static final int POOL_MAX_IDLE = 4;

  private ConnectionFactory() {}

  /** A read-only view with no WAL or other write, to look at a file before deciding to use it. */
  static DataSource readOnlyForFile(Path file) {
    return readOnlyForFile(file, null);
  }

  /**
   * A read-only view with no WAL or other write, of a book that may be encrypted.
   *
   * @param dataKey the book's data key, or null for a plain book; it is copied
   */
  static DataSource readOnlyForFile(Path file, byte[] dataKey) {
    SQLiteConfig config = new SQLiteConfig();
    config.setReadOnly(true);
    config.setTempStore(SQLiteConfig.TempStore.MEMORY);
    return source(file, config, dataKey);
  }

  /**
   * For the whole check of a copy of a book: nothing is written through it, but it is not opened
   * read-only, since SQLite then leaves out the {@code CHECK} constraints and {@code
   * integrity_check} passes rows that break them. It may leave sidecar files beside the copy.
   *
   * @param dataKey the copy's key, or null for a plain copy; it is copied
   */
  static DataSource checkOf(Path copy, byte[] dataKey) {
    SQLiteConfig config = new SQLiteConfig();
    config.setTempStore(SQLiteConfig.TempStore.MEMORY);
    config.resetOpenMode(SQLiteOpenMode.CREATE);
    return source(copy, config, dataKey);
  }

  /**
   * As {@link #checkOf(Path, byte[])}, with the key {@code like} holds (or none): for a copy of the
   * book {@code like} is open on. Its own copy of the key is the caller's to {@link #forget}.
   */
  static DataSource checkOf(Path copy, DataSource like) {
    byte[] key = keyOf(like);
    try {
      return checkOf(copy, key);
    } finally {
      if (key != null) {
        Arrays.fill(key, (byte) 0);
      }
    }
  }

  /** A copy of the data key a data source from this class holds, the caller's to zero, or null. */
  static byte[] keyOf(DataSource dataSource) {
    DataSource source = dataSource instanceof PooledDataSource pool ? pool.source() : dataSource;
    return source instanceof KeyedDataSource keyed ? keyed.key() : null;
  }

  /**
   * One connection to a re-key's copy, for its check and nothing else (docs/schema-design.md D18.6
   * step 4): in journal mode {@code DELETE}, so the copy never gets a write-ahead log; temporary
   * storage in memory; never creating the file. The caller closes it.
   *
   * @param dataKey the copy's key, or null for a plain copy; only read
   */
  static Connection forCheck(Path file, byte[] dataKey) throws SQLException {
    SQLiteConfig config = new SQLiteConfig();
    config.setJournalMode(SQLiteConfig.JournalMode.DELETE);
    config.setTempStore(SQLiteConfig.TempStore.MEMORY);
    config.resetOpenMode(SQLiteOpenMode.CREATE);
    DataSource ds = source(file, config, dataKey);
    try {
      return ds.getConnection();
    } finally {
      // The connection is open: the key is needed by no other.
      forget(ds);
    }
  }

  /**
   * One connection to a restore's new book, to load the rows of an export into it: with a book's
   * settings, but in journal mode {@code DELETE}. All rows go in with one transaction, and a
   * write-ahead log would hold every one of them a second time. The caller closes it.
   *
   * @param dataKey the book's key, or null for a plain one; only read
   */
  static Connection forLoading(Path file, byte[] dataKey) throws SQLException {
    SQLiteConfig config = new SQLiteConfig();
    config.setCacheSize(-BOOK_CACHE_KIB);
    config.setJournalMode(SQLiteConfig.JournalMode.DELETE);
    config.enforceForeignKeys(true);
    config.setTempStore(SQLiteConfig.TempStore.MEMORY);
    config.resetOpenMode(SQLiteOpenMode.CREATE);
    DataSource ds = source(file, config, dataKey);
    try {
      return ds.getConnection();
    } finally {
      // The connection is open: the key is needed by no other.
      forget(ds);
    }
  }

  /**
   * Copies the book at {@code source} into the empty file {@code target}, through a read-only
   * connection, with {@code VACUUM INTO} (D18.1, D18.6 step 3): encrypted with {@code targetKey}
   * (SQLCipher 4, raw key), or plain when it is null. The copy is left in journal mode {@code
   * DELETE}.
   *
   * <p>The statement's text holds the target's key, so it runs on a plain JDBC {@code Statement}
   * here and nowhere else, and is never logged. Any failure becomes a {@link KeyedSqlException}
   * with the SQLite result code only: a driver's message could quote the statement.
   *
   * @param sourceKey the source's key, or null for a plain book; only read
   * @param targetKey the copy's key, or null for a plain copy; only read
   */
  static void vacuumInto(Path source, byte[] sourceKey, Path target, byte[] targetKey)
      throws KeyedSqlException {
    if (targetKey != null && targetKey.length != DATA_KEY_BYTES) {
      throw new IllegalArgumentException("data key must be " + DATA_KEY_BYTES + " bytes");
    }
    DataSource readOnly = readOnlyForFile(source, sourceKey);
    StringBuilder sql = new StringBuilder("vacuum into '");
    try (Connection c = readOnly.getConnection();
        Statement st = c.createStatement()) {
      // A URI filename, so the target's cipher and key are its parameters: the path is
      // percent-encoded as file:///... on every OS, and a quote in it doubled for the literal.
      sql.append(("file://" + target.toAbsolutePath().toUri().getRawPath()).replace("'", "''"));
      if (targetKey == null) {
        // An empty key: a plain copy, whatever the source's cipher.
        sql.append("?key=");
      } else {
        sql.append("?cipher=").append(CIPHER).append("&legacy=").append(CIPHER_LEGACY);
        sql.append("&key=x%27").append(HexFormat.of().formatHex(targetKey)).append("%27");
      }
      sql.append('\'');
      st.execute(sql.toString());
    } catch (SQLException e) {
      throw new KeyedSqlException(e.getErrorCode());
    } catch (RuntimeException e) {
      throw new KeyedSqlException(0);
    } finally {
      // The statement's text, like the driver's key setting, is a String that cannot be zeroed
      // (D18.1's limit); it is dropped here and never kept.
      forget(readOnly);
    }
  }

  /**
   * The driver reads {@code ?} as the start of URL parameters, so such a path cannot be opened
   * exactly.
   */
  static boolean isUsable(Path file) {
    return file.toString().indexOf('?') < 0;
  }

  /**
   * One connection to a new, private database in memory, with the book's foreign key setting and
   * temporary storage in memory too. The database lives as long as the connection; it is never
   * written to a file.
   */
  static Connection inMemory() throws SQLException {
    SQLiteConfig config = new SQLiteConfig();
    config.enforceForeignKeys(true);
    // Temporary tables, indexes and large sorts too: the default may spill them to a temp file.
    config.setTempStore(SQLiteConfig.TempStore.MEMORY);
    SQLiteDataSource ds = new SQLiteDataSource(config);
    ds.setUrl("jdbc:sqlite::memory:");
    return ds.getConnection();
  }

  static String sqliteVersion() throws SQLException {
    try (Connection connection = inMemory()) {
      return DSL.using(connection, SQLDialect.SQLITE)
          .fetchValue(DSL.function("sqlite_version", String.class));
    }
  }

  /**
   * @param create whether the file may be created: false for {@code open}, which never creates
   */
  static DataSource forFile(Path file, boolean create) {
    return forFile(file, create, null);
  }

  /**
   * A pool of the book's connections ({@link PooledDataSource}), each with a page cache of {@link
   * #BOOK_CACHE_KIB}. {@link #closePool} closes its connections.
   *
   * @param create whether the file may be created: false for {@code open}, which never creates
   * @param dataKey the book's data key, or null for a plain book; it is copied, and the copy is
   *     zeroed by {@link #forget}
   */
  static DataSource forFile(Path file, boolean create, byte[] dataKey) {
    return forFile(file, create, dataKey, BOOK_CACHE_KIB);
  }

  /**
   * As {@link #forFile(Path, boolean, byte[])}, with a page cache of the given size per connection,
   * or SQLite's default for 0. For the performance check (D18.11), which compares the two.
   */
  static DataSource forFile(Path file, boolean create, byte[] dataKey, int cacheSizeKib) {
    SQLiteConfig config = new SQLiteConfig();
    if (cacheSizeKib > 0) {
      // A negative cache_size is in KiB.
      config.setCacheSize(-cacheSizeKib);
    }
    config.setJournalMode(SQLiteConfig.JournalMode.WAL);
    config.setSynchronous(SQLiteConfig.SynchronousMode.NORMAL);
    config.enforceForeignKeys(true);
    config.setBusyTimeout(BUSY_TIMEOUT_MS);
    // Sorts, temporary tables and statement journals stay off the disk, encrypted or not (D18.7).
    config.setTempStore(SQLiteConfig.TempStore.MEMORY);
    if (!create) {
      config.resetOpenMode(SQLiteOpenMode.CREATE);
    }
    return new PooledDataSource(source(file, config, dataKey), POOL_MAX_IDLE);
  }

  /**
   * Closes a pool's idle connections and stops it pooling; a data source that is not a pool has
   * none. A connection still in use is really closed when its user closes it. An open connection
   * holds what the driver derived from the data key, so a book closes its pool as it forgets the
   * key.
   *
   * @throws SQLException when an idle connection fails to close; the rest are closed all the same
   */
  static void closePool(DataSource dataSource) throws SQLException {
    if (dataSource instanceof PooledDataSource pool) {
      pool.close();
    }
  }

  /**
   * Zeroes the data key a data source from this class holds, a pool's included; a plain one holds
   * none. It does not close a pool's connections: see {@link #closePool}.
   *
   * @return whether the data source is an encrypted one, whose key is now zeroed
   */
  static boolean forget(DataSource dataSource) {
    DataSource source = dataSource instanceof PooledDataSource pool ? pool.source() : dataSource;
    if (source instanceof KeyedDataSource keyed) {
      keyed.forget();
      return true;
    }
    return false;
  }

  /**
   * The cipher the connection's driver reports ({@code PRAGMA cipher}), or null when it has none:
   * on xerial's driver the pragma is unknown and returns no result at all.
   */
  static String cipherOf(Connection c) throws SQLException {
    try (Statement st = c.createStatement()) {
      if (!st.execute("pragma cipher")) {
        return null;
      }
      try (ResultSet rs = st.getResultSet()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static DataSource source(Path file, SQLiteConfig config, byte[] dataKey) {
    String url = "jdbc:sqlite:" + file.toAbsolutePath();
    if (dataKey == null) {
      SQLiteDataSource ds = new SQLiteDataSource(config);
      ds.setUrl(url);
      return ds;
    }
    if (dataKey.length != DATA_KEY_BYTES) {
      // The length only: never the key.
      throw new IllegalArgumentException("data key must be " + DATA_KEY_BYTES + " bytes");
    }
    return new KeyedDataSource(url, config.toProperties(), dataKey.clone());
  }

  /**
   * Opening an encrypted book failed: the driver refused the key's statement or a setting after it.
   * Carries the SQLite result code (26, {@code SQLITE_NOTADB}, for a wrong key or a damaged file)
   * and nothing else: no message and no cause, since the statement's text holds the key and a
   * driver's message can quote it.
   */
  static final class KeyedOpenException extends SQLException {
    private static final long serialVersionUID = 1L;

    KeyedOpenException(int sqliteCode) {
      super(null, null, sqliteCode);
    }
  }

  /**
   * A statement that holds a key failed: the re-key's {@code VACUUM INTO}. Carries the SQLite
   * result code and nothing else, for the same reason as {@link KeyedOpenException}.
   */
  static final class KeyedSqlException extends SQLException {
    private static final long serialVersionUID = 1L;

    KeyedSqlException(int sqliteCode) {
      super(null, null, sqliteCode);
    }
  }

  /**
   * A data source for an encrypted book. The cipher settings and the key are passed by their
   * property names, not sqlite-jdbc-crypt's own constants, so this compiles on xerial's driver too.
   * The data key is held as bytes and made into the driver's key text afresh for each connection,
   * so no long-lived object holds it as a {@code String}: the driver's own copy is overwritten as
   * soon as the connection is open. Each connection is checked to be encrypted, so a driver without
   * the cipher (xerial's) fails loudly instead of writing the book in plain form.
   */
  private static final class KeyedDataSource implements DataSource {

    private final String url;
    private final Properties settings;
    private final byte[] dataKey;
    private volatile boolean forgotten;

    KeyedDataSource(String url, Properties settings, byte[] dataKey) {
      this.url = url;
      this.settings = settings;
      this.dataKey = dataKey;
    }

    synchronized byte[] key() {
      if (forgotten) {
        throw new IllegalStateException("the book is closed");
      }
      return dataKey.clone();
    }

    synchronized void forget() {
      Arrays.fill(dataKey, (byte) 0);
      forgotten = true;
    }

    @Override
    public Connection getConnection() throws SQLException {
      Properties p = new Properties();
      p.putAll(settings);
      p.setProperty("cipher", CIPHER);
      p.setProperty("legacy", CIPHER_LEGACY);
      synchronized (this) {
        if (forgotten) {
          throw new SQLNonTransientConnectionException();
        }
        // SQLCipher's raw key form: x'<64 hex digits>', which skips its passphrase derivation.
        p.setProperty("key", "x'" + HexFormat.of().formatHex(dataKey) + "'");
      }
      Connection c;
      try {
        c = JDBC.createConnection(url, p);
      } catch (SQLException e) {
        throw new KeyedOpenException(e.getErrorCode());
      } catch (RuntimeException e) {
        throw new KeyedOpenException(0);
      } finally {
        p.clear();
      }
      try {
        requireCipher(c);
        blankKeyText(c);
        return c;
      } catch (SQLFeatureNotSupportedException e) {
        // Ours, with no message: the driver has no cipher.
        c.close();
        throw e;
      } catch (SQLException e) {
        c.close();
        throw new KeyedOpenException(e.getErrorCode());
      } catch (RuntimeException e) {
        c.close();
        throw new KeyedOpenException(0);
      }
    }

    /**
     * Overwrites the key's text in the open connection's config, where the driver would keep it for
     * the connection's life. The driver reads it only while opening. The pragma is looked up by
     * name because xerial's driver, which never gets here, has no such constant.
     */
    private static void blankKeyText(Connection c) {
      ((SQLiteConnection) c)
          .getDatabase()
          .getConfig()
          .setPragma(SQLiteConfig.Pragma.valueOf("KEY"), "");
    }

    /** The cipher must be in force, or the driver ignored the key and the file is plain. */
    private static void requireCipher(Connection c) throws SQLException {
      if (!CIPHER.equalsIgnoreCase(cipherOf(c))) {
        throw new SQLFeatureNotSupportedException();
      }
    }

    @Override
    public Connection getConnection(String username, String password) throws SQLException {
      throw new SQLFeatureNotSupportedException();
    }

    @Override
    public PrintWriter getLogWriter() {
      return null;
    }

    @Override
    public void setLogWriter(PrintWriter out) {
      // No driver logging: its messages can quote values.
    }

    @Override
    public void setLoginTimeout(int seconds) {
      // Not used by SQLite.
    }

    @Override
    public int getLoginTimeout() {
      return 0;
    }

    @Override
    public Logger getParentLogger() throws SQLFeatureNotSupportedException {
      throw new SQLFeatureNotSupportedException();
    }

    @Override
    public <T> T unwrap(Class<T> iface) throws SQLException {
      throw new SQLException();
    }

    @Override
    public boolean isWrapperFor(Class<?> iface) {
      return false;
    }
  }
}
