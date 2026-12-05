package io.github.seud0nym.moneyredux.server.book;

import java.nio.file.Path;
import javax.sql.DataSource;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteDataSource;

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

  static DataSource forFile(Path file) {
    SQLiteConfig config = new SQLiteConfig();
    config.setJournalMode(SQLiteConfig.JournalMode.WAL);
    config.setSynchronous(SQLiteConfig.SynchronousMode.NORMAL);
    config.enforceForeignKeys(true);
    config.setBusyTimeout(BUSY_TIMEOUT_MS);
    SQLiteDataSource ds = new SQLiteDataSource(config);
    ds.setUrl("jdbc:sqlite:" + file.toAbsolutePath());
    return ds;
  }
}
