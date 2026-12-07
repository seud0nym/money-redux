package io.github.seud0nym.moneyredux.server.imports;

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
 * Test helper: builds a synthetic staging file by applying the importer's seven schema files in
 * order (they are on the test classpath as {@code /schema/...}), then offers small insert helpers.
 * Foreign keys stay off on this connection so rows can be inserted in any order, and so a fixture
 * can hold deliberately inconsistent data. Synthetic canary data only.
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
          "0007_payees_classifications.sql");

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
      }
      for (String script : SCRIPTS) {
        apply(script);
      }
      exec("insert into meta (key, value) values ('schema_version', '7')");
      exec("insert into meta (key, value) values ('extractor_version', 'test')");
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

  /** The finished file. Closes the fixture's connection, so the importer can open it. */
  Path path() {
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
}
