package io.github.seud0nym.moneyredux.server.book;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.seud0nym.moneyredux.common.log.Log;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;

/**
 * Flyway V12: what reconciliation adds to {@code statement}, and {@code statement_cleared_before}
 * (issue #530, D22). Synthetic canary data only.
 */
class SchemaV12Test extends SchemaV1Support {

  static final Set<String> V12_TABLES = Set.of("statement_cleared_before");

  private static final List<String> OTHER_KINDS =
      List.of("bank", "cash", "asset", "liability", "loan", "investment");

  private static final String STATEMENT =
      "insert into statement(uid, account_id, statement_on, opening_balance_cents,"
          + " closing_balance_cents, status, minimum_payment_cents, payment_due_on,"
          + " fee_txn_id, interest_txn_id, adjustment_txn_id)"
          + " values (?, ?, ?, 0, -424242, 'done', ?, ?, ?, ?, ?)";

  private static final String NOTE =
      "insert into statement_cleared_before(statement_id, txn_id) values (?, ?)";

  private long stmt(long account, String on, String status) throws SQLException {
    return insert(
        "insert into statement(uid, account_id, statement_on, opening_balance_cents,"
            + " closing_balance_cents, status) values (?, ?, ?, 0, -424242, ?)",
        uid(),
        account,
        on,
        status);
  }

  private long card(String name) throws SQLException {
    return account(name, "credit_card");
  }

  private long fee(long account) throws SQLException {
    return standardTxn(account, "2024-01-31", -777);
  }

  private void set(long statement, String column, Object value) throws SQLException {
    exec("update statement set " + column + " = ? where id = ?", value, statement);
  }

  private void assertSetRejected(long statement, String column, Object value) {
    assertRejected("update statement set " + column + " = ? where id = ?", value, statement);
  }

  private Object get(long statement, String column) throws SQLException {
    return scalar("select " + column + " from statement where id = ?", statement);
  }

  private void note(long statement, long txn) throws SQLException {
    exec(NOTE, statement, txn);
  }

  private long notes() throws SQLException {
    return count("select count(*) from statement_cleared_before");
  }

  private long noteTombstones() throws SQLException {
    return count("select count(*) from deleted_row where table_name = 'statement_cleared_before'");
  }

  private long noteTime(long statement, long txn) throws SQLException {
    return scalarLong(
        "select updated_at_ms from statement_cleared_before where statement_id = ? and txn_id = ?",
        statement,
        txn);
  }

  private void tick(long statement, long txn) throws SQLException {
    exec("update txn set cleared_state = 'cleared', statement_id = ? where id = ?", statement, txn);
  }

  private void untick(long txn) throws SQLException {
    exec("update txn set cleared_state = 'uncleared', statement_id = null where id = ?", txn);
  }

  // ---- minimum payment and due date ----

  @Test
  void aNewStatementHasNoneOfTheNewColumnsSet() throws Exception {
    long s = stmt(card("CANARY_CARD"), "2024-01-31", "open");
    for (String column :
        List.of("minimum_payment_cents", "payment_due_on", "fee_txn_id", "interest_txn_id")) {
      assertNull(get(s, column), column);
    }
  }

  @Test
  void theMinimumPaymentIsAWholeNumberOfCentsFromZeroUp() throws Exception {
    long s = stmt(card("CANARY_CARD"), "2024-01-31", "open");
    for (long good : new long[] {0, 1, 424242}) {
      set(s, "minimum_payment_cents", good);
      assertEquals(good, ((Number) get(s, "minimum_payment_cents")).longValue());
    }
    for (Object bad : new Object[] {-1, -424242, "CANARY_AMOUNT", 1.5}) {
      assertSetRejected(s, "minimum_payment_cents", bad);
    }
    set(s, "minimum_payment_cents", null);
    assertNull(get(s, "minimum_payment_cents"));
  }

  @Test
  void thePaymentDueDateIsARealDate() throws Exception {
    long s = stmt(card("CANARY_CARD"), "2024-01-31", "open");
    for (String good : List.of("2024-02-29", "2024-04-30", "2024-12-31", "2025-01-01")) {
      set(s, "payment_due_on", good);
      assertEquals(good, get(s, "payment_due_on"));
    }
    for (String bad :
        List.of("2024-02-30", "2023-02-29", "2024-04-31", "2024-13-01", "", "CANARY_DATE")) {
      assertSetRejected(s, "payment_due_on", bad);
    }
    set(s, "payment_due_on", null);
    assertNull(get(s, "payment_due_on"));
  }

