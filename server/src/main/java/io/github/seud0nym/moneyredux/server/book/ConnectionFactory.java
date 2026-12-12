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
import org.sqlite.JDBC;
import org.sqlite.SQLiteConfig;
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
 * key cannot be set later by a statement here. A plain book needs no key and opens as it always
 * has, also on xerial's driver (the non-blocking CI job).
 */
final class ConnectionFactory {

  static final int BUSY_TIMEOUT_MS = 5_000;

  /** The data key's length: a raw 256-bit SQLCipher key. */
  static final int DATA_KEY_BYTES = 32;

  /** The cipher SQLite3 Multiple Ciphers reports for the SQLCipher scheme. */
  static final String CIPHER = "sqlcipher";

  /** SQLCipher 4's settings: AES-256-CBC, HMAC-SHA512, 4 KiB pages. */
  static final String CIPHER_LEGACY = "4";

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

  /**
   * @param create whether the file may be created: false for {@code open}, which never creates
   */
  static DataSource forFile(Path file, boolean create) {
    return forFile(file, create, null);
  }

  /**
   * @param create whether the file may be created: false for {@code open}, which never creates
   * @param dataKey the book's data key, or null for a plain book; it is copied, and the copy is
   *     zeroed by {@link #forget}
   */
  static DataSource forFile(Path file, boolean create, byte[] dataKey) {
    return forFile(file, create, dataKey, 0);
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
    return source(file, config, dataKey);
  }

  /**
   * Zeroes the data key a data source from this class holds; a plain one holds none.
   *
   * @return whether the data source is an encrypted one, whose key is now zeroed
   */
  static boolean forget(DataSource dataSource) {
    if (dataSource instanceof KeyedDataSource keyed) {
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
   * A data source for an encrypted book. The cipher settings and the key are passed by their
   * property names, not sqlite-jdbc-crypt's own constants, so this compiles on xerial's driver too.
   * The data key is held as bytes and made into the driver's key text afresh for each connection,
   * so no long-lived object holds it as a {@code String}. Each connection is checked to be
   * encrypted, so a driver without the cipher (xerial's) fails loudly instead of writing the book
   * in plain form.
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
