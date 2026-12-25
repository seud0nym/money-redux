package io.github.seud0nym.moneyredux.server.book;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.SQLException;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Flyway V13: {@code user_home_panel}, each user's order of the Home page panels and which are
 * collapsed or hidden (issue #391).
 */
class SchemaV13Test extends SchemaV1Support {

  static final Set<String> V13_TABLES = Set.of("user_home_panel");

  private static final String INSERT =
      "insert into user_home_panel(user_id, panel, sort_order, is_collapsed, is_hidden)"
          + " values (?, ?, ?, ?, ?)";

  private long user(String name) throws SQLException {
    return insert(
        "insert into app_user(uid, subject, display_name) values (?, ?, ?)", uid(), name, name);
  }

  private void choose(long userId, String panel) throws SQLException {
    exec(INSERT, userId, panel, 0, 0, 0);
  }

  private long rows() throws SQLException {
    return count("select count(*) from user_home_panel");
  }

  private long tombstones() throws SQLException {
    return count("select count(*) from deleted_row where table_name = 'user_home_panel'");
  }

  private long rowTime(long userId, String panel) throws SQLException {
    return scalarLong(
        "select updated_at_ms from user_home_panel where user_id = ? and panel = ?", userId, panel);
  }

  @Test
  void aUserHasEachPanelOnceAndUsersAreSeparate() throws Exception {
    long u = user("CANARY_USER_A");
    long v = user("CANARY_USER_B");
    choose(u, "canary-a");
    choose(u, "canary-b");
    choose(v, "canary-a");
    assertRejected(INSERT, u, "canary-a", 1, 0, 0);
    assertEquals(3, rows());
  }

  @Test
  void theUserMustExist() throws Exception {
    assertRejected(INSERT, null, "canary", 0, 0, 0);
    assertRejected(INSERT, 999_999L, "canary", 0, 0, 0);
  }

  @Test
  void aPanelIdIsALowerCaseSlugOfAtMostFortyCharacters() throws Exception {
    long u = user("CANARY_USER");
    for (String panel :
        List.of(
            "", "1canary", "-canary", "Canary", "cAnary", "can ary", "can_ary", "canar\u00e9")) {
      assertRejected(INSERT, u, panel, 0, 0, 0);
    }
    assertRejected(INSERT, u, "a".repeat(41), 0, 0, 0);
    assertRejected(INSERT, u, null, 0, 0, 0);
    choose(u, "a");
    choose(u, "a".repeat(40));
    choose(u, "canary-9");
    assertEquals(3, rows());
  }

  @Test
  void thePositionIsNotNegativeAndTheFlagsAreZeroOrOne() throws Exception {
    long u = user("CANARY_USER");
    assertRejected(INSERT, u, "canary", -1, 0, 0);
    assertRejected(INSERT, u, "canary", null, 0, 0);
    assertRejected(INSERT, u, "canary", 0, 2, 0);
    assertRejected(INSERT, u, "canary", 0, -1, 0);
    assertRejected(INSERT, u, "canary", 0, null, 0);
    assertRejected(INSERT, u, "canary", 0, 0, 2);
    assertRejected(INSERT, u, "canary", 0, 0, null);
    exec(INSERT, u, "canary", 0, 1, 1);
    assertEquals(1, rows());
  }

  @Test
  void deletingAUserDeletesItsPanelsWithoutTombstonesOfTheirOwn() throws Exception {
    long u = user("CANARY_USER_A");
    long v = user("CANARY_USER_B");
    choose(u, "canary-a");
    choose(v, "canary-a");

    exec("delete from app_user where id = ?", u);

    assertEquals(1, rows());
    assertEquals(v, scalarLong("select user_id from user_home_panel"));
    assertEquals(0, tombstones());
  }

  @Test
  void deletingARowLeavesATombstoneKeyedByTheUserUidAndThePanel() throws Exception {
    long u = user("CANARY_USER");
    choose(u, "canary-a");

    exec("delete from user_home_panel where user_id = ?", u);

    assertEquals(
        List.of(List.of("[\"" + uidOf("app_user", u) + "\",\"canary-a\"]")),
        rows("select row_key from deleted_row where table_name = 'user_home_panel'"));
  }

  @Test
  void theKeyColumnsCannotChange() throws Exception {
    long u = user("CANARY_USER_A");
    long v = user("CANARY_USER_B");
    choose(u, "canary-a");
    assertRejected("update user_home_panel set user_id = ?", v);
    assertRejected("update user_home_panel set panel = ?", "canary-b");
  }

  @Test
  void rowTimeIsSetOnInsertKeptWhenSuppliedAndMovedOnUpdate() throws Exception {
    long u = user("CANARY_USER");
    choose(u, "canary-a");
    long set = rowTime(u, "canary-a");
    assertTrue(set > 0);
    exec("update user_home_panel set is_hidden = 1 where panel = ?", "canary-a");
    assertTrue(rowTime(u, "canary-a") > set);

    exec(
        "insert into user_home_panel(user_id, panel, sort_order, is_collapsed, is_hidden, updated_at_ms)"
            + " values (?, 'canary-b', 1, 0, 0, 42)",
        u);
    assertEquals(42, rowTime(u, "canary-b"));
  }

  @Test
  void isStrictWithoutRowid() throws Exception {
    assertEquals(
        1,
        count(
            "select count(*) from pragma_table_list where schema = 'main'"
                + " and name = 'user_home_panel' and strict = 1 and wr = 1"));
  }
}
