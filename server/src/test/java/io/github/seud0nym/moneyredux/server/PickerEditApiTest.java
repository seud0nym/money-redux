package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.book.Book;
import io.github.seud0nym.moneyredux.server.book.Uid;
import io.javalin.Javalin;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Viewing, editing and merging payees and categories (issue 92), and moving categories (issue 365).
 * Synthetic data, canary strings.
 */
class PickerEditApiTest {

  @TempDir Path tmp;

  private final ByteArrayOutputStream logBuffer = new ByteArrayOutputStream();
  private final HttpClient http = HttpClient.newHttpClient();
  private final ObjectMapper json = new ObjectMapper();
  private Book book;
  private Connection conn;
  private WindowTracker tracker;
  private Javalin app;

  @BeforeEach
  void start() throws Exception {
    Log log = Log.consoleOnly(new PrintStream(logBuffer, true, StandardCharsets.UTF_8));
    book = Book.create(tmp.resolve("x.db"), log);
    conn = book.connection();
    tracker = WindowTracker.counting();
    Config c =
        new Config(
            Mode.SERVER,
            "127.0.0.1",
            0,
            Path.of("canary-data-dir"),
            true,
            Path.of("canary-data-dir").resolve("logs"),
            Duration.ofSeconds(15));
    app = SignedInServer.create(c, log, tracker, null, book, null);
    app.start(c.host(), c.port());
  }

  @AfterEach
  void stop() throws Exception {
    app.stop();
    tracker.close();
    conn.close();
    book.close();
  }

  // ---- SQL helpers ----

