package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.BookStatuses.assertStatus;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.Cipher;
import io.github.seud0nym.moneyredux.server.book.PasswordKey;
import io.github.seud0nym.moneyredux.server.imports.Extractor;
import io.github.seud0nym.moneyredux.server.imports.ImportService;
import io.github.seud0nym.moneyredux.server.imports.MnyImport;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A running import refuses a re-key with 409 {@code BOOK_BUSY}, the book stays as it was, and the
 * confirmed key stays pending so the change can be tried again (docs/schema-design.md D18.6 step
 * 2).
 */
class BookRekeyBusyTest {

  private static final String PASSWORD = "CANARY_PASSWORD_b7e2";
  private static final String CANARY_UPLOAD = "CANARY_RUNNING_UPLOAD_3f9a";

  @TempDir Path tmp;

  private final ByteArrayOutputStream out = new ByteArrayOutputStream();
  private final Log log = Log.consoleOnly(new PrintStream(out, true, UTF_8));
  private final CountDownLatch entered = new CountDownLatch(1);
  private final CountDownLatch release = new CountDownLatch(1);

  /** Holds the run until released, then fails it: the import never reaches the book. */
  private final Extractor held =
      (file, password, fullNumbers, workDir) -> {
        entered.countDown();
        try {
          release.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        throw new IllegalStateException("released");
      };

  @Test
  void aRunningImportRefusesEncryptWithBookBusyAndTheChangeCanBeTriedAgain() throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    Path file = tmp.resolve("busy.sqlite");
    Book.create(file, log).close();
    Book opened = Book.open(file, log);
    AtomicReference<ImportService> service = new AtomicReference<>();
    try (BookHolder h =
        new BookHolder(
            file,
            log,
            Locale.ROOT,
            b -> {
              ImportService s = new ImportService(b, held, tmp.resolve("import-temp"), log);
              service.set(s);
              return s;
            },
            null,
            new UnlockThrottle(),
            BookState.UNLOCKED,
            false,
            opened)) {
      service
          .get()
          .start(
              new ByteArrayInputStream(CANARY_UPLOAD.getBytes(UTF_8)),
              0L,
              null,
              MnyImport.Confirmed.NONE);
      assertTrue(entered.await(10, TimeUnit.SECONDS));

      BookHolder.Issued issued = h.beginEncrypt(PasswordKey.utf8Nfc(PASSWORD));
      char[] key = issued.recoveryKey();
      String id = issued.issuanceId();
      char[] last = Arrays.copyOfRange(key, key.length - 4, key.length);
      ApiException busy = assertThrows(ApiException.class, () -> h.finishEncrypt(id, last.clone()));
      assertEquals(409, busy.status());
      assertEquals(ErrorCode.BOOK_BUSY, busy.code());
      assertStatus(BookState.UNLOCKED, false, h.status());
      assertFalse(Book.encryptedOnDisk(file), "the book is unchanged");

      release.countDown();
      // Once the run has ended, the same confirmed key encrypts the book.
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      BookStatus done = null;
      while (done == null) {
        try {
          done = h.finishEncrypt(id, last.clone());
        } catch (ApiException e) {
          if (e.code() != ErrorCode.BOOK_BUSY || System.nanoTime() > deadline) {
            throw e;
          }
          Thread.sleep(50);
        }
      }
      assertStatus(BookState.UNLOCKED, true, done);
      assertTrue(Book.encryptedOnDisk(file));
    } finally {
      release.countDown();
    }
    String logged = out.toString(UTF_8);
    assertFalse(logged.contains(PASSWORD));
    assertFalse(logged.contains(CANARY_UPLOAD));
    assertFalse(logged.contains(tmp.toString()));
  }
}