  @Test
  void onlyACardStatementIsInsertedWithAMinimumOrADueDate() throws Exception {
    for (String kind : OTHER_KINDS) {
      long a = account("CANARY_" + kind, kind);
      assertRejected(STATEMENT, uid(), a, "2024-01-31", 0, null, null, null, null);
      assertRejected(STATEMENT, uid(), a, "2024-01-31", 4242, null, null, null, null);
      assertRejected(STATEMENT, uid(), a, "2024-01-31", null, "2024-02-29", null, null, null);
      exec(STATEMENT, uid(), a, "2024-01-31", null, null, null, null, null);
    }
    exec(STATEMENT, uid(), card("CANARY_CARD"), "2024-01-31", 0, "2024-02-29", null, null, null);
  }

  @Test
  void onlyACardStatementIsUpdatedWithAMinimumOrADueDate() throws Exception {
    for (String kind : OTHER_KINDS) {
      long s = stmt(account("CANARY_" + kind, kind), "2024-01-31", "open");
      assertSetRejected(s, "minimum_payment_cents", 0);
      assertSetRejected(s, "minimum_payment_cents", 4242);
      assertSetRejected(s, "payment_due_on", "2024-02-29");
      set(s, "minimum_payment_cents", null);
      set(s, "payment_due_on", null);
    }
  }

  @Test
  void aStatementWithAMinimumOrADueDateMovesOnlyToAnotherCard() throws Exception {
    long from = card("CANARY_CARD_A");
    long to = card("CANARY_CARD_B");
    long bank = account("CANARY_BANK", "bank");
    long minimum = stmt(from, "2024-01-31", "done");
    set(minimum, "minimum_payment_cents", 0);
    long due = stmt(from, "2024-02-29", "done");
    set(due, "payment_due_on", "2024-03-31");
    long neither = stmt(from, "2024-03-31", "done");

    assertSetRejected(minimum, "account_id", bank);
    assertSetRejected(due, "account_id", bank);
    assertEquals(from, ((Number) get(minimum, "account_id")).longValue());
    assertEquals(from, ((Number) get(due, "account_id")).longValue());

    set(minimum, "account_id", to);
    set(due, "account_id", to);
    set(neither, "account_id", bank);
  }

  @Test
  void aCardThatBecomesAnotherKindHasBothClearedOnItsStatementsOnly() throws Exception {
    for (String kind : OTHER_KINDS) {
      long changed = card("CANARY_CARD_CHANGED_" + kind);
      long kept = card("CANARY_CARD_KEPT_" + kind);
      long done = stmt(changed, "2024-01-31", "done");
      long open = stmt(changed, "2024-02-29", "open");
      long other = stmt(kept, "2024-01-31", "done");
      for (long s : new long[] {done, open, other}) {
        set(s, "minimum_payment_cents", 4242);
        set(s, "payment_due_on", "2024-03-31");
      }

      exec("update account set kind = ? where id = ?", kind, changed);

      for (long s : new long[] {done, open}) {
        assertNull(get(s, "minimum_payment_cents"), kind);
        assertNull(get(s, "payment_due_on"), kind);
        assertEquals(-424242L, ((Number) get(s, "closing_balance_cents")).longValue());
      }
      assertEquals(4242L, ((Number) get(other, "minimum_payment_cents")).longValue());
      assertEquals("2024-03-31", get(other, "payment_due_on"));
    }
  }

  @Test
  void anotherChangeToACardKeepsBoth() throws Exception {
    long a = card("CANARY_CARD");
    long s = stmt(a, "2024-01-31", "done");
    set(s, "minimum_payment_cents", 4242);
    set(s, "payment_due_on", "2024-02-29");

    exec("update account set name = 'CANARY_CARD_RENAMED', kind = 'credit_card' where id = ?", a);

    assertEquals(4242L, ((Number) get(s, "minimum_payment_cents")).longValue());
    assertEquals("2024-02-29", get(s, "payment_due_on"));
  }

  // ---- unfinished statements ----

  @Test
  void anAccountCanHaveSeveralOpenStatements() throws Exception {
    long a = account("CANARY_BANK", "bank");
    stmt(a, "2023-12-31", "open");
    stmt(a, "2024-01-31", "open");
    long done = stmt(a, "2024-02-29", "done");
    set(done, "status", "open");
    assertEquals(
        3, count("select count(*) from statement where account_id = ? and status = 'open'", a));
    assertEquals(0, count("select count(*) from sqlite_schema where name = 'statement_one_open'"));
  }

