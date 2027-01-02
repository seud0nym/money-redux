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
import io.github.seud0nym.moneyredux.server.imports.ImportStatus;
import io.github.seud0nym.moneyredux.server.imports.MnyImport;
import io.javalin.http.Context;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A Lock now that is refused with 409 {@code BOOK_BUSY} leaves a recovery-key replacement that is
 * not yet confirmed pending; a lock that succeeds discards it (issue #326).
 */
class BookLockPendingRekeyTest {

  private static final String PASSWORD = "CANARY_PASSWORD_326a";
  private static final String CANARY_UPLOAD = "CANARY_RUNNING_UPLOAD_326b";

  @TempDir Path tmp;

  private final ByteArrayOutputStream out = new ByteArrayOutputStream();
  private final Log log = Log.consoleOnly(new PrintStream(out, true, UTF_8));
  private final CountDownLatch release = new CountDownLatch(1);
  private final AtomicReference<ImportService> service = new AtomicReference<>();

  /** Holds the run until released, then fails it: the import never reaches the book. */
  private final Extractor held =
      (file, password, fullNumbers, workDir) -> {
        try {
          release.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        throw new IllegalStateException("released");
      };

  private BookHolder holder;
  private String issuanceId;
  private char[] lastGroup;

  /** An encrypted, open book with a replacement recovery key issued and not yet confirmed. */
  @BeforeEach
  void issueAReplacementKey() throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    Path file = tmp.resolve("lock.sqlite");
    Book.create(file, log).close();
    holder =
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
            Book.open(file, log));
    BookHolder.Issued first = holder.beginEncrypt(PasswordKey.utf8Nfc(PASSWORD));
    holder.finishEncrypt(first.issuanceId(), lastGroupOf(first));
    BookHolder.Issued next =
        holder.beginRotate(PasswordKey.utf8Nfc(PASSWORD), "test", true).issued();
    issuanceId = next.issuanceId();
    lastGroup = lastGroupOf(next);
  }

  @AfterEach
  void close() {
    release.countDown();
    if (holder != null) {
      holder.close();
    }
    String logged = out.toString(UTF_8);
    assertFalse(logged.contains(PASSWORD));
    assertFalse(logged.contains(CANARY_UPLOAD));
    assertFalse(logged.contains(tmp.toString()));
  }

  @Test
  void aLockThatTimesOutBehindARequestLeavesTheReplacementPending() throws Exception {
    CountDownLatch reading = new CountDownLatch(1);
    CountDownLatch done = new CountDownLatch(1);
    // A book request that is still running: it holds the read lock.
    Thread request =
        new Thread(
            () -> {
              try {
                holder.serve(
                    anonymousRequest(),
                    _ -> {
                      reading.countDown();
                      done.await(30, TimeUnit.SECONDS);
                    });
              } catch (Exception e) {
                throw new IllegalStateException(e);
              }
            });
    request.start();
    try {
      assertTrue(reading.await(10, TimeUnit.SECONDS));
      holder.lockWaitMillis = 50;
      assertBusy();
    } finally {
      done.countDown();
      request.join(10_000);
    }
    assertConfirms();
  }

  @Test
  void anInterruptedLockLeavesTheReplacementPending() {
    Thread.currentThread().interrupt();
    try {
      assertBusy();
    } finally {
      assertTrue(Thread.interrupted(), "the interrupt is kept for the caller");
    }
    assertConfirms();
  }

  @Test
  void aLockRefusedByARunningImportLeavesTheReplacementPending() throws Exception {
    service
        .get()
        .start(
            new ByteArrayInputStream(CANARY_UPLOAD.getBytes(UTF_8)),
            0L,
            null,
            MnyImport.Confirmed.NONE);
    assertBusy();

    release.countDown();
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (ImportStatus.RUNNING.equals(service.get().status().state())) {
      assertTrue(System.nanoTime() < deadline, "the import did not end");
      Thread.sleep(20);
    }
    assertConfirms();
  }

  @Test
  void aLockThatSucceedsDiscardsTheReplacement() {
    assertStatus(BookState.LOCKED, true, holder.lock());
    holder.unlock(PasswordKey.utf8Nfc(PASSWORD), null, "test", true);

    ApiException gone =
        assertThrows(ApiException.class, () -> holder.finishRotate(issuanceId, lastGroup));
    assertEquals(ErrorCode.SETUP_NOT_STARTED, gone.code());
  }

  private void assertBusy() {
    ApiException busy = assertThrows(ApiException.class, holder::lock);
    assertEquals(409, busy.status());
    assertEquals(ErrorCode.BOOK_BUSY, busy.code());
    assertStatus(BookState.UNLOCKED, true, holder.status());
  }

  private void assertConfirms() {
    assertStatus(BookState.UNLOCKED, true, holder.finishRotate(issuanceId, lastGroup));
  }

  private static char[] lastGroupOf(BookHolder.Issued issued) {
    char[] key = issued.recoveryKey();
    return Arrays.copyOfRange(key, key.length - 4, key.length);
  }

  /** A request with nobody signed in, as in standalone, which is all {@code serve} reads. */
  private static Context anonymousRequest() {
    return (Context)
        Proxy.newProxyInstance(
            Context.class.getClassLoader(),
            new Class<?>[] {Context.class},
            (_, method, _) -> method.getReturnType() == Map.class ? Map.of() : null);
  }
}
