package io.github.seud0nym.moneyredux.server.book;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Flyway V7: {@code account_kind_default}, each account kind's default group (issue #55, D16). */
class SchemaV7Test extends SchemaV1Support {

  static final Set<String> V7_TABLES = Set.of("account_kind_default");

  private static final String INSERT =
      "insert into account_kind_default(kind, account_group_id) values (?, ?)";

  private long defaults() throws Exception {
    return count("select count(*) from account_kind_default");
  }

  private long tombstones(String key) throws Exception {
    return count(
        "select count(*) from deleted_row where table_name = 'account_kind_default'"
            + " and row_key = ?",
        key);
  }

  @Test
  void everyAccountKindIsAcceptedAndNothingElse() throws Exception {
    long g = group("CANARY_GROUP");
    for (String kind :
        List.of("bank", "credit_card", "cash", "asset", "liability", "loan", "investment")) {
      exec(INSERT, kind, g);
    }
    assertEquals(7, defaults());
    assertRejected(INSERT, "savings", g);
    assertRejected(INSERT, "Bank", g);
    assertRejected(INSERT, null, g);
  }

  @Test
  void aKindHasOneDefaultAtMost() throws Exception {
    exec(INSERT, "bank", group("CANARY_A"));
    assertRejected(INSERT, "bank", group("CANARY_B"));
  }

  @Test
  void theGroupMustExist() throws Exception {
    assertRejected(INSERT, "bank", null);
    assertRejected(INSERT, "bank", 999_999L);
  }

  @Test
  void deletingAGroupDeletesItsDefaultsWithoutTombstonesOfTheirOwn() throws Exception {
    long a = group("CANARY_A");
    long b = group("CANARY_B");
    exec(INSERT, "bank", a);
    exec(INSERT, "cash", a);
    exec(INSERT, "loan", b);
    String aUid = uidOf("account_group", a);

    exec("delete from account_group where id = ?", a);

    assertEquals(List.of(List.of("loan")), rows("select kind from account_kind_default"));
    assertEquals(
        1,
        count(
            "select count(*) from deleted_row where table_name = 'account_group' and row_key = ?",
            aUid));
    assertEquals(
        0, count("select count(*) from deleted_row where table_name = 'account_kind_default'"));
  }

  @Test
  void renamingAGroupKeepsItsDefaults() throws Exception {
    long a = group("CANARY_A");
    exec(INSERT, "bank", a);
    exec("update account_group set name = 'CANARY_RENAMED' where id = ?", a);
    assertEquals(a, scalarLong("select account_group_id from account_kind_default"));
  }

  @Test
  void deletingADefaultLeavesATombstoneKeyedByKind() throws Exception {
    exec(INSERT, "credit_card", group("CANARY_A"));
    exec("delete from account_kind_default where kind = 'credit_card'");
    assertEquals(0, defaults());
    assertEquals(1, tombstones("[\"credit_card\"]"));
  }

  @Test
  void theKindCannotChangeButTheGroupCan() throws Exception {
    long a = group("CANARY_A");
    long b = group("CANARY_B");
    exec(INSERT, "bank", a);
    assertRejected("update account_kind_default set kind = 'cash' where kind = 'bank'");
    exec("update account_kind_default set account_group_id = ? where kind = 'bank'", b);
    assertEquals(b, scalarLong("select account_group_id from account_kind_default"));
    assertEquals(0, tombstones("[\"bank\"]"));
  }

  @Test
  void rowTimeIsSetOnInsertKeptWhenSuppliedAndMovedOnUpdate() throws Exception {
    long a = group("CANARY_A");
    long b = group("CANARY_B");
    exec(INSERT, "bank", a);
    long set = scalarLong("select updated_at_ms from account_kind_default where kind = 'bank'");
    assertTrue(set > 0);
    exec("update account_kind_default set account_group_id = ? where kind = 'bank'", b);
    assertTrue(
        scalarLong("select updated_at_ms from account_kind_default where kind = 'bank'") > set);

    exec(
        "insert into account_kind_default(kind, account_group_id, updated_at_ms) values (?, ?, 42)",
        "cash",
        a);
    assertEquals(
        42, scalarLong("select updated_at_ms from account_kind_default where kind = 'cash'"));
  }

  @Test
  void isStrictAndIndexedByGroup() throws Exception {
    assertEquals(
        1,
        scalarLong(
            "select strict from pragma_table_list where schema = 'main'"
                + " and name = 'account_kind_default'"));
    assertEquals(
        1,
        count(
            "select count(*) from pragma_index_list('account_kind_default') l"
                + " join pragma_index_info(l.name) i where i.name = 'account_group_id'"));
  }
}
