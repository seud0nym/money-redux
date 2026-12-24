package io.github.seud0nym.moneyredux.server.book;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.seud0nym.moneyredux.common.log.Log;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.lang.ref.Reference;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteConnection;

/**
 * The driver claims the book's encryption relies on (docs/schema-design.md D18.1), proved on
 * synthetic data: an encrypted book in the SQLCipher 4 format with a raw data key, interop with
 * SQLCipher's own CLI both ways, no plain content in the book, its {@code -wal} or its {@code
 * -shm}, what {@code VACUUM INTO} does, which copy-with-a-new-key mechanism works, and {@code
 * temp_store = MEMORY} on every book connection, Flyway's included.
 *
 * <p>Most tests need sqlite-jdbc-crypt, the server's driver; on xerial's (the {@code sqlite-xerial}
 * CI job) they are skipped, and one test checks instead that an encrypted book refuses to open
 * rather than being written in plain form. The CLI tests are skipped where {@code sqlcipher} is not
 * installed, unless {@code MONEYREDUX_REQUIRE_SQLCIPHER_CLI=true} (CI's build job), where a missing
 * CLI fails.
 */
class BookEncryptionTest {

  private static final String CANARY_ROW = "CANARY_PAYEE_c1f0e2";
  private static final String CANARY_CLI = "CANARY_CLI_ROW_9b7d";
  private static final String CANARY_DIR = "CANARY_PERSON_3a6c";

  /** Synthetic data keys. */
  private static final byte[] KEY = new byte[ConnectionFactory.DATA_KEY_BYTES];

  private static final byte[] KEY2 = new byte[ConnectionFactory.DATA_KEY_BYTES];

  static {
    for (int i = 0; i < KEY.length; i++) {
      KEY[i] = (byte) (0xA0 + i);
      KEY2[i] = (byte) (0x11 * (i % 15) + 1);
    }
  }

  private static final String HEX = HexFormat.of().formatHex(KEY);
  private static final String HEX2 = HexFormat.of().formatHex(KEY2);

  /** A plain SQLite file starts with this; a SQLCipher file starts with its random salt. */
  private static final byte[] PLAIN_HEADER = "SQLite format 3\0".getBytes(UTF_8);

  /** SQLite's result code for a file that is not a database, which a wrong key gives. */
  private static final int SQLITE_NOTADB = 26;

  private static final boolean CIPHER = driverHasCipher();

  @TempDir Path tmp;

  private ByteArrayOutputStream out;
  private Log log;
  private Path file;

  @BeforeEach
  void setUp() throws Exception {
    out = new ByteArrayOutputStream();
    log = Log.consoleOnly(new PrintStream(out, true, UTF_8));
    file = Files.createDirectory(tmp.resolve(CANARY_DIR)).resolve("book.db");
  }

  // ---- opening with a data key ------------------------------------------------------------------

  @Test
  void theDriverHasTheCipherWhereTheBuildExpectsIt() {
    // Without this, a build that loaded a driver with no cipher would skip every proof below and
    // stay green. Maven sets the expectation: true by default, false in the sqlite-xerial profile.
    String expected = System.getProperty("moneyredux.expectCipher");
    assumeTrue(expected != null, "the expectation is set by the Maven build");
    assertEquals(Boolean.parseBoolean(expected), CIPHER, "the driver's cipher support");
  }

  @Test
  void anEncryptedBookIsNotPlainSqliteAndReopensWithItsKey() throws Exception {
    assumeTrue(CIPHER, "needs sqlite-jdbc-crypt");
    Book.create(file, KEY, log).close();

    assertFalse(isPlain(file));
    try (Book book = Book.open(file, KEY, log);
        Connection c = book.connection()) {
      assertEquals(1, queryInt(c, "select count(*) > 0 from flyway_schema_history"));
      assertEquals(ConnectionFactory.CIPHER, queryString(c, "pragma cipher"));
      assertEquals(4, queryInt(c, "pragma legacy"));
      assertEquals("wal", queryString(c, "pragma journal_mode"));
      // The key is set through the driver's config, never in the JDBC URL.
      assertFalse(c.getMetaData().getURL().contains(HEX));
    }
    assertNoSecretLogged();
  }

