package io.github.seud0nym.moneyredux.server.book;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.SQLException;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Flyway V11: {@code user_forecast_account}, the accounts each user's forecast starts with (issue
 * #351).
 */
class SchemaV11Test extends SchemaV1Support {

  static final Set<String> V11_TABLES = Set.of("user_forecast_account");

  private static final String INSERT =
      "insert into user_forecast_account(user_id, account_id) values (?, ?)";

  private long user(String name) throws SQLException {
    return insert(
        "insert into app_user(uid, subject, display_name) values (?, ?, ?)", uid(), name, name);
  }

  private void choose(long userId, long accountId) throws SQLException {
    exec(INSERT, userId, accountId);
  }

  private long choices() throws SQLException {
    return count("select count(*) from user_forecast_account");
  }

  private long tombstones() throws SQLException {
    return count("select count(*) from deleted_row where table_name = 'user_forecast_account'");
  }

  private long rowTime(long userId, long accountId) throws SQLException {
    return scalarLong(
        "select updated_at_ms from user_forecast_account where user_id = ? and account_id = ?",
        userId,
        accountId);
  }

  @Test
  void aUserChoosesSeveralAccountsAndAnAccountIsChosenBySeveralUsers() throws Exception {
    long u = user("CANARY_USER_A");
    long v = user("CANARY_USER_B");
    long a = account("CANARY_A", "bank");
    long b = account("CANARY_B", "cash");
    choose(u, a);
    choose(u, b);
    choose(v, a);
    assertEquals(3, choices());
  }

  @Test
  void anAccountIsChosenOnceByAUser() throws Exception {
    long u = user("CANARY_USER");
    long a = account("CANARY_A", "bank");
    choose(u, a);
    assertRejected(INSERT, u, a);
  }

  @Test
  void theUserAndTheAccountMustExist() throws Exception {
    long u = user("CANARY_USER");
    long a = account("CANARY_A", "bank");
    assertRejected(INSERT, null, a);
    assertRejected(INSERT, u, null);
    assertRejected(INSERT, 999_999L, a);
    assertRejected(INSERT, u, 999_999L);
  }

  @Test
  void deletingAUserDeletesItsChoiceWithoutTombstonesOfItsOwn() throws Exception {
    long u = user("CANARY_USER_A");
    long v = user("CANARY_USER_B");
    long a = account("CANARY_A", "bank");
    choose(u, a);
    choose(v, a);
    String uUid = uidOf("app_user", u);

    exec("delete from app_user where id = ?", u);

    assertEquals(1, choices());
    assertEquals(v, scalarLong("select user_id from user_forecast_account"));
    assertEquals(0, tombstones());
    assertEquals(
        1,
        count(
            "select count(*) from deleted_row where table_name = 'app_user' and row_key = ?",
            uUid));
  }

  @Test
  void deletingAnAccountDeletesItsChoicesWithoutTombstonesOfTheirOwn() throws Exception {
    long u = user("CANARY_USER_A");
    long v = user("CANARY_USER_B");
    long a = account("CANARY_A", "bank");
    long b = account("CANARY_B", "bank");
    choose(u, a);
    choose(u, b);
    choose(v, a);
    String aUid = uidOf("account", a);

    exec("delete from account where id = ?", a);

    assertEquals(1, choices());
    assertEquals(b, scalarLong("select account_id from user_forecast_account"));
    assertEquals(0, tombstones());
    assertEquals(
        1,
        count(
            "select count(*) from deleted_row where table_name = 'account' and row_key = ?", aUid));
  }

  @Test
  void deletingAChoiceLeavesATombstoneKeyedByTheTwoUids() throws Exception {
    long u = user("CANARY_USER");
    long a = account("CANARY_A", "bank");
    choose(u, a);

    exec("delete from user_forecast_account where user_id = ? and account_id = ?", u, a);

    assertEquals(0, choices());
    assertEquals(
        List.of(List.of("[\"" + uidOf("app_user", u) + "\",\"" + uidOf("account", a) + "\"]")),
        rows("select row_key from deleted_row where table_name = 'user_forecast_account'"));
  }

  @Test
  void theKeyColumnsCannotChange() throws Exception {
    long u = user("CANARY_USER_A");
    long v = user("CANARY_USER_B");
    long a = account("CANARY_A", "bank");
    long b = account("CANARY_B", "bank");
    choose(u, a);
    assertRejected("update user_forecast_account set user_id = ?", v);
    assertRejected("update user_forecast_account set account_id = ?", b);
    assertEquals(u, scalarLong("select user_id from user_forecast_account"));
    assertEquals(a, scalarLong("select account_id from user_forecast_account"));
  }

  @Test
  void rowTimeIsSetOnInsertKeptWhenSuppliedAndMovedOnUpdate() throws Exception {
    long u = user("CANARY_USER");
    long a = account("CANARY_A", "bank");
    long b = account("CANARY_B", "bank");
    choose(u, a);
    long set = rowTime(u, a);
    assertTrue(set > 0);
    exec("update user_forecast_account set updated_at_ms = updated_at_ms where account_id = ?", a);
    assertTrue(rowTime(u, a) > set);

    exec(
        "insert into user_forecast_account(user_id, account_id, updated_at_ms) values (?, ?, 42)",
        u,
        b);
    assertEquals(42, rowTime(u, b));
  }

  @Test
  void isStrictWithoutRowidAndIndexedByAccount() throws Exception {
    assertEquals(
        1,
        count(
            "select count(*) from pragma_table_list where schema = 'main'"
                + " and name = 'user_forecast_account' and strict = 1 and wr = 1"));
    assertTrue(
        count(
                "select count(*) from pragma_index_list('user_forecast_account') l"
                    + " join pragma_index_info(l.name) i"
                    + " where i.name = 'account_id' and i.seqno = 0")
            >= 1);
  }
}
