package io.github.seud0nym.moneyredux.server.book;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Rekey.Recovery;
import io.github.seud0nym.moneyredux.server.book.Rekey.Step;
import io.github.seud0nym.moneyredux.server.book.RekeyException.Reason;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Encrypting a plain book, rotating the data key and removing encryption by copy, verify and swap,
 * and the crash recovery after every step (docs/schema-design.md D18.2, D18.6; issue #274). Written
 * from the acceptance criteria before the feature. Synthetic data, canary strings; the cheap
 * Argon2id profile keeps the library tests fast.
 */
class RekeyTest {

  private static final String CANARY_DIR = "CANARY_PERSON_REKEY_5b7e";
  private static final String CANARY_BOOK = "CANARY_PERSON_book_5b7e.db";
  private static final String CANARY_ROW = "CANARY_PAYEE_ROW_3c91d4";
  private static final String CANARY_NOTE = "CANARY_NOTE_BODY_a82f60";
  private static final String CANARY_PASSWORD = "CANARY_PASSWORD_77aa";
  private static final String CANARY_NEW_PASSWORD = "CANARY_NEW_PASSWORD_19cf";
  private static final PasswordKey.Params CHEAP = new PasswordKey.Params(64, 1, 1);
  private static final byte[] PASSWORD = CANARY_PASSWORD.getBytes(UTF_8);
  private static final byte[] NEW_PASSWORD = CANARY_NEW_PASSWORD.getBytes(UTF_8);

  @TempDir Path tmp;

  private ByteArrayOutputStream out;
  private ByteArrayOutputStream console;
  private PrintStream realOut;
  private PrintStream realErr;
  private Log log;
  private Path file;

  /** Every exception text seen by {@link #attempt}. */
  private final List<String> thrown = new ArrayList<>();

  @BeforeEach
  void setUp() throws IOException {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    out = new ByteArrayOutputStream();
    console = new ByteArrayOutputStream();
    realOut = System.out;
    realErr = System.err;
    System.setOut(new PrintStream(console, true, UTF_8));
    System.setErr(new PrintStream(console, true, UTF_8));
    log = Log.consoleOnly(new PrintStream(out, true, UTF_8));
    file = Files.createDirectory(tmp.resolve(CANARY_DIR)).resolve(CANARY_BOOK);
  }

  @AfterEach
  void restoreConsole() {
    if (realOut != null) {
      System.setOut(realOut);
      System.setErr(realErr);
    }
  }

  // ---- fixtures --------------------------------------------------------------------------------

  private static void exec(Connection c, String sql) throws SQLException {
    try (Statement st = c.createStatement()) {
      st.execute(sql);
    }
  }

  /** Synthetic rows: a payee, and a table of canary notes. */
  private static void addCanaryRows(Book book) {
    try (Connection c = book.connection()) {
      exec(c, "create table canary_note (id integer primary key, body text not null) strict");
      for (int i = 0; i < 5; i++) {
        exec(c, "insert into canary_note (body) values ('" + CANARY_NOTE + "_" + i + "')");
      }
      try (PreparedStatement ps =
          c.prepareStatement("insert into payee (uid, name) values (?, ?)")) {
        ps.setString(1, Uid.next());
        ps.setString(2, CANARY_ROW);
        ps.executeUpdate();
      }
    } catch (SQLException e) {
      throw new IllegalStateException("cannot add the canary rows", e);
    }
  }

  /** A closed plain book with the base set-up and canary rows. */
  private void makePlain(Path at) {
    try (Book b = Book.create(at, log)) {
      BookSetup.create(b.dsl(), "CANARY_BOOK_NAME_5b7e", "AUD", "en");
      addCanaryRows(b);
    }
  }

  /** A closed encrypted book with canary rows and a key file whose password wrap is PASSWORD. */
  private byte[] makeEncrypted(Path at) {
    byte[] key = BookUnlock.newDataKey();
    try (Book b = Book.create(at, key, log)) {
      BookSetup.create(b.dsl(), "CANARY_BOOK_NAME_5b7e", "AUD", "en");
      addCanaryRows(b);
    }
    KeyFile.create(key, PASSWORD, CHEAP).writeFirst(at, log);
    return key;
  }

  private static KeyFile keysFor(byte[] key, byte[] password) {
    return KeyFile.create(key, password, CHEAP);
  }

  /** The row count of every table, by name. */
  private static Map<String, Long> counts(Book book) {
    Map<String, Long> counts = new TreeMap<>();
    try (Connection c = book.connection();
        Statement st = c.createStatement();
        ResultSet rs =
            st.executeQuery(
                "select name from sqlite_master where type = 'table' and name not like"
                    + " 'sqlite_%'")) {
      List<String> names = new ArrayList<>();
      while (rs.next()) {
        names.add(rs.getString(1));
      }
      for (String name : names) {
        try (ResultSet n = st.executeQuery("select count(*) from \"" + name + "\"")) {
          n.next();
          counts.put(name, n.getLong(1));
        }
      }
    } catch (SQLException e) {
      throw new IllegalStateException("cannot count the rows", e);
    }
    return counts;
  }

  private Map<String, Long> countsPlain(Path at) {
    try (Book b = Book.open(at, log)) {
      return counts(b);
    }
  }

  private Map<String, Long> countsWithKey(Path at, byte[] key) {
    try (Book b = Book.open(at, key, log)) {
      return counts(b);
    }
  }

  private Map<String, Long> countsWithPassword(Path at, byte[] password) {
    try (Book b = BookUnlock.withPassword(at, password, log)) {
      return counts(b);
    }
  }

  private static byte[] bytes(Path p) throws IOException {
    return Files.readAllBytes(p);
  }

  private static Path sibling(Path book, String suffix) {
    return book.resolveSibling(book.getFileName() + suffix);
  }

  private static int indexOf(byte[] hay, byte[] needle) {
    outer:
    for (int i = 0; i + needle.length <= hay.length; i++) {
      for (int j = 0; j < needle.length; j++) {
        if (hay[i + j] != needle[j]) {
          continue outer;
        }
      }
      return i;
    }
    return -1;
  }

  private static void assertNoRekeyResidue(Path book) throws IOException {
    for (String suffix : new String[] {".rekey", ".rekey-wal", ".rekey-shm", ".rekey-journal"}) {
      assertFalse(Files.exists(sibling(book, suffix)), "left behind: " + suffix);
    }
    assertFalse(Files.exists(Rekey.newKeyFilePathFor(book)), "left behind: .keys.new");
    Path wal = sibling(book, "-wal");
    assertTrue(!Files.exists(wal) || Files.size(wal) == 0, "a non-empty -wal is left");
  }

  private static boolean isPlainOnDisk(Path book) throws IOException {
    byte[] head = new byte[16];
    try (var in = Files.newInputStream(book)) {
      in.readNBytes(head, 0, 16);
    }
    return Arrays.equals(head, "SQLite format 3\0".getBytes(UTF_8));
  }

  /** Runs an action that must throw a {@link RekeyException}; keeps its text for the leak check. */
  private RekeyException attempt(Runnable action) {
    try {
      action.run();
    } catch (RekeyException e) {
      record(e);
      return e;
    } catch (RuntimeException e) {
      record(e);
      throw e;
    }
    return fail("the re-key did not fail");
  }

  private void record(Throwable e) {
    thrown.add(String.valueOf(e));
    thrown.add(String.valueOf(e.getMessage()));
    thrown.add(String.valueOf(e.getCause()));
    for (Throwable s : e.getSuppressed()) {
      thrown.add(String.valueOf(s));
    }
    StringWriter trace = new StringWriter();
    e.printStackTrace(new PrintWriter(trace));
    thrown.add(trace.toString());
  }

  private static final Set<Reason> BEFORE_REPLACE =
      Set.of(Reason.COPY_FAILED, Reason.VERIFY_FAILED, Reason.SWAP_FAILED);

  /** Everything that must be unchanged by a failure before the book's rename. */
  private record Snapshot(byte[] book, byte[] keys) {
    static Snapshot of(Path book) throws IOException {
      Path keyFile = KeyFile.pathFor(book);
      return new Snapshot(bytes(book), Files.exists(keyFile) ? bytes(keyFile) : null);
    }

    void assertUnchanged(Path book) throws IOException {
      assertArrayEquals(this.book, bytes(book), "the old book changed");
      Path keyFile = KeyFile.pathFor(book);
      if (keys == null) {
        assertFalse(Files.exists(keyFile), "a key file appeared");
      } else {
        assertArrayEquals(keys, bytes(keyFile), "the old key file changed");
      }
    }
  }

  private void assertFailedCleanly(RekeyException e, Snapshot before, Path book)
      throws IOException {
    assertFalse(e.bookReplaced());
    assertTrue(BEFORE_REPLACE.contains(e.reason()) || e.reason() == Reason.ACCOUNT_KEY_UNSUPPORTED);
    before.assertUnchanged(book);
    assertFalse(Files.exists(Rekey.copyPathFor(book)), "the copy is not deleted");
    assertFalse(Files.exists(Rekey.newKeyFilePathFor(book)), ".keys.new is left");
  }

  // ---- the three operations --------------------------------------------------------------------

  @Test
  void aKeyFileIsPendingOnlyOnceTheBookWasReplaced() throws Exception {
    Path file = tmp.resolve("pending.sqlite");
    Files.write(file, new byte[] {1});
    Path keysNew = Rekey.newKeyFilePathFor(file);
    Path copy = Rekey.copyPathFor(file);
    assertFalse(Rekey.keyFilePending(file), "no .keys.new");

    Files.write(keysNew, new byte[] {2});
    assertTrue(Rekey.keyFilePending(file), "the copy took the book's name");

    Files.write(copy, new byte[] {1});
    assertFalse(Rekey.keyFilePending(file), "the copy is still its own file");

    Files.delete(copy);
    Files.createLink(copy, file);
    assertTrue(Rekey.keyFilePending(file), "the copy is a second name for the book");
  }

  @Test
  void encryptMakesTheBookEncryptedAndItOpensWithTheNewKeyAndThePassword() throws Exception {
    makePlain(file);
    Map<String, Long> before = countsPlain(file);
    assertEquals(5L, before.get("canary_note"));
    byte[] newKey = BookUnlock.newDataKey();

    Rekey.encrypt(file, newKey, keysFor(newKey, PASSWORD), log);

    assertTrue(Book.encryptedOnDisk(file));
    assertTrue(Book.keyOpens(file, newKey));
    assertEquals(before, countsWithKey(file, newKey));
    assertEquals(before, countsWithPassword(file, PASSWORD));
    assertTrue(Files.isRegularFile(KeyFile.pathFor(file)));
    assertArrayEquals(newKey, KeyFile.read(file, log).unwrap(KeyFile.PASSWORD, PASSWORD));
    assertNoRekeyResidue(file);
  }

  @Test
  void encryptLeavesNoCanaryTextInTheBookFile() throws Exception {
    makePlain(file);
    assertTrue(indexOf(bytes(file), CANARY_NOTE.getBytes(UTF_8)) >= 0, "the fixture holds it");
    byte[] newKey = BookUnlock.newDataKey();

    Rekey.encrypt(file, newKey, keysFor(newKey, PASSWORD), log);

    byte[] raw = bytes(file);
    assertEquals(-1, indexOf(raw, CANARY_NOTE.getBytes(UTF_8)));
    assertEquals(-1, indexOf(raw, CANARY_ROW.getBytes(UTF_8)));
    assertEquals(-1, indexOf(raw, "CANARY_BOOK_NAME_5b7e".getBytes(UTF_8)));
    assertFalse(isPlainOnDisk(file));
    assertNoRekeyResidue(file);
  }

  @Test
  void rotateOpensWithTheNewKeyAndNotTheOldAndTheKeyFileHoldsTheNewWraps() throws Exception {
    byte[] oldKey = makeEncrypted(file);
    Map<String, Long> before = countsWithKey(file, oldKey);
    byte[] newKey = BookUnlock.newDataKey();
    KeyFile newKeys = keysFor(newKey, NEW_PASSWORD);

    Rekey.rotate(file, oldKey, newKey, newKeys, log);

    assertTrue(Book.keyOpens(file, newKey));
    assertFalse(Book.keyOpens(file, oldKey));
    assertEquals(before, countsWithKey(file, newKey));
    assertEquals(before, countsWithPassword(file, NEW_PASSWORD));
    BookKeyException refused =
        assertThrows(
            BookKeyException.class,
            () -> BookUnlock.withRecoveryKey(file, new String(RecoveryKey.format(oldKey)), log));
    assertEquals(BookKeyException.Reason.UNLOCK_FAILED, refused.reason());
    // The key file is the new one: the old password no longer unwraps anything.
    KeyFile onDisk = KeyFile.read(file, log);
    assertArrayEquals(newKey, onDisk.unwrap(KeyFile.PASSWORD, NEW_PASSWORD));
    assertArrayEquals(newKeys.fileKeyId(), onDisk.fileKeyId());
    assertThrows(BookKeyException.class, () -> onDisk.unwrap(KeyFile.PASSWORD, PASSWORD));
    assertNoRekeyResidue(file);
  }

  @Test
  void decryptMakesThePlainBookDeletesTheKeyFileAndOpensWithoutAKey() throws Exception {
    byte[] key = makeEncrypted(file);
    Map<String, Long> before = countsWithKey(file, key);

    Rekey.decrypt(file, key, log);

    assertFalse(Book.encryptedOnDisk(file));
    assertTrue(isPlainOnDisk(file));
    assertFalse(Files.exists(KeyFile.pathFor(file)), "the key file is deleted");
    assertEquals(before, countsPlain(file));
    assertTrue(indexOf(bytes(file), CANARY_NOTE.getBytes(UTF_8)) >= 0, "the data is plain now");
    assertNoRekeyResidue(file);
  }

  @Test
  void theFinalBookIsOwnerOnlyAfterEncryptRotateAndDecrypt() throws Exception {
    assumeTrue(file.getFileSystem().supportedFileAttributeViews().contains("posix"), "needs POSIX");
    var ownerOnly = PosixFilePermissions.fromString("rw-------");
    makePlain(file);
    byte[] k1 = BookUnlock.newDataKey();
    Rekey.encrypt(file, k1, keysFor(k1, PASSWORD), log);
    assertEquals(ownerOnly, Files.getPosixFilePermissions(file), "after encrypt");
    byte[] k2 = BookUnlock.newDataKey();
    Rekey.rotate(file, k1, k2, keysFor(k2, PASSWORD), log);
    assertEquals(ownerOnly, Files.getPosixFilePermissions(file), "after rotate");
    Rekey.decrypt(file, k2, log);
    assertEquals(ownerOnly, Files.getPosixFilePermissions(file), "after decrypt");
  }

  @Test
  void aFreshBookWithNoCanaryRowsEncryptsWithEveryRowCountEqual() throws Exception {
    // The edge: only the schema's own rows, no canary table.
    try (Book b = Book.create(file, log)) {
      assertNotEquals(0, counts(b).size());
    }
    Map<String, Long> before = countsPlain(file);
    byte[] key = BookUnlock.newDataKey();
    Rekey.encrypt(file, key, keysFor(key, PASSWORD), log);
    assertEquals(before, countsWithKey(file, key));
  }

  // ---- book_key_wrap (D11's account-number wraps, D18.2) ---------------------------------------

  private void addBookKeyWrap(Path book, byte[] key, boolean withRow) throws Exception {
    try (Book b = key == null ? Book.open(book, log) : Book.open(book, key, log);
        Connection c = b.connection()) {
      exec(
          c,
          "create table book_key_wrap (id integer primary key, holder text not null, wrapped blob"
              + " not null) strict");
      if (withRow) {
        exec(c, "insert into book_key_wrap (holder, wrapped) values ('book', x'00112233')");
      }
    }
  }

  @Test
  void aBookHoldingAnAccountKeyWrapFailsAccountKeyUnsupportedAndNothingChanges() throws Exception {
    makePlain(file);
    addBookKeyWrap(file, null, true);
    Snapshot before = Snapshot.of(file);
    byte[] newKey = BookUnlock.newDataKey();

    RekeyException e = attempt(() -> Rekey.encrypt(file, newKey, keysFor(newKey, PASSWORD), log));

    assertEquals(Reason.ACCOUNT_KEY_UNSUPPORTED, e.reason());
    assertFailedCleanly(e, before, file);
    assertFalse(Book.encryptedOnDisk(file));
  }

  @Test
  void anEncryptedBookHoldingAnAccountKeyWrapFailsRotateAndDecryptUnchanged() throws Exception {
    byte[] key = makeEncrypted(file);
    addBookKeyWrap(file, key, true);
    Snapshot before = Snapshot.of(file);
    byte[] newKey = BookUnlock.newDataKey();

    RekeyException rotate =
        attempt(() -> Rekey.rotate(file, key, newKey, keysFor(newKey, PASSWORD), log));
    assertEquals(Reason.ACCOUNT_KEY_UNSUPPORTED, rotate.reason());
    assertFailedCleanly(rotate, before, file);

    RekeyException decrypt = attempt(() -> Rekey.decrypt(file, key, log));
    assertEquals(Reason.ACCOUNT_KEY_UNSUPPORTED, decrypt.reason());
    assertFailedCleanly(decrypt, before, file);
  }

  @Test
  void aBookWithAnEmptyAccountKeyWrapTableIsEncryptedAndTheTableStaysEmpty() throws Exception {
    makePlain(file);
    addBookKeyWrap(file, null, false);
    byte[] newKey = BookUnlock.newDataKey();

    Rekey.encrypt(file, newKey, keysFor(newKey, PASSWORD), log);

    Map<String, Long> after = countsWithKey(file, newKey);
    assertEquals(0L, after.get("book_key_wrap"));
    assertTrue(Book.keyOpens(file, newKey));
  }

  // ---- failures before the swap ----------------------------------------------------------------

  @Test
  void rekeyRefusesASymlinkWithoutReplacingItOrChangingItsTarget() throws Exception {
    assumeTrue(file.getFileSystem().supportedFileAttributeViews().contains("posix"), "needs POSIX");
    makePlain(file);
    Path link = file.resolveSibling("link.db");
    Files.createSymbolicLink(link, file.getFileName());
    Snapshot before = Snapshot.of(file);
    byte[] newKey = BookUnlock.newDataKey();

    assertEquals(
        Reason.COPY_FAILED,
        attempt(() -> Rekey.encrypt(link, newKey, keysFor(newKey, PASSWORD), log)).reason());
    assertTrue(Files.isSymbolicLink(link));
    before.assertUnchanged(file);
    assertNoRekeyResidue(link);
  }

  @Test
  void unfinishedRollbackKeepsTheMarkerOnFailureAndOnRetry() throws Exception {
    makePlain(file);
    Snapshot before = Snapshot.of(file);
    byte[] newKey = BookUnlock.newDataKey();
    KeyFile keys = keysFor(newKey, PASSWORD);
    Path copy = Rekey.copyPathFor(file);
    Path keysNew = Rekey.newKeyFilePathFor(file);
    Path entry = keysNew.resolve("blocks-deletion");

    RekeyException failure =
        attempt(
            () ->
                Rekey.run(
                    file,
                    null,
                    newKey,
                    keys,
                    log,
                    step -> {
                      if (step == Step.VERIFIED) {
                        assertDoesNotThrow(
                            () -> {
                              Files.createDirectory(keysNew);
                              Files.createFile(entry);
                            });
                      }
                    }));
    assertEquals(Reason.SWAP_FAILED, failure.reason());
    assertTrue(Files.exists(copy));

    assertEquals(Recovery.NOTHING, Rekey.recover(file, log));
    assertTrue(Files.exists(copy));
    assertEquals(
        Reason.COPY_FAILED, attempt(() -> Rekey.encrypt(file, newKey, keys, log)).reason());
    assertTrue(Files.exists(copy));
    before.assertUnchanged(file);
  }

  @Test
  void aFailedDecryptWhoseCopyCannotBeDeletedLeavesAPlainCopyUntilARetryRemovesIt()
      throws Exception {
    byte[] key = makeEncrypted(file);
    Snapshot before = Snapshot.of(file);
    Path copy = Rekey.copyPathFor(file);
    Path held = copy.resolve("held");

    RekeyException failure =
        attempt(
            () ->
                Rekey.run(
                    file,
                    key,
                    null,
                    null,
                    log,
                    step -> {
                      if (step == Step.VERIFIED) {
                        // The plain copy itself, now in a folder that so cannot be deleted.
                        assertDoesNotThrow(
                            () -> {
                              Path aside = file.resolveSibling("aside");
                              Files.move(copy, aside);
                              Files.createDirectory(copy);
                              Files.move(aside, held);
                            });
                      }
                    }));

    assertEquals(Reason.SWAP_FAILED, failure.reason());
    before.assertUnchanged(file);
    assertTrue(isPlainOnDisk(held));
    assertTrue(Rekey.plainCopyLeft(file));
    assertFalse(Rekey.removeLeftCopy(file, log));
    assertTrue(Rekey.plainCopyLeft(file));

    Files.delete(held);
    assertTrue(Rekey.removeLeftCopy(file, log));
    assertFalse(Rekey.plainCopyLeft(file));
    assertFalse(Files.exists(copy));
    before.assertUnchanged(file);
    assertTrue(Rekey.removeLeftCopy(file, log), "nothing left to remove");
    String logged = out.toString(UTF_8) + console.toString(UTF_8);
    assertTrue(logged.contains("book.cleanup_failed"));
    assertFalse(logged.contains("CANARY"), "a failed deletion is logged by its type only");
  }

  @Test
  void aCopyLeftIsPlainUnlessItIsEmptyOrLooksEncrypted() throws Exception {
    makeEncrypted(file);
    Path copy = Rekey.copyPathFor(file);
    assertFalse(Rekey.plainCopyLeft(file), "no copy");

    Files.createFile(copy);
    assertFalse(Rekey.plainCopyLeft(file), "nothing was written to it");

    Files.write(copy, bytes(file));
    assertFalse(Rekey.plainCopyLeft(file), "encrypted");

    // Other pages can be written before the first: until then there is a hole before them.
    Files.write(copy, new byte[8192]);
    assertTrue(Rekey.plainCopyLeft(file), "half written");

    Files.delete(copy);
    makePlain(copy);
    assertTrue(Rekey.plainCopyLeft(file), "plain");
  }

  @Test
  void aNonEmptyWalBesideTheClosedBookFailsBeforeTheSwapAndLeavesTheOldBookAndNoCopy()
      throws Exception {
    makePlain(file);
    Files.write(sibling(file, "-wal"), "CANARY_STALE_WAL_BYTES".getBytes(UTF_8));
    Snapshot before = Snapshot.of(file);
    byte[] newKey = BookUnlock.newDataKey();

    RekeyException e = attempt(() -> Rekey.encrypt(file, newKey, keysFor(newKey, PASSWORD), log));

    assertFalse(e.bookReplaced());
    assertTrue(BEFORE_REPLACE.contains(e.reason()), "was " + e.reason());
    before.assertUnchanged(file);
    assertFalse(Files.exists(Rekey.copyPathFor(file)));
    assertFalse(Files.exists(sibling(file, ".rekey-wal")));
    assertFalse(Files.exists(Rekey.newKeyFilePathFor(file)));
  }

  @Test
  void aWrongOldKeyFailsRotateBeforeTheSwapAndLeavesBookAndKeyFileUnchanged() throws Exception {
    makeEncrypted(file);
    Snapshot before = Snapshot.of(file);
    byte[] wrongOld = BookUnlock.newDataKey();
    byte[] newKey = BookUnlock.newDataKey();

    RekeyException e =
        attempt(() -> Rekey.rotate(file, wrongOld, newKey, keysFor(newKey, PASSWORD), log));

    assertTrue(BEFORE_REPLACE.contains(e.reason()), "was " + e.reason());
    assertFailedCleanly(e, before, file);
  }

  @Test
  void aWrongKeyFailsDecryptBeforeTheSwapAndLeavesBookAndKeyFileUnchanged() throws Exception {
    makeEncrypted(file);
    Snapshot before = Snapshot.of(file);
    byte[] wrong = BookUnlock.newDataKey();

    RekeyException e = attempt(() -> Rekey.decrypt(file, wrong, log));

    assertTrue(BEFORE_REPLACE.contains(e.reason()), "was " + e.reason());
    assertFailedCleanly(e, before, file);
  }

  @Test
  void aFailedEncryptLeavesThePlainBookOpenableWithEveryRowThere() throws Exception {
    makePlain(file);
    addBookKeyWrap(file, null, true);
    Map<String, Long> before = countsPlain(file);
    byte[] newKey = BookUnlock.newDataKey();
    attempt(() -> Rekey.encrypt(file, newKey, keysFor(newKey, PASSWORD), log));
    assertEquals(before, countsPlain(file));
  }

  // ---- logging ---------------------------------------------------------------------------------

  private List<String> forbidden(List<byte[]> keys) {
    List<String> f = new ArrayList<>();
    for (String s : new String[] {CANARY_PASSWORD, CANARY_NEW_PASSWORD}) {
      f.add(s);
      f.add(HexFormat.of().formatHex(s.getBytes(UTF_8)));
      f.add(Base64.getEncoder().encodeToString(s.getBytes(UTF_8)));
    }
    for (byte[] k : keys) {
      f.add(HexFormat.of().formatHex(k));
      f.add(Base64.getEncoder().encodeToString(k));
      String recovery = new String(RecoveryKey.format(k));
      f.add(recovery);
      f.add(recovery.replace("-", ""));
    }
    f.add(CANARY_ROW);
    f.add(CANARY_NOTE);
    f.add("CANARY_BOOK_NAME_5b7e");
    f.add(CANARY_DIR);
    f.add(CANARY_BOOK);
    f.add("CANARY_PERSON_book_5b7e");
    return f;
  }

  @Test
  void everyRekeyOutcomeLogsNothingSecretAndAFailureLogsItsReason() throws Exception {
    List<byte[]> keys = new ArrayList<>();

    // successes: encrypt, rotate, decrypt
    makePlain(file);
    byte[] k1 = BookUnlock.newDataKey();
    keys.add(k1);
    Rekey.encrypt(file, k1, keysFor(k1, PASSWORD), log);
    byte[] k2 = BookUnlock.newDataKey();
    keys.add(k2);
    Rekey.rotate(file, k1, k2, keysFor(k2, NEW_PASSWORD), log);

    // failures: wrong old key, a bad decrypt key
    byte[] wrong = BookUnlock.newDataKey();
    keys.add(wrong);
    byte[] k3 = BookUnlock.newDataKey();
    keys.add(k3);
    attempt(() -> Rekey.rotate(file, wrong, k3, keysFor(k3, PASSWORD), log));
    attempt(() -> Rekey.decrypt(file, wrong, log));
    Rekey.decrypt(file, k2, log);

    // a failure that names its reason: an account-key wrap, and a stale -wal
    addBookKeyWrap(file, null, true);
    RekeyException unsupported = attempt(() -> Rekey.encrypt(file, k3, keysFor(k3, PASSWORD), log));
    assertEquals(Reason.ACCOUNT_KEY_UNSUPPORTED, unsupported.reason());
    Path other = file.resolveSibling("other.db");
    makePlain(other);
    Files.write(sibling(other, "-wal"), "CANARY_STALE_WAL_BYTES".getBytes(UTF_8));
    attempt(() -> Rekey.encrypt(other, k3, keysFor(k3, PASSWORD), log));

    // recovery has its own paths
    Rekey.recover(file, log);
    Rekey.recover(other, log);

    String logged = out.toString(UTF_8);
    assertTrue(logged.contains("book.rekey_failed"), "the failure is logged");
    assertTrue(logged.contains("ACCOUNT_KEY_UNSUPPORTED"), "with its reason");
    String consoleText = console.toString(UTF_8);
    String exceptions = String.join("\n", thrown);
    for (String secret : forbidden(keys)) {
      assertFalse(logged.contains(secret), "log has a secret of length " + secret.length());
      assertFalse(consoleText.contains(secret), "console has a secret: " + secret.length());
      assertFalse(exceptions.contains(secret), "exception has a secret: " + secret.length());
    }
  }

  @Test
  void aRollbackThatFailsLogsNoCanaryPathOrKeyInTheRekeyOrAtStart() throws Exception {
    byte[] oldKey = makeEncrypted(file);
    Snapshot before = Snapshot.of(file);
    byte[] newKey = BookUnlock.newDataKey();
    KeyFile newKeys = keysFor(newKey, NEW_PASSWORD);
    Path copy = Rekey.copyPathFor(file);
    Path keysNew = Rekey.newKeyFilePathFor(file);

    // A folder with something in it, at .keys.new: the key file cannot be written there, and the
    // rollback cannot delete it. The file system's own error names its whole path.
    RekeyException failure =
        attempt(
            () ->
                Rekey.run(
                    file,
                    oldKey,
                    newKey,
                    newKeys,
                    log,
                    step -> {
                      if (step == Step.VERIFIED) {
                        assertDoesNotThrow(
                            () -> {
                              Files.createDirectory(keysNew);
                              Files.createFile(keysNew.resolve("blocks-deletion"));
                            });
                      }
                    }));
    assertEquals(Reason.SWAP_FAILED, failure.reason());
    assertFailedRollbackLoggedNoSecret(List.of(oldKey, newKey));

    out.reset();
    console.reset();
    assertEquals(Recovery.NOTHING, Rekey.recover(file, log));
    assertFailedRollbackLoggedNoSecret(List.of(oldKey, newKey));

    assertTrue(Files.exists(copy), "the copy stays while the rollback fails");
    assertTrue(Files.isDirectory(keysNew));
    before.assertUnchanged(file);
  }

  /** The rollback's failed deletion is logged, and neither the log nor the console says where. */
  private void assertFailedRollbackLoggedNoSecret(List<byte[]> keys) {
    String logged = out.toString(UTF_8);
    assertTrue(logged.contains("book.cleanup_failed"), "the failed rollback is logged");
    assertTrue(logged.contains("DirectoryNotEmptyException"), "by the failed deletion's type");
    List<String> secrets = forbidden(keys);
    secrets.add(tmp.toString());
    for (byte[] written : List.of(out.toByteArray(), console.toByteArray())) {
      String text = new String(written, UTF_8);
      for (String secret : secrets) {
        assertFalse(text.contains(secret), "a secret of length " + secret.length());
      }
      for (byte[] key : keys) {
        assertEquals(-1, indexOf(written, key), "a key's bytes");
      }
    }
    String exceptions = String.join("\n", thrown);
    for (String secret : secrets) {
      assertFalse(exceptions.contains(secret), "an exception has a secret: " + secret.length());
    }
  }

  // ---- crash recovery (D18.6) ------------------------------------------------------------------

  enum Op {
    ENCRYPT,
    ROTATE,
    DECRYPT
  }

  static Stream<Arguments> crashCases() {
    List<Arguments> cases = new ArrayList<>();
    for (Op op : Op.values()) {
      for (Step step : Step.values()) {
        if (op == Op.DECRYPT && step == Step.NEW_KEY_FILE_WRITTEN) {
          continue; // removing encryption writes no new key file
        }
        if (step == Step.BOOK_LINKED || step == Step.BOOK_KEPT) {
          continue; // only a restore into an empty place links
        }
        cases.add(Arguments.of(op, step));
      }
    }
    return cases.stream();
  }

  @ParameterizedTest(name = "{0} crashed after {1}")
  @MethodSource("crashCases")
  void aCrashAfterAnyStepLeavesABookThatOpensAfterRecovery(Op op, Step step) throws Exception {
    byte[] oldKey;
    byte[] newKey = op == Op.DECRYPT ? null : BookUnlock.newDataKey();
    byte[] oldKeyFile = null;
    if (op == Op.ENCRYPT) {
      makePlain(file);
      oldKey = null;
    } else {
      oldKey = makeEncrypted(file);
      oldKeyFile = bytes(KeyFile.pathFor(file));
    }
    Map<String, Long> rows = oldKey == null ? countsPlain(file) : countsWithKey(file, oldKey);
    byte[] oldBook = bytes(file);

    RekeyCrash.runAndCrashAfter(
        file, oldKey, newKey, newKey == null ? null : keysFor(newKey, NEW_PASSWORD), log, step);

    Recovery recovery = Rekey.recover(file, log);

    boolean beforeSwap =
        step == Step.COPIED || step == Step.VERIFIED || step == Step.NEW_KEY_FILE_WRITTEN;
    if (beforeSwap) {
      assertArrayEquals(oldBook, bytes(file), "the old book is in use, unchanged");
      // On every platform: a start that cannot clear the copy would block every later re-key.
      assertEquals(Recovery.COPY_DELETED, recovery);
      assertNoRekeyResidue(file);
      if (op == Op.ENCRYPT) {
        assertFalse(Files.exists(KeyFile.pathFor(file)));
        assertEquals(rows, countsPlain(file));
      } else {
        assertArrayEquals(oldKeyFile, bytes(KeyFile.pathFor(file)), "the old key file is kept");
        assertTrue(Book.keyOpens(file, oldKey));
        assertEquals(rows, countsWithKey(file, oldKey));
        assertEquals(rows, countsWithPassword(file, PASSWORD));
      }
    } else if (step == Step.BOOK_REPLACED && op == Op.DECRYPT) {
      assertEquals(Recovery.KEY_FILE_SET_ASIDE, recovery);
      assertNoRekeyResidue(file);
      assertFalse(Book.encryptedOnDisk(file));
      assertEquals(rows, countsPlain(file));
      assertFalse(Files.exists(KeyFile.pathFor(file)), "the old key file no longer applies");
      assertArrayEquals(
          oldKeyFile, bytes(Rekey.unusedKeyFilePathFor(file)), "set aside, never deleted");
    } else if (step == Step.BOOK_REPLACED) {
      assertEquals(Recovery.KEY_FILE_FINISHED, recovery);
      assertNoRekeyResidue(file);
      assertNewBookOpens(op, oldKey, newKey, rows);
    } else {
      assertEquals(Step.KEY_FILE_REPLACED, step);
      assertEquals(Recovery.NOTHING, recovery);
      assertNoRekeyResidue(file);
      if (op == Op.DECRYPT) {
        assertFalse(Book.encryptedOnDisk(file));
        assertFalse(Files.exists(KeyFile.pathFor(file)));
        assertEquals(rows, countsPlain(file));
      } else {
        assertNewBookOpens(op, oldKey, newKey, rows);
      }
    }
    assertEquals(Recovery.NOTHING, Rekey.recover(file, log));
  }

  private void assertNewBookOpens(Op op, byte[] oldKey, byte[] newKey, Map<String, Long> rows) {
    assertTrue(Book.encryptedOnDisk(file));
    assertTrue(Book.keyOpens(file, newKey));
    if (oldKey != null) {
      assertFalse(Book.keyOpens(file, oldKey));
    }
    assertEquals(rows, countsWithPassword(file, NEW_PASSWORD), op.name());
  }

  // ---- the folder cannot be synced after the book's rename (issue #316) -------------------------

  private static final String CANARY_SYNC = "CANARY_SYNC_FAILURE_41be";

  /** A folder's fsync that fails on its {@code nth} call only, or on every call for 0. */
  private static Rekey.FolderSync failingSync(int nth) {
    AtomicInteger calls = new AtomicInteger();
    return book -> {
      int call = calls.incrementAndGet();
      if (nth == 0 || call == nth) {
        throw new IOException(CANARY_SYNC);
      }
      KeyFile.syncFolder(book);
    };
  }

  /** What storage kept of a rename that was not synced, when the machine lost power. */
  enum PowerCut {
    KEEPS_THE_RENAME,
    LOSES_THE_RENAME
  }

  static Stream<Arguments> unsyncedCases() {
    return Stream.of(Op.values())
        .flatMap(op -> Stream.of(PowerCut.values()).map(cut -> Arguments.of(op, cut)));
  }

  @ParameterizedTest(name = "{0}, a power cut {1}")
  @MethodSource("unsyncedCases")
  void aBookWhoseRenameMayNotBeDurableKeepsBothKeyFilesUntilAStart(Op op, PowerCut cut)
      throws Exception {
    byte[] oldKey = null;
    byte[] oldKeyFile = null;
    if (op == Op.ENCRYPT) {
      makePlain(file);
    } else {
      oldKey = makeEncrypted(file);
      oldKeyFile = bytes(KeyFile.pathFor(file));
    }
    byte[] from = oldKey;
    byte[] newKey = op == Op.DECRYPT ? null : BookUnlock.newDataKey();
    KeyFile newKeys = newKey == null ? null : keysFor(newKey, NEW_PASSWORD);
    Map<String, Long> rows = oldKey == null ? countsPlain(file) : countsWithKey(file, oldKey);
    byte[] oldBook = bytes(file);

    // Only the first fsync fails: a later one that works must not let the key file go ahead.
    RekeyException e =
        attempt(() -> Rekey.run(file, from, newKey, newKeys, log, failingSync(1), step -> {}));

    assertEquals(Reason.KEY_FILE_PENDING, e.reason());
    assertTrue(e.bookReplaced());
    if (op == Op.ENCRYPT) {
      assertFalse(Files.exists(KeyFile.pathFor(file)), "no key file yet");
    } else {
      assertArrayEquals(oldKeyFile, bytes(KeyFile.pathFor(file)), "the old key file is kept");
    }
    assertEquals(newKeys != null, Files.exists(Rekey.newKeyFilePathFor(file)));

    if (cut == PowerCut.LOSES_THE_RENAME) {
      Files.move(file, Rekey.copyPathFor(file));
      Files.write(file, oldBook);
    }
    Recovery recovery = Rekey.recover(file, log);

    if (cut == PowerCut.LOSES_THE_RENAME) {
      assertEquals(Recovery.COPY_DELETED, recovery);
      assertArrayEquals(oldBook, bytes(file));
      assertEquals(rows, op == Op.ENCRYPT ? countsPlain(file) : countsWithPassword(file, PASSWORD));
      assertEquals(op != Op.ENCRYPT, Files.exists(KeyFile.pathFor(file)));
    } else if (op == Op.DECRYPT) {
      assertEquals(Recovery.KEY_FILE_SET_ASIDE, recovery);
      assertEquals(rows, countsPlain(file));
      assertArrayEquals(oldKeyFile, bytes(Rekey.unusedKeyFilePathFor(file)));
    } else {
      assertEquals(Recovery.KEY_FILE_FINISHED, recovery);
      assertNewBookOpens(op, oldKey, newKey, rows);
    }
    assertNoRekeyResidue(file);
    assertEquals(Recovery.NOTHING, Rekey.recover(file, log));
    assertSyncFailureLoggedWithoutItsMessage();
  }

  private void assertSyncFailureLoggedWithoutItsMessage() {
    String logged = out.toString(UTF_8);
    assertTrue(logged.contains("book.cleanup_failed"), "the failed sync is logged");
    assertFalse(logged.contains(CANARY_SYNC), "the exception's message is logged");
    assertFalse(console.toString(UTF_8).contains(CANARY_SYNC));
    assertFalse(String.join("\n", thrown).contains(CANARY_SYNC));
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Op.class)
  void aStartThatCannotSyncTheFolderLeavesTheKeyFilesForTheNext(Op op) throws Exception {
    byte[] oldKey = op == Op.ENCRYPT ? null : makeEncrypted(file);
    if (op == Op.ENCRYPT) {
      makePlain(file);
    }
    Path keys = KeyFile.pathFor(file);
    byte[] oldKeyFile = op == Op.ENCRYPT ? null : bytes(keys);
    byte[] newKey = op == Op.DECRYPT ? null : BookUnlock.newDataKey();
    RekeyCrash.runAndCrashAfter(
        file,
        oldKey,
        newKey,
        newKey == null ? null : keysFor(newKey, NEW_PASSWORD),
        log,
        Step.BOOK_REPLACED);

    assertEquals(Recovery.NOTHING, Rekey.recover(file, log, failingSync(0)));

    if (op == Op.ENCRYPT) {
      assertFalse(Files.exists(keys));
    } else {
      assertArrayEquals(oldKeyFile, bytes(keys));
    }
    assertEquals(newKey != null, Files.exists(Rekey.newKeyFilePathFor(file)));
    assertEquals(newKey != null, Rekey.keyFilePending(file));
    assertFalse(Files.exists(Rekey.unusedKeyFilePathFor(file)));

    assertEquals(
        op == Op.DECRYPT ? Recovery.KEY_FILE_SET_ASIDE : Recovery.KEY_FILE_FINISHED,
        Rekey.recover(file, log));
    assertNoRekeyResidue(file);
    if (newKey != null) {
      countsWithPassword(file, NEW_PASSWORD);
    } else {
      countsPlain(file);
    }
    assertSyncFailureLoggedWithoutItsMessage();
  }

  /** The book's rename is durable by then, so a start can finish whatever a power cut undoes. */
  @ParameterizedTest(name = "{0}")
  @EnumSource(Op.class)
  void aFailedSyncAfterTheKeyFilesStepIsReportedButEveryStepIsDone(Op op) throws Exception {
    byte[] oldKey = op == Op.ENCRYPT ? null : makeEncrypted(file);
    if (op == Op.ENCRYPT) {
      makePlain(file);
    }
    byte[] newKey = op == Op.DECRYPT ? null : BookUnlock.newDataKey();
    KeyFile newKeys = newKey == null ? null : keysFor(newKey, NEW_PASSWORD);

    RekeyException e =
        attempt(() -> Rekey.run(file, oldKey, newKey, newKeys, log, failingSync(2), step -> {}));

    assertEquals(Reason.SYNC_FAILED, e.reason());
    assertNoRekeyResidue(file);
    assertEquals(newKey != null, Files.exists(KeyFile.pathFor(file)));
    if (newKey != null) {
      countsWithPassword(file, NEW_PASSWORD);
    } else {
      countsPlain(file);
    }
    assertSyncFailureLoggedWithoutItsMessage();
  }

  // ---- a file at the key file's name that is not the book's (issue #429) ------------------------

  private static final String CANARY_STRAY = "CANARY_STRAY_KEY_FILE_6d20";

  /** Every step of encrypting; null: before it starts. */
  static Stream<Step> encryptSteps() {
    return Stream.concat(
        Stream.of((Step) null),
        Stream.of(Step.COPIED, Step.VERIFIED, Step.NEW_KEY_FILE_WRITTEN, Step.BOOK_REPLACED));
  }

  @ParameterizedTest(name = "appears after {0}")
  @MethodSource("encryptSteps")
  void encryptingSetsAsideAFileThatIsAtTheKeyFilesName(Step appears) throws Exception {
    makePlain(file);
    Map<String, Long> rows = countsPlain(file);
    byte[] newKey = BookUnlock.newDataKey();
    if (appears == null) {
      Files.writeString(KeyFile.pathFor(file), CANARY_STRAY);
    }

    Rekey.run(
        file,
        null,
        newKey,
        keysFor(newKey, NEW_PASSWORD),
        log,
        step -> {
          if (step == appears) {
            assertDoesNotThrow(() -> Files.writeString(KeyFile.pathFor(file), CANARY_STRAY));
          }
        });

    assertEquals(CANARY_STRAY, Files.readString(Rekey.unusedKeyFilePathFor(file)));
    assertNewBookOpens(Op.ENCRYPT, null, newKey, rows);
    assertNoRekeyResidue(file);
    assertEquals(Recovery.NOTHING, Rekey.recover(file, log));
    assertStrayLogged(List.of(newKey));
  }

  @Test
  void encryptingKeepsAnEarlierUnusedKeyFileToo() throws Exception {
    makePlain(file);
    Files.writeString(Rekey.unusedKeyFilePathFor(file), "CANARY_EARLIER_UNUSED_KEY_FILE");
    Files.writeString(KeyFile.pathFor(file), CANARY_STRAY);
    byte[] newKey = BookUnlock.newDataKey();

    Rekey.encrypt(file, newKey, keysFor(newKey, NEW_PASSWORD), log);

    assertEquals(
        "CANARY_EARLIER_UNUSED_KEY_FILE", Files.readString(Rekey.unusedKeyFilePathFor(file)));
    assertEquals(CANARY_STRAY, Files.readString(sibling(file, ".keys.unused.2")));
    assertArrayEquals(newKey, KeyFile.read(file, log).unwrap(KeyFile.PASSWORD, NEW_PASSWORD));
  }

  @ParameterizedTest(name = "crashed after {0}")
  @MethodSource("encryptCrashes")
  void aCrashWhileEncryptingKeepsAFileThatWasAtTheKeyFilesName(Step crashAfter) throws Exception {
    makePlain(file);
    Map<String, Long> rows = countsPlain(file);
    Files.writeString(KeyFile.pathFor(file), CANARY_STRAY);
    byte[] newKey = BookUnlock.newDataKey();

    RekeyCrash.runAndCrashAfter(file, null, newKey, keysFor(newKey, NEW_PASSWORD), log, crashAfter);
    // Twice: a start that deletes the copy leaves the file beside the plain book for the next.
    Rekey.recover(file, log);
    Rekey.recover(file, log);

    assertEquals(CANARY_STRAY, Files.readString(Rekey.unusedKeyFilePathFor(file)));
    assertNoRekeyResidue(file);
    if (crashAfter == Step.BOOK_REPLACED || crashAfter == Step.KEY_FILE_REPLACED) {
      assertNewBookOpens(Op.ENCRYPT, null, newKey, rows);
    } else {
      assertFalse(Files.exists(KeyFile.pathFor(file)));
      assertEquals(rows, countsPlain(file));
    }
    assertEquals(Recovery.NOTHING, Rekey.recover(file, log));
    assertStrayLogged(List.of(newKey));
  }

  static Stream<Step> encryptCrashes() {
    return Stream.of(Step.values()).filter(s -> s != Step.BOOK_LINKED && s != Step.BOOK_KEPT);
  }

  /** A crash after the key file took its name, before the staged name was dropped. */
  @Test
  void aStagedKeyFileThatIsASecondLinkToTheKeyFileIsRemovedAtStart() throws Exception {
    byte[] key = makeEncrypted(file);
    try {
      Files.createLink(Rekey.newKeyFilePathFor(file), KeyFile.pathFor(file));
    } catch (IOException | UnsupportedOperationException e) {
      assumeTrue(false, "needs hard links");
    }

    assertEquals(Recovery.KEY_FILE_FINISHED, Rekey.recover(file, log));

    assertNoRekeyResidue(file);
    assertArrayEquals(key, KeyFile.read(file, log).unwrap(KeyFile.PASSWORD, PASSWORD));
    assertEquals(Recovery.NOTHING, Rekey.recover(file, log));
  }

  @Test
  void rotatingLeavesNoCopyOfTheOldWraps() throws Exception {
    byte[] oldKey = makeEncrypted(file);
    byte[] oldKeyFile = bytes(KeyFile.pathFor(file));
    byte[] newKey = BookUnlock.newDataKey();

    Rekey.rotate(file, oldKey, newKey, keysFor(newKey, NEW_PASSWORD), log);

    assertArrayEquals(newKey, KeyFile.read(file, log).unwrap(KeyFile.PASSWORD, NEW_PASSWORD));
    try (Stream<Path> files = Files.list(file.getParent())) {
      for (Path p : files.toList()) {
        assertFalse(Arrays.equals(oldKeyFile, bytes(p)), "a copy of the old key file is left");
      }
    }
    assertFalse(Files.exists(Rekey.unusedKeyFilePathFor(file)));
    assertFalse(out.toString(UTF_8).contains("book.key_file_unused"));
  }

  private void assertStrayLogged(List<byte[]> keys) {
    String logged = out.toString(UTF_8);
    assertTrue(logged.contains("book.key_file_unused"), "setting it aside is logged");
    String all = logged + console.toString(UTF_8);
    assertFalse(all.contains(CANARY_STRAY), "the file's content is logged");
    for (String secret : forbidden(keys)) {
      assertFalse(all.contains(secret), "logged a secret of length " + secret.length());
    }
  }

  @Test
  void aKeysNewBesideAPlainBookIsSetAsideAsKeysUnusedAndTheBookOpens() throws Exception {
    makePlain(file);
    Map<String, Long> rows = countsPlain(file);
    byte[] stray = "CANARY_STRAY_KEYS_NEW".getBytes(UTF_8);
    Files.write(Rekey.newKeyFilePathFor(file), stray);

    assertEquals(Recovery.KEY_FILE_SET_ASIDE, Rekey.recover(file, log));

    assertFalse(Files.exists(Rekey.newKeyFilePathFor(file)));
    assertArrayEquals(stray, bytes(Rekey.unusedKeyFilePathFor(file)));
    assertEquals(rows, countsPlain(file));
  }

  @Test
  void anEncryptedBookWithNoKeyFileIsLeftAloneAndUnlockReportsTheMissingKeyFile() throws Exception {
    byte[] key = makeEncrypted(file);
    Files.delete(KeyFile.pathFor(file));
    byte[] before = bytes(file);

    assertEquals(Recovery.NOTHING, Rekey.recover(file, log));

    assertArrayEquals(before, bytes(file));
    BookKeyException e =
        assertThrows(BookKeyException.class, () -> BookUnlock.withPassword(file, PASSWORD, log));
    assertEquals(BookKeyException.Reason.BOOK_KEY_FILE_NOT_FOUND, e.reason());
    assertTrue(Book.keyOpens(file, key), "the recovery key still opens it");
  }

  @Test
  void recoverNeverOverwritesAnEarlierKeysUnusedNorDeletesTheKeyFileItSetsAside() throws Exception {
    byte[] key = makeEncrypted(file);
    byte[] keyFileBytes = bytes(KeyFile.pathFor(file));
    RekeyCrash.runAndCrashAfter(file, key, null, null, log, Step.BOOK_REPLACED);
    byte[] earlier = "CANARY_EARLIER_UNUSED_KEY_FILE".getBytes(UTF_8);
    Files.write(Rekey.unusedKeyFilePathFor(file), earlier);

    assertEquals(Recovery.KEY_FILE_SET_ASIDE, Rekey.recover(file, log));
    assertFalse(Files.exists(KeyFile.pathFor(file)));
    assertArrayEquals(earlier, bytes(Rekey.unusedKeyFilePathFor(file)), "the earlier one is kept");
    assertArrayEquals(
        keyFileBytes, bytes(file.resolveSibling(file.getFileName() + ".keys.unused.2")));
    assertFalse(Book.encryptedOnDisk(file));
  }

  @Test
  void recoverOnABookWithNothingLeftByARekeyDoesNothing() throws Exception {
    makePlain(file);
    byte[] before = bytes(file);
    assertEquals(Recovery.NOTHING, Rekey.recover(file, log));
    assertArrayEquals(before, bytes(file));

    Path enc = file.resolveSibling("enc.db");
    byte[] key = makeEncrypted(enc);
    byte[] encBefore = bytes(enc);
    byte[] keysBefore = bytes(KeyFile.pathFor(enc));
    assertEquals(Recovery.NOTHING, Rekey.recover(enc, log));
    assertArrayEquals(encBefore, bytes(enc));
    assertArrayEquals(keysBefore, bytes(KeyFile.pathFor(enc)));
    assertTrue(Book.keyOpens(enc, key));
  }
}