  @Test
  void aWrongKeyOrNoKeyFailsAsOpenFailedWithTheResultCodeOnly() {
    assumeTrue(CIPHER, "needs sqlite-jdbc-crypt");
    Book.create(file, KEY, log).close();

    BookException wrong = assertThrows(BookException.class, () -> Book.open(file, KEY2, log));
    assertEquals(BookException.Reason.OPEN_FAILED, wrong.reason());
    SQLException e = assertInstanceOf(SQLException.class, rootOf(wrong.original()));
    assertInstanceOf(ConnectionFactory.KeyedOpenException.class, e);
    assertNull(e.getMessage());
    assertNull(e.getCause());
    assertEquals(SQLITE_NOTADB, e.getErrorCode());

    BookException none = assertThrows(BookException.class, () -> Book.open(file, log));
    assertEquals(BookException.Reason.OPEN_FAILED, none.reason());
    assertNoSecretLogged();
  }

  @Test
  void aKeyThatIsNot32BytesIsRefusedWithoutTouchingTheFile() {
    BookException e = assertThrows(BookException.class, () -> Book.create(file, new byte[16], log));
    assertEquals(BookException.Reason.OPEN_FAILED, e.reason());
    assertFalse(Files.exists(file));
  }

  @Test
  void theDataKeyIsZeroedWhenTheBookCloses() throws Exception {
    assumeTrue(CIPHER, "needs sqlite-jdbc-crypt");
    byte[] mine = KEY.clone();
    Book book = Book.create(file, mine, log);
    Arrays.fill(mine, (byte) 0);
    // The book holds its own copy: zeroing the caller's does not affect it.
    try (Connection c = book.connection()) {
      assertEquals(ConnectionFactory.CIPHER, queryString(c, "pragma cipher"));
    }
    book.close();
    assertThrows(SQLException.class, book::connection);
  }

  @Test
  void theDataKeyIsZeroedEvenWhenTheCloseCannotCheckpoint() throws Exception {
    assumeTrue(CIPHER, "needs sqlite-jdbc-crypt");
    Book book = Book.create(file, KEY, log);
    try (Connection reader = book.connection()) {
      try (Statement st = reader.createStatement()) {
        st.execute("create table canary_hold (t text) strict");
        st.execute("insert into canary_hold values ('" + CANARY_ROW + "')");
      }
      // An open read transaction keeps wal_checkpoint(TRUNCATE) from finishing.
      reader.setAutoCommit(false);
      assertEquals(1, queryInt(reader, "select count(*) from canary_hold"));

      BookException e = assertThrows(BookException.class, book::close);
      assertEquals(BookException.Reason.CHECKPOINT_FAILED, e.reason());
      assertThrows(SQLException.class, book::connection, "the key is gone");
      book.close(); // already closed: nothing to retry without the key
      reader.rollback();
    }
    try (Book reopened = Book.open(file, KEY, log);
        Connection c = reopened.connection()) {
      assertEquals(1, queryInt(c, "select count(*) from canary_hold"), "the WAL is replayed");
    }
  }

  @Test
  void aPlainBookClosedForGoodKeepsNoConnectionWhenItCannotCheckpoint() throws Exception {
    Book book = Book.create(file, log);
    try (Connection reader = book.connection()) {
      try (Statement st = reader.createStatement()) {
        st.execute("create table canary_hold (t text) strict");
        st.execute("insert into canary_hold values ('" + CANARY_ROW + "')");
      }
      reader.setAutoCommit(false);
      assertEquals(1, queryInt(reader, "select count(*) from canary_hold"));

      BookException e = assertThrows(BookException.class, book::close);
      assertEquals(BookException.Reason.CHECKPOINT_FAILED, e.reason());
      book.connection().close(); // still open, so that the close can be tried again
      book.closeForGood();
      book.close(); // already closed: nothing to retry
      reader.rollback();
    }
    // SQLite deletes the log when the last connection closes, so none is left open.
    assertFalse(Files.exists(file.resolveSibling(file.getFileName() + "-wal")));
    try (Book reopened = Book.open(file, log);
        Connection c = reopened.connection()) {
      assertEquals(1, queryInt(c, "select count(*) from canary_hold"), "nothing is lost");
    }
  }

