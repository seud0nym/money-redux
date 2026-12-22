package io.github.seud0nym.moneyredux.server.book;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.seud0nym.moneyredux.common.log.Log;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Opening an encrypted book through its key file (docs/schema-design.md D18.2/D18.3). Needs the
 * cipher driver for every test that opens an encrypted book. Synthetic secrets, canary strings.
 */
class BookUnlockTest {

  private static final String CANARY_DIR = "CANARY_PERSON_KEYS_8d2b";
  private static final PasswordKey.Params CHEAP = new PasswordKey.Params(64, 1, 1);
  private static final byte[] PASSWORD = "CANARY_PASSWORD_5e1d".getBytes(UTF_8);
  private static final boolean CIPHER = driverHasCipher();

  @TempDir Path tmp;

  private ByteArrayOutputStream out;
  private Log log;
  private Path file;
  private byte[] dataKey;

  @BeforeEach
  void setUp() throws IOException {
    out = new ByteArrayOutputStream();
    log = Log.consoleOnly(new PrintStream(out, true, UTF_8));
    file = Files.createDirectory(tmp.resolve(CANARY_DIR)).resolve("book.db");
    dataKey = BookUnlock.newDataKey();
  }

  // ---- helpers ---------------------------------------------------------------------------------

  private static boolean driverHasCipher() {
    try (Connection c = ConnectionFactory.inMemory()) {
      return ConnectionFactory.cipherOf(c) != null;
    } catch (SQLException e) {
      throw new IllegalStateException("cannot ask the driver for its cipher", e);
    }
  }

  /** Makes an encrypted book at {@code at} and its key file with a password wrap. */
  private static byte[] makeBook(Path at, byte[] password, Log log) {
    byte[] key = BookUnlock.newDataKey();
    Book.create(at, key, log).close();
    KeyFile.create(key, password, CHEAP).writeFirst(at, log);
    return key;
  }

  private static void assertOpens(Book book) throws SQLException {
    try (Book b = book;
        Connection c = b.connection();
        Statement st = c.createStatement();
        ResultSet rs = st.executeQuery("select count(*) from flyway_schema_history")) {
      assertTrue(rs.next());
      assertTrue(rs.getInt(1) > 0);
    }
  }

  private static BookKeyException.Reason reasonOf(Runnable action) {
    BookKeyException e = assertThrows(BookKeyException.class, action::run);
    return e.reason();
  }

  private void assertFailureLogged(String reason) {
    String logged = out.toString(UTF_8);
    assertTrue(logged.contains("book.unlock_failed"), "event logged");
    assertTrue(logged.contains(reason), "reason logged");
  }

  // ---- data key --------------------------------------------------------------------------------

  @Test
  void aNewDataKeyIs32RandomBytes() {
    byte[] a = BookUnlock.newDataKey();
    byte[] b = BookUnlock.newDataKey();
    assertEquals(32, a.length);
    assertEquals(32, b.length);
    assertFalse(Arrays.equals(a, b));
    assertFalse(Arrays.equals(new byte[32], a));
  }

  // ---- password --------------------------------------------------------------------------------

  @Test
  void thePasswordOpensTheBook() throws Exception {
    assumeTrue(CIPHER, "needs sqlite-jdbc-crypt");
    makeBook(file, PASSWORD, log);
    assertOpens(BookUnlock.withPassword(file, PASSWORD, log));
  }

  @Test
  void theCallersPasswordIsNotChangedByUnlocking() throws Exception {
    assumeTrue(CIPHER, "needs sqlite-jdbc-crypt");
    makeBook(file, PASSWORD, log);
    byte[] mine = PASSWORD.clone();
    assertOpens(BookUnlock.withPassword(file, mine, log));
    assertTrue(Arrays.equals(PASSWORD, mine));
  }

  @Test
  void aWrongPasswordIsUnlockFailedAndLogsOnlyTheReason() {
    assumeTrue(CIPHER, "needs sqlite-jdbc-crypt");
    makeBook(file, PASSWORD, log);
    byte[] wrong = "CANARY_PASSWORD_wrong".getBytes(UTF_8);
    assertEquals(
        BookKeyException.Reason.UNLOCK_FAILED,
        reasonOf(() -> BookUnlock.withPassword(file, wrong, log)));
    assertFailureLogged("UNLOCK_FAILED");
  }

