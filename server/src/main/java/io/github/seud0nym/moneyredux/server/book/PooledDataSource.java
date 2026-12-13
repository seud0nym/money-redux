package io.github.seud0nym.moneyredux.server.book;

import java.io.PrintWriter;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ParameterMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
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
 * connection is refused by its handle: a caller cannot use it after its close.
 *
 * <p>The lease is enforced on everything reached through the handle, not only the handle: the
 * statements, metadata (of the connection, a result set or a statement's parameters) and result
 * sets it gives are wrapped, so their {@code getConnection()} and {@code getStatement()} return the
 * leased objects, never the real connection, and every one of them is refused once the lease is
 * returned. {@code unwrap} gives only the lease's own objects. An earlier user therefore cannot
 * reach, close or use a connection lent to the next.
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
    return new Lease(real).handle;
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

  /**
   * One use of a pooled connection: the handle the caller holds until it closes it, and every JDBC
   * object reached through it.
   */
  private final class Lease {

    private final Connection real;
    private final Connection handle;
    private final List<Statement> statements = new ArrayList<>();
    private volatile boolean returned;

    Lease(Connection real) {
      this.real = real;
      this.handle = (Connection) guard(Connection.class, real, null);
    }

    /** A proxy of {@code target} as {@code type}, refused once the lease is returned. */
    private Object guard(Class<?> type, Object target, Statement owner) {
      return Proxy.newProxyInstance(
          type.getClassLoader(), new Class<?>[] {type}, new Guard(type, target, owner));
    }

    /**
     * The wrapped form of a value a JDBC method returned: never a raw JDBC object that leads back
     * to the connection. Chosen by the method's declared type, not the value's class: one driver
     * object can implement several interfaces (sqlite-jdbc's result set is also its metadata).
     */
    private Object wrap(Method method, Object result, Object self) {
      if (result == null) {
        return null;
      }
      Class<?> type = method.getReturnType();
      if (type == Connection.class) {
        return handle;
      }
      if (type == ResultSet.class) {
        return guard(type, result, self instanceof Statement st ? st : null);
      }
      if (type == Statement.class
          || type == PreparedStatement.class
          || type == CallableStatement.class
          || type == DatabaseMetaData.class
          // sqlite-jdbc returns the result set or statement itself as these: unwrapped, a cast
          // would reach the statement and the real connection.
          || type == ResultSetMetaData.class
          || type == ParameterMetaData.class) {
        return guard(type, result, null);
      }
      return result;
    }

    /** Hands out one JDBC object of the lease. */
    private final class Guard implements InvocationHandler {

      private final Class<?> type;
      private final Object target;

      /** For a result set: the wrapped statement that made it, or null (metadata's). */
      private final Statement owner;

      Guard(Class<?> type, Object target, Statement owner) {
        this.type = type;
        this.target = target;
        this.owner = owner;
      }

      @Override
      public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        String name = method.getName();
        switch (name) {
          case "equals" -> {
            return proxy == args[0];
          }
          case "hashCode" -> {
            return System.identityHashCode(proxy);
          }
          case "toString" -> {
            return "Pooled" + type.getSimpleName();
          }
          case "unwrap" -> {
            Class<?> iface = (Class<?>) args[0];
            if (iface.isInstance(proxy)) {
              return proxy;
            }
            throw new SQLException();
          }
          case "isWrapperFor" -> {
            return ((Class<?>) args[0]).isInstance(proxy);
          }
          default -> {
            // The checks below.
          }
        }
        if (type == Connection.class) {
          synchronized (Lease.this) {
            return onHandle(proxy, method, args);
          }
        }
        if (name.equals("isClosed")) {
          return returned || (Boolean) call(method, args);
        }
        if (name.equals("close")) {
          // Closed with the lease already: nothing left to close.
          return returned ? null : call(method, args);
        }
        if (returned) {
          throw new SQLNonTransientConnectionException();
        }
        if (name.equals("getConnection")) {
          return handle;
        }
        if (name.equals("getStatement") && target instanceof ResultSet) {
          return owner;
        }
        return wrap(method, call(method, args), proxy);
      }

      private Object onHandle(Object proxy, Method method, Object[] args) throws Throwable {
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
        Object result = call(method, args);
        if (result instanceof Statement st) {
          // Statements already closed are dropped, so a long lease (a migration) keeps few.
          statements.removeIf(PooledDataSource::isClosedQuietly);
          statements.add(st);
        }
        return wrap(method, result, proxy);
      }

      private Object call(Method method, Object[] args) throws Throwable {
        try {
          return method.invoke(target, args);
        } catch (InvocationTargetException e) {
          throw e.getCause();
        }
      }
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
