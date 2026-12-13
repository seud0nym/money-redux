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
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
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
 * <p>A connection is pooled again only when it is known to be clean: no transaction open, even one
 * begun in SQL, no temporary object or attached database left, and every setting in {@link
 * #SETTINGS} as it was when the connection was opened. Otherwise it is really closed, which rolls
 * back what was left. A call still running on something reached through a handle keeps the
 * connection from going back until it finishes; {@code cancel} can still stop it.
 *
 * <p>{@link #close()} really closes the idle connections and stops pooling: a connection returned
 * after it is really closed too. An open connection holds what the driver derived from the data
 * key, so a book that forgets its key closes its pool (D18.4).
 */
final class PooledDataSource implements DataSource {

  private final DataSource source;
  private final int maxIdle;

  /**
   * The settings a connection must still have to be pooled again: those the factory sets, and those
   * a caller could change in SQL to the next user's harm.
   */
  static final List<String> SETTINGS =
      List.of(
          "foreign_keys",
          "defer_foreign_keys",
          "query_only",
          "recursive_triggers",
          "synchronous",
          "temp_store",
          "cache_size",
          "busy_timeout",
          "journal_mode");

  /** An idle connection and its settings as it was opened. */
  private record Idle(Connection real, List<String> settings) {}

  private final Deque<Idle> idle = new ArrayDeque<>();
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
    Idle reused;
    synchronized (this) {
      reused = closed ? null : idle.pollFirst();
    }
    if (reused != null) {
      return new Lease(reused.real(), reused.settings()).handle;
    }
    Connection real = source.getConnection();
    List<String> settings;
    try {
      settings = settingsOf(real);
    } catch (SQLException | RuntimeException e) {
      try {
        real.close();
      } catch (SQLException suppressed) {
        e.addSuppressed(suppressed);
      }
      throw e;
    }
    return new Lease(real, settings).handle;
  }

  /** Really closes the idle connections, and every connection returned from now on. */
  void close() throws SQLException {
    List<Connection> toClose;
    synchronized (this) {
      closed = true;
      toClose = new ArrayList<>();
      for (Idle i : idle) {
        toClose.add(i.real());
      }
      idle.clear();
    }
    closeAll(toClose);
  }

  private void giveBack(Connection real, List<String> settings) throws SQLException {
    if (!real.isClosed()) {
      synchronized (this) {
        if (!closed && idle.size() < maxIdle) {
          idle.addFirst(new Idle(real, settings));
          return;
        }
      }
      real.close();
    }
  }

  /**
   * What the next user of a connection could see of the last one's session: the session's temporary
   * objects (a temporary table is scratch space another user could read, and it hides a book table
   * of the same name) and the databases attached to it.
   */
  private static final List<String> SESSION =
      List.of(
          "select count(*) from temp.sqlite_master",
          "select group_concat(name, ',') from pragma_database_list");

  /** The values of {@link #SETTINGS}, then of {@link #SESSION}, on a connection, in that order. */
  private static List<String> settingsOf(Connection c) throws SQLException {
    List<String> values = new ArrayList<>(SETTINGS.size() + SESSION.size());
    try (Statement st = c.createStatement()) {
      for (String name : SETTINGS) {
        values.add(first(st, "pragma " + name));
      }
      for (String query : SESSION) {
        values.add(first(st, query));
      }
    }
    return values;
  }

  private static String first(Statement st, String query) throws SQLException {
    try (ResultSet rs = st.executeQuery(query)) {
      return rs.next() ? rs.getString(1) : null;
    }
  }

  /**
   * Whether a connection is as it was opened: no transaction open, even one begun in SQL, which
   * {@code getAutoCommit()} does not see, and its settings and session unchanged. One that cannot
   * be checked is not clean.
   */
  private static boolean isClean(Connection real, List<String> settings) {
    try (Statement st = real.createStatement()) {
      // BEGIN fails inside a transaction; outside one, BEGIN and COMMIT change nothing.
      st.execute("begin");
      st.execute("commit");
    } catch (SQLException | RuntimeException e) {
      return false;
    }
    try {
      return settingsOf(real).equals(settings);
    } catch (SQLException | RuntimeException e) {
      return false;
    }
  }

  /** Whether a statement or result set is closed; one that cannot say is kept, to be closed. */
  private static boolean isClosedQuietly(AutoCloseable c) {
    try {
      if (c instanceof Statement st) {
        return st.isClosed();
      }
      return c instanceof ResultSet rs && rs.isClosed();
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
    private final List<String> settings;
    private final Connection handle;

    /** Statements, and result sets from metadata: closed when the lease is returned. */
    private final List<AutoCloseable> open = new ArrayList<>();

    /** Calls through the lease's objects hold it shared; returning the lease holds it alone. */
    private final ReentrantReadWriteLock gate = new ReentrantReadWriteLock();

    private volatile boolean returned;

    Lease(Connection real, List<String> settings) {
      this.real = real;
      this.settings = settings;
      this.handle = (Connection) guard(Connection.class, real, null);
    }

    private void track(AutoCloseable c) {
      synchronized (open) {
        // Those already closed are dropped, so a long lease (a migration) keeps few.
        open.removeIf(PooledDataSource::isClosedQuietly);
        open.add(c);
      }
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
        if (self instanceof Statement st) {
          return guard(type, result, st);
        }
        // From metadata: no statement of the caller's closes it, so the lease does.
        track((AutoCloseable) result);
        return guard(type, result, null);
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
        if (name.equals("cancel")) {
          return cancel(method, args);
        }
        Lock shared = gate.readLock();
        shared.lock();
        try {
          return onChild(proxy, method, args);
        } finally {
          shared.unlock();
        }
      }

      /**
       * Cancels from another thread while a call runs, which holds the gate shared too. A lease
       * being returned holds the gate alone, and then there is nothing of its own to cancel.
       */
      private Object cancel(Method method, Object[] args) throws Throwable {
        Lock shared = gate.readLock();
        if (!shared.tryLock()) {
          return null;
        }
        try {
          return returned ? null : call(method, args);
        } finally {
          shared.unlock();
        }
      }

      private Object onChild(Object proxy, Method method, Object[] args) throws Throwable {
        String name = method.getName();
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
              // Waits for calls still running through the lease's objects.
              Lock alone = gate.writeLock();
              alone.lock();
              try {
                returned = true;
                release();
              } finally {
                alone.unlock();
              }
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
          track(st);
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
     * Leaves the connection as a new one would be: no open statement or metadata cursor, no
     * transaction, auto-commit on, settings as opened. If closing what is open or rolling back
     * fails, the connection is really closed, never pooled, and the failure is thrown. One that is
     * still not clean after that (see {@link #isClean}) is really closed too, which rolls back a
     * transaction begun in SQL, as closing an unpooled connection did.
     */
    private void release() throws SQLException {
      try {
        synchronized (open) {
          for (AutoCloseable c : open) {
            if (c instanceof Statement st) {
              st.close();
            } else if (c instanceof ResultSet rs) {
              rs.close();
            }
          }
          open.clear();
        }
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
      if (!isClean(real, settings)) {
        real.close();
        return;
      }
      giveBack(real, settings);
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
