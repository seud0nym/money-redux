package io.github.seud0nym.moneyredux.server.book;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The canary test for the key file and unlock paths: a canary password, machine key, data key (so
 * canary recovery key and hex) and a canary folder name go through every success and failure path,
 * and none may appear in a log, the console, an exception's text, or the key file itself.
 */
class BookKeysCanaryTest {

  private static final String CANARY_DIR = "CANARY_PERSON_KEYS_8d2b";
  private static final String CANARY_PASSWORD = "CANARY_PASSWORD_5e1d";
  private static final PasswordKey.Params CHEAP = new PasswordKey.Params(64, 1, 1);
  private static final boolean CIPHER = driverHasCipher();

  private static final byte[] PASSWORD = CANARY_PASSWORD.getBytes(UTF_8);
  private static final byte[] MACHINE_KEY = ascii32("CANARY_MACHINE_KEY_0f9e_padpadpa");
  private static final byte[] DATA_KEY = ascii32("CANARY_DATA_KEY_7a3c_padpadpadpad");

  @TempDir Path tmp;

  private ByteArrayOutputStream out;
  private ByteArrayOutputStream console;
  private PrintStream realOut;
  private PrintStream realErr;
  private Log log;
  private Path file;

  /** Every thrown exception's toString and getMessage, collected by {@link #attempt}. */
  private final List<String> thrown = new ArrayList<>();

  @BeforeEach
  void setUp() throws IOException {
    out = new ByteArrayOutputStream();
    console = new ByteArrayOutputStream();
    realOut = System.out;
    realErr = System.err;
    System.setOut(new PrintStream(console, true, UTF_8));
    System.setErr(new PrintStream(console, true, UTF_8));
    log = Log.consoleOnly(new PrintStream(out, true, UTF_8));
    file = Files.createDirectory(tmp.resolve(CANARY_DIR)).resolve("book.db");
  }

  @AfterEach
  void restoreConsole() {
    System.setOut(realOut);
    System.setErr(realErr);
  }

  // ---- helpers ---------------------------------------------------------------------------------

  private static byte[] ascii32(String s) {
    byte[] b = new byte[32];
    byte[] src = s.getBytes(UTF_8);
    System.arraycopy(src, 0, b, 0, Math.min(src.length, 32));
    return b;
  }

  private static boolean driverHasCipher() {
    try (Connection c = ConnectionFactory.inMemory()) {
      return ConnectionFactory.cipherOf(c) != null;
    } catch (SQLException e) {
      throw new IllegalStateException("cannot ask the driver for its cipher", e);
    }
  }

  private static String hex(byte[] b) {
    return HexFormat.of().formatHex(b);
  }

  private static String b64(byte[] b) {
    return Base64.getEncoder().encodeToString(b);
  }

  /** Runs an action; records the exception's text if it throws, and never lets it escape. */
  private void attempt(Runnable action) {
    try {
      action.run();
    } catch (RuntimeException e) {
      thrown.add(String.valueOf(e));
      thrown.add(String.valueOf(e.getMessage()));
    }
  }

  private static void closeQuietly(Book book) {
    book.close();
  }

  private List<String> forbidden(List<String> fromKeyFile) {
    List<String> f = new ArrayList<>();
    // the password
    f.add(CANARY_PASSWORD);
    f.add(hex(PASSWORD));
    f.add(b64(PASSWORD));
    // the machine key
    f.add(hex(MACHINE_KEY));
    f.add(b64(MACHINE_KEY));
    f.add("CANARY_MACHINE_KEY_0f9e");
    // the data key and its recovery forms
    String recovery = new String(RecoveryKey.format(DATA_KEY));
    f.add(recovery);
    f.add(recovery.replace("-", ""));
    f.add(new String(RecoveryKey.hex(DATA_KEY)));
    f.add(hex(DATA_KEY));
    f.add(b64(DATA_KEY));
    f.add("CANARY_DATA_KEY_7a3c");
    // the folder name, in the path of the book and the key file
    f.add(CANARY_DIR);
    f.addAll(fromKeyFile);
    return f;
  }

