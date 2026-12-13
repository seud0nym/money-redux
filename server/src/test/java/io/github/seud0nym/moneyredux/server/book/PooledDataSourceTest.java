package io.github.seud0nym.moneyredux.server.book;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteDataSource;

/** The book's connection pool (issue #280, D18.11). Synthetic data only. */
class PooledDataSourceTest {

  @TempDir Path tmp;

  private final List<Counting> sources = new ArrayList<>();

  /** Windows cannot delete a file a connection still holds, so close them all, pooled or not. */
  @AfterEach
  void closeEveryRealConnection() throws SQLException {
    for (Counting source : sources) {
      for (Connection c : source.opened) {
        c.close();
      }
    }
  }

  /** Opens real SQLite connections and remembers each, to see which are really closed. */
  private static final class Counting implements DataSource {
    final SQLiteDataSource sqlite;
    final List<Connection> opened = new ArrayList<>();

    Counting(Path file) {
      SQLiteConfig config = new SQLiteConfig();
      config.setJournalMode(SQLiteConfig.JournalMode.WAL);
      sqlite = new SQLiteDataSource(config);
      sqlite.setUrl("jdbc:sqlite:" + file.toAbsolutePath());
    }

    @Override
    public synchronized Connection getConnection() throws SQLException {
      Connection c = sqlite.getConnection();
      opened.add(c);
      return c;
    }

    long open() throws SQLException {
      long n = 0;
      for (Connection c : opened) {
        if (!c.isClosed()) {
          n++;
        }
      }
      return n;
    }

    @Override
    public Connection getConnection(String u, String p) {
      throw new UnsupportedOperationException();
    }

    @Override
    public java.io.PrintWriter getLogWriter() {
      return null;
    }

    @Override
    public void setLogWriter(java.io.PrintWriter out) {}

    @Override
    public void setLoginTimeout(int seconds) {}

    @Override
    public int getLoginTimeout() {
      return 0;
    }

    @Override
    public java.util.logging.Logger getParentLogger() {
      throw new UnsupportedOperationException();
    }

    @Override
    public <T> T unwrap(Class<T> iface) {
      throw new UnsupportedOperationException();
    }

    @Override
    public boolean isWrapperFor(Class<?> iface) {
      return false;
    }
  }

  private Counting counting() throws SQLException {
    Counting source = new Counting(tmp.resolve("pool.db"));
    sources.add(source);
    try (Connection c = source.sqlite.getConnection();
        Statement st = c.createStatement()) {
      st.execute("create table t (x text not null) strict");
    }
    return source;
  }

  private static long rows(Connection c) throws SQLException {
    try (Statement st = c.createStatement();
        ResultSet rs = st.executeQuery("select count(*) from t")) {
      rs.next();
      return rs.getLong(1);
    }
  }

  @Test
  void connectionsUsedOneAfterAnotherShareOneRealConnection() throws Exception {
    Counting source = counting();
    PooledDataSource pool = new PooledDataSource(source, 4);
    for (int i = 0; i < 5; i++) {
      try (Connection c = pool.getConnection()) {
        rows(c);
      }
    }
    assertEquals(1, source.opened.size());
    assertEquals(1, pool.idleCount());
  }

  @Test
  void overlappingUsesGetTheirOwnConnectionsAndTheIdleListIsCapped() throws Exception {
    Counting source = counting();
    PooledDataSource pool = new PooledDataSource(source, 2);
    List<Connection> held = new ArrayList<>();
    for (int i = 0; i < 3; i++) {
      held.add(pool.getConnection());
    }
    assertEquals(3, source.opened.size());
    for (Connection c : held) {
      c.close();
    }
    assertEquals(2, pool.idleCount());
    assertEquals(2, source.open());
  }

  @Test
  void theMostRecentlyReturnedConnectionIsHandedOutFirst() throws Exception {
    Counting source = counting();
    PooledDataSource pool = new PooledDataSource(source, 4);
    Connection a = pool.getConnection();
    Connection b = pool.getConnection();
    a.close();
    b.close();
    try (Connection c = pool.getConnection()) {
      rows(c);
    }
    // b's real connection was returned last, so it served the next use; a's is still idle.
    assertEquals(2, pool.idleCount());
    assertEquals(2, source.opened.size());
  }

  @Test
  void anOpenTransactionIsRolledBackAndAutoCommitRestoredOnReturn() throws Exception {
    PooledDataSource pool = new PooledDataSource(counting(), 4);
    try (Connection c = pool.getConnection()) {
      c.setAutoCommit(false);
      try (Statement st = c.createStatement()) {
        st.execute("insert into t values ('CANARY_POOL_UNCOMMITTED')");
      }
    }
    try (Connection c = pool.getConnection()) {
      assertTrue(c.getAutoCommit());
      assertEquals(0, rows(c));
    }
  }

