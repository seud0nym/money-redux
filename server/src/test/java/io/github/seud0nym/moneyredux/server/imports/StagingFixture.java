package io.github.seud0nym.moneyredux.server.imports;

import io.github.seud0nym.moneyredux.importer.mny.stage.HoldingValues;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

/**
 * Test helper: builds a synthetic staging file by applying the importer's schema files in order
 * (they are on the test classpath as {@code /schema/...}), then offers small insert helpers. {@link
 * #path()} values the holdings as the extractor does ({@link HoldingValues#store}), so each holding
 * carries the value staging gives it. Foreign keys stay off on this connection so rows can be
 * inserted in any order, and so a fixture can hold deliberately inconsistent data. Synthetic canary
 * data only.
 */
final class StagingFixture implements AutoCloseable {

  private static final List<String> SCRIPTS =
      List.of(
          "0001_staging.sql",
          "0002_classifications_loyalty.sql",
          "0003_investments.sql",
          "0004_loans.sql",
          "0005_budgets.sql",
          "0006_institutions.sql",
          "0007_payees_classifications.sql",
          "0008_source_identity.sql",
          "0009_bill_links.sql",
          "0010_holding_values.sql",
          "0011_card_payment.sql",
          "0012_category_grouping.sql",
          "0013_schedule_line_transfer.sql",
          "0014_auto_enter_days.sql",
          "0015_account_numbers.sql",
          "0016_full_account_numbers.sql",
          "0017_category_flags.sql",
          "0018_source_file_id.sql");

  /** The fixture's {@code meta.source_identity}: one synthetic Money file. */
  static final String IDENTITY = "0123456789abcdef".repeat(4);

  /** The fixture's {@code meta.source_file_id}: Money's own id for that file. */
  static final String FILE_ID = "fedcba9876543210".repeat(4);

  /** The fixture's default {@code meta.source_mtime}: when the synthetic Money file was saved. */
  static final String SAVED_AT = "2026-01-02T03:04:05Z";

  /** The fixture's default {@code meta.extracted_at}: after {@link #SAVED_AT}. */
  static final String EXTRACTED_AT = "2026-01-02T04:00:00Z";

  private final Path file;
  private Connection conn;

  private StagingFixture(Path file) {
    this.file = file;
    try {
      conn = DriverManager.getConnection("jdbc:sqlite:" + file);
      // Rows are inserted out of order (a link set before its target exists) and some fixtures are
      // broken on purpose. Off explicitly: sqlite-jdbc-crypt turns foreign keys on by default.
      try (var st = conn.createStatement()) {
        st.execute("pragma foreign_keys = off");
        // A throwaway file built one autocommit statement at a time. Without these, every
        // statement is a durable commit, which dominated the Windows CI run (disk flushes).
        // Neither setting is stored in the file, so the importer opens it as usual.
        st.execute("pragma journal_mode = off");
        st.execute("pragma synchronous = off");
      }
      for (String script : SCRIPTS) {
        apply(script);
      }
      exec("insert into meta (key, value) values ('schema_version', '18')");
      exec("insert into meta (key, value) values ('source_identity', '" + IDENTITY + "')");
      exec("insert into meta (key, value) values ('source_file_id', '" + FILE_ID + "')");
      exec("insert into meta (key, value) values ('extractor_version', 'test')");
      exec("insert into meta (key, value) values ('source_mtime', '" + SAVED_AT + "')");
      exec("insert into meta (key, value) values ('extracted_at', '" + EXTRACTED_AT + "')");
    } catch (SQLException | IOException e) {
      throw new IllegalStateException("staging fixture could not be built", e);
    }
  }

  /** A new staging file with the given file name in {@code dir}. */
  static StagingFixture create(Path dir, String fileName) {
    return new StagingFixture(dir.resolve(fileName));
  }

  private void apply(String script) throws IOException, SQLException {
    String text;
    try (InputStream in = StagingFixture.class.getResourceAsStream("/schema/" + script)) {
      if (in == null) {
        throw new IllegalStateException("schema resource missing: " + script);
      }
      text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
    StringBuilder stripped = new StringBuilder();
    for (String line : text.split("\n", -1)) {
      int comment = line.indexOf("--");
      stripped.append(comment >= 0 ? line.substring(0, comment) : line).append('\n');
    }
    // The staging scripts have no triggers and no semicolons inside strings, so ';' ends a
    // statement.
    for (String sql : stripped.toString().split(";")) {
      if (!sql.isBlank()) {
        try (Statement st = conn.createStatement()) {
          st.execute(sql);
        }
      }
    }
  }

  /**
   * The finished file. Values its holdings as the extractor does, then closes the fixture's
   * connection, so the importer can open it.
   */
  Path path() {
    if (conn != null) {
      try {
        HoldingValues.store(conn);
      } catch (SQLException e) {
        throw new IllegalStateException("fixture holdings could not be valued", e);
      }
    }
    close();
    return file;
  }

  @Override
  public void close() {
    if (conn != null) {
      try {
        conn.close();
      } catch (SQLException e) {
        throw new IllegalStateException(e);
      }
      conn = null;
    }
  }

  StagingFixture exec(String sql, Object... args) {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      ps.executeUpdate();
    } catch (SQLException e) {
      throw new IllegalStateException("fixture insert failed", e);
    }
    return this;
  }

