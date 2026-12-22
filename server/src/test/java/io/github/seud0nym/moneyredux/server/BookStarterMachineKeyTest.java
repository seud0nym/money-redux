package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.BookUnlock;
import io.github.seud0nym.moneyredux.server.book.Cipher;
import io.github.seud0nym.moneyredux.server.book.KeyFile;
import io.github.seud0nym.moneyredux.server.book.MachineKey;
import io.github.seud0nym.moneyredux.server.book.PasswordKey;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Starting an encrypted book with {@code book-key-file} (issue #273): the machine key unlocks it,
 * and any failure leaves it locked. Synthetic data, canary names.
 */
class BookStarterMachineKeyTest {

  private static final String PASSWORD = "CANARY_PASSWORD_4d2e";
  private static final String CANARY_KEY_DIR = "CANARY_START_KEY_DIR_9c40";
  private static final long FROZEN_NANOS = 1_000_000_000_000L;

  @TempDir Path tmp;
  @TempDir Path keys;

  private final ByteArrayOutputStream logBuffer = new ByteArrayOutputStream();
  private final Log log = Log.consoleOnly(new PrintStream(logBuffer, true, StandardCharsets.UTF_8));

  private Path book;
  private byte[] dataKey;

  @BeforeEach
  void encryptedBook() {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    book = tmp.resolve("machine.sqlite");
    dataKey = BookUnlock.newDataKey();
    Book.create(book, dataKey, log).close();
    KeyFile.create(dataKey, PasswordKey.utf8Nfc(PASSWORD)).writeFirst(book, log);
    logBuffer.reset();
  }

  private Config config(Path keyFile, Mode mode) {
    return new Config(
        mode,
        "127.0.0.1",
        0,
        tmp,
        true,
        tmp.resolve("logs"),
        book,
        Duration.ofSeconds(15),
        NetworkAccess.DEFAULT,
        true,
        false,
        false,
        keyFile);
  }

  private BookHolder start(Path keyFile) {
    return BookStarter.start(
        config(keyFile, Mode.SERVER), log, Locale.ROOT, new UnlockThrottle(() -> FROZEN_NANOS));
  }

  /** Adds a machine wrap to the book's key file; returns the key as the API would show it. */
  private String addMachineWrap() {
    byte[] machineKey = MachineKey.create();
    KeyFile keys = KeyFile.read(book, log);
    keys.withMachineWrap(machineKey, dataKey).replace(book, keys.fileKeyId(), log);
    return new String(MachineKey.format(machineKey));
  }

  private Path keyFile(String content) throws Exception {
    Path dir = Files.createDirectories(keys.resolve(CANARY_KEY_DIR));
    Path f = dir.resolve("book.key");
    Files.writeString(f, content);
    return f;
  }

  private String logged() {
    return logBuffer.toString(StandardCharsets.UTF_8);
  }

  @Test
  void aValidMachineKeyFileUnlocksTheBookAtStart() throws Exception {
    String key = addMachineWrap();
    try (BookHolder h = start(keyFile(key))) {
      assertEquals(new BookStatus(BookState.UNLOCKED, true), h.status());
    }
    assertTrue(logged().contains("book.unlocked"), logged());
    assertFalse(logged().contains(key));
    assertFalse(logged().contains(CANARY_KEY_DIR));
  }

  @Test
  void aTrailingNewlineInTheFileIsAccepted() throws Exception {
    String key = addMachineWrap();
    try (BookHolder h = start(keyFile(key + "\n"))) {
      assertEquals(BookState.UNLOCKED, h.status().state());
    }
  }

  @Test
  void noKeyFileConfiguredStartsLockedEvenWithAMachineWrap() throws Exception {
    addMachineWrap();
    try (BookHolder h = start(null)) {
      assertEquals(new BookStatus(BookState.LOCKED, true), h.status());
    }
  }

  @Test
  void aMachineKeyThatIsNotWrappedStartsLockedAndLogsUnlockFailed() throws Exception {
    addMachineWrap();
    String other = new String(MachineKey.format(MachineKey.create()));
    try (BookHolder h = start(keyFile(other))) {
      assertEquals(new BookStatus(BookState.LOCKED, true), h.status());
    }
    assertTrue(logged().contains("book.unlock_failed"), logged());
    assertFalse(logged().contains(other));
  }

  @Test
  void aRevokedMachineKeyStartsLockedAndLogsUnlockFailed() throws Exception {
    String key = addMachineWrap();
    KeyFile keys = KeyFile.read(book, log);
    keys.without(KeyFile.MACHINE).replace(book, keys.fileKeyId(), log);
    try (BookHolder h = start(keyFile(key))) {
      assertEquals(BookState.LOCKED, h.status().state());
    }
    assertTrue(logged().contains("book.unlock_failed"), logged());
  }

  @Test
  void aBookWithNoMachineWrapStartsLockedAndLogsUnlockFailed() throws Exception {
    String key = new String(MachineKey.format(MachineKey.create()));
    try (BookHolder h = start(keyFile(key))) {
      assertEquals(BookState.LOCKED, h.status().state());
    }
    assertTrue(logged().contains("book.unlock_failed"), logged());
  }

  @Test
  void garbageContentStartsLockedAndLogsUnlockFailedWithoutTheContent() throws Exception {
    addMachineWrap();
    try (BookHolder h = start(keyFile("CANARY_GARBAGE_KEY_CONTENT"))) {
      assertEquals(BookState.LOCKED, h.status().state());
    }
    assertTrue(logged().contains("book.unlock_failed"), logged());
    assertFalse(logged().contains("CANARY_GARBAGE_KEY_CONTENT"));
    assertFalse(logged().contains(CANARY_KEY_DIR));
  }

  @Test
  void aKeyWithABadChecksumStartsLockedAndLogsUnlockFailed() throws Exception {
    String key = addMachineWrap();
    char last = key.charAt(key.length() - 1);
    String broken = key.substring(0, key.length() - 1) + (last == 'A' ? 'B' : 'A');
    try (BookHolder h = start(keyFile(broken))) {
      assertEquals(BookState.LOCKED, h.status().state());
    }
    assertTrue(logged().contains("book.unlock_failed"), logged());
  }

  @Test
  void aMissingKeyFileStartsLockedAndLogsUnlockFailed() throws Exception {
    addMachineWrap();
    try (BookHolder h = start(keys.resolve("missing.key"))) {
      assertEquals(BookState.LOCKED, h.status().state());
    }
    assertTrue(logged().contains("book.unlock_failed"), logged());
  }

  @Test
  void aBookThatFailedToUnlockWithTheMachineKeyStillUnlocksWithThePassword() throws Exception {
    addMachineWrap();
    try (BookHolder h = start(keyFile("CANARY_GARBAGE_KEY_CONTENT"))) {
      assertEquals(BookState.LOCKED, h.status().state());
      BookStatus s = h.unlock(PasswordKey.utf8Nfc(PASSWORD), null, "192.0.2.1", true);
      assertEquals(new BookStatus(BookState.UNLOCKED, true), s);
    }
  }

  @Test
  void aPlainBookIgnoresTheKeyFile() throws Exception {
    Path plain = tmp.resolve("plain.sqlite");
    Book.create(plain, log).close();
    book = plain;
    try (BookHolder h = start(keyFile("CANARY_GARBAGE_KEY_CONTENT"))) {
      assertEquals(new BookStatus(BookState.UNLOCKED, false), h.status());
    }
  }
}
