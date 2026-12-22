package io.github.seud0nym.moneyredux.importer.mny;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HexFormat;
import java.util.Properties;
import org.sqlite.JDBC;
import org.sqlite.SQLiteConfig;

/**
 * Opens a run's SQLite files (the raw archive and staging): all of them plain, or all of them
 * encrypted with the run's key. The server passes a random key made for each import
 * (docs/schema-design.md D18.7), so what an import leaves on the disk, also after deletion, cannot
 * be read. The command line has no way to pass one and writes plain files.
 *
 * <p>An encrypted file is in the format of an encrypted book: SQLCipher 4 with a raw 256-bit key
 * (D18.1), set through the driver's config, never in the JDBC URL. Temporary storage is in memory
 * on every connection, since SQLite's temporary files would hold plain rows.
 */
public final class SqliteFiles {

  /** The key's length: a raw 256-bit SQLCipher key. */
  public static final int KEY_BYTES = 32;

  /** Plain files. */
  public static final SqliteFiles PLAIN = new SqliteFiles(null);

  private static final String CIPHER = "sqlcipher";
  private static final String CIPHER_LEGACY = "4";

  private final byte[] key;

  private SqliteFiles(byte[] key) {
    this.key = key;
  }

  /**
   * Files encrypted with {@code key}.
   *
   * @param key {@link #KEY_BYTES} bytes; read for each connection and not copied, so the caller
   *     zeroes the only array once the run has ended
   */
  public static SqliteFiles keyed(byte[] key) {
    if (key.length != KEY_BYTES) {
      // The length only: never the key.
      throw new IllegalArgumentException("file key must be " + KEY_BYTES + " bytes");
    }
    return new SqliteFiles(key);
  }

  public boolean encrypted() {
    return key != null;
  }

  /** A new connection; the caller closes it. */
  public Connection open(Path file, boolean readOnly) throws SQLException {
    SQLiteConfig config = new SQLiteConfig();
    config.setReadOnly(readOnly);
    config.setTempStore(SQLiteConfig.TempStore.MEMORY);
    Properties settings = config.toProperties();
    String url = "jdbc:sqlite:" + file.toAbsolutePath();
    return key == null ? JDBC.createConnection(url, settings) : openKeyed(url, settings);
  }

  private Connection openKeyed(String url, Properties settings) throws SQLException {
    settings.setProperty("cipher", CIPHER);
    settings.setProperty("legacy", CIPHER_LEGACY);
    // SQLCipher's raw key form. The driver takes the key only as a String, which cannot be zeroed,
    // and keeps it until the connection is closed (D18.1's accepted limit).
    settings.setProperty("key", "x'" + HexFormat.of().formatHex(key) + "'");
    Connection c;
    try {
      c = JDBC.createConnection(url, settings);
    } catch (SQLException e) {
      throw new KeyedOpenException(e.getErrorCode());
    } catch (RuntimeException e) {
      throw new KeyedOpenException(0);
    } finally {
      settings.clear();
    }
    try {
      requireCipher(c);
      return c;
    } catch (NoCipherException e) {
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

  /** The cipher must be in force, or the driver ignored the key and would write a plain file. */
  private static void requireCipher(Connection c) throws SQLException {
    try (Statement st = c.createStatement()) {
      if (st.execute("pragma cipher")) {
        try (ResultSet rs = st.getResultSet()) {
          if (rs.next() && CIPHER.equalsIgnoreCase(rs.getString(1))) {
            return;
          }
        }
      }
    }
    throw new NoCipherException();
  }

  /**
   * Opening an encrypted file failed. Carries the SQLite result code (26, {@code SQLITE_NOTADB},
   * for a wrong key) and nothing else: no message and no cause, since the driver's statement holds
   * the key and its message could quote it.
   */
  static final class KeyedOpenException extends SQLException {
    private static final long serialVersionUID = 1L;

    KeyedOpenException(int sqliteCode) {
      super(null, null, sqliteCode);
    }
  }

  /** The driver on the class path (xerial's) cannot encrypt, so nothing is written. */
  static final class NoCipherException extends SQLException {
    private static final long serialVersionUID = 1L;
  }
}
