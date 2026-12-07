package io.github.seud0nym.moneyredux.server.book;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;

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
    return ConnectionFactory.readOnlyForFile(file).getConnection();
  }
}