  @Test
  void aWrongPasswordLeavesTheBookClosedAndUsableAfterwards() throws Exception {
    assumeTrue(CIPHER, "needs sqlite-jdbc-crypt");
    makeBook(file, PASSWORD, log);
    reasonOf(() -> BookUnlock.withPassword(file, "CANARY_PASSWORD_wrong".getBytes(UTF_8), log));
    assertOpens(BookUnlock.withPassword(file, PASSWORD, log));
  }

  @Test
  void aMissingKeyFileIsNotFound() {
    assumeTrue(CIPHER, "needs sqlite-jdbc-crypt");
    Book.create(file, dataKey, log).close();
    assertEquals(
        BookKeyException.Reason.BOOK_KEY_FILE_NOT_FOUND,
        reasonOf(() -> BookUnlock.withPassword(file, PASSWORD, log)));
    assertFailureLogged("BOOK_KEY_FILE_NOT_FOUND");
  }

  @Test
  void aKeyFileThatIsNotAKeyFileIsInvalid() throws IOException {
    assumeTrue(CIPHER, "needs sqlite-jdbc-crypt");
    makeBook(file, PASSWORD, log);
    Files.writeString(KeyFile.pathFor(file), "CANARY_NOT_JSON");
    assertEquals(
        BookKeyException.Reason.BOOK_KEY_FILE_INVALID,
        reasonOf(() -> BookUnlock.withPassword(file, PASSWORD, log)));
    assertFailureLogged("BOOK_KEY_FILE_INVALID");
  }

  @Test
  void anotherBooksKeyFileWithTheSamePasswordIsBookKeyFileInvalid() throws IOException {
    assumeTrue(CIPHER, "needs sqlite-jdbc-crypt");
    Path other = file.resolveSibling("other.db");
    makeBook(file, PASSWORD, log);
    makeBook(other, PASSWORD, log);
    // The password unwraps the other book's key, which this book refuses.
    Files.copy(KeyFile.pathFor(other), KeyFile.pathFor(file), StandardCopyOption.REPLACE_EXISTING);

    assertEquals(
        BookKeyException.Reason.BOOK_KEY_FILE_INVALID,
        reasonOf(() -> BookUnlock.withPassword(file, PASSWORD, log)));
    assertFailureLogged("BOOK_KEY_FILE_INVALID");
  }

  @Test
  void aDamagedBookIsBookKeyFileInvalid() throws IOException {
    assumeTrue(CIPHER, "needs sqlite-jdbc-crypt");
    makeBook(file, PASSWORD, log);
    byte[] bytes = Files.readAllBytes(file);
    assertTrue(bytes.length > 1100, "the book is longer than the damaged span");
    // After the 16-byte SQLCipher salt: the first page's ciphertext and its check value.
    Arrays.fill(bytes, 1024, 1100, (byte) 0x5A);
    Files.write(file, bytes);

    assertEquals(
        BookKeyException.Reason.BOOK_KEY_FILE_INVALID,
        reasonOf(() -> BookUnlock.withPassword(file, PASSWORD, log)));
    assertFailureLogged("BOOK_KEY_FILE_INVALID");
  }

  @Test
  void aBookThatDoesNotExistPassesThroughAsABookException() throws IOException {
    assumeTrue(CIPHER, "needs sqlite-jdbc-crypt");
    KeyFile.create(dataKey, PASSWORD, CHEAP).writeFirst(file, log);
    BookException e =
        assertThrows(BookException.class, () -> BookUnlock.withPassword(file, PASSWORD, log));
    assertEquals(BookException.Reason.NOT_FOUND, e.reason());
  }

  // ---- machine key and user wraps --------------------------------------------------------------

  @Test
  void aMachineKeyOpensTheBookAndAWrongOneIsUnlockFailed() throws Exception {
    assumeTrue(CIPHER, "needs sqlite-jdbc-crypt");
    byte[] machine = new byte[32];
    Arrays.fill(machine, (byte) 0x6D);
    Book.create(file, dataKey, log).close();
    KeyFile.create(dataKey, PASSWORD, CHEAP)
        .withMachineWrap(machine, dataKey)
        .writeFirst(file, log);

    assertOpens(BookUnlock.withSecret(file, KeyFile.MACHINE, machine, log));
    byte[] wrong = machine.clone();
    wrong[0] ^= 1;
    assertEquals(
        BookKeyException.Reason.UNLOCK_FAILED,
        reasonOf(() -> BookUnlock.withSecret(file, KeyFile.MACHINE, wrong, log)));
    assertFailureLogged("UNLOCK_FAILED");
  }