  /** Sets one column of the row with the given id. */
  StagingFixture set(String table, long id, String column, Object value) {
    return exec("update " + table + " set " + column + " = ? where id = ?", value, id);
  }

  StagingFixture setMeta(String key, String value) {
    return exec("update meta set value = ? where key = ?", value, key);
  }

  StagingFixture deleteMeta(String key) {
    return exec("delete from meta where key = ?", key);
  }

  StagingFixture setUserVersion(int version) {
    try (Statement st = conn.createStatement()) {
      st.execute("pragma user_version = " + version);
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
    return this;
  }

  StagingFixture institution(long id, String name, String notes, boolean hidden) {
    return exec(
        "insert into institution (id, name, notes, is_hidden) values (?, ?, ?, ?)",
        id,
        name,
        notes,
        hidden ? 1 : 0);
  }

  StagingFixture account(long id, String name, String kind, String openedOn, long openingCents) {
    return exec(
        "insert into account (id, name, kind, opened_on, opening_balance_cents)"
            + " values (?, ?, ?, ?, ?)",
        id,
        name,
        kind,
        openedOn,
        openingCents);
  }

  /** The end of the account's number, read from Money. */
  StagingFixture accountNumber(long id, String last4) {
    return exec(
        "update account set account_number_state = 'decoded', account_number_last4 = ? where id = ?",
        last4,
        id);
  }

  /** As {@link #accountNumber(long, String)}, staged with the whole number too. */
  StagingFixture accountNumber(long id, String last4, String full) {
    return accountNumber(id, last4).set("account", id, "account_number_full", full);
  }

  /** Money pays the card in full; its last statement ended on {@code lastStatementOn}, if any. */
  StagingFixture paidInFull(long id, Integer statementDay, String lastStatementOn) {
    return set("account", id, "is_paid_in_full", 1)
        .set("account", id, "statement_day", statementDay)
        .set("account", id, "last_statement_on", lastStatementOn);
  }

  StagingFixture payee(long id, String name, Long parentId, boolean hidden) {
    return exec(
        "insert into payee (id, name, parent_id, is_hidden) values (?, ?, ?, ?)",
        id,
        name,
        parentId,
        hidden ? 1 : 0);
  }

  StagingFixture category(long id, Long parentId, String name, String kind) {
    return exec(
        "insert into category (id, parent_id, name, kind) values (?, ?, ?, ?)",
        id,
        parentId,
        name,
        kind);
  }

  /** One of Money's two category headings, INCOME and EXPENSE. */
  StagingFixture grouping(long id, String name, String kind) {
    return category(id, null, name, kind).set("category", id, "is_grouping", 1);
  }

  StagingFixture classification(long id, String name, Integer slot) {
    return exec(
        "insert into classification (id, name, slot, src_ctid) values (?, ?, ?, ?)",
        id,
        name,
        slot,
        slot == null ? 0 : slot);
  }

  StagingFixture classificationValue(long id, Long classificationId, Long parentId, String name) {
    return exec(
        "insert into classification_value (id, classification_id, parent_id, name)"
            + " values (?, ?, ?, ?)",
        id,
        classificationId,
        parentId,
        name);
  }

  /** A standard, uncleared, non-void transaction; adjust with {@link #set}. */
  StagingFixture txn(long id, long accountId, String postedOn, long amountCents) {
    return exec(
        "insert into txn (id, account_id, posted_on, amount_cents) values (?, ?, ?, ?)",
        id,
        accountId,
        postedOn,
        amountCents);
  }

  StagingFixture split(long txnId, int splitNo, Long categoryId, long amountCents, String memo) {
    return exec(
        "insert into txn_split (txn_id, split_no, category_id, amount_cents, memo)"
            + " values (?, ?, ?, ?, ?)",
        txnId,
        splitNo,
        categoryId,
        amountCents,
        memo);
  }

  /** Makes two transactions the two sides of a transfer. */
  StagingFixture transfer(long txnA, long txnB) {
    set("txn", txnA, "transfer_txn_id", txnB);
    return set("txn", txnB, "transfer_txn_id", txnA);
  }

  StagingFixture splitTransfer(long txnId, int splitNo, long otherTxnId) {
    return exec(
        "insert into split_transfer (txn_id, split_no, transfer_txn_id) values (?, ?, ?)",
        txnId,
        splitNo,
        otherTxnId);
  }

  StagingFixture txnClassification(long txnId, int slot, long valueId) {
    return exec(
        "insert into txn_classification (txn_id, slot, value_id) values (?, ?, ?)",
        txnId,
        slot,
        valueId);
  }

  StagingFixture splitClassification(long txnId, int splitNo, int slot, long valueId) {
    return exec(
        "insert into txn_split_classification (txn_id, split_no, slot, value_id)"
            + " values (?, ?, ?, ?)",
        txnId,
        splitNo,
        slot,
        valueId);
  }

  StagingFixture security(long id, String name) {
    return exec("insert into security (id, name, symbol) values (?, ?, ?)", id, name, "CNRY");
  }

  StagingFixture price(long securityId, String asOf, long priceMicros) {
    return exec(
        "insert into security_price (security_id, as_of, price_micros) values (?, ?, ?)",
        securityId,
        asOf,
        priceMicros);
  }

  StagingFixture holding(long accountId, long securityId, long quantityE6) {
    return exec(
        "insert into holding (account_id, security_id, quantity_e6) values (?, ?, ?)",
        accountId,
        securityId,
        quantityE6);
  }

  /** A non-void investment activity; adjust with {@link #set}. */
  StagingFixture inv(
      long id,
      long accountId,
      String postedOn,
      Long securityId,
      int act,
      long amountCents,
      Long quantityE6,
      Long priceMicros) {
    return exec(
        "insert into investment_txn (id, account_id, posted_on, src_security_id, src_act,"
            + " amount_cents, quantity_e6, price_micros) values (?, ?, ?, ?, ?, ?, ?, ?)",
        id,
        accountId,
        postedOn,
        securityId,
        act,
        amountCents,
        quantityE6,
        priceMicros);
  }

  StagingFixture lot(
      long id,
      long accountId,
      long securityId,
      long quantityE6,
      String openedOn,
      String closedOn,
      Long openHtrn,
      Long closeHtrn) {
    return exec(
        "insert into investment_lot (id, account_id, security_id, quantity_e6, opened_on,"
            + " closed_on, src_open_htrn, src_close_htrn) values (?, ?, ?, ?, ?, ?, ?, ?)",
        id,
        accountId,
        securityId,
        quantityE6,
        openedOn,
        closedOn,
        openHtrn,
        closeHtrn);
  }

  StagingFixture loan(long accountId, Long annualRateE6, Long paymentCents, Long interestCategory) {
    return exec(
        "insert into loan (account_id, annual_rate_e6, payment_cents, interest_category_id)"
            + " values (?, ?, ?, ?)",
        accountId,
        annualRateE6,
        paymentCents,
        interestCategory);
  }

  /** An active schedule; adjust with {@link #set}. */
  StagingFixture schedule(
      long id,
      Long accountId,
      long amountCents,
      String frequency,
      int intervalCount,
      String startOn,
      String nextDueOn) {
    return exec(
        "insert into schedule (id, account_id, amount_cents, frequency, interval_count, start_on,"
            + " next_due_on) values (?, ?, ?, ?, ?, ?, ?)",
        id,
        accountId,
        amountCents,
        frequency,
        intervalCount,
        startOn,
        nextDueOn);
  }

  StagingFixture scheduleSplit(long scheduleId, int splitNo, Long categoryId, long amountCents) {
    return exec(
        "insert into schedule_split (schedule_id, split_no, category_id, amount_cents)"
            + " values (?, ?, ?, ?)",
        scheduleId,
        splitNo,
        categoryId,
        amountCents);
  }

  /** An uncategorised line of a schedule that transfers to an account. */
  StagingFixture scheduleTransferLine(
      long scheduleId, int splitNo, long transferAccountId, long amountCents) {
    return scheduleSplit(scheduleId, splitNo, null, amountCents)
        .exec(
            "update schedule_split set transfer_account_id = ? where schedule_id = ?"
                + " and split_no = ?",
            transferAccountId,
            scheduleId,
            splitNo);
  }

  StagingFixture budget(long id, boolean live, String startsOn) {
    return exec(
        "insert into budget (id, mode, is_live, starts_on) values (?, 'essential', ?, ?)",
        id,
        live ? 1 : 0,
        startsOn);
  }

  StagingFixture budgetGroup(long id, long budgetId, String kind, String name) {
    return exec(
        "insert into budget_group (id, budget_id, kind, name) values (?, ?, ?, ?)",
        id,
        budgetId,
        kind,
        name);
  }

  /** A budget line that is not custom; adjust with {@link #set}. */
  StagingFixture budgetItem(
      long id,
      long budgetId,
      Long groupId,
      Long categoryId,
      Long amountCents,
      String frequency,
      Integer intervalCount,
      Long monthlyCents) {
    return exec(
        "insert into budget_item (id, budget_id, group_id, category_id, amount_cents, frequency,"
            + " interval_count, monthly_cents) values (?, ?, ?, ?, ?, ?, ?, ?)",
        id,
        budgetId,
        groupId,
        categoryId,
        amountCents,
        frequency,
        intervalCount,
        monthlyCents);
  }

  StagingFixture budgetMonth(long itemId, int month, long amountCents) {
    return exec(
        "insert into budget_item_month (item_id, month, amount_cents) values (?, ?, ?)",
        itemId,
        month,
        amountCents);
  }

  StagingFixture goal(long id, String name, String targetOn, Long amountCents) {
    return exec(
        "insert into savings_goal (id, name, target_on, amount_cents) values (?, ?, ?, ?)",
        id,
        name,
        targetOn,
        amountCents);
  }
}
