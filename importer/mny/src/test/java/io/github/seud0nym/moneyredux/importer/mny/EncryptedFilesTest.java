package io.github.seud0nym.moneyredux.importer.mny;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.importer.mny.fixtures.SyntheticMoney;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The importer's {@code raw.sqlite} and {@code staging.sqlite} written with a run key
 * (docs/schema-design.md D18.7). Synthetic canary data and made-up keys only.
 */
class EncryptedFilesTest {

  static final Map<String, String> ENV = Map.of(Main.PASSWORD_ENV, SyntheticMoney.PASSWORD);
  static final List<String> FILES = List.of("raw.sqlite", "staging.sqlite");
  static final byte[] SQLITE_HEADER = "SQLite format 3\0".getBytes(StandardCharsets.US_ASCII);

  /** Meta keys that hold the time of the run. */
  static final Set<String> TIMESTAMP_KEYS = Set.of("extracted_at");

  @TempDir static Path tmp;
  static Path money;
  static final AtomicInteger seq = new AtomicInteger();

  static Path keyedOut;
  static Path plainOut;
  static Run keyed;
  static Run plain;

  record Run(int exit, String console, String stray, String logFiles) {
    String all() {
      return console + "\n" + stray + "\n" + logFiles;
    }
  }

  /** A made-up 32-byte key; different seeds give different keys. */
  static byte[] key(int seed) {
    byte[] k = new byte[32];
    for (int i = 0; i < k.length; i++) {
      k[i] = (byte) (seed + 7 * i);
    }
    return k;
  }

  @BeforeAll
  static void extractBothWays() throws Exception {
    Log.silenceLibraryLogging();
    money = SyntheticMoney.create(tmp);
    keyedOut = newDir("keyed");
    keyed = extract(keyedOut, key(0xA1));
    plainOut = newDir("plain");
    plain = extract(plainOut, null);
  }

  static Path newDir(String name) throws Exception {
    return Files.createDirectories(
        tmp.resolve(SyntheticMoney.DIR + "_" + name + seq.incrementAndGet()).resolve("out"));
  }

  /** Runs one command in-process with {@code key}, capturing all it writes. */
  static synchronized Run run(byte[] key, Path logs, String... args) throws Exception {
    ByteArrayOutputStream console = new ByteArrayOutputStream();
    ByteArrayOutputStream stray = new ByteArrayOutputStream();
    PrintStream oldOut = System.out;
    PrintStream oldErr = System.err;
    PrintStream strayStream = new PrintStream(stray, true, StandardCharsets.UTF_8);
    List<String> all = new ArrayList<>(List.of(args));
    all.add("--logs");
    all.add(logs.toString());
    int exit;
    try {
      System.setOut(strayStream);
      System.setErr(strayStream);
      exit =
          Main.run(
              all.toArray(String[]::new),
              ENV,
              new PrintStream(console, true, StandardCharsets.UTF_8),
              key);
    } finally {
      System.setOut(oldOut);
      System.setErr(oldErr);
    }
    return new Run(
        exit,
        console.toString(StandardCharsets.UTF_8),
        stray.toString(StandardCharsets.UTF_8),
        TestRun.readLogs(logs));
  }

  static Run extract(Path out, byte[] key) throws Exception {
    return run(
        key,
        out.resolveSibling("logs"),
        "extract",
        "--money",
        money.toString(),
        "--out",
        out.toString(),
        "--private",
        out.resolveSibling("private").toString());
  }

  static Run raw(Path out, byte[] key) throws Exception {
    return run(
        key,
        out.resolveSibling("logs-raw"),
        "raw",
        "--money",
        money.toString(),
        "--out",
        out.toString());
  }

  static Run stage(Path out, byte[] key) throws Exception {
    return run(
        key,
        out.resolveSibling("logs-stage"),
        "stage",
        "--out",
        out.toString(),
        "--private",
        out.resolveSibling("private").toString());
  }

