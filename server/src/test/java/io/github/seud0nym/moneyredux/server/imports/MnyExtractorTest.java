package io.github.seud0nym.moneyredux.server.imports;

import static io.github.seud0nym.moneyredux.server.db.Tables.PAYEE;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Cipher;
import io.github.seud0nym.moneyredux.server.book.ReadOnlyFile;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The real extract step writes its files with a run key and no private report
 * (docs/schema-design.md D18.7), on the committed synthetic sample.
 */
class MnyExtractorTest {

  private static final Path SAMPLE =
      Path.of("../importer/mny/src/test/resources/synthetic/sample.mny");

  /** A made-up payee of the sample (see its README). */
  private static final String SAMPLE_PAYEE = "Employer";

  @TempDir Path tmp;

  private Path logs() {
    return tmp.resolve("logs");
  }

  private Path workDir(String name) throws Exception {
    return Files.createDirectories(tmp.resolve(name));
  }

  /** A made-up 32-byte key. */
  private static byte[] madeUpKey() {
    byte[] k = new byte[32];
    for (int i = 0; i < k.length; i++) {
      k[i] = (byte) (0xB0 + i);
    }
    return k;
  }

  private static List<Path> filesIn(Path dir) throws Exception {
    try (Stream<Path> s = Files.walk(dir)) {
      return s.filter(Files::isRegularFile).toList();
    }
  }

  private static boolean contains(byte[] haystack, byte[] needle) {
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

  @Test
  void stagingOpensWithTheExtractionsKeyAndImports() throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    Path bookDir = workDir("book");
    try (Extraction e = new MnyExtractor(logs()).extract(SAMPLE, null, true, workDir("run"));
        BookFixture bk = BookFixture.create(bookDir, true)) {
      assertEquals(32, e.key().length);
      assertTrue(e.staging().startsWith(tmp.resolve("run").resolve("out")));

      ImportResult r =
          MnyImport.run(bk.book, e.staging(), e.key(), MnyImport.Confirmed.NONE, null, bk.log);

      assertTrue(r.count(ImportCount.INVESTMENT_TXN) > 0);
      assertEquals(1, bk.dsl().fetchCount(PAYEE, PAYEE.NAME.eq(SAMPLE_PAYEE)));
    }
  }

