package io.github.seud0nym.moneyredux.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.BookUnlock;
import io.github.seud0nym.moneyredux.server.book.Cipher;
import io.github.seud0nym.moneyredux.server.book.KeyFile;
import io.github.seud0nym.moneyredux.server.book.PasswordKey;
import io.github.seud0nym.moneyredux.server.book.Rekey;
import io.github.seud0nym.moneyredux.server.book.RekeyCrash;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The start runs the re-key crash recovery before it looks at the book (docs/schema-design.md
 * D18.6; issue #274). Synthetic data, canary names.
 */
class BookStarterRekeyTest {

  private static final String CANARY_PASSWORD = "CANARY_PASSWORD_6e1a";
  private static final String CANARY_DIR = "CANARY_REKEY_START_DIR_2f8c";
  private static final long FROZEN_NANOS = 1_000_000_000_000L;

  @TempDir Path tmp;

  private final ByteArrayOutputStream logBuffer = new ByteArrayOutputStream();
  private final Log log = Log.consoleOnly(new PrintStream(logBuffer, true, UTF_8));

  private Config config(Path bookFile) {
    return new Config(
        Mode.SERVER,
        "127.0.0.1",
        0,
        tmp,
        true,
        tmp.resolve("logs"),
        bookFile,
        Duration.ofSeconds(15));
  }

  private BookHolder start(Path file) {
    return BookStarter.start(
        config(file), log, Locale.getDefault(), new UnlockThrottle(() -> FROZEN_NANOS));
  }

  @Test
  void aPlainBookOpensUnlockedAndStartupRemovesTheCopyOnlyWhenRollbackIsDurable() throws Exception {
    Path file = Files.createDirectory(tmp.resolve(CANARY_DIR)).resolve("book.sqlite");
    Book.create(file, log).close();
    Path copy = Rekey.copyPathFor(file);
    Files.writeString(copy, "CANARY_HALF_WRITTEN_COPY");
    Path copyWal = file.resolveSibling(copy.getFileName() + "-wal");
    Files.writeString(copyWal, "CANARY_COPY_WAL");

    try (BookHolder holder = start(file)) {
      assertEquals(new BookStatus(BookState.UNLOCKED, false), holder.status());
    }

    boolean canSyncFolder = RekeyCrash.canSyncDirectory(file.getParent());
    assertEquals(!canSyncFolder, Files.exists(copy), "retain the marker if rollback cannot sync");
    assertEquals(!canSyncFolder, Files.exists(copyWal), "remove sidecars with the marker");
    assertFalse(logBuffer.toString(UTF_8).contains(CANARY_DIR));
    assertFalse(logBuffer.toString(UTF_8).contains("CANARY_HALF_WRITTEN_COPY"));
  }

  @Test
  void aCrashAtTheBookRenameWhileEncryptingStartsLockedWithTheNewKeyFileAndThePasswordUnlocks()
      throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    Path file = tmp.resolve("crash.sqlite");
    Book.create(file, log).close();
    byte[] newKey = BookUnlock.newDataKey();
    KeyFile newKeys = KeyFile.create(newKey, PasswordKey.utf8Nfc(CANARY_PASSWORD));
    RekeyCrash.runAndCrashAfter(file, null, newKey, newKeys, log, Rekey.Step.BOOK_REPLACED);
    assertTrue(Files.exists(Rekey.newKeyFilePathFor(file)));
    assertFalse(Files.exists(KeyFile.pathFor(file)));
    byte[] newKeysBytes = Files.readAllBytes(Rekey.newKeyFilePathFor(file));

    try (BookHolder holder = start(file)) {
      assertEquals(new BookStatus(BookState.LOCKED, true), holder.status());
      assertFalse(Files.exists(Rekey.newKeyFilePathFor(file)), ".keys.new is finished");
      assertArrayEquals(newKeysBytes, Files.readAllBytes(KeyFile.pathFor(file)));
      BookStatus unlocked =
          holder.unlock(PasswordKey.utf8Nfc(CANARY_PASSWORD), null, "127.0.0.1", true);
      assertEquals(new BookStatus(BookState.UNLOCKED, true), unlocked);
    }
    assertFalse(logBuffer.toString(UTF_8).contains(CANARY_PASSWORD));
  }

  @Test
  void aCrashAtTheBookRenameWhileRemovingEncryptionStartsUnlockedPlainAndKeepsTheKeyFileAside()
      throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    Path file = tmp.resolve("crashdecrypt.sqlite");
    byte[] key = BookUnlock.newDataKey();
    Book.create(file, key, log).close();
    KeyFile.create(key, PasswordKey.utf8Nfc(CANARY_PASSWORD)).write(file, log);
    byte[] keyFileBytes = Files.readAllBytes(KeyFile.pathFor(file));
    RekeyCrash.runAndCrashAfter(file, key, null, null, log, Rekey.Step.BOOK_REPLACED);

    try (BookHolder holder = start(file)) {
      assertEquals(new BookStatus(BookState.UNLOCKED, false), holder.status());
    }
    assertFalse(Files.exists(KeyFile.pathFor(file)));
    assertArrayEquals(keyFileBytes, Files.readAllBytes(Rekey.unusedKeyFilePathFor(file)));
  }
}