  static boolean contains(byte[] haystack, byte[] needle) {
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

  /**
   * The canaries looked for in file bytes. Those under five characters are left out: they can turn
   * up by chance in ciphertext.
   */
  static List<String> byteCanaries() {
    List<String> all = new ArrayList<>(List.of(SyntheticMoney.PAYEE, SyntheticMoney.MEMO));
    all.add(SyntheticMoney.ACCOUNT);
    SyntheticMoney.CANARIES.stream().filter(c -> c.length() >= 5).forEach(all::add);
    return all;
  }

  static boolean containsText(byte[] bytes, String text) {
    return contains(bytes, text.getBytes(StandardCharsets.UTF_8))
        || contains(bytes, text.getBytes(StandardCharsets.UTF_16LE));
  }

  static List<Path> filesIn(Path dir) throws Exception {
    try (Stream<Path> s = Files.walk(dir)) {
      return s.filter(Files::isRegularFile).sorted().toList();
    }
  }

  /** Every table's rows, sorted, without the meta rows that hold the time of the run. */
  static Map<String, List<String>> dump(SqliteFiles files, Path file) throws Exception {
    Map<String, List<String>> out = new LinkedHashMap<>();
    try (Connection c = files.open(file, true);
        Statement st = c.createStatement()) {
      List<String> tables = new ArrayList<>();
      try (ResultSet rs =
          st.executeQuery(
              "select name from sqlite_master where type = 'table'"
                  + " and name not like 'sqlite_%' order by name")) {
        while (rs.next()) {
          tables.add(rs.getString(1));
        }
      }
      for (String table : tables) {
        List<String> rows = new ArrayList<>();
        try (ResultSet rs = st.executeQuery("select * from \"" + table + "\"")) {
          int n = rs.getMetaData().getColumnCount();
          boolean meta = table.equals("meta") || table.equals("_raw_meta");
          while (rs.next()) {
            if (meta && TIMESTAMP_KEYS.contains(rs.getString(1))) {
              continue;
            }
            List<String> row = new ArrayList<>();
            for (int i = 1; i <= n; i++) {
              Object o = rs.getObject(i);
              row.add(o instanceof byte[] b ? HexFormat.of().formatHex(b) : String.valueOf(o));
            }
            rows.add(String.join("|", row));
          }
        }
        Collections.sort(rows);
        out.put(table, rows);
      }
    }
    return out;
  }

  static String runStart(Run r) {
    return r.console().lines().filter(l -> l.contains("event=run.start")).findFirst().orElse("");
  }

  static void assertCannotOpen(SqliteFiles files, Path file) {
    assertThrows(
        SQLException.class,
        () -> {
          try (Connection c = files.open(file, true);
              Statement st = c.createStatement();
              ResultSet rs = st.executeQuery("select count(*) from sqlite_master")) {
            rs.next();
          }
        });
  }

  /** As {@link CanaryTest#assertNoCanary}, for this class's temporary folder. */
  static void assertNoCanary(String raw) {
    String text = CanaryTest.withoutTimings(raw);
    for (String c : SyntheticMoney.CANARIES) {
      assertFalse(text.contains(c), "leaked canary fragment " + c + ":\n" + text);
    }
    assertFalse(text.contains(tmp.toString()), "leaked a path:\n" + text);
  }

  @Test
  void keyedExtractPublishesFilesWithNoCanaryAndNoSqliteHeader() throws Exception {
    assertEquals(Main.EXIT_PASS, keyed.exit(), keyed.console());
    for (String name : FILES) {
      assertTrue(Files.isRegularFile(keyedOut.resolve(name)), name);
    }
    for (Path f : filesIn(keyedOut)) {
      byte[] bytes = Files.readAllBytes(f);
      for (String canary : byteCanaries()) {
        assertFalse(containsText(bytes, canary), f.getFileName() + " holds " + canary);
      }
      assertFalse(
          bytes.length >= 16 && Arrays.equals(bytes, 0, 16, SQLITE_HEADER, 0, 16),
          f.getFileName() + " begins with the SQLite header");
    }
  }

  @Test
  void plainExtractDoesHoldACanaryInBothFiles() throws Exception {
    assertEquals(Main.EXIT_PASS, plain.exit(), plain.console());
    for (String name : FILES) {
      byte[] bytes = Files.readAllBytes(plainOut.resolve(name));
      assertTrue(containsText(bytes, SyntheticMoney.PAYEE), name);
      assertTrue(Arrays.equals(bytes, 0, 16, SQLITE_HEADER, 0, 16), name);
    }
  }

  @Test
  void keyedRunWritesNeitherCanaryNorKeyToConsoleOrLogs() {
    assertNoCanary(keyed.all());
    assertEquals("", keyed.stray(), "nothing may bypass the logger");
    String hex = HexFormat.of().formatHex(key(0xA1));
    assertFalse(keyed.all().toLowerCase().contains(hex), "the key is logged");
  }

  @Test
  void keyedFilesHoldTheSameRowsAsPlainFiles() throws Exception {
    for (String name : FILES) {
      Map<String, List<String>> expected = dump(SqliteFiles.PLAIN, plainOut.resolve(name));
      Map<String, List<String>> actual = dump(SqliteFiles.keyed(key(0xA1)), keyedOut.resolve(name));
      assertFalse(expected.isEmpty(), name);
      assertEquals(expected.keySet(), actual.keySet(), name);
      for (String table : expected.keySet()) {
        assertEquals(expected.get(table).size(), actual.get(table).size(), name + " " + table);
        assertEquals(expected.get(table), actual.get(table), name + " " + table);
      }
    }
  }

  @Test
  void wrongKeyFailsToOpenWithResultCodeOnly() {
    for (String name : FILES) {
      SQLException e =
          assertThrows(
              SQLException.class,
              () -> SqliteFiles.keyed(key(0x3C)).open(keyedOut.resolve(name), true).close());
      assertNull(e.getMessage(), name);
      assertNull(e.getCause(), name);
      assertEquals(26, e.getErrorCode(), name);
    }
  }

  @Test
  void keyedFilesDoNotOpenWithoutAKey() {
    for (String name : FILES) {
      assertCannotOpen(SqliteFiles.PLAIN, keyedOut.resolve(name));
    }
  }

  @Test
  void rawThenStageWithTheSameKeyPublishesEncryptedStaging() throws Exception {
    Path out = newDir("two-step");
    byte[] k = key(0x51);
    Run r = raw(out, k);
    assertEquals(Main.EXIT_PASS, r.exit(), r.console());
    Run s = stage(out, k);
    assertEquals(Main.EXIT_PASS, s.exit(), s.console());
    assertArrayEquals(key(0x51), k, "the caller's array is unchanged");
    assertFalse(
        containsText(Files.readAllBytes(out.resolve("staging.sqlite")), SyntheticMoney.PAYEE));
    assertFalse(dump(SqliteFiles.keyed(k), out.resolve("staging.sqlite")).isEmpty());
  }

  @Test
  void stageWithAnotherKeyFailsAndLeavesNoStagingOrTempFile() throws Exception {
    Path out = newDir("other-key");
    assertEquals(Main.EXIT_PASS, raw(out, key(0x51)).exit());
    byte[] other = key(0x77);
    Run s = stage(out, other);
    assertEquals(Main.EXIT_FAILURE, s.exit(), s.console());
    assertArrayEquals(key(0x77), other, "the caller's array is unchanged after a failure");
    assertNoStaging(out);
    assertNoCanary(s.all());
    assertFalse(s.all().toLowerCase().contains(HexFormat.of().formatHex(other)));
  }

  @Test
  void stageWithoutAKeyOnAnEncryptedRawFails() throws Exception {
    Path out = newDir("no-key");
    assertEquals(Main.EXIT_PASS, raw(out, key(0x51)).exit());
    Run s = stage(out, null);
    assertEquals(Main.EXIT_FAILURE, s.exit(), s.console());
    assertNoStaging(out);
    assertNoCanary(s.all());
  }

  static void assertNoStaging(Path out) throws Exception {
    assertFalse(Files.exists(out.resolve("staging.sqlite")));
    for (Path f : filesIn(out)) {
      assertFalse(f.getFileName().toString().contains(".tmp"), "a temporary file is left");
    }
  }

  @Test
  void callersKeyArrayIsUnchangedByARun() throws Exception {
    byte[] k = key(0xA1);
    Run r = extract(newDir("unchanged"), k);
    assertEquals(Main.EXIT_PASS, r.exit(), r.console());
    assertArrayEquals(key(0xA1), k);
  }

  @Test
  void keyOfTheWrongLengthIsRefusedAndNothingIsWritten() throws Exception {
    for (int length : new int[] {0, 16, 31, 33, 64}) {
      Path out = newDir("length");
      assertThrows(IllegalArgumentException.class, () -> extract(out, new byte[length]));
      assertTrue(filesIn(out).isEmpty(), "length " + length);
    }
  }

  @Test
  void runStartSaysWhetherTheRunIsEncrypted() {
    assertTrue(runStart(keyed).contains("encrypted=true"), keyed.console());
    assertTrue(runStart(plain).contains("encrypted=false"), plain.console());
  }
}