  @Test
  void anAccountStillHasOneStatementForADate() throws Exception {
    long a = account("CANARY_BANK", "bank");
    stmt(a, "2024-12-31", "open");
    assertStatementRejected(a, "2024-12-31", "open");
    assertStatementRejected(a, "2024-12-31", "done");
  }

  private void assertStatementRejected(long account, String on, String status) {
    assertThrows(SQLException.class, () -> stmt(account, on, status));
  }

  // ---- fee and interest transactions ----

  @Test
  void theFeeAndInterestTransactionsMustExist() throws Exception {
    long a = account("CANARY_BANK", "bank");
    long s = stmt(a, "2024-01-31", "open");
    for (String column : List.of("fee_txn_id", "interest_txn_id")) {
      assertSetRejected(s, column, 999_999L);
    }
    assertRejected(STATEMENT, uid(), a, "2024-02-29", null, null, 999_999L, null, null);
    assertRejected(STATEMENT, uid(), a, "2024-02-29", null, null, null, 999_999L, null);
    exec(STATEMENT, uid(), a, "2024-02-29", null, null, fee(a), fee(a), fee(a));
  }

  @Test
  void deletingTheFeeOrInterestTransactionClearsOnlyItsLink() throws Exception {
    long a = account("CANARY_BANK", "bank");
    long s = stmt(a, "2024-01-31", "open");
    long f = fee(a);
    long i = fee(a);
    set(s, "fee_txn_id", f);
    set(s, "interest_txn_id", i);

    exec("delete from txn where id = ?", f);
    assertNull(get(s, "fee_txn_id"));
    assertEquals(i, ((Number) get(s, "interest_txn_id")).longValue());

    exec("delete from txn where id = ?", i);
    assertNull(get(s, "interest_txn_id"));
    assertEquals(1, count("select count(*) from statement where id = ?", s));
  }

  @Test
  void aTransactionIsTheFeeOrTheInterestOfOneStatementAtMost() throws Exception {
    long a = account("CANARY_BANK", "bank");
    long first = stmt(a, "2024-01-31", "done");
    long second = stmt(a, "2024-02-29", "open");
    for (String column : List.of("fee_txn_id", "interest_txn_id")) {
      long t = fee(a);
      set(first, column, t);
      assertSetRejected(second, column, t);
      assertNull(get(second, column));
    }
  }

  @Test
  void theFeeInterestAndAdjustmentAreDifferentTransactions() throws Exception {
    long a = account("CANARY_BANK", "bank");
    long t = fee(a);
    assertRejected(STATEMENT, uid(), a, "2024-01-31", null, null, t, t, null);
    assertRejected(STATEMENT, uid(), a, "2024-01-31", null, null, t, null, t);
    assertRejected(STATEMENT, uid(), a, "2024-01-31", null, null, null, t, t);

    List<String> columns = List.of("fee_txn_id", "interest_txn_id", "adjustment_txn_id");
    for (String held : columns) {
      long s = stmt(a, "2024-0" + (columns.indexOf(held) + 2) + "-28", "open");
      long own = fee(a);
      set(s, held, own);
      for (String other : columns) {
        if (!other.equals(held)) {
          assertSetRejected(s, other, own);
        }
      }
    }
  }

  @Test
  void theFeeAndInterestLinksStayWhenTheTransactionsAreUnticked() throws Exception {
    long a = account("CANARY_BANK", "bank");
    long s = stmt(a, "2024-01-31", "open");
    long f = fee(a);
    long i = fee(a);
    set(s, "fee_txn_id", f);
    set(s, "interest_txn_id", i);
    tick(s, f);
    tick(s, i);

    untick(f);
    untick(i);

    assertEquals(f, ((Number) get(s, "fee_txn_id")).longValue());
    assertEquals(i, ((Number) get(s, "interest_txn_id")).longValue());
  }

  // ---- statement_cleared_before ----

  @Test
  void aTransactionIsNotedOnceForAStatementAndCanBeOnSeveral() throws Exception {
    long a = account("CANARY_BANK", "bank");
    long first = stmt(a, "2024-01-31", "open");
    long second = stmt(a, "2024-02-29", "open");
    long t = fee(a);
    long u = fee(a);
    note(first, t);
    assertRejected(NOTE, first, t);
    note(second, t);
    note(first, u);
    assertEquals(3, notes());
  }