  @Test
  void textThatIsInStagingIsNotInTheBytesOfAnyFileLeft() throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    Path work = workDir("run");
    try (Extraction e = new MnyExtractor(logs()).extract(SAMPLE, null, false, work)) {
      // The control: read through the key, the text is there.
      try (var c = ReadOnlyFile.connect(e.staging(), e.key());
          var st = c.createStatement();
          var rs =
              st.executeQuery("select count(*) from payee where name = '" + SAMPLE_PAYEE + "'")) {
        assertTrue(rs.next());
        assertEquals(1, rs.getInt(1));
      }

      List<Path> left = filesIn(work.resolve("out"));
      assertTrue(left.contains(e.staging()));
      for (Path f : left) {
        byte[] bytes = Files.readAllBytes(f);
        assertFalse(
            contains(bytes, SAMPLE_PAYEE.getBytes(StandardCharsets.UTF_8)),
            f.getFileName().toString());
        assertFalse(
            contains(bytes, SAMPLE_PAYEE.getBytes(StandardCharsets.UTF_16LE)),
            f.getFileName().toString());
      }
    }
  }

  @Test
  void noPrivateReportIsWritten() throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    Path work = workDir("run");
    try (Extraction _ = new MnyExtractor(logs()).extract(SAMPLE, null, false, work);
        Stream<Path> all = Files.walk(work)) {
      List<String> names = all.map(p -> p.getFileName().toString()).toList();
      assertFalse(names.contains("report"), "a report folder was made");
      assertFalse(names.contains("report.txt"), "a report was written");
    }
  }

  @Test
  void theImporterIsToldToCopyTheMoneyFileIntoTheRunsFolder() throws Exception {
    Path work = workDir("run");

    List<String> args = new MnyExtractor(logs()).arguments(SAMPLE, false, work);

    assertEquals(work.toString(), args.get(args.indexOf("--work") + 1));
  }

  @Test
  void theStartUpSweepRemovesAReadOnlyCopyAKilledRunLeft() throws Exception {
    Path root = workDir("temp");
    Path dir = Files.createDirectories(root.resolve("import-1").resolve("mb-extract-1"));
    Path copy = Files.writeString(dir.resolve("copy.bin"), "CANARY_LEFT_COPY");
    assertTrue(copy.toFile().setReadOnly());

    ImportService.prepareRoot(
        root, Log.consoleOnly(new PrintStream(OutputStream.nullOutputStream())));

    assertFalse(Files.exists(root.resolve("import-1")));
  }

  @Test
  void eachRunMakesItsOwnRandomKey() throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    MnyExtractor extractor = new MnyExtractor(logs());
    try (Extraction first = extractor.extract(SAMPLE, null, false, workDir("run1"));
        Extraction second = extractor.extract(SAMPLE, null, false, workDir("run2"))) {
      assertEquals(32, first.key().length);
      assertEquals(32, second.key().length);
      assertFalse(Arrays.equals(first.key(), new byte[32]), "the key is all zero");
      assertFalse(Arrays.equals(second.key(), new byte[32]), "the key is all zero");
      assertFalse(Arrays.equals(first.key(), second.key()), "two runs share a key");
    }
  }

  @Test
  void closingTheExtractionZeroesTheRunKey() throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    byte[] key = madeUpKey();
    Extraction e = new MnyExtractor(logs(), () -> key).extract(SAMPLE, null, false, workDir("run"));
    assertArrayEquals(madeUpKey(), e.key(), "the supplied key is the run's key");

    e.close();

    assertArrayEquals(new byte[32], key);
  }

  @Test
  void failedExtractZeroesTheKey() throws Exception {
    Path notMoney = tmp.resolve("not-money.mny");
    Files.writeString(notMoney, "CANARY_NOT_A_MONEY_FILE ".repeat(400));
    byte[] key = madeUpKey();
    MnyExtractor extractor = new MnyExtractor(logs(), () -> key);
    Path work = workDir("run");

    ExtractFailed failed =
        assertThrows(ExtractFailed.class, () -> extractor.extract(notMoney, null, false, work));

    assertEquals(ExtractFailed.Kind.FAILED, failed.kind());
    assertArrayEquals(new byte[32], key);
  }

  @Test
  void importersLogsNeverHoldTheKey() throws Exception {
    assumeTrue(Cipher.AVAILABLE, "needs sqlite-jdbc-crypt");
    byte[] key = madeUpKey();
    try (Extraction _ =
        new MnyExtractor(logs(), () -> key).extract(SAMPLE, null, false, workDir("run"))) {
      List<Path> files = filesIn(logs());
      assertFalse(files.isEmpty(), "the importer logged");
      String hex = HexFormat.of().formatHex(madeUpKey());
      for (Path f : files) {
        String text = Files.readString(f, StandardCharsets.ISO_8859_1).toLowerCase();
        assertFalse(text.contains(hex), "a log holds the key");
      }
    }
  }

  @Test
  void onADriverWithoutTheCipherNothingIsWritten() throws Exception {
    assumeFalse(Cipher.AVAILABLE, "only on a driver without the cipher");
    byte[] key = madeUpKey();
    Path work = workDir("run");

    assertThrows(
        ExtractFailed.class,
        () -> new MnyExtractor(logs(), () -> key).extract(SAMPLE, null, false, work));

    for (Path f : filesIn(work)) {
      String name = f.getFileName().toString();
      assertFalse(name.startsWith("raw.sqlite"), name);
      assertFalse(name.startsWith("staging.sqlite"), name);
    }
    assertArrayEquals(new byte[32], key);
  }
}