  @Test
  void theDriverHoldsNoKeyTextOnceAConnectionIsOpen() throws Exception {
    assumeTrue(CIPHER, "needs sqlite-jdbc-crypt");
    Book.create(file, KEY, log).close();

    DataSource pool = ConnectionFactory.forFile(file, false, KEY);
    try (Connection book = ((PooledDataSource) pool).source().getConnection();
        Connection readOnly = ConnectionFactory.readOnlyForFile(file, KEY).getConnection()) {
      assertDriverHoldsNoKeyText(book);
      assertDriverHoldsNoKeyText(readOnly);
      // Blanking the text does not touch the open connection's cipher.
      assertEquals(0, queryInt(book, "select count(*) from account"));
      assertEquals(0, queryInt(readOnly, "select count(*) from account"));
    }
    try (Connection check = ConnectionFactory.forCheck(file, KEY)) {
      assertDriverHoldsNoKeyText(check);
      assertEquals(0, queryInt(check, "select count(*) from account"));
    }
  }

  @Test
  void theFileCopyOfAnEncryptedBookKeepsTheCipherAndOpensWithTheSameKey() throws Exception {
    assumeTrue(CIPHER, "needs sqlite-jdbc-crypt");
    Path copy = file.resolveSibling("copy.db");
    try (Book book = Book.create(file, KEY, log)) {
      try (Connection c = book.connection();
          Statement st = c.createStatement()) {
        st.execute("create table canary_copy (t text) strict");
        st.execute("insert into canary_copy values ('" + CANARY_ROW + "')");
      }
      book.copyTo(copy);
    }
    byte[] head = Arrays.copyOf(Files.readAllBytes(copy), PLAIN_HEADER.length);
    assertFalse(Arrays.equals(PLAIN_HEADER, head), "the copy is not plain SQLite");
    assertFalse(rawContains(copy, CANARY_ROW), "no row in clear");
    try (Book opened = Book.open(copy, KEY, log);
        Connection c = opened.connection()) {
      assertEquals(1, queryInt(c, "select count(*) from canary_copy"));
    }
    assertThrows(BookException.class, () -> Book.open(copy, KEY2, log));
  }

  @Test
  void closingAnEncryptedBookClosesItsPooledConnections() throws Exception {
    assumeTrue(CIPHER, "needs sqlite-jdbc-crypt");
    Book book = Book.create(file, KEY, log);
    // Two connections used at once leave two idle in the pool once returned.
    try (Connection a = book.connection();
        Connection b = book.connection()) {
      assertEquals(0, queryInt(a, "select count(*) from account"));
      assertEquals(0, queryInt(b, "select count(*) from account"));
    }
    Connection held = book.connection();
    assertEquals(0, queryInt(held, "select count(*) from account"));

    book.close();
    assertThrows(SQLException.class, book::connection, "the key is gone");
    Path wal = file.resolveSibling(file.getFileName() + "-wal");
    assertTrue(Files.exists(wal), "the connection still in use keeps the WAL open");
    held.close();
    // SQLite removes the WAL when the last connection to the file closes: none is left open.
    assertFalse(Files.exists(wal));
    assertFalse(Files.exists(file.resolveSibling(file.getFileName() + "-shm")));
  }

  @Test
  void onADriverWithoutTheCipherAnEncryptedBookRefusesToBeMade() {
    assumeFalse(CIPHER, "only on a driver without the cipher (xerial's)");
    BookException e = assertThrows(BookException.class, () -> Book.create(file, KEY, log));
    assertEquals(BookException.Reason.OPEN_FAILED, e.reason());
    assertInstanceOf(SQLFeatureNotSupportedException.class, rootOf(e.original()));
    assertFalse(Files.exists(file));
  }