  @Test
  void theStatementAndTheTransactionMustExist() throws Exception {
    long a = account("CANARY_BANK", "bank");
    long s = stmt(a, "2024-01-31", "open");
    long t = fee(a);
    assertRejected(NOTE, null, t);
    assertRejected(NOTE, s, null);
    assertRejected(NOTE, 999_999L, t);
    assertRejected(NOTE, s, 999_999L);
  }

  @Test
  void theNoteStaysWhenTheTransactionIsUnticked() throws Exception {
    long a = account("CANARY_BANK", "bank");
    long s = stmt(a, "2024-01-31", "open");
    long t = txn(a, "2024-01-31", "standard", -777, "cleared");
    tick(s, t);
    note(s, t);

    untick(t);

    assertEquals(1, notes());
  }

  @Test
  void deletingAStatementDeletesItsNotesWithoutTombstonesOfTheirOwn() throws Exception {
    long a = account("CANARY_BANK", "bank");
    long gone = stmt(a, "2024-01-31", "open");
    long kept = stmt(a, "2024-02-29", "open");
    long t = fee(a);
    long f = fee(a);
    set(gone, "fee_txn_id", f);
    note(gone, t);
    note(kept, t);

    exec("delete from statement where id = ?", gone);

    assertEquals(1, notes());
    assertEquals(kept, scalarLong("select statement_id from statement_cleared_before"));
    assertEquals(0, noteTombstones());
    assertEquals(2, count("select count(*) from txn where id in (?, ?)", t, f));
  }

  @Test
  void deletingATransactionDeletesItsNotesWithoutTombstonesOfTheirOwn() throws Exception {
    long a = account("CANARY_BANK", "bank");
    long first = stmt(a, "2024-01-31", "open");
    long second = stmt(a, "2024-02-29", "open");
    long gone = fee(a);
    long kept = fee(a);
    note(first, gone);
    note(second, gone);
    note(first, kept);

    exec("delete from txn where id = ?", gone);

    assertEquals(1, notes());
    assertEquals(kept, scalarLong("select txn_id from statement_cleared_before"));
    assertEquals(0, noteTombstones());
  }

  @Test
  void deletingANoteLeavesATombstoneKeyedByTheTwoUids() throws Exception {
    long a = account("CANARY_BANK", "bank");
    long s = stmt(a, "2024-01-31", "open");
    long t = fee(a);
    note(s, t);

    exec("delete from statement_cleared_before where statement_id = ? and txn_id = ?", s, t);

    assertEquals(0, notes());
    assertEquals(
        List.of(List.of("[\"" + uidOf("statement", s) + "\",\"" + uidOf("txn", t) + "\"]")),
        rows("select row_key from deleted_row where table_name = 'statement_cleared_before'"));
  }

  @Test
  void theKeyColumnsOfANoteCannotChange() throws Exception {
    long a = account("CANARY_BANK", "bank");
    long s = stmt(a, "2024-01-31", "open");
    long otherStatement = stmt(a, "2024-02-29", "open");
    long t = fee(a);
    long otherTxn = fee(a);
    note(s, t);

    assertRejected("update statement_cleared_before set statement_id = ?", otherStatement);
    assertRejected("update statement_cleared_before set txn_id = ?", otherTxn);

    assertEquals(
        List.of(List.of((int) s, (int) t)),
        rows("select statement_id, txn_id from statement_cleared_before"));
  }

  @Test
  void aNotesRowTimeIsSetOnInsertKeptWhenSuppliedAndMovedOnUpdate() throws Exception {
    long a = account("CANARY_BANK", "bank");
    long s = stmt(a, "2024-01-31", "open");
    long t = fee(a);
    long u = fee(a);
    note(s, t);
    long set = noteTime(s, t);
    assertTrue(set > 0);
    exec("update statement_cleared_before set updated_at_ms = updated_at_ms where txn_id = ?", t);
    assertTrue(noteTime(s, t) > set);

    exec(
        "insert into statement_cleared_before(statement_id, txn_id, updated_at_ms)"
            + " values (?, ?, 42)",
        s,
        u);
    assertEquals(42, noteTime(s, u));
  }

  @Test
  void theNotesTableIsStrictWithoutRowidAndIndexedByTransaction() throws Exception {
    assertEquals(
        1,
        count(
            "select count(*) from pragma_table_list where schema = 'main'"
                + " and name = 'statement_cleared_before' and strict = 1 and wr = 1"));
    assertTrue(
        count(
                "select count(*) from pragma_index_list('statement_cleared_before') l"
                    + " join pragma_index_info(l.name) i"
                    + " where i.name = 'txn_id' and i.seqno = 0")
            >= 1);
  }