  /** The salts, nonces and wrapped keys of a key file, as written (base64 strings). */
  private List<String> keyFileValues() throws IOException {
    List<String> values = new ArrayList<>();
    String text = Files.readString(KeyFile.pathFor(file));
    var root = new com.fasterxml.jackson.databind.ObjectMapper().readTree(text);
    values.add(root.get("fileKeyId").asText());
    for (var w : root.get("wraps")) {
      for (String field : new String[] {"salt", "nonce", "wrappedKey"}) {
        if (w.has(field)) {
          values.add(w.get(field).asText());
        }
      }
    }
    return values;
  }

  private void assertNothingLeaked(List<String> keyFileValues) {
    String logged = out.toString(UTF_8);
    String consoleText = console.toString(UTF_8);
    String exceptions = String.join("\n", thrown);
    for (String secret : forbidden(keyFileValues)) {
      assertFalse(logged.contains(secret), "log contains a secret of length " + secret.length());
      assertFalse(
          consoleText.contains(secret), "console contains a secret of length " + secret.length());
      assertFalse(
          exceptions.contains(secret),
          "an exception contains a secret of length " + secret.length());
    }
  }

  private void assertKeyFileHoldsNoSecret() throws IOException {
    String text = Files.readString(KeyFile.pathFor(file));
    for (String secret :
        new String[] {
          CANARY_PASSWORD,
          hex(PASSWORD),
          b64(PASSWORD),
          hex(MACHINE_KEY),
          b64(MACHINE_KEY),
          "CANARY_MACHINE_KEY_0f9e",
          hex(DATA_KEY),
          b64(DATA_KEY),
          "CANARY_DATA_KEY_7a3c",
          new String(RecoveryKey.format(DATA_KEY)),
          new String(RecoveryKey.hex(DATA_KEY))
        }) {
      assertFalse(
          text.contains(secret), "the key file contains a secret of length " + secret.length());
    }
  }

  // ---- tests -----------------------------------------------------------------------------------

  @Test
  void theKeyFileWritingAndReadingPathsLeakNothing() throws IOException {
    KeyFile.create(DATA_KEY, PASSWORD, CHEAP)
        .withMachineWrap(MACHINE_KEY, DATA_KEY)
        .write(file, log);
    assertKeyFileHoldsNoSecret();

    KeyFile read = KeyFile.read(file, log);
    read.unwrap(KeyFile.PASSWORD, PASSWORD);
    read.unwrap(KeyFile.MACHINE, MACHINE_KEY);
    attempt(() -> read.unwrap(KeyFile.PASSWORD, "CANARY_PASSWORD_wrong".getBytes(UTF_8)));
    attempt(() -> read.unwrap(KeyFile.MACHINE, new byte[32]));

    // not found, invalid, and a write that fails because a temp file is in the way
    Path other = file.resolveSibling("other.db");
    attempt(() -> KeyFile.read(other, log));
    Files.writeString(KeyFile.tempPathFor(other), "CANARY_LEFTOVER_BODY");
    attempt(() -> KeyFile.create(DATA_KEY, PASSWORD, CHEAP).write(other, log));
    KeyFile.deleteLeftover(other, log);
    Files.writeString(KeyFile.pathFor(other), CANARY_PASSWORD + hex(DATA_KEY));
    attempt(() -> KeyFile.read(other, log));

    assertTrue(thrown.size() >= 10, "the failure paths were exercised");
    assertNothingLeaked(keyFileValues());
    assertFalse(out.toString(UTF_8).contains("CANARY_LEFTOVER_BODY"));
  }

