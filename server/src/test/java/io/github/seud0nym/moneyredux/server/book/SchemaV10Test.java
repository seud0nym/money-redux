package io.github.seud0nym.moneyredux.server.book;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.seud0nym.moneyredux.common.log.Log;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Flyway V10: investment cash accounts already in a book are left out of the forecast, once (issue
 * #455). Synthetic canary data only.
 */
class SchemaV10Test {

  private static final long STAMP = 1_700_000_000_000L;

  @TempDir Path tmp;

  private Path file;
  private String url;
  private int made;

  /** A book as the version before this migration left it. */
  @BeforeEach
  void bookAtVersionNine() throws SQLException {
    file = tmp.resolve("book.db");
    url = "jdbc:sqlite:" + file;
    Flyway.configure()
        .dataSource(url, null, null)
        .locations("classpath:db/migration")
        .target("9")
        .load()
        .migrate();
    exec(
        "insert or ignore into currency(code, minor_units, is_historic, is_enabled)"
            + " values ('AUD', 2, 0, 1)");
  }

  private void exec(String sql, Object... params) throws SQLException {
    try (Connection c = DriverManager.getConnection(url);
        PreparedStatement ps = c.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        ps.setObject(i + 1, params[i]);
      }
      ps.executeUpdate();
    }
  }

  private long number(String sql, Object... params) throws SQLException {
    try (Connection c = DriverManager.getConnection(url);
        PreparedStatement ps = c.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        ps.setObject(i + 1, params[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  private long account(String kind, int flag) throws SQLException {
    made++;
    String uid = Uid.next();
    exec(
        "insert into account(uid, name, kind, currency_code, opened_on, include_in_forecast,"
            + " created_at_ms, updated_at_ms) values (?, ?, ?, 'AUD', '2020-12-31', ?, ?, ?)",
        uid,
        "CANARY_ACCT_" + made,
        kind,
        flag,
        STAMP,
        STAMP);
    return number("select id from account where uid = ?", uid);
  }

  private void link(long from, long to) throws SQLException {
    exec("update account set related_account_id = ? where id = ?", to, from);
    // The link is older than the migration: put the stamp back.
    exec("update account set updated_at_ms = ? where id = ?", STAMP, from);
  }

  /** Opens the book as the app does, which runs what it has not had. */
  private void upgrade() {
    Log log =
        Log.consoleOnly(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
    Book.open(file, log).close();
  }

  private void assertLeftOut(long id) throws SQLException {
    assertEquals(0, number("select include_in_forecast from account where id = ?", id));
    assertEquals(STAMP + 1, number("select updated_at_ms from account where id = ?", id));
  }

  private void assertUntouched(long id, int flag) throws SQLException {
    assertEquals(flag, number("select include_in_forecast from account where id = ?", id));
    assertEquals(STAMP, number("select updated_at_ms from account where id = ?", id));
  }

  @Test
  void aBankOrCashAccountAnInvestmentAccountLinksToIsLeftOut() throws SQLException {
    long bank = account("bank", 1);
    long cash = account("cash", 1);
    long first = account("investment", 0);
    long second = account("investment", 0);
    link(first, bank);
    link(second, cash);

    upgrade();

    assertLeftOut(bank);
    assertLeftOut(cash);
    assertUntouched(first, 0);
    assertUntouched(second, 0);
  }

  @Test
  void aBankOrCashAccountThatLinksToAnInvestmentAccountIsLeftOut() throws SQLException {
    long investment = account("investment", 1);
    long bank = account("bank", 1);
    long cash = account("cash", 1);
    link(bank, investment);
    link(cash, investment);

    upgrade();

    assertLeftOut(bank);
    assertLeftOut(cash);
    assertUntouched(investment, 1);
  }

  @Test
  void anAccountLinkedFromBothSidesIsStampedOnce() throws SQLException {
    long investment = account("investment", 0);
    long other = account("investment", 0);
    long bank = account("bank", 1);
    link(bank, investment);
    link(investment, bank);
    link(other, bank);

    upgrade();

    assertLeftOut(bank);
  }

  @Test
  void accountsThatAreNotInvestmentCashAreNotTouched() throws SQLException {
    long unlinked = account("bank", 1);
    long bankToBank = account("bank", 1);
    long target = account("cash", 1);
    long card = account("credit_card", 1);
    long linkingCard = account("credit_card", 1);
    long asset = account("asset", 1);
    long first = account("investment", 1);
    long second = account("investment", 1);
    long third = account("investment", 1);
    link(bankToBank, target);
    link(first, card);
    link(linkingCard, first);
    link(second, asset);
    link(third, second);

    upgrade();

    for (long id : new long[] {unlinked, bankToBank, target, card, linkingCard, asset}) {
      assertUntouched(id, 1);
    }
    for (long id : new long[] {first, second, third}) {
      assertUntouched(id, 1);
    }
  }

  @Test
  void aLinkedAccountAlreadyLeftOutIsNotTouched() throws SQLException {
    long bank = account("bank", 0);
    long investment = account("investment", 0);
    link(investment, bank);

    upgrade();

    assertUntouched(bank, 0);
  }

  @Test
  void turnedBackOnItStaysOnWhenTheBookIsOpenedAgain() throws SQLException {
    long bank = account("bank", 1);
    long investment = account("investment", 0);
    link(investment, bank);
    upgrade();
    assertLeftOut(bank);
    exec("update account set include_in_forecast = 1 where id = ?", bank);

    upgrade();

    assertEquals(1, number("select include_in_forecast from account where id = ?", bank));
  }
}
