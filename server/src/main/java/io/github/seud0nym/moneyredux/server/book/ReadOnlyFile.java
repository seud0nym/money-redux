package io.github.seud0nym.moneyredux.server.book;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import javax.sql.DataSource;

/**
 * A read-only connection to another SQLite file, such as an importer's staging file. Nothing is
 * written to the file: no WAL, no journal, no schema change.
 */
public final class ReadOnlyFile {

  private ReadOnlyFile() {}

  /** Whether the path can be opened exactly as given (see {@link ConnectionFactory#isUsable}). */
  public static boolean isUsable(Path file) {
    return ConnectionFactory.isUsable(file);
  }

  /** A new read-only connection; the caller closes it. */
  public static Connection connect(Path file) throws SQLException {
    return connect(file, null);
  }

  /**
   * A new read-only connection to a file that may be encrypted, as a book is; the caller closes it.
   *
   * @param key the file's key, or null for a plain file; only read, and no copy is kept
   */
  public static Connection connect(Path file, byte[] key) throws SQLException {
    DataSource ds = ConnectionFactory.readOnlyForFile(file, key);
    try {
      return ds.getConnection();
    } finally {
      // The connection is open: the key is needed by no other.
      ConnectionFactory.forget(ds);
    }
  }
}