  @Test
  void statementsLeftOpenAreClosedOnReturnSoACheckpointCanFinish() throws Exception {
    Counting source = counting();
    PooledDataSource pool = new PooledDataSource(source, 4);
    try (Connection c = pool.getConnection();
        Statement st = c.createStatement()) {
      st.execute("insert into t values ('CANARY_POOL_A'), ('CANARY_POOL_B')");
    }
    Connection leaky = pool.getConnection();
    Statement st = leaky.createStatement();
    ResultSet rs = st.executeQuery("select x from t");
    assertTrue(rs.next());
    Connection other = pool.getConnection();
    leaky.close();
    assertTrue(st.isClosed());
    // The returned connection holds no read snapshot, so a truncating checkpoint finishes.
    try (Statement cp = other.createStatement();
        ResultSet r = cp.executeQuery("pragma wal_checkpoint(TRUNCATE)")) {
      assertTrue(r.next());
      assertEquals(0, r.getInt(1));
    }
    other.close();
  }

  @Test
  void metadataCursorsLeftOpenAreClosedOnReturnSoACheckpointCanFinish() throws Exception {
    Counting source = counting();
    PooledDataSource pool = new PooledDataSource(source, 4);
    try (Connection c = pool.getConnection();
        Statement st = c.createStatement()) {
      st.execute("insert into t values ('CANARY_POOL_META')");
    }
    Connection leaky = pool.getConnection();
    ResultSet tables = leaky.getMetaData().getTables(null, null, "%", null);
    assertTrue(tables.next());
    Connection other = pool.getConnection();
    leaky.close();
    assertTrue(tables.isClosed());
    try (Statement cp = other.createStatement();
        ResultSet r = cp.executeQuery("pragma wal_checkpoint(TRUNCATE)")) {
      assertTrue(r.next());
      assertEquals(0, r.getInt(1));
    }
    other.close();
  }

  @Test
  void aTransactionBegunInSqlIsRolledBackAndTheConnectionNotPooled() throws Exception {
    Counting source = counting();
    PooledDataSource pool = new PooledDataSource(source, 4);
    try (Connection c = pool.getConnection();
        Statement st = c.createStatement()) {
      // getAutoCommit() stays true: only the database knows a transaction is open.
      st.execute("begin immediate");
      st.execute("insert into t values ('CANARY_POOL_BEGIN')");
      assertTrue(c.getAutoCommit());
    }
    assertTrue(source.opened.get(0).isClosed(), "the connection holding the lock is closed");
    assertEquals(0, pool.idleCount());
    // The write lock is gone and the insert rolled back: another writer gets in at once.
    try (Connection c = source.sqlite.getConnection();
        Statement st = c.createStatement()) {
      st.execute("insert into t values ('CANARY_POOL_AFTER')");
      assertEquals(1, rows(c));
    }
  }

  @Test
  void aConnectionWhoseSettingsWereChangedIsNotPooled() throws Exception {
    Counting source = counting();
    PooledDataSource pool = new PooledDataSource(source, 4);
    try (Connection c = pool.getConnection();
        Statement st = c.createStatement()) {
      st.execute("pragma query_only = 1");
    }
    assertEquals(0, pool.idleCount());
    try (Connection c = pool.getConnection();
        Statement st = c.createStatement()) {
      assertEquals(2, source.opened.size(), "a new connection, with the settings it opens with");
      st.execute("insert into t values ('CANARY_POOL_WRITABLE')");
    }
    assertEquals(1, pool.idleCount(), "a clean connection is pooled again");
  }

  @Test
  void aConnectionLeftWithATemporaryTableIsNotPooled() throws Exception {
    Counting source = counting();
    PooledDataSource pool = new PooledDataSource(source, 4);
    try (Connection c = pool.getConnection();
        Statement st = c.createStatement()) {
      // A temporary t would hide the book's t from the next user, and its rows could be read.
      st.execute("create temp table t (x text not null)");
      st.execute("insert into temp.t values ('CANARY_POOL_TEMP')");
    }
    assertEquals(0, pool.idleCount());
    try (Connection c = pool.getConnection()) {
      assertEquals(2, source.opened.size());
      assertEquals(0, rows(c), "the book's own t, not the earlier user's temporary one");
    }
  }

  @Test
  void aConnectionLeftWithAnAttachedDatabaseIsNotPooled() throws Exception {
    Counting source = counting();
    PooledDataSource pool = new PooledDataSource(source, 4);
    try (Connection c = pool.getConnection();
        Statement st = c.createStatement()) {
      st.execute("attach database '' as scratch");
    }
    assertEquals(0, pool.idleCount());
  }

  @Test
  void cancelAfterTheLeaseIsReturnedDoesNothingToTheNextUser() throws Exception {
    Counting source = counting();
    PooledDataSource pool = new PooledDataSource(source, 4);
    Connection first = pool.getConnection();
    Statement kept = first.createStatement();
    first.close();
    try (Connection next = pool.getConnection();
        Statement st = next.createStatement()) {
      kept.cancel();
      st.execute("insert into t values ('CANARY_POOL_CANCEL')");
      assertEquals(1, rows(next));
    }
  }

