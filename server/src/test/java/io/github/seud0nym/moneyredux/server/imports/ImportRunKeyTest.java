package io.github.seud0nym.moneyredux.server.imports;

import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT;
import static io.github.seud0nym.moneyredux.server.db.Tables.IMPORT_RUN;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.seud0nym.moneyredux.server.book.Cipher;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The run key's life in {@link ImportService}: used to read staging, and zeroed before anyone is
 * told the run ended (docs/schema-design.md D18.7). A fake extractor; canary data and made-up keys.
 */
class ImportRunKeyTest {

  @TempDir Path tmp;

  private BookFixture bk;

  /** The final status, and a copy of the key array as it was when a listener got that status. */
  private record Ended(ImportStatus status, byte[] keyThen) {}

  @BeforeEach
  void setUp() throws Exception {
    bk = BookFixture.create(Files.createDirectories(tmp.resolve("book")), true);
  }

  @AfterEach
  void tearDown() {
    bk.close();
  }

  private static byte[] madeUpKey(int seed) {
    byte[] k = new byte[32];
    for (int i = 0; i < k.length; i++) {
      k[i] = (byte) (seed + i);
    }
    return k;
  }

  /** A synthetic staging file in {@code work}, encrypted with {@code key}. */
  private static Path encryptedStaging(Path work, byte[] key) {
    Path plain = StagingSamples.minimal(work, "plain.sqlite");
    Path staging = work.resolve("staging.sqlite");
    try (var c = DriverManager.getConnection("jdbc:sqlite:" + plain);
        var st = c.createStatement()) {
      st.execute(
          "vacuum into '"
              + ("file://" + staging.toAbsolutePath().toUri().getRawPath()).replace("'", "''")
              + "?cipher=sqlcipher&legacy=4&key=x%27"
              + HexFormat.of().formatHex(key)
              + "%27'");
    } catch (SQLException e) {
      throw new IllegalStateException("staging could not be encrypted", e);
    }
    try {
      // Only once the connection is closed: Windows does not delete an open file.
      Files.delete(plain);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return staging;
  }

  private Ended run(Extractor extractor, byte[] watched) throws Exception {
    CompletableFuture<Ended> ended = new CompletableFuture<>();
    try (ImportService service =
        new ImportService(bk.book, extractor, tmp.resolve("import-temp"), bk.log)) {
      service.onChange(
          s -> {
            if (!ImportStatus.RUNNING.equals(s.state())) {
              ended.complete(new Ended(s, watched.clone()));
            }
          });
      service.start(
          new ByteArrayInputStream("CANARY_UPLOAD".getBytes(StandardCharsets.UTF_8)),
          0L,
          null,
          MnyImport.Confirmed.NONE);
      return ended.get(60, TimeUnit.SECONDS);
    }
  }

  private void assertBookUnchanged() {
    assertEquals(0, bk.dsl().fetchCount(ACCOUNT));
    assertEquals(0, bk.dsl().fetchCount(TXN));
    assertEquals(0, bk.dsl().fetchCount(IMPORT_RUN));
  }

  @Test
  void encryptedStagingImportsAndTheKeyIsZeroWhenDoneIsPublished() throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    byte[] key = madeUpKey(0x40);

    Ended e =
        run((m, p, fullNumbers, work) -> new Extraction(encryptedStaging(work, key), key), key);

    assertEquals(ImportStatus.DONE, e.status().state(), e.status().reason());
    assertArrayEquals(new byte[32], e.keyThen());
    // The staged transaction, and the account's opening balance.
    assertEquals(2, bk.dsl().fetchCount(TXN));
    assertFalse(bk.logged().toLowerCase().contains(HexFormat.of().formatHex(madeUpKey(0x40))));
  }

  @Test
  void wrongKeyFailsAsUnreadableAndTheKeyIsZeroWhenFailedIsPublished() throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    byte[] wrong = madeUpKey(0x60);

    Ended e =
        run(
            (m, p, fullNumbers, work) ->
                new Extraction(encryptedStaging(work, madeUpKey(0x40)), wrong),
            wrong);

    assertEquals(ImportStatus.FAILED, e.status().state());
    assertEquals("STAGING_UNREADABLE", e.status().reason());
    assertArrayEquals(new byte[32], e.keyThen());
    assertBookUnchanged();
  }

  @Test
  void keyIsZeroWhenARunFailsForWantOfStaging() throws Exception {
    byte[] key = madeUpKey(0x40);

    Ended e =
        run((m, p, fullNumbers, work) -> new Extraction(work.resolve("none.sqlite"), key), key);

    assertEquals(ImportStatus.FAILED, e.status().state());
    assertEquals("STAGING_NOT_FOUND", e.status().reason());
    assertArrayEquals(new byte[32], e.keyThen());
    assertBookUnchanged();
  }

  @Test
  void plainStagingWithNoKeyStillImports() throws Exception {
    Ended e =
        run(
            (m, p, fullNumbers, work) ->
                new Extraction(StagingSamples.minimal(work, "staging.sqlite"), null),
            new byte[0]);

    assertEquals(ImportStatus.DONE, e.status().state(), e.status().reason());
  }

  @Test
  void importWithAWrongOrMissingKeyIsStagingUnreadable() throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    Path staging =
        encryptedStaging(Files.createDirectories(tmp.resolve("direct")), madeUpKey(0x40));

    for (byte[] key : new byte[][] {madeUpKey(0x60), null}) {
      ImportException e =
          assertThrows(
              ImportException.class,
              () -> MnyImport.run(bk.book, staging, key, MnyImport.Confirmed.NONE, null, bk.log));
      assertEquals(ImportException.Reason.STAGING_UNREADABLE, e.reason());
    }
    assertBookUnchanged();
  }

  @Test
  void closingAnExtractionZeroesItsOwnArrayAndIsSafeToRepeat() {
    byte[] key = madeUpKey(0x40);
    Extraction e = new Extraction(tmp.resolve("staging.sqlite"), key);

    e.close();
    e.close();

    assertArrayEquals(new byte[32], key, "the array is owned, not copied");
    assertDoesNotThrow(() -> new Extraction(tmp.resolve("staging.sqlite"), null).close());
  }

  @Test
  void extractionsTextShowsNeitherPathNorKey() {
    byte[] key = madeUpKey(0x40);
    try (Extraction e = new Extraction(tmp.resolve("CANARY_STAGING.sqlite"), key)) {
      String text = e.toString();
      assertFalse(text.contains("CANARY_STAGING"));
      assertFalse(text.contains(tmp.toString()));
      assertFalse(text.toLowerCase().contains(HexFormat.of().formatHex(key)));
      assertFalse(text.contains(java.util.Arrays.toString(key)));
    }
  }
}
