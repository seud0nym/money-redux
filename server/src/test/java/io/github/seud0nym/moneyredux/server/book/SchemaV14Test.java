package io.github.seud0nym.moneyredux.server.book;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.seud0nym.moneyredux.common.log.Log;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;

/**
 * Flyway V14: {@code schedule.auto_enter_days}, how many days before its due date an automatic bill
 * is entered (issue #605).
 */
class SchemaV14Test extends SchemaV1Support {

  private static final String INSERT =
      "insert into schedule(uid, amount_cents, amount_method, frequency, interval_count, start_on,"
          + " next_due_on, auto_enter, auto_enter_days)"
          + " values (?, -100, 'fixed', 'monthly', 1, '2025-01-31', '2025-01-31', ?, ?)";

  @Test
  void theDaysAreZeroUnlessGiven() throws Exception {
    exec(
        "insert into schedule(uid, amount_cents, amount_method, frequency, interval_count,"
            + " start_on, next_due_on)"
            + " values (?, -100, 'fixed', 'monthly', 1, '2025-01-31', '2025-01-31')",
        uid());

    assertEquals(0, scalarLong("select auto_enter_days from schedule"));
  }

  @Test
  void theDaysAreNotNegativeAndOnlyAnAutomaticBillHasThem() throws Exception {
    assertRejected(INSERT, uid(), 1, -1);
    assertRejected(INSERT, uid(), 1, null);
    assertRejected(INSERT, uid(), 1, "CANARY_DAYS");
    assertRejected(INSERT, uid(), 0, 3);
    assertRejected(INSERT, uid(), 1, 32);
    exec(INSERT, uid(), 1, 0);
    exec(INSERT, uid(), 1, 3);
    exec(INSERT, uid(), 0, 0);
    assertEquals(3, count("select count(*) from schedule"));

    assertRejected("update schedule set auto_enter = 0 where auto_enter_days = 3");
    exec("update schedule set auto_enter = 0, auto_enter_days = 0 where auto_enter_days = 3");
  }

  @Test
  void aBookAtVersionThirteenGetsNoDays() throws Exception {
    Path file = Files.createDirectory(tmp.resolve("old")).resolve("book.db");
    String url = "jdbc:sqlite:" + file;
    Flyway.configure()
        .dataSource(url, null, null)
        .locations("classpath:db/migration")
        .target("13")
        .load()
        .migrate();
    try (Connection old = DriverManager.getConnection(url);
        Statement st = old.createStatement()) {
      st.execute(
          "insert into schedule(uid, amount_cents, amount_method, frequency, interval_count,"
              + " start_on, next_due_on, auto_enter) values ('"
              + uid()
              + "', -100, 'fixed', 'monthly', 1, '2025-01-31', '2025-01-31', 1)");
    }

    Log log =
        Log.consoleOnly(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
    Book.open(file, log).close();

    try (Connection upgraded = DriverManager.getConnection(url);
        Statement st = upgraded.createStatement();
        ResultSet rs = st.executeQuery("select auto_enter, auto_enter_days from schedule")) {
      assertTrue(rs.next(), "the bill is kept");
      assertEquals(1, rs.getLong(1));
      assertEquals(0, rs.getLong(2));
    }
  }
}