  @Test
  void aHandleCannotBeUsedAfterItsClose() throws Exception {
    PooledDataSource pool = new PooledDataSource(counting(), 4);
    Connection c = pool.getConnection();
    c.close();
    assertTrue(c.isClosed());
    assertFalse(c.isValid(1));
    assertThrows(SQLException.class, c::createStatement);
    // A second close is a no-op, and does not give the connection back twice.
    c.close();
    assertEquals(1, pool.idleCount());
    try (Connection d = pool.getConnection()) {
      assertNotSame(c, d);
      assertTrue(Proxy.isProxyClass(d.getClass()));
    }
  }

  @Test
  void nothingReachedThroughAHandleGivesTheRealConnection() throws Exception {
    PooledDataSource pool = new PooledDataSource(counting(), 4);
    try (Connection c = pool.getConnection()) {
      try (Statement st = c.createStatement();
          ResultSet rs = st.executeQuery("select count(*) from t")) {
        assertSame(c, st.getConnection());
        assertSame(st, rs.getStatement());
        // sqlite-jdbc's metadata is the result set or statement itself; it must not be reachable.
        assertFalse(rs.getMetaData() instanceof ResultSet);
        assertEquals(1, rs.getMetaData().getColumnCount());
      }
      try (var ps = c.prepareStatement("select count(*) from t where x = ?")) {
        assertSame(c, ps.getConnection());
        assertFalse(ps.getParameterMetaData() instanceof PreparedStatement);
        assertEquals(1, ps.getParameterMetaData().getParameterCount());
      }
      assertSame(c, c.getMetaData().getConnection());
      assertSame(c, c.unwrap(Connection.class));
      assertFalse(c.isWrapperFor(org.sqlite.SQLiteConnection.class));
      assertThrows(SQLException.class, () -> c.unwrap(org.sqlite.SQLiteConnection.class));
    }
  }

  @Test
  void anEarlierUserCannotTouchTheConnectionLentToTheNext() throws Exception {
    Counting source = counting();
    PooledDataSource pool = new PooledDataSource(source, 4);
    Connection first = pool.getConnection();
    Statement kept = first.createStatement();
    var meta = first.getMetaData();
    var columns = kept.executeQuery("select count(*) from t").getMetaData();
    var parameters = first.prepareStatement("select ?").getParameterMetaData();
    first.close();

    try (Connection next = pool.getConnection()) {
      assertEquals(1, source.opened.size(), "the same real connection is lent again");
      // Everything the first user kept is refused, so it cannot reach or close the real one.
      assertTrue(kept.isClosed());
      assertThrows(SQLException.class, kept::getConnection);
      assertThrows(SQLException.class, () -> kept.executeQuery("select 1"));
      assertThrows(SQLException.class, meta::getConnection);
      assertThrows(SQLException.class, columns::getColumnCount);
      assertThrows(SQLException.class, parameters::getParameterCount);
      kept.close();
      assertEquals(0, rows(next));
    }
  }

  @Test
  void closeReallyClosesIdleConnectionsAndThoseReturnedAfterIt() throws Exception {
    Counting source = counting();
    PooledDataSource pool = new PooledDataSource(source, 4);
    Connection inUse = pool.getConnection();
    pool.getConnection().close();
    assertEquals(2, source.open());

    pool.close();
    assertEquals(1, source.open());
    inUse.close();
    assertEquals(0, source.open());
    assertEquals(0, pool.idleCount());
  }

  @Test
  void jooqWorksThroughThePool() throws Exception {
    Counting source = counting();
    PooledDataSource pool = new PooledDataSource(source, 4);
    var dsl = DSL.using(pool, org.jooq.SQLDialect.SQLITE);
    dsl.transaction(cfg -> cfg.dsl().execute("insert into t values ('CANARY_POOL_TX')"));
    assertEquals(1, ((Number) dsl.fetchValue("select count(*) from t")).intValue());
    assertEquals(1, source.opened.size());
    assertEquals(1, pool.idleCount());
  }

  // ---- the book's use of the pool ----

  private static io.github.seud0nym.moneyredux.common.log.Log quietLog() {
    return io.github.seud0nym.moneyredux.common.log.Log.consoleOnly(
        new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
  }

  @Test
  void everyBookConnectionHasTheLargePageCache() throws Exception {
    try (Book book = Book.create(tmp.resolve("cache.db"), quietLog())) {
      for (int i = 0; i < 2; i++) {
        try (Connection c = book.connection();
            Statement st = c.createStatement();
            ResultSet rs = st.executeQuery("pragma cache_size")) {
          rs.next();
          assertEquals(-ConnectionFactory.BOOK_CACHE_KIB, rs.getInt(1));
        }
      }
    }
  }

  @Test
  void aClosedBookLeavesNoConnectionOpenSoItsSidecarsAreGone() throws Exception {
    Path file = tmp.resolve("sidecars.db");
    Book book = Book.create(file, quietLog());
    book.dsl().fetchValue("select count(*) from account");
    try (Connection c = book.connection()) {
      c.isValid(1);
    }
    book.close();
    // SQLite removes the WAL and its index when the last connection to the file closes.
    assertFalse(java.nio.file.Files.exists(file.resolveSibling(file.getFileName() + "-wal")));
    assertFalse(java.nio.file.Files.exists(file.resolveSibling(file.getFileName() + "-shm")));
  }
}
