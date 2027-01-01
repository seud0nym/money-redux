package io.github.seud0nym.moneyredux.importer.mny;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.seud0nym.moneyredux.common.fs.OwnerOnly;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.importer.mny.fixtures.SyntheticMoney;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RawArchiveTest {

  @TempDir static Path tmp;
  static Path money;

  @BeforeAll
  static void fixture() throws Exception {
    Log.silenceLibraryLogging();
    money = SyntheticMoney.create(tmp);
  }

  static Path newDir(String name) throws Exception {
    return Files.createDirectories(tmp.resolve(name));
  }

  static TestRun.Result raw(Path out, Path logs, Faults faults) throws Exception {
    return TestRun.run(
        Map.of(),
        faults,
        logs,
        "raw",
        "--money",
        money.toString(),
        "--out",
        out.toString(),
        "--logs",
        logs.toString());
  }

  static Connection open(Path db) throws Exception {
    return DriverManager.getConnection("jdbc:sqlite:" + db);
  }

  static long count(Connection c, String sql) throws Exception {
    try (Statement st = c.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      rs.next();
      return rs.getLong(1);
    }
  }

  @Test
  void archivesEveryTableWithMatchingCounts() throws Exception {
    Path out = newDir("out_ok");
    TestRun.Result r = raw(out, newDir("logs_ok"), Faults.NONE);
    assertEquals(Main.EXIT_PASS, r.exit(), r.console());
    assertTrue(
        r.console()
            .contains(
                "event=raw.verified tables="
                    + SyntheticMoney.TABLES
                    + " rows="
                    + SyntheticMoney.TOTAL_ROWS
                    + " mismatches=0 integrity_ok=true result=PASS"),
        r.console());
    assertTrue(
        r.console()
            .contains(
                "event=raw.table_copied table=TRN table_no="
                    + SyntheticMoney.TRN_TABLE_NO
                    + " columns=20 columns_written=20"
                    + " rows_declared="
                    + SyntheticMoney.TRN_ROWS
                    + " rows_read="
                    + SyntheticMoney.TRN_ROWS
                    + " rows_written="
                    + SyntheticMoney.TRN_ROWS
                    + " match=true"),
        r.console());
    assertTrue(r.console().contains("event=raw.published"));
    assertTrue(r.console().contains("event=run.done result=PASS"));
    assertEquals(
        r.console().strip(), r.logFiles().strip(), "log file must hold exactly the console lines");

    Path db = out.resolve("raw.sqlite");
    assertTrue(Files.isRegularFile(db));
    assertFalse(Files.exists(out.resolve("raw.sqlite.tmp")));
    assertTrue(OwnerOnly.isPrivateFile(db), "raw.sqlite is owner-only, on Windows too");
    if (Posix.supported(db)) {
      assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(db)));
    }

    try (Connection c = open(db)) {
      assertEquals(SyntheticMoney.TABLES, count(c, "SELECT COUNT(*) FROM _raw_table"));
      assertEquals(SyntheticMoney.TRN_ROWS, count(c, "SELECT COUNT(*) FROM TRN"));
      assertEquals(1, count(c, "SELECT COUNT(*) FROM \"" + SyntheticMoney.SPACED_TABLE + "\""));
      assertEquals(1, count(c, "SELECT COUNT(*) FROM \"" + SyntheticMoney.ODD_TABLE + "\""));
      assertEquals(0, count(c, "SELECT COUNT(*) FROM EMPTY_TBL"));
      assertEquals(
          0, count(c, "SELECT COUNT(*) FROM _raw_table t WHERE rows_read <> rows_declared"));
    }
  }

  @Test
  void valuesRoundTripExactly() throws Exception {
    Path out = newDir("out_values");
    assertEquals(Main.EXIT_PASS, raw(out, newDir("logs_values"), Faults.NONE).exit());
    try (Connection c = open(out.resolve("raw.sqlite"));
        Statement st = c.createStatement()) {
      try (ResultSet rs = st.executeQuery("SELECT * FROM ACCT ORDER BY hacct")) {
        rs.next();
        assertEquals(1, rs.getLong("hacct"));
        assertEquals(SyntheticMoney.ACCOUNT, rs.getString("szFull"));
        assertEquals(0, new BigDecimal(rs.getString("amtOpen")).compareTo(SyntheticMoney.AMOUNT));
        assertEquals("1987-06-05T13:14:15", rs.getString("dtOpen"));
        assertEquals(0, rs.getInt("fClosed"));
        assertEquals(0, rs.getInt("at"));
        assertEquals(200, rs.getInt("bKind"), "Access BYTE is unsigned");
        rs.next();
        assertEquals(
            0, new BigDecimal(rs.getString("amtOpen")).compareTo(SyntheticMoney.AMOUNT.negate()));
        rs.next();
        assertNull(rs.getString("szFull"));
        assertNull(rs.getObject("amtOpen"));
        assertNull(rs.getObject("dtOpen"));
        assertNull(rs.getObject("bKind"));
      }
      try (ResultSet rs =
          st.executeQuery("SELECT * FROM TRN WHERE htrn IN (1, 10) ORDER BY htrn")) {
        rs.next();
        assertEquals(SyntheticMoney.REF + 1, rs.getString("szId"));
        assertEquals(SyntheticMoney.MEMO + "_1", rs.getString("mMemo"));
        assertEquals(SyntheticMoney.FLAGS, rs.getLong("grftt"));
        assertEquals(SyntheticMoney.GUID, rs.getString("sguid"));
        assertEquals(SyntheticMoney.DOUBLE, rs.getDouble("dRate"));
        assertEquals((double) SyntheticMoney.FLOAT, rs.getDouble("fRate"));
        assertEquals(0, new BigDecimal(rs.getString("nQty")).compareTo(SyntheticMoney.NUMERIC));
        assertArrayEquals(SyntheticMoney.BLOB, rs.getBytes("rgbBin"));
        assertArrayEquals(SyntheticMoney.BLOB, rs.getBytes("oleBlob"));
        rs.next();
        assertNull(rs.getObject("hacct"));
        assertNull(rs.getObject("sguid"));
        assertNull(rs.getObject("rgbBin"));
      }
      try (ResultSet rs =
          st.executeQuery(
              "SELECT typeof(amt), typeof(dt), typeof(dRate), typeof(rgbBin)"
                  + " FROM TRN WHERE htrn = 1")) {
        rs.next();
        assertEquals(
            List.of("text", "text", "real", "blob"),
            List.of(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)));
      }
      try (ResultSet rs =
          st.executeQuery(
              "SELECT c.access_type, c.sqlite_type, c.precision, c.scale"
                  + " FROM _raw_column c JOIN _raw_table t USING (table_no)"
                  + " WHERE t.name = 'TRN' AND c.name = 'nQty'")) {
        rs.next();
        assertEquals("NUMERIC", rs.getString(1));
        assertEquals("TEXT", rs.getString(2));
        assertEquals(18, rs.getInt(3));
        assertEquals(4, rs.getInt(4));
      }
      assertEquals(
          1,
          count(
              c,
              "SELECT COUNT(*) FROM \""
                  + SyntheticMoney.SPACED_TABLE
                  + "\" WHERE \"Pool Name\" = '"
                  + SyntheticMoney.PAYEE
                  + "'"));
      assertEquals(
          1,
          count(
              c, "SELECT COUNT(*) FROM _raw_meta WHERE key = 'source_format' AND value = 'V2003'"));
    }
  }

  @Test
  void namesAreLoggedPlainQuotedOrByPosition() throws Exception {
    TestRun.Result r = raw(newDir("out_names"), newDir("logs_names"), Faults.NONE);
    assertTrue(r.console().contains("table=\"Advisor Custom Pool\" table_no=3 "), r.console());
    assertTrue(
        r.console()
            .contains(
                "table=#"
                    + SyntheticMoney.ODD_TABLE_NO
                    + " table_no="
                    + SyntheticMoney.ODD_TABLE_NO
                    + " "),
        r.console());
    assertFalse(r.console().contains("Odd"));
  }

  @Test
  void sourceFileIsNotModified() throws Exception {
    byte[] before = sha256(money);
    var mtime = Files.getLastModifiedTime(money);
    raw(newDir("out_src"), newDir("logs_src"), Faults.NONE);
    assertArrayEquals(before, sha256(money));
    assertEquals(mtime, Files.getLastModifiedTime(money));
  }

  @Test
  void failedVerificationKeepsThePreviousArchive() throws Exception {
    Path out = newDir("out_keep");
    assertEquals(Main.EXIT_PASS, raw(out, newDir("logs_keep1"), Faults.NONE).exit());
    byte[] before = sha256(out.resolve("raw.sqlite"));

    Faults dropOne =
        new Faults() {
          @Override
          public boolean dropRow(int tableNo, long row) {
            return tableNo == SyntheticMoney.TRN_TABLE_NO && row == 100;
          }
        };
    TestRun.Result r = raw(out, newDir("logs_keep2"), dropOne);
    assertEquals(Main.EXIT_VERIFY_FAILED, r.exit(), r.console());
    assertTrue(
        r.console()
            .contains(
                "table=TRN table_no="
                    + SyntheticMoney.TRN_TABLE_NO
                    + " columns=20 columns_written=20 rows_declared="
                    + SyntheticMoney.TRN_ROWS
                    + " rows_read="
                    + SyntheticMoney.TRN_ROWS
                    + " rows_written="
                    + (SyntheticMoney.TRN_ROWS - 1)
                    + " match=false"),
        r.console());
    assertTrue(r.console().contains("mismatches=1 integrity_ok=true result=FAIL"));
    assertTrue(r.console().contains("event=raw.discarded reason=COUNT_MISMATCH"));
    assertArrayEquals(before, sha256(out.resolve("raw.sqlite")));
    assertFalse(Files.exists(out.resolve("raw.sqlite.tmp")));
  }

  @Test
  void failureMidTableKeepsThePreviousArchive() throws Exception {
    Path out = newDir("out_fail");
    assertEquals(Main.EXIT_PASS, raw(out, newDir("logs_fail1"), Faults.NONE).exit());
    byte[] before = sha256(out.resolve("raw.sqlite"));
    Faults boom =
        new Faults() {
          @Override
          public void at(Point point, int tableNo, long row) {
            if (point == Point.WRITE_ROW && tableNo == SyntheticMoney.TRN_TABLE_NO && row == 1500) {
              throw new IllegalStateException("x");
            }
          }
        };
    TestRun.Result r = raw(out, newDir("logs_fail2"), boom);
    assertEquals(Main.EXIT_FAILURE, r.exit());
    assertTrue(
        r.console()
            .contains(
                "event=run.failed step=WRITE_RAW reason=EXCEPTION"
                    + " exception=java.lang.IllegalStateException table=TRN table_no="
                    + SyntheticMoney.TRN_TABLE_NO
                    + " row=1500"),
        r.console());
    assertArrayEquals(before, sha256(out.resolve("raw.sqlite")));
    assertFalse(Files.exists(out.resolve("raw.sqlite.tmp")));
  }

  @Test
  void runningOutOfMemoryHasItsOwnExitCode() throws Exception {
    assertOutOfMemory("heap", () -> new OutOfMemoryError("x"));
    assertOutOfMemory("sqlite", () -> new SQLException("x", null, 7));
  }

  private void assertOutOfMemory(String name, Supplier<Throwable> failure) throws Exception {
    Faults full =
        new Faults() {
          @Override
          public void at(Point point, int tableNo, long row) throws Exception {
            if (point == Point.WRITE_ROW && row == 10) {
              if (failure.get() instanceof Error e) {
                throw e;
              }
              throw (Exception) failure.get();
            }
          }
        };
    Path out = newDir("out_memory_" + name);
    TestRun.Result r = raw(out, newDir("logs_memory_" + name), full);
    assertEquals(Main.EXIT_OUT_OF_MEMORY, r.exit(), r.console());
    assertFalse(Files.exists(out.resolve("raw.sqlite.tmp")));
  }

  @Test
  void reservedTableNameIsRefused() throws Exception {
    Path dir = newDir("reserved");
    Path file = dir.resolve("reserved.mny");
    SyntheticMoney.create(file, List.of("_raw_extra"));
    Path logs = newDir("logs_reserved");
    TestRun.Result r =
        TestRun.run(
            Map.of(),
            Faults.NONE,
            logs,
            "raw",
            "--money",
            file.toString(),
            "--out",
            newDir("out_reserved").toString(),
            "--logs",
            logs.toString());
    assertEquals(Main.EXIT_FAILURE, r.exit());
    assertTrue(r.console().contains("step=LIST_TABLES reason=RESERVED_NAME"), r.console());
  }

  @Test
  void sqliteTypesCoverEveryAccessType() {
    for (var t : com.healthmarketscience.jackcess.DataType.values()) {
      assertTrue(
          Arrays.asList("INTEGER", "REAL", "TEXT", "BLOB")
              .contains(
                  io.github.seud0nym.moneyredux.importer.mny.raw.RawArchiverAccess.sqliteType(t)));
    }
  }

  static byte[] sha256(Path p) throws Exception {
    return MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(p));
  }
}
