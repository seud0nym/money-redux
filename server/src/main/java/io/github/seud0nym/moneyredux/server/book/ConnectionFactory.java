package io.github.seud0nym.moneyredux.server.book;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteDataSource;
import org.sqlite.SQLiteOpenMode;

/**
 * The only place that touches the JDBC driver's own classes ({@code org.sqlite}), so that swapping
 * the driver or adding a file-encryption key (docs/schema-design.md, D12) is a change here alone.
 * Every connection, including Flyway's, comes from this data source and so gets the same settings.
 */
final class ConnectionFactory {

  static final int BUSY_TIMEOUT_MS = 5_000;

  private ConnectionFactory() {}

  /** A read-only view with no WAL or other write, to look at a file before deciding to use it. */
  static DataSource readOnlyForFile(Path file) {
    SQLiteConfig config = new SQLiteConfig();
    config.setReadOnly(true);
    SQLiteDataSource ds = new SQLiteDataSource(config);
    ds.setUrl("jdbc:sqlite:" + file.toAbsolutePath());
    return ds;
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
    SQLiteConfig config = new SQLiteConfig();
    config.setJournalMode(SQLiteConfig.JournalMode.WAL);
    config.setSynchronous(SQLiteConfig.SynchronousMode.NORMAL);
    config.enforceForeignKeys(true);
    config.setBusyTimeout(BUSY_TIMEOUT_MS);
    if (!create) {
      config.resetOpenMode(SQLiteOpenMode.CREATE);
    }
    SQLiteDataSource ds = new SQLiteDataSource(config);
    ds.setUrl("jdbc:sqlite:" + file.toAbsolutePath());
    return ds;
  }
}