  // ---- temp_store ------------------------------------------------------------------------------

  @Test
  void everyBookConnectionKeepsTemporaryStorageInMemory() throws Exception {
    try (Book book = Book.create(file, log);
        Connection c = book.connection()) {
      assertEquals(2, queryInt(c, "pragma temp_store"));
    }
    try (Connection c = ConnectionFactory.readOnlyForFile(file).getConnection()) {
      assertEquals(2, queryInt(c, "pragma temp_store"));
    }
    try (Connection c = ConnectionFactory.inMemory()) {
      assertEquals(2, queryInt(c, "pragma temp_store"));
    }
    if (CIPHER) {
      Path encrypted = file.resolveSibling("encrypted.db");
      try (Book book = Book.create(encrypted, KEY, log);
          Connection c = book.connection()) {
        assertEquals(2, queryInt(c, "pragma temp_store"));
      }
      try (Connection c = ConnectionFactory.readOnlyForFile(encrypted, KEY).getConnection()) {
        assertEquals(2, queryInt(c, "pragma temp_store"));
      }
    }
  }

  @Test
  void flywayMigratesOnAConnectionThatKeepsTemporaryStorageInMemory() throws Exception {
    String migrations = "classpath:db-temp-store";
    try (Book book = Book.create(file, null, log, migrations);
        Connection c = book.connection()) {
      assertEquals(2, queryInt(c, "select v from probe_temp_store"));
    }
    if (CIPHER) {
      try (Book book = Book.create(file.resolveSibling("encrypted.db"), KEY, log, migrations);
          Connection c = book.connection()) {
        assertEquals(2, queryInt(c, "select v from probe_temp_store"));
      }
    }
  }

  // ---- what is on the disk
  // -----------------------------------------------------------------------

  @Test
  void aCanaryWrittenToAnEncryptedBookIsNotInItsFileItsWalOrItsShm() throws Exception {
    assumeTrue(CIPHER, "needs sqlite-jdbc-crypt");
    try (Book book = Book.create(file, KEY, log);
        // Held open so the write stays in the WAL: the last connection to close checkpoints it.
        Connection holder = book.connection()) {
      writeCanary(book);
      Path wal = sidecar(file, "-wal");
      Path shm = sidecar(file, "-shm");
      assertTrue(Files.size(wal) > 0, "the write is in the WAL");
      assertTrue(Files.exists(shm));
      assertFalse(rawContains(file, CANARY_ROW), "book");
      assertFalse(rawContains(wal, CANARY_ROW), "-wal");
      // On Windows SQLite holds byte-range locks on the -shm while the book is open, so it
      // cannot be read here; the Linux jobs check it.
      if (!System.getProperty("os.name", "").startsWith("Windows")) {
        assertFalse(rawContains(shm, CANARY_ROW), "-shm");
      }
      assertEquals(1, queryInt(holder, "select count(*) from canary_probe"));
    }
  }

  @Test
  void theCanaryCheckFindsTheCanaryInAPlainBooksWal() throws Exception {
    // The control for the test above: the same steps on a plain book do show the canary.
    try (Book book = Book.create(file, log);
        Connection holder = book.connection()) {
      writeCanary(book);
      assertTrue(rawContains(sidecar(file, "-wal"), CANARY_ROW));
      assertEquals(1, queryInt(holder, "select count(*) from canary_probe"));
    }
  }

  // ---- SQLCipher's CLI
  // ---------------------------------------------------------------------------

