package io.github.seud0nym.moneyredux.server.book;

import java.io.PrintWriter;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.Statement;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.logging.Logger;
import javax.sql.DataSource;

/**
 * Keeps a book's connections open between uses, so each keeps its page cache (docs/schema-design.md
 * D18.11, issue #280). On an encrypted book every page read from the file is a decryption; a
 * connection opened per statement starts with an empty cache and decrypts again what the last
 * statement read.
 *
 * <p>A connection is opened when none is idle, so a caller never waits. When it is closed, any
 * statement left open on it is closed and an open transaction is rolled back, then it goes back to
 * the idle list if that holds fewer than {@link #maxIdle}; otherwise it is really closed. The most
 * recently returned connection is handed out first, so the warmest cache is used. A returned
 * connection is refused by its handle: a caller cannot use it after its close. Only the handle is
 * leased: a statement's or metadata's {@code getConnection()} returns the real connection, which a
 * caller must not close (neither jOOQ nor Flyway does).
 *
 * <p>{@link #close()} really closes the idle connections and stops pooling: a connection returned
 * after it is really closed too. An open connection holds what the driver derived from the data
 * key, so a book that forgets its key closes its pool (D18.4).
 */
final class PooledDataSource implements DataSource {

  private final DataSource source;
  private final int maxIdle;
  private final Deque<Connection> idle = new ArrayDeque<>();
  private boolean closed;

  PooledDataSource(DataSource source, int maxIdle) {
    if (maxIdle < 1) {
      throw new IllegalArgumentException("maxIdle must be at least 1");
    }
    this.source = source;
    this.maxIdle = maxIdle;
  }

  /** The data source that opens the connections, for its key. */
  DataSource source() {
    return source;
  }

  /** How many connections are idle now. For tests. */
  synchronized int idleCount() {
    return idle.size();
  }

  @Override
  public Connection getConnection() throws SQLException {
    Connection real;
    synchronized (this) {
      real = closed ? null : idle.pollFirst();
    }
    if (real == null) {
      real = source.getConnection();
    }
    return (Connection)
        Proxy.newProxyInstance(
            Connection.class.getClassLoader(), new Class<?>[] {Connection.class}, new Lease(real));
  }

  /** Really closes the idle connections, and every connection returned from now on. */
  void close() throws SQLException {
    List<Connection> toClose;
    synchronized (this) {
      closed = true;
      toClose = new ArrayList<>(idle);
      idle.clear();
    }
    closeAll(toClose);
  }

  private void giveBack(Connection real) throws SQLException {
    if (!real.isClosed()) {
      synchronized (this) {
        if (!closed && idle.size() < maxIdle) {
          idle.addFirst(real);
          return;
        }
      }
      real.close();
    }
  }

  /** Whether a statement is closed; one that cannot say is kept, to be closed on return. */
  private static boolean isClosedQuietly(Statement st) {
    try {
      return st.isClosed();
    } catch (SQLException e) {
      return false;
    }
  }

  private static void closeAll(List<Connection> connections) throws SQLException {
    SQLException first = null;
    for (Connection c : connections) {
      try {
        c.close();
      } catch (SQLException e) {
        if (first == null) {
          first = e;
        } else {
          first.addSuppressed(e);
        }
      }
    }
    if (first != null) {
      throw first;
    }
  }

  /** One use of a pooled connection: what the caller holds until it closes it. */
  private final class Lease implements InvocationHandler {

    private final Connection real;
    private final List<Statement> statements = new ArrayList<>();
    private boolean returned;

    Lease(Connection real) {
      this.real = real;
    }

    @Override
    public synchronized Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
      switch (method.getName()) {
        case "close" -> {
          if (!returned) {
            returned = true;
            release();
          }
          return null;
        }
        case "isClosed" -> {
          return returned || real.isClosed();
        }
        case "equals" -> {
          return proxy == args[0];
        }
        case "hashCode" -> {
          return System.identityHashCode(proxy);
        }
        case "toString" -> {
          return "PooledConnection";
        }
        default -> {
          // isValid and the like answer for a returned handle as for a closed connection.
          if (returned) {
            if (method.getName().equals("isValid")) {
              return false;
            }
            throw new SQLNonTransientConnectionException();
          }
        }
      }
      Object result;
      try {
        result = method.invoke(real, args);
      } catch (InvocationTargetException e) {
        throw e.getCause();
      }
      if (result instanceof Statement st) {
        // Statements already closed are dropped, so a long lease (a migration) keeps few.
        statements.removeIf(PooledDataSource::isClosedQuietly);
        statements.add(st);
      }
      return result;
    }

    /**
     * Leaves the connection as a new one would be: no open statement, no transaction, auto-commit
     * on. If that fails, the connection is really closed, never pooled, and the failure is thrown.
     */
    private void release() throws SQLException {
      try {
        for (Statement st : statements) {
          st.close();
        }
        statements.clear();
        if (!real.getAutoCommit()) {
          real.rollback();
          real.setAutoCommit(true);
        }
      } catch (SQLException | RuntimeException e) {
        try {
          real.close();
        } catch (SQLException suppressed) {
          e.addSuppressed(suppressed);
        }
        throw e;
      }
      giveBack(real);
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