  @Test
  void aUserHolderOpensTheBookWithItsOwnPassword() throws Exception {
    assumeTrue(CIPHER, "needs sqlite-jdbc-crypt");
    String uid = "018f0000-0000-7000-8000-000000000001";
    byte[] userPassword = "CANARY_USER_PASSWORD_3c4a".getBytes(UTF_8);
    Book.create(file, dataKey, log).close();
    KeyFile.create(dataKey, PASSWORD, CHEAP)
        .withPasswordWrap(KeyFile.userHolder(uid), userPassword, dataKey, CHEAP)
        .writeFirst(file, log);

    assertOpens(BookUnlock.withSecret(file, uid, userPassword, log));
    assertEquals(
        BookKeyException.Reason.UNLOCK_FAILED,
        reasonOf(() -> BookUnlock.withSecret(file, uid, PASSWORD, log)));
  }

  @Test
  void aHolderWithNoWrapIsUnlockFailed() {
    assumeTrue(CIPHER, "needs sqlite-jdbc-crypt");
    makeBook(file, PASSWORD, log);
    assertEquals(
        BookKeyException.Reason.UNLOCK_FAILED,
        reasonOf(() -> BookUnlock.withSecret(file, KeyFile.MACHINE, new byte[32], log)));
  }

  // ---- recovery key ----------------------------------------------------------------------------

  @Test
  void theRecoveryKeyOpensTheBookInEitherCaseAndWithOrWithoutDashes() throws Exception {
    assumeTrue(CIPHER, "needs sqlite-jdbc-crypt");
    byte[] key = makeBook(file, PASSWORD, log);
    String text = new String(RecoveryKey.format(key));

    assertOpens(BookUnlock.withRecoveryKey(file, text, log));
    assertOpens(BookUnlock.withRecoveryKey(file, text.toLowerCase(), log));
    assertOpens(BookUnlock.withRecoveryKey(file, text.replace("-", ""), log));
  }

  @Test
  void theRecoveryKeyOpensTheBookWhenThePasswordIsForgottenAndTheKeyFileIsGone() throws Exception {
    assumeTrue(CIPHER, "needs sqlite-jdbc-crypt");
    byte[] key = makeBook(file, PASSWORD, log);
    Files.delete(KeyFile.pathFor(file));
    assertOpens(BookUnlock.withRecoveryKey(file, new String(RecoveryKey.format(key)), log));
  }

  @Test
  void theRecoveryKeyOfAnotherBookIsUnlockFailed() {
    assumeTrue(CIPHER, "needs sqlite-jdbc-crypt");
    makeBook(file, PASSWORD, log);
    String other = new String(RecoveryKey.format(BookUnlock.newDataKey()));
    assertEquals(
        BookKeyException.Reason.UNLOCK_FAILED,
        reasonOf(() -> BookUnlock.withRecoveryKey(file, other, log)));
    assertFailureLogged("UNLOCK_FAILED");
  }

  @Test
  void aMalformedRecoveryKeyIsRecoveryKeyInvalid() {
    assumeTrue(CIPHER, "needs sqlite-jdbc-crypt");
    byte[] key = makeBook(file, PASSWORD, log);
    String text = new String(RecoveryKey.format(key));
    String typo = text.substring(0, 6) + (text.charAt(6) == 'Z' ? 'Y' : 'Z') + text.substring(7);

    assertEquals(
        BookKeyException.Reason.RECOVERY_KEY_INVALID,
        reasonOf(() -> BookUnlock.withRecoveryKey(file, typo, log)));
    assertEquals(
        BookKeyException.Reason.RECOVERY_KEY_INVALID,
        reasonOf(() -> BookUnlock.withRecoveryKey(file, "CANARY-NOT-A-KEY", log)));
    assertEquals(
        BookKeyException.Reason.RECOVERY_KEY_INVALID,
        reasonOf(() -> BookUnlock.withRecoveryKey(file, "", log)));
    assertFailureLogged("RECOVERY_KEY_INVALID");
  }

  @Test
  void aMalformedRecoveryKeyDoesNotOpenOrChangeTheBook() throws IOException {
    assumeTrue(CIPHER, "needs sqlite-jdbc-crypt");
    makeBook(file, PASSWORD, log);
    byte[] before = Files.readAllBytes(file);
    reasonOf(() -> BookUnlock.withRecoveryKey(file, "CANARY-NOT-A-KEY", log));
    assertTrue(Arrays.equals(before, Files.readAllBytes(file)));
    assertNotNull(KeyFile.read(file, log));
  }
}
