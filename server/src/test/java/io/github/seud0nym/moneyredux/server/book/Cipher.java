package io.github.seud0nym.moneyredux.server.book;

import java.sql.Connection;
import java.sql.SQLException;

/**
 * Whether the SQLite driver on the class path can encrypt: sqlite-jdbc-crypt can, xerial's (the
 * {@code sqlite-xerial} profile, D18.1) cannot. Tests that make an encrypted book skip themselves
 * when it cannot, as the book package's own encryption tests do.
 */
public final class Cipher {

  /** True on sqlite-jdbc-crypt. */
  public static final boolean AVAILABLE = driverHasCipher();

  private Cipher() {}

  private static boolean driverHasCipher() {
    try (Connection c = ConnectionFactory.inMemory()) {
      return ConnectionFactory.cipherOf(c) != null;
    } catch (SQLException e) {
      throw new IllegalStateException("cannot ask the driver for its cipher", e);
    }
  }
}