  @Test
  void theHexFormOfTheKeyOpensTheBookInSqlcipherCli() throws Exception {
    assumeTrue(CIPHER, "needs sqlite-jdbc-crypt");
    requireSqlcipherCli();
    try (Book book = Book.create(file, KEY, log)) {
      writeCanary(book);
    }
    String shown = sqlcipher(file, keyPragma(HEX) + "SELECT x FROM canary_probe;\n");
    assertTrue(shown.contains(CANARY_ROW), "the CLI read the book with the hex key");
    String wrong = sqlcipher(file, keyPragma(HEX2) + "SELECT x FROM canary_probe;\n");
    assertFalse(wrong.contains(CANARY_ROW));
  }

  @Test
  void aFileWrittenBySqlcipherCliOpensInTheApp() throws Exception {
    assumeTrue(CIPHER, "needs sqlite-jdbc-crypt");
    requireSqlcipherCli();
    Path cli = file.resolveSibling("cli.db");
    sqlcipher(
        cli,
        keyPragma(HEX)
            + "CREATE TABLE canary_probe (x TEXT);\n"
            + "INSERT INTO canary_probe VALUES ('"
            + CANARY_CLI
            + "');\n");
    assertFalse(isPlain(cli));
    try (Connection c = ConnectionFactory.readOnlyForFile(cli, KEY).getConnection()) {
      assertEquals(CANARY_CLI, queryString(c, "select x from canary_probe"));
    }
  }

  // ---- copies ----------------------------------------------------------------------------------

  @Test
  void vacuumIntoWritesACopyThatOpensWithTheSameKeyAndTheSameSalt() throws Exception {
    assumeTrue(CIPHER, "needs sqlite-jdbc-crypt");
    Path copy = file.resolveSibling("copy.db");
    try (Book book = Book.create(file, KEY, log)) {
      writeCanary(book);
      try (Connection c = book.connection();
          Statement st = c.createStatement()) {
        st.execute("vacuum into " + literal(copy.toString()));
      }
    }
    assertFalse(isPlain(copy));
    assertFalse(rawContains(copy, CANARY_ROW));
    try (Connection c = ConnectionFactory.readOnlyForFile(copy, KEY).getConnection()) {
      assertEquals(CANARY_ROW, queryString(c, "select x from canary_probe"));
      assertEquals("delete", queryString(c, "pragma journal_mode"));
    }
    // Recorded in D18.1: the copy keeps the source's SQLCipher salt (the file's first 16 bytes).
    assertArrayEquals(firstBytes(file, 16), firstBytes(copy, 16));
  }

  @Test
  void sqlcipherExportIsNotOffered() throws Exception {
    assumeTrue(CIPHER, "needs sqlite-jdbc-crypt");
    try (Book book = Book.create(file, KEY, log);
        Connection c = book.connection();
        Statement st = c.createStatement()) {
      assertThrows(SQLException.class, () -> st.execute("select sqlcipher_export('main')"));
    }
  }

  @Test
  void vacuumIntoWithUriParametersCopiesWithANewKeyInRollbackJournalMode() throws Exception {
    assumeTrue(CIPHER, "needs sqlite-jdbc-crypt");
    Path rekeyed = file.resolveSibling("rekeyed.db");
    try (Book book = Book.create(file, KEY, log)) {
      writeCanary(book);
    }
    // Through a read-only connection to the closed book, as D18.6 step 3 makes the copy.
    try (Connection c = ConnectionFactory.readOnlyForFile(file, KEY).getConnection()) {
      vacuumInto(c, rekeyed, "cipher=sqlcipher&legacy=4&key=x%27" + HEX2 + "%27");
    }
    assertFalse(isPlain(rekeyed));
    assertFalse(rawContains(rekeyed, CANARY_ROW));
    try (Connection c = ConnectionFactory.readOnlyForFile(rekeyed, KEY2).getConnection()) {
      assertEquals(CANARY_ROW, queryString(c, "select x from canary_probe"));
      assertEquals("delete", queryString(c, "pragma journal_mode"));
    }
    SQLException old =
        assertThrows(
            SQLException.class,
            () -> ConnectionFactory.readOnlyForFile(rekeyed, KEY).getConnection().close());
    assertEquals(SQLITE_NOTADB, old.getErrorCode());
    assertFalse(Files.exists(sidecar(rekeyed, "-wal")));
  }