  @Test
  void theRecoveryKeyParserLeaksNothingOnAnyMalformedKey() {
    String good = new String(RecoveryKey.format(DATA_KEY));
    String typo = good.substring(0, 5) + (good.charAt(5) == 'Z' ? 'Y' : 'Z') + good.substring(6);
    attempt(() -> RecoveryKey.parse(typo));
    attempt(() -> RecoveryKey.parse(good.substring(0, 40)));
    attempt(() -> RecoveryKey.parse(good.replace('C', 'U')));
    attempt(() -> RecoveryKey.parse(""));
    assertTrue(thrown.size() >= 8);
    assertNothingLeaked(List.of());
  }

  @Test
  void everyUnlockSuccessAndFailureLeaksNothing() throws Exception {
    assumeTrue(CIPHER, "needs sqlite-jdbc-crypt");
    Book.create(file, DATA_KEY, log).close();
    KeyFile.create(DATA_KEY, PASSWORD, CHEAP)
        .withMachineWrap(MACHINE_KEY, DATA_KEY)
        .write(file, log);
    List<String> fileValues = keyFileValues();
    String recovery = new String(RecoveryKey.format(DATA_KEY));

    // successes
    closeQuietly(BookUnlock.withPassword(file, PASSWORD, log));
    closeQuietly(BookUnlock.withSecret(file, KeyFile.MACHINE, MACHINE_KEY, log));
    closeQuietly(BookUnlock.withRecoveryKey(file, recovery, log));
    closeQuietly(BookUnlock.withRecoveryKey(file, recovery.toLowerCase().replace("-", " "), log));

    // wrong password, wrong machine key, wrong recovery key, malformed recovery key
    attempt(() -> BookUnlock.withPassword(file, "CANARY_PASSWORD_wrong".getBytes(UTF_8), log));
    attempt(() -> BookUnlock.withSecret(file, KeyFile.MACHINE, new byte[32], log));
    attempt(
        () ->
            BookUnlock.withRecoveryKey(
                file, new String(RecoveryKey.format(BookUnlock.newDataKey())), log));
    attempt(() -> BookUnlock.withRecoveryKey(file, recovery.substring(2), log));

    // another book's key file, and a damaged book
    Path other = file.resolveSibling("other.db");
    byte[] otherKey = BookUnlock.newDataKey();
    Book.create(other, otherKey, log).close();
    KeyFile.create(otherKey, PASSWORD, CHEAP).write(other, log);
    Path foreign = file.resolveSibling("foreign.db");
    Files.copy(file, foreign);
    Files.copy(KeyFile.pathFor(other), KeyFile.pathFor(foreign));
    attempt(() -> BookUnlock.withPassword(foreign, PASSWORD, log));

    Path damaged = file.resolveSibling("damaged.db");
    Files.copy(file, damaged);
    Files.copy(
        KeyFile.pathFor(file), KeyFile.pathFor(damaged), StandardCopyOption.REPLACE_EXISTING);
    byte[] bytes = Files.readAllBytes(damaged);
    Arrays.fill(bytes, 1024, 1100, (byte) 0x5A);
    Files.write(damaged, bytes);
    attempt(() -> BookUnlock.withPassword(damaged, PASSWORD, log));

    // no key file, an invalid key file, a book that is not there
    Path bare = file.resolveSibling("bare.db");
    Files.copy(file, bare);
    attempt(() -> BookUnlock.withPassword(bare, PASSWORD, log));
    Files.writeString(KeyFile.pathFor(bare), CANARY_PASSWORD);
    attempt(() -> BookUnlock.withPassword(bare, PASSWORD, log));
    attempt(() -> BookUnlock.withPassword(file.resolveSibling("missing.db"), PASSWORD, log));

    assertTrue(thrown.size() >= 20, "the failure paths were exercised");
    assertTrue(out.toString(UTF_8).contains("book.unlock_failed"));
    assertNothingLeaked(fileValues);
    assertKeyFileHoldsNoSecret();
  }
}