  private void exec(String sql, Object... params) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        ps.setObject(i + 1, params[i]);
      }
      ps.executeUpdate();
    }
  }

  private String text(String sql, Object... params) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        ps.setObject(i + 1, params[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private long num(String sql, Object... params) throws SQLException {
    return Long.parseLong(text(sql, params));
  }

  private long id(String table, String uid) throws SQLException {
    return num("select id from " + table + " where uid = ?", uid);
  }

  /** Every row of every table a payee or category change could write. */
  private String snapshot() throws SQLException {
    StringBuilder out = new StringBuilder();
    for (String table :
        new String[] {
          "payee",
          "payee_alias",
          "category",
          "txn",
          "txn_split",
          "investment_txn",
          "schedule",
          "schedule_split",
          "budget_line",
          "loan",
          "loyalty_program_payee",
          "deleted_row"
        }) {
      try (PreparedStatement ps = conn.prepareStatement("select * from " + table);
          ResultSet rs = ps.executeQuery()) {
        List<String> rows = new ArrayList<>();
        while (rs.next()) {
          StringBuilder row = new StringBuilder();
          for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) {
            row.append(rs.getString(i)).append('|');
          }
          rows.add(row.toString());
        }
        rows.sort(null);
        out.append(table).append(rows).append('\n');
      }
    }
    return out.toString();
  }

  private String payee(String name) throws SQLException {
    String uid = Uid.next();
    exec("insert into payee(uid, name) values (?, ?)", uid, name);
    return uid;
  }

  private String alias(String payeeUid, String type, String pattern, int priority)
      throws SQLException {
    String uid = Uid.next();
    exec(
        "insert into payee_alias(uid, payee_id, match_type, pattern, priority)"
            + " values (?, ?, ?, ?, ?)",
        uid,
        id("payee", payeeUid),
        type,
        pattern,
        priority);
    return uid;
  }

  private String category(String parentUid, String name, String kind) throws SQLException {
    String uid = Uid.next();
    Long parentId = parentUid == null ? null : id("category", parentUid);
    long depth =
        parentId == null ? 0 : num("select depth + 1 from category where id = ?", parentId);
    exec(
        "insert into category(uid, parent_id, depth, kind, name) values (?, ?, ?, ?, ?)",
        uid,
        parentId,
        depth,
        kind,
        name);
    return uid;
  }

  private String expense(String parentUid, String name) throws SQLException {
    return category(parentUid, name, "expense");
  }

  private String account(String name, String kind) throws SQLException {
    exec(
        "insert or ignore into currency(code, minor_units, is_historic, is_enabled)"
            + " values ('AUD', 2, 0, 1)");
    String uid = Uid.next();
    exec(
        "insert into account(uid, name, kind, currency_code, opened_on, include_in_forecast)"
            + " values (?, ?, ?, 'AUD', '2000-01-01', 1)",
        uid,
        name,
        kind);
    return uid;
  }

  private String txn(String accountUid, String date, String kind, String payeeUid, long cents)
      throws SQLException {
    String uid = Uid.next();
    exec(
        "insert into txn(uid, account_id, posted_on, kind, payee_id, amount_cents)"
            + " values (?, ?, ?, ?, ?, ?)",
        uid,
        id("account", accountUid),
        date,
        kind,
        payeeUid == null ? null : id("payee", payeeUid),
        cents);
    return uid;
  }

  private void split(String txnUid, int line, long cents, String categoryUid) throws SQLException {
    exec(
        "insert into txn_split(uid, txn_id, line_no, amount_cents, category_id)"
            + " values (?, ?, ?, ?, ?)",
        Uid.next(),
        id("txn", txnUid),
        line,
        cents,
        categoryUid == null ? null : id("category", categoryUid));
  }

  private String schedule(String accountUid, String payeeUid) throws SQLException {
    String uid = Uid.next();
    exec(
        "insert into schedule(uid, account_id, payee_id, amount_cents, amount_method, frequency,"
            + " start_on, next_due_on) values (?, ?, ?, -999999, 'fixed', 'monthly',"
            + " '2025-01-31', '2025-01-31')",
        uid,
        id("account", accountUid),
        payeeUid == null ? null : id("payee", payeeUid));
    return uid;
  }

  private String program(String name) throws SQLException {
    String uid = Uid.next();
    exec("insert into loyalty_program(uid, name, unit) values (?, ?, 'points')", uid, name);
    return uid;
  }

  private void earn(String programUid, String payeeUid, long units) throws SQLException {
    exec(
        "insert into loyalty_program_payee(uid, program_id, payee_id, units_e6, spend_cents)"
            + " values (?, ?, ?, ?, 100)",
        Uid.next(),
        id("loyalty_program", programUid),
        id("payee", payeeUid),
        units);
  }

  // ---- HTTP helpers ----

  private JsonNode send(String method, String path, String body, int expectedStatus)
      throws Exception {
    HttpRequest.Builder b =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path));
    if (body != null) {
      b.header("Content-Type", "application/json")
          .method(method, HttpRequest.BodyPublishers.ofString(body));
    }
    HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    assertEquals(expectedStatus, r.statusCode(), method + " " + path + " " + r.body());
    assertFalse(
        logBuffer.toString(StandardCharsets.UTF_8).contains("CANARY"),
        "log must not contain a canary");
    if (expectedStatus >= 400) {
      assertFalse(r.body().contains("CANARY"), "errors must not echo values");
    }
    return json.readTree(r.body());
  }

  private JsonNode get(String path) throws Exception {
    return send("GET", path, null, 200);
  }

  private long version(String path) throws Exception {
    return get(path).get("version").asLong();
  }

  private JsonNode put(String path, String body, int status) throws Exception {
    return send("PUT", path + "?version=" + version(path), body, status);
  }

  private JsonNode merge(String path, String intoUid, int status) throws Exception {
    return send(
        "POST",
        path + "/merge?version=" + version(path),
        "{\"intoUid\":\"" + intoUid + "\"}",
        status);
  }

  private JsonNode move(String path, String parentUid, int status) throws Exception {
    String value = parentUid == null ? "null" : "\"" + parentUid + "\"";
    return send(
        "POST", path + "/move?version=" + version(path), "{\"parentUid\":" + value + "}", status);
  }

  private static void assertError(JsonNode e, String code, String field) {
    assertEquals(code, e.get("code").asText(), e.toString());
    if (field != null) {
      assertEquals(field, e.get("params").get("field").asText(), e.toString());
    }
  }

  private static String payeeBody(String aliases) {
    return "{\"name\":\"CANARY_Renamed\",\"hidden\":false,\"aliases\":[" + aliases + "]}";
  }

  private static String aliasJson(String type, String pattern) {
    return "{\"matchType\":\"" + type + "\",\"pattern\":\"" + pattern + "\"}";
  }

  private static String payeePath(String uid) {
    return "/api/payees/" + uid;
  }

  private static String categoryPath(String uid) {
    return "/api/categories/" + uid;
  }

  // ---- payee detail and edit ----

  @Test
  void payeeDetailShowsFieldsVersionAndAliasesByPriorityThenPattern() throws Exception {
    String p = payee("CANARY_Payee");
    String cat = expense(null, "CANARY_Cat");
    exec(
        "update payee set is_hidden = 1, notes = 'CANARY_Note', default_category_id = ?"
            + " where uid = ?",
        id("category", cat),
        p);
    alias(p, "contains", "CANARY_B", 1);
    alias(p, "exact", "CANARY_Z", 0);
    alias(p, "starts_with", "CANARY_A", 1);

    JsonNode d = get(payeePath(p));
    assertEquals(p, d.get("uid").asText());
    assertEquals("CANARY_Payee", d.get("name").asText());
    assertTrue(d.get("hidden").asBoolean());
    assertEquals(cat, d.get("defaultCategoryUid").asText());
    assertEquals("CANARY_Note", d.get("notes").asText());
    List<String> patterns = new ArrayList<>();
    d.get("aliases").forEach(a -> patterns.add(a.get("pattern").asText()));
    assertEquals(List.of("CANARY_Z", "CANARY_A", "CANARY_B"), patterns);
    assertEquals("exact", d.get("aliases").get(0).get("matchType").asText());
    assertEquals(0, d.get("aliases").get(0).get("priority").asInt());

    assertError(send("GET", payeePath(Uid.next()), null, 404), "NOT_FOUND", null);
  }

  @Test
  void payeeUpdateSetsFieldsStripsPatternsAndAllowsDuplicateNames() throws Exception {
    String p = payee("CANARY_Payee");
    payee("CANARY_Renamed");
    String cat = expense(null, "CANARY_Cat");

    JsonNode d =
        put(
            payeePath(p),
            "{\"name\":\"CANARY_Renamed\",\"hidden\":true,\"defaultCategoryUid\":\""
                + cat
                + "\",\"notes\":\"CANARY_Note\",\"aliases\":["
                + aliasJson("ends_with", "  CANARY_Pattern  ")
                + "]}",
            200);
    assertEquals("CANARY_Renamed", d.get("name").asText());
    assertTrue(d.get("hidden").asBoolean());
    assertEquals(cat, d.get("defaultCategoryUid").asText());
    assertEquals("CANARY_Note", d.get("notes").asText());
    assertEquals("CANARY_Pattern", d.get("aliases").get(0).get("pattern").asText());
    assertEquals(0, d.get("aliases").get(0).get("priority").asInt());

    // Absent and null both clear; an empty alias list removes the aliases.
    JsonNode cleared =
        put(
            payeePath(p),
            "{\"name\":\"CANARY_Renamed\",\"hidden\":false,\"notes\":null,\"aliases\":[]}",
            200);
    assertTrue(cleared.path("defaultCategoryUid").isNull());
    assertTrue(cleared.path("notes").isNull());
    assertEquals(0, cleared.get("aliases").size());
    assertEquals(0, num("select count(*) from payee_alias"));
  }

  @Test
  void payeeAliasOnlyChangeMovesVersionAndUnchangedAliasKeepsItsRow() throws Exception {
    String p = payee("CANARY_Renamed");
    String kept = alias(p, "contains", "CANARY_Kept", 0);
    long before = version(payeePath(p));

    JsonNode d =
        put(
            payeePath(p),
            payeeBody(
                aliasJson("contains", "CANARY_Kept") + "," + aliasJson("regex", "CANARY_[0-9]+")),
            200);
    assertNotEquals(before, d.get("version").asLong());
    assertEquals(kept, text("select uid from payee_alias where pattern = 'CANARY_Kept'"));
    assertEquals(2, num("select count(*) from payee_alias"));

    // The old version is now stale, and nothing is written.
    String snap = snapshot();
    assertError(
        send("PUT", payeePath(p) + "?version=" + before, payeeBody(""), 409), "STALE", null);
    assertEquals(snap, snapshot());
  }

  @Test
  void payeeUpdateRefusesBadInputAndWritesNothing() throws Exception {
    String p = payee("CANARY_Payee");
    String snap = snapshot();

    assertError(
        put(
            payeePath(p),
            "{\"name\":\"CANARY_X\",\"hidden\":false,\"defaultCategoryUid\":\""
                + Uid.next()
                + "\",\"aliases\":[]}",
            400),
        "UNKNOWN_REFERENCE",
        "defaultCategoryUid");
    assertError(
        put(payeePath(p), payeeBody(aliasJson("CANARY_type", "CANARY_P")), 400),
        "BAD_REQUEST",
        "aliases[0].matchType");
    for (String pattern : new String[] {"   ", "x".repeat(201)}) {
      assertError(
          put(payeePath(p), payeeBody(aliasJson("contains", pattern)), 400),
          "BAD_REQUEST",
          "aliases[0].pattern");
    }
    assertError(
        put(payeePath(p), payeeBody(aliasJson("regex", "CANARY_([")), 400),
        "BAD_REQUEST",
        "aliases[0].pattern");
    for (String priority : new String[] {"-1", "1.5", "\"1\""}) {
      put(
          payeePath(p),
          payeeBody(
              "{\"matchType\":\"exact\",\"pattern\":\"CANARY_P\",\"priority\":" + priority + "}"),
          400);
    }
    for (String body :
        new String[] {
          "{\"hidden\":false,\"aliases\":[]}",
          "{\"name\":\"CANARY_X\",\"aliases\":[]}",
          "{\"name\":\"CANARY_X\",\"hidden\":false}",
          "{\"name\":\"  \",\"hidden\":false,\"aliases\":[]}",
          "{\"name\":\"CANARY_X\",\"hidden\":false,\"aliases\":[],\"CANARY_Prop\":1}"
        }) {
      assertError(put(payeePath(p), body, 400), "BAD_REQUEST", null);
    }
    send("PUT", payeePath(Uid.next()) + "?version=1", payeeBody(""), 404);
    assertEquals(snap, snapshot());
  }

  @Test
  void payeeAliasUsedElsewhereOrRepeatedIsAConflict() throws Exception {
    String other = payee("CANARY_Other");
    alias(other, "contains", "CANARY_Taken", 0);
    String p = payee("CANARY_Payee");
    String snap = snapshot();

    assertError(
        put(
            payeePath(p),
            payeeBody(
                aliasJson("contains", "CANARY_Free") + "," + aliasJson("contains", "canary_taken")),
            409),
        "CONFLICT",
        "aliases[1].pattern");
    assertError(
        put(
            payeePath(p),
            payeeBody(aliasJson("exact", "CANARY_Same") + "," + aliasJson("exact", "canary_same")),
            409),
        "CONFLICT",
        "aliases[1].pattern");
    assertEquals(snap, snapshot());

    // The same pattern with another match type is a different alias.
    put(payeePath(p), payeeBody(aliasJson("exact", "CANARY_Taken")), 200);
  }

  // ---- payee merge ----

  @Test
  void payeeMergeMovesEveryReferenceAndDeletesTheSource() throws Exception {
    String source = payee("CANARY_Source");
    String target = payee("CANARY_Target");
    String cat = expense(null, "CANARY_Cat");
    exec(
        "update payee set default_category_id = ?, notes = 'CANARY_Note' where uid = ?",
        id("category", cat),
        source);
    String bank = account("CANARY_Bank", "bank");
    String feb = txn(bank, "2024-02-29", "standard", source, -999999);
    split(feb, 0, -999999, null);
    String yearEnd = txn(bank, "2025-12-31", "standard", source, 0);
    split(yearEnd, 0, 0, null);
    String untouched = txn(bank, "2025-12-31", "standard", target, 1);
    split(untouched, 0, 1, null);
    String sched = schedule(bank, source);
    String aliasUid = alias(source, "contains", "CANARY_Alias", 3);
    String shared = program("CANARY_Shared");
    String only = program("CANARY_Only");
    earn(shared, source, 111);
    earn(shared, target, 222);
    earn(only, source, 333);
    long revision = num("select revision from txn where uid = ?", feb);

    JsonNode d = merge(payeePath(source), target, 200);

    assertEquals(target, d.get("uid").asText());
    assertEquals("CANARY_Target", d.get("name").asText());
    assertEquals(cat, d.get("defaultCategoryUid").asText());
    assertEquals("CANARY_Note", d.get("notes").asText());
    assertEquals(aliasUid, text("select uid from payee_alias"));
    assertEquals("CANARY_Alias", d.get("aliases").get(0).get("pattern").asText());
    long targetId = id("payee", target);
    assertEquals(3, num("select count(*) from txn where payee_id = ?", targetId));
    assertEquals(targetId, num("select payee_id from schedule where uid = ?", sched));
    assertEquals(2, num("select count(*) from loyalty_program_payee where payee_id = ?", targetId));
    assertEquals(2, num("select count(*) from loyalty_program_payee"));
    assertEquals(555, num("select sum(units_e6) from loyalty_program_payee"));
    assertTrue(num("select revision from txn where uid = ?", feb) > revision);
    assertTrue(num("select revision from txn where uid = ?", yearEnd) > 0);
    assertEquals(0, num("select revision from txn where uid = ?", untouched));
    assertEquals(0, num("select count(*) from payee where uid = ?", source));
    assertEquals(
        1,
        num("select count(*) from deleted_row where table_name = 'payee' and row_key = ?", source));
  }

  @Test
  void payeeMergeKeepsTheTargetsOwnValues() throws Exception {
    String source = payee("CANARY_Source");
    String target = payee("CANARY_Target");
    String mine = expense(null, "CANARY_Mine");
    String theirs = expense(null, "CANARY_Theirs");
    for (String[] row :
        new String[][] {{source, theirs, "CANARY_SourceNote"}, {target, mine, "CANARY_Own"}}) {
      exec(
          "update payee set default_category_id = ?, notes = ? where uid = ?",
          id("category", row[1]),
          row[2],
          row[0]);
    }
    JsonNode d = merge(payeePath(source), target, 200);
    assertEquals(mine, d.get("defaultCategoryUid").asText());
    assertEquals("CANARY_Own", d.get("notes").asText());
  }

  @Test
  void payeeMergeRefusalsWriteNothing() throws Exception {
    String source = payee("CANARY_Source");
    String target = payee("CANARY_Target");
    alias(source, "contains", "CANARY_Alias", 0);
    String snap = snapshot();

    assertError(merge(payeePath(source), source, 400), "BAD_REQUEST", "intoUid");
    assertError(merge(payeePath(source), Uid.next(), 400), "UNKNOWN_REFERENCE", "intoUid");
    long stale = version(payeePath(source)) ^ 1;
    assertError(
        send(
            "POST",
            payeePath(source) + "/merge?version=" + stale,
            "{\"intoUid\":\"" + target + "\"}",
            409),
        "STALE",
        null);
    assertEquals(snap, snapshot());
  }

  // ---- category detail and edit ----

  @Test
  void categoryDetailShowsPathAndVersion() throws Exception {
    String top = expense(null, "CANARY_Top");
    String mid = expense(top, "CANARY_Mid");
    JsonNode d = get(categoryPath(mid));
    assertEquals(mid, d.get("uid").asText());
    assertEquals("CANARY_Mid", d.get("name").asText());
    assertEquals(top, d.get("parentUid").asText());
    assertEquals(1, d.get("depth").asInt());
    assertEquals("expense", d.get("kind").asText());
    assertEquals("CANARY_Top", d.get("path").get(0).asText());
    assertEquals("CANARY_Mid", d.get("path").get(1).asText());
    assertFalse(d.get("hidden").asBoolean());
    assertEquals(
        num("select updated_at_ms from category where uid = ?", mid), d.get("version").asLong());
    assertError(send("GET", categoryPath(Uid.next()), null, 404), "NOT_FOUND", null);
  }

  @Test
  void categoryRenameAndHideIncludingCaseOnlyRename() throws Exception {
    String top = expense(null, "CANARY_Top");
    category(null, "CANARY_Shared", "income");
    long before = version(categoryPath(top));

    JsonNode d = put(categoryPath(top), "{\"name\":\"canary_TOP\",\"hidden\":true}", 200);
    assertEquals("canary_TOP", d.get("name").asText());
    assertTrue(d.get("hidden").asBoolean());
    assertNotEquals(before, d.get("version").asLong());
    // A top-level name used only by the other kind is free.
    put(categoryPath(top), "{\"name\":\"CANARY_Shared\",\"hidden\":false}", 200);

    String snap = snapshot();
    assertError(
        send(
            "PUT",
            categoryPath(top) + "?version=" + before,
            "{\"name\":\"CANARY_Stale\",\"hidden\":false}",
            409),
        "STALE",
        null);
    assertEquals(snap, snapshot());
  }

  @Test
  void categoryUpdateRefusesDuplicateSiblingsAndBadBodies() throws Exception {
    String top = expense(null, "CANARY_Top");
    expense(null, "CANARY_Other");
    String a = expense(top, "CANARY_A");
    expense(top, "CANARY_B");
    String snap = snapshot();

    assertError(
        put(categoryPath(top), "{\"name\":\"canary_other\",\"hidden\":false}", 409),
        "CONFLICT",
        "name");
    assertError(
        put(categoryPath(a), "{\"name\":\"canary_b\",\"hidden\":false}", 409), "CONFLICT", "name");
    for (String body :
        new String[] {
          "{\"name\":\"CANARY_X\"}",
          "{\"hidden\":true}",
          "{\"name\":\"  \",\"hidden\":false}",
          "{\"name\":\"CANARY_X\",\"hidden\":false,\"CANARY_Prop\":1}"
        }) {
      assertError(put(categoryPath(a), body, 400), "BAD_REQUEST", null);
    }
    send("PUT", categoryPath(Uid.next()) + "?version=1", "{\"name\":\"X\",\"hidden\":false}", 404);
    assertEquals(snap, snapshot());
  }

  // ---- category move ----

  @Test
  void categoryMoveTakesItsSubcategoriesToAnotherParentAndToTheTop() throws Exception {
    String from = expense(null, "CANARY_From");
    String moved = expense(from, "CANARY_Moved");
    String leaf = expense(moved, "CANARY_Leaf");
    String to = expense(null, "CANARY_To");
    String bank = account("CANARY_Bank", "bank");
    String t = txn(bank, "2025-01-31", "standard", null, -1);
    split(t, 0, -1, leaf);

    // To the top level: the whole subtree comes up a level.
    JsonNode d = move(categoryPath(moved), null, 200);
    assertTrue(d.path("parentUid").isNull());
    assertEquals(0, d.get("depth").asInt());
    assertEquals(1, get(categoryPath(leaf)).get("depth").asInt());

    d = move(categoryPath(moved), to, 200);
    assertEquals(to, d.get("parentUid").asText());
    assertEquals(1, d.get("depth").asInt());
    assertEquals(2, get(categoryPath(leaf)).get("depth").asInt());
    assertEquals("[\"CANARY_To\",\"CANARY_Moved\"]", d.get("path").toString());
    assertEquals(0, num("select count(*) from v_chk_categories"));
    assertEquals(id("category", leaf), num("select category_id from txn_split"));

    // Under the parent it has already: nothing changes place.
    assertEquals(to, move(categoryPath(moved), to, 200).get("parentUid").asText());
  }

  @Test
  void categoryMoveToTheTopMayShareANameWithTheOtherKind() throws Exception {
    category(null, "CANARY_Same", "income");
    String moved = expense(expense(null, "CANARY_Parent"), "CANARY_Same");
    assertTrue(move(categoryPath(moved), null, 200).path("parentUid").isNull());
  }

  @Test
  void categoryMoveRefusalsWriteNothing() throws Exception {
    String source = expense(null, "CANARY_Source");
    String child = expense(source, "CANARY_Child");
    String grandchild = expense(child, "CANARY_Grandchild");
    String target = expense(null, "CANARY_Target");
    String income = category(null, "CANARY_Income", "income");
    String clash = expense(null, "CANARY_Clash");
    expense(clash, "canary_child");
    String topClash = expense(expense(null, "CANARY_Holder"), "canary_target");
    String snap = snapshot();

    for (String parent : new String[] {source, child, grandchild}) {
      assertError(move(categoryPath(source), parent, 400), "MOVE_CYCLE", "parentUid");
    }
    assertError(move(categoryPath(source), income, 400), "MOVE_KIND_MISMATCH", "parentUid");
    assertError(move(categoryPath(source), target, 400), "MOVE_TOO_DEEP", "parentUid");
    assertError(move(categoryPath(child), clash, 409), "CONFLICT", "name");
    assertError(move(categoryPath(topClash), null, 409), "CONFLICT", "name");
    assertError(move(categoryPath(source), Uid.next(), 400), "UNKNOWN_REFERENCE", "parentUid");
    String path = categoryPath(source) + "/move?version=" + version(categoryPath(source));
    for (String body : new String[] {"{}", "{\"parentUid\":1}"}) {
      assertError(send("POST", path, body, 400), "BAD_REQUEST", "parentUid");
    }
    assertError(
        send(
            "POST",
            categoryPath(source) + "/move?version=" + (version(categoryPath(source)) - 1),
            "{\"parentUid\":null}",
            409),
        "STALE",
        null);
    send("POST", categoryPath(Uid.next()) + "/move?version=1", "{\"parentUid\":null}", 404);
    assertEquals(snap, snapshot());
  }

  // ---- category merge ----

  @Test
  void categoryMergeMovesEveryReferenceAndDeletesTheSource() throws Exception {
    String source = expense(null, "CANARY_Source");
    String target = expense(null, "CANARY_Target");
    exec("update category set role = 'CANARY_role' where uid = ?", source);
    long sourceId = id("category", source);
    long targetId = id("category", target);

    String p = payee("CANARY_Payee");
    exec("update payee set default_category_id = ? where uid = ?", sourceId, p);
    String bank = account("CANARY_Bank", "bank");
    // Split lines that sum to the parent; only one of them is in the source category.
    String split = txn(bank, "2025-01-31", "standard", null, -1001);
    split(split, 0, -1000, source);
    split(split, 1, -1, null);
    String other = txn(bank, "2025-01-31", "standard", null, -5);
    split(other, 0, -5, target);
    String shares = account("CANARY_Invest", "investment");
    String dividend = txn(shares, "2025-12-31", "investment", null, 0);
    exec(
        "insert into investment_txn(txn_id, activity, total_cents, category_id)"
            + " values (?, 'dividend', 999999, ?)",
        id("txn", dividend),
        sourceId);
    String sched = schedule(bank, null);
    exec(
        "insert into schedule_split(uid, schedule_id, line_no, amount_cents, category_id)"
            + " values (?, ?, 0, -999999, ?)",
        Uid.next(),
        id("schedule", sched),
        sourceId);
    exec(
        "insert into budget_line(uid, category_id, amount_cents, frequency, interval_count)"
            + " values (?, ?, -999999, 'monthly', 1)",
        Uid.next(),
        sourceId);
    String loan = account("CANARY_Loan", "loan");
    exec(
        "insert into loan(account_id, interest_rule, interest_category_id) values (?, 'manual', ?)",
        id("account", loan),
        sourceId);

    JsonNode d = merge(categoryPath(source), target, 200);

    assertEquals(target, d.get("uid").asText());
    for (String[] ref :
        new String[][] {
          {"txn_split", "category_id"},
          {"investment_txn", "category_id"},
          {"schedule_split", "category_id"},
          {"budget_line", "category_id"},
          {"payee", "default_category_id"},
          {"loan", "interest_category_id"}
        }) {
      assertTrue(
          num("select count(*) from " + ref[0] + " where " + ref[1] + " = ?", targetId) >= 1,
          ref[0]);
    }
    assertEquals(
        -1001, num("select sum(amount_cents) from txn_split where txn_id = ?", id("txn", split)));
    assertTrue(num("select revision from txn where uid = ?", split) > 0);
    assertTrue(num("select revision from txn where uid = ?", dividend) > 0);
    assertEquals(0, num("select revision from txn where uid = ?", other));
    assertEquals("CANARY_role", text("select role from category where uid = ?", target));
    assertEquals(0, num("select count(*) from category where uid = ?", source));
    assertEquals(
        1,
        num(
            "select count(*) from deleted_row where table_name = 'category' and row_key = ?",
            source));
  }

  @Test
  void categoryMergeMovesChildrenAndGrandchildrenAndAdjustsDepth() throws Exception {
    String source = expense(null, "CANARY_Source");
    String child = expense(source, "CANARY_Child");
    String grandchild = expense(child, "CANARY_Grandchild");
    String target = expense(null, "CANARY_Target");

    merge(categoryPath(source), target, 200);
    assertEquals(target, get(categoryPath(child)).get("parentUid").asText());
    assertEquals(1, get(categoryPath(child)).get("depth").asInt());
    assertEquals(2, get(categoryPath(grandchild)).get("depth").asInt());
    assertEquals(0, num("select count(*) from v_chk_categories"));

    // A subtree moving one level deeper.
    String top = expense(null, "CANARY_Top");
    String under = expense(top, "CANARY_Under");
    String flat = expense(null, "CANARY_Flat");
    String leaf = expense(flat, "CANARY_Leaf");
    merge(categoryPath(flat), under, 200);
    assertEquals(under, get(categoryPath(leaf)).get("parentUid").asText());
    assertEquals(2, get(categoryPath(leaf)).get("depth").asInt());
    assertEquals(0, num("select count(*) from v_chk_categories"));
  }

  @Test
  void categoryMergeOfAChildIntoItsParentWorks() throws Exception {
    String parent = expense(null, "CANARY_Parent");
    String child = expense(parent, "CANARY_Child");
    String grandchild = expense(child, "CANARY_Grandchild");
    merge(categoryPath(child), parent, 200);
    assertEquals(parent, get(categoryPath(grandchild)).get("parentUid").asText());
    assertEquals(1, get(categoryPath(grandchild)).get("depth").asInt());
    assertEquals(0, num("select count(*) from category where uid = ?", child));
  }

  @Test
  void categoryMergeIntoAParentThatSharesItsSubcategoryNameWorks() throws Exception {
    String parent = expense(null, "CANARY_Parent");
    String middle = expense(parent, "CANARY_Same");
    String leaf = expense(middle, "CANARY_Same");
    merge(categoryPath(middle), parent, 200);
    assertEquals(parent, get(categoryPath(leaf)).get("parentUid").asText());
    assertEquals(0, num("select count(*) from category where uid = ?", middle));
  }

  @Test
  void categoryMergeWorksBesideASiblingNamedAsTheSourcesUid() throws Exception {
    String source = expense(null, "CANARY_Source");
    String target = expense(null, "CANARY_Target");
    expense(null, source);
    merge(categoryPath(source), target, 200);
    assertEquals(0, num("select count(*) from category where uid = ?", source));
  }

  @Test
  void payeeMergeMovesTheRevisionOfTheOtherSideOfATransfer() throws Exception {
    String source = payee("CANARY_Source");
    String target = payee("CANARY_Target");
    String from = txn(account("CANARY_From", "bank"), "2026-01-02", "standard", source, -100);
    String to = txn(account("CANARY_To", "bank"), "2026-01-02", "standard", null, 100);
    split(from, 1, -100, null);
    split(to, 1, 100, null);
    String link =
        "update txn_split set transfer_split_id ="
            + " (select id from txn_split where txn_id = ?) where txn_id = ?";
    exec(link, id("txn", to), id("txn", from));
    exec(link, id("txn", from), id("txn", to));
    long before = num("select revision from txn where uid = ?", to);

    merge(payeePath(source), target, 200);

    assertTrue(num("select revision from txn where uid = ?", to) > before);
  }

  @Test
  void payeeVersionMovesWhenAnAliasIsWrittenWithoutThePayee() throws Exception {
    String p = payee("CANARY_Payee");
    long before = version(payeePath(p));
    alias(p, "contains", "CANARY_Imported", 0);
    assertError(
        send("PUT", payeePath(p) + "?version=" + before, payeeBody(""), 409), "STALE", null);
    assertEquals(1, num("select count(*) from payee_alias"));
  }

  @Test
  void categoryMergeRefusalsWriteNothing() throws Exception {
    String source = expense(null, "CANARY_Source");
    String child = expense(source, "CANARY_Child");
    String grandchild = expense(child, "CANARY_Grandchild");
    String target = expense(null, "CANARY_Target");
    String targetChild = expense(target, "CANARY_Mid");
    String income = category(null, "CANARY_Income", "income");
    String clash = expense(null, "CANARY_Clash");
    expense(clash, "canary_child");
    String roled = expense(null, "CANARY_Roled");
    String alsoRoled = expense(null, "CANARY_AlsoRoled");
    exec("update category set role = 'CANARY_one' where uid = ?", roled);
    exec("update category set role = 'CANARY_two' where uid = ?", alsoRoled);
    String bank = account("CANARY_Bank", "bank");
    String t = txn(bank, "2025-01-31", "standard", null, -1);
    split(t, 0, -1, source);
    String snap = snapshot();

    assertError(merge(categoryPath(source), income, 400), "MERGE_KIND_MISMATCH", "intoUid");
    for (String into : new String[] {source, child, grandchild}) {
      assertError(merge(categoryPath(source), into, 400), "BAD_REQUEST", "intoUid");
    }
    assertError(merge(categoryPath(source), targetChild, 400), "MERGE_TOO_DEEP", "intoUid");
    assertError(merge(categoryPath(source), clash, 409), "CONFLICT", "name");
    assertError(merge(categoryPath(roled), alsoRoled, 409), "MERGE_ROLE_CONFLICT", null);
    assertError(merge(categoryPath(source), Uid.next(), 400), "UNKNOWN_REFERENCE", "intoUid");
    long stale = version(categoryPath(source)) - 1;
    assertError(
        send(
            "POST",
            categoryPath(source) + "/merge?version=" + stale,
            "{\"intoUid\":\"" + target + "\"}",
            409),
        "STALE",
        null);
    assertEquals(snap, snapshot());
  }

  // ---- logging ----

  @Test
  void noCanaryAppearsInTheLogAfterEditsAndMerges() throws Exception {
    String source = payee("CANARY_Source");
    String target = payee("CANARY_Target");
    String cat = expense(null, "CANARY_Cat");
    String into = expense(null, "CANARY_Into");

    put(payeePath(source), payeeBody(aliasJson("contains", "CANARY_Alias")), 200);
    put(payeePath(source), payeeBody(aliasJson("regex", "CANARY_([")), 400);
    merge(payeePath(source), target, 200);
    put(categoryPath(cat), "{\"name\":\"CANARY_Into\",\"hidden\":false}", 409);
    merge(categoryPath(cat), into, 200);

    String logged = logBuffer.toString(StandardCharsets.UTF_8);
    assertFalse(logged.toUpperCase(java.util.Locale.ROOT).contains("CANARY_"));
  }
}