  @Test
  void vacuumIntoWithUriParametersEncryptsAPlainBooksCopy() throws Exception {
    assumeTrue(CIPHER, "needs sqlite-jdbc-crypt");
    Path encrypted = file.resolveSibling("encrypted.db");
    try (Book book = Book.create(file, log)) {
      writeCanary(book);
      vacuumInto(book, encrypted, "cipher=sqlcipher&legacy=4&key=x%27" + HEX + "%27");
    }
    assertFalse(isPlain(encrypted));
    assertFalse(rawContains(encrypted, CANARY_ROW));
    try (Book book = Book.open(encrypted, KEY, log);
        Connection c = book.connection()) {
      assertEquals(CANARY_ROW, queryString(c, "select x from canary_probe"));
    }
  }

  @Test
  void vacuumIntoWithAnEmptyKeyWritesAPlainCopy() throws Exception {
    assumeTrue(CIPHER, "needs sqlite-jdbc-crypt");
    Path plain = file.resolveSibling("plain.db");
    try (Book book = Book.create(file, KEY, log)) {
      writeCanary(book);
      vacuumInto(book, plain, "key=");
    }
    assertTrue(isPlain(plain));
    try (Book book = Book.open(plain, log);
        Connection c = book.connection()) {
      assertEquals(CANARY_ROW, queryString(c, "select x from canary_probe"));
    }
  }

  // ---- helpers ---------------------------------------------------------------------------------

  private static boolean driverHasCipher() {
    try (Connection c = ConnectionFactory.inMemory()) {
      return ConnectionFactory.cipherOf(c) != null;
    } catch (SQLException e) {
      throw new IllegalStateException("cannot ask the driver for its cipher", e);
    }
  }

  /** No {@code String} reachable from the driver's connection has the key's hex text. */
  private static void assertDriverHoldsNoKeyText(Connection c) throws Exception {
    assertInstanceOf(SQLiteConnection.class, c, "the driver's own connection, not a wrapper");
    List<String> held = stringsHeldBy(c);
    // The search does reach the driver's settings: the cipher's name is among them.
    assertTrue(held.contains(ConnectionFactory.CIPHER), "the driver's config was searched");
    assertFalse(
        held.stream().anyMatch(s -> s.toLowerCase(Locale.ROOT).contains(HEX)),
        "the driver holds the key's text");
  }

  /** Every string reachable from {@code root} through the driver's objects and collections. */
  private static List<String> stringsHeldBy(Object root) throws IllegalAccessException {
    List<String> strings = new ArrayList<>();
    Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    Deque<Object> todo = new ArrayDeque<>();
    todo.add(root);
    while (!todo.isEmpty()) {
      Object o = todo.remove();
      if (!seen.add(o)) {
        continue;
      }
      switch (o) {
        case String s -> strings.add(s);
        case Map<?, ?> m -> {
          addAllPresent(todo, m.keySet());
          addAllPresent(todo, m.values());
        }
        case Collection<?> values -> addAllPresent(todo, values);
        case Object[] values -> addAllPresent(todo, Arrays.asList(values));
        case Reference<?> r -> addAllPresent(todo, Collections.singletonList(r.get()));
        default -> {
          if (!o.getClass().getName().startsWith("org.sqlite.")) {
            continue;
          }
          for (Class<?> k = o.getClass(); k != Object.class; k = k.getSuperclass()) {
            for (Field f : k.getDeclaredFields()) {
              if (!f.getType().isPrimitive() && k.getName().startsWith("org.sqlite.")) {
                f.setAccessible(true);
                addAllPresent(todo, Collections.singletonList(f.get(o)));
              }
            }
          }
        }
      }
    }
    return strings;
  }

  private static void addAllPresent(Deque<Object> todo, Collection<?> values) {
    for (Object value : values) {
      if (value != null) {
        todo.add(value);
      }
    }
  }