  // ---- v_chk_statement_links ----

  private List<List<Object>> linkProblems() throws SQLException {
    return rows("select problem, txn_id from v_chk_statement_links");
  }

  @Test
  void theLinkCheckFlagsAFeeInterestOrNoteInAnotherAccount() throws Exception {
    long a = account("CANARY_BANK_A", "bank");
    long b = account("CANARY_BANK_B", "bank");
    long s = stmt(a, "2024-01-31", "open");

    long f = fee(b);
    set(s, "fee_txn_id", f);
    assertEquals(List.of(List.of("fee_account", (int) f)), linkProblems());
    set(s, "fee_txn_id", null);

    long i = fee(b);
    set(s, "interest_txn_id", i);
    assertEquals(List.of(List.of("interest_account", (int) i)), linkProblems());
    set(s, "interest_txn_id", null);

    long t = fee(b);
    note(s, t);
    assertEquals(List.of(List.of("cleared_before_account", (int) t)), linkProblems());
  }

  @Test
  void theLinkCheckPassesLinksInTheStatementsAccountIncludingEachSideOfATransfer()
      throws Exception {
    long a = account("CANARY_BANK_A", "bank");
    long b = account("CANARY_BANK_B", "bank");
    long sa = stmt(a, "2024-03-31", "open");
    long sb = stmt(b, "2024-03-31", "open");
    set(sa, "fee_txn_id", fee(a));
    set(sa, "interest_txn_id", fee(a));
    long[] t = transfer(a, b, -12345, 12345);
    note(sa, t[0]);
    note(sb, t[2]);
    tick(sa, t[0]);
    tick(sb, t[2]);

    assertEquals(List.of(), linkProblems());
  }

  // ---- upgrade ----

  @Test
  void aBookAtVersionElevenKeepsItsStatementsWithTheNewColumnsNull() throws Exception {
    Path file = Files.createDirectory(tmp.resolve("old")).resolve("book.db");
    String url = "jdbc:sqlite:" + file;
    Flyway.configure()
        .dataSource(url, null, null)
        .locations("classpath:db/migration")
        .target("11")
        .load()
        .migrate();

    // Point the helpers at the old book.
    Connection fresh = conn;
    String statements =
        "select id, uid, account_id, statement_on, opening_balance_cents, closing_balance_cents,"
            + " status, finished_at_ms, adjustment_txn_id, notes, created_at_ms, updated_at_ms"
            + " from statement order by id";
    String txns =
        "select id, uid, account_id, amount_cents, cleared_state, statement_id, revision,"
            + " updated_at_ms from txn order by id";
    List<List<Object>> statementsBefore;
    List<List<Object>> txnsBefore;
    long a;
    try (Connection old = DriverManager.getConnection(url)) {
      conn = old;
      a = card("CANARY_CARD");
      long done = stmt(a, "2023-12-31", "done");
      long open = stmt(a, "2024-01-31", "open");
      long ticked = txn(a, "2024-01-15", "standard", -12345, "uncleared");
      split(ticked, 0, -12345, null);
      tick(open, ticked);
      long adjustment = txn(a, "2023-12-31", "standard", 1, "reconciled");
      split(adjustment, 0, 1, null);
      exec("update txn set statement_id = ? where id = ?", done, adjustment);
      set(done, "adjustment_txn_id", adjustment);
      set(done, "finished_at_ms", 4242);
      statementsBefore = rows(statements);
      txnsBefore = rows(txns);
    } finally {
      conn = fresh;
    }

    Log log =
        Log.consoleOnly(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
    Book.open(file, log).close();

    try (Connection upgraded = DriverManager.getConnection(url)) {
      conn = upgraded;
      assertEquals(statementsBefore, rows(statements));
      assertEquals(txnsBefore, rows(txns));
      List<Object> none = new ArrayList<>();
      for (int i = 0; i < 4; i++) {
        none.add(null);
      }
      assertEquals(
          List.of(none, none),
          rows(
              "select minimum_payment_cents, payment_due_on, fee_txn_id, interest_txn_id"
                  + " from statement order by id"));
      assertEquals(0, notes());
      assertEquals(List.of(), linkProblems());
      // The one-unfinished-statement index went with the upgrade.
      stmt(a, "2024-02-29", "open");
    } finally {
      conn = fresh;
    }
  }
}