  private void assertNoSecretLogged() {
    String logged = out.toString(UTF_8);
    assertFalse(logged.contains(HEX));
    assertFalse(logged.contains(HEX2));
    assertFalse(logged.contains(CANARY_DIR));
    assertFalse(logged.contains(CANARY_ROW));
  }

  private static void writeCanary(Book book) throws SQLException {
    try (Connection c = book.connection();
        Statement st = c.createStatement()) {
      st.execute("create table canary_probe (x text not null) strict");
      st.execute("insert into canary_probe values ('" + CANARY_ROW + "')");
    }
  }

  private static void vacuumInto(Book book, Path target, String query) throws SQLException {
    try (Connection c = book.connection()) {
      vacuumInto(c, target, query);
    }
  }

  private static void vacuumInto(Connection c, Path target, String query) throws SQLException {
    // A URI filename: the path percent-encoded, as file:///... on every OS.
    String uri = "file://" + target.toAbsolutePath().toUri().getRawPath() + "?" + query;
    try (Statement st = c.createStatement()) {
      st.execute("vacuum into " + literal(uri));
    }
  }

  private static String literal(String s) {
    return "'" + s.replace("'", "''") + "'";
  }

  private static Throwable rootOf(Throwable t) {
    Throwable c = t;
    while (c.getCause() != null && c.getCause() != c) {
      c = c.getCause();
    }
    return c;
  }

  private static Path sidecar(Path book, String suffix) {
    return book.resolveSibling(book.getFileName() + suffix);
  }

  private static boolean isPlain(Path f) throws IOException {
    return Arrays.equals(firstBytes(f, PLAIN_HEADER.length), PLAIN_HEADER);
  }

  private static byte[] firstBytes(Path f, int n) throws IOException {
    return Arrays.copyOf(Files.readAllBytes(f), n);
  }

  private static boolean rawContains(Path f, String canary) throws IOException {
    byte[] haystack = Files.readAllBytes(f);
    byte[] needle = canary.getBytes(UTF_8);
    outer:
    for (int i = 0; i + needle.length <= haystack.length; i++) {
      for (int j = 0; j < needle.length; j++) {
        if (haystack[i + j] != needle[j]) {
          continue outer;
        }
      }
      return true;
    }
    return false;
  }

  private static int queryInt(Connection c, String sql) throws SQLException {
    try (Statement st = c.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      assertTrue(rs.next());
      return rs.getInt(1);
    }
  }

  private static String queryString(Connection c, String sql) throws SQLException {
    try (Statement st = c.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      assertTrue(rs.next());
      return rs.getString(1);
    }
  }

  private static String keyPragma(String hex) {
    return "PRAGMA key = \"x'" + hex + "'\";\n";
  }

  private static void requireSqlcipherCli() {
    boolean available;
    try {
      Process p = new ProcessBuilder("sqlcipher", "-version").redirectErrorStream(true).start();
      p.getInputStream().readAllBytes();
      available = p.waitFor(30, TimeUnit.SECONDS) && p.exitValue() == 0;
    } catch (IOException e) {
      available = false;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      available = false;
    }
    if (!available && "true".equals(System.getenv("MONEYREDUX_REQUIRE_SQLCIPHER_CLI"))) {
      fail("sqlcipher CLI is required here (MONEYREDUX_REQUIRE_SQLCIPHER_CLI) but not found");
    }
    assumeTrue(available, "sqlcipher CLI not installed");
  }

  /** Runs SQLCipher's CLI on a file with a script on stdin (never the key on the command line). */
  private static String sqlcipher(Path db, String script) throws Exception {
    Process p =
        new ProcessBuilder("sqlcipher", "-batch", db.toString()).redirectErrorStream(true).start();
    try (OutputStream in = p.getOutputStream()) {
      in.write(script.getBytes(UTF_8));
    }
    String output = new String(p.getInputStream().readAllBytes(), UTF_8);
    assertTrue(p.waitFor(60, TimeUnit.SECONDS), "sqlcipher finished");
    return output;
  }
}
