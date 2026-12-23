package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
import java.net.URLEncoder;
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
 * The payee, category and classification endpoints over a seeded book. Synthetic data, canary
 * strings.
 */
class PickersApiTest {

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

  private void exec(String sql, Object... params) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < params.length; i++) {
        ps.setObject(i + 1, params[i]);
      }
      ps.executeUpdate();
    }
  }

  private long id(String table, String uid) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement("select id from " + table + " where uid = ?")) {
      ps.setString(1, uid);
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  private long count(String sql) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      rs.next();
      return rs.getLong(1);
    }
  }

  private String payee(String name, int hidden) throws SQLException {
    String uid = Uid.next();
    exec("insert into payee(uid, name, is_hidden) values (?, ?, ?)", uid, name, hidden);
    return uid;
  }

  private void alias(String payeeUid, String pattern, int priority) throws SQLException {
    exec(
        "insert into payee_alias(uid, payee_id, match_type, pattern, priority)"
            + " values (?, ?, 'contains', ?, ?)",
        Uid.next(),
        id("payee", payeeUid),
        pattern,
        priority);
  }

  private String category(String parentUid, String name, String kind, int hidden)
      throws SQLException {
    String uid = Uid.next();
    Long parentId = parentUid == null ? null : id("category", parentUid);
    int depth =
        parentUid == null
            ? 0
            : (int) count("select depth + 1 from category where id = " + parentId);
    exec(
        "insert into category(uid, parent_id, depth, kind, name, is_hidden) values (?, ?, ?, ?, ?, ?)",
        uid,
        parentId,
        depth,
        kind,
        name,
        hidden);
    return uid;
  }

  private String classification(String name, int sort) throws SQLException {
    String uid = Uid.next();
    exec("insert into classification(uid, name, sort_order) values (?, ?, ?)", uid, name, sort);
    return uid;
  }

  private String value(String classUid, String parentUid, String name, int hidden)
      throws SQLException {
    String uid = Uid.next();
    exec(
        "insert into classification_value(uid, classification_id, parent_id, name, is_hidden)"
            + " values (?, ?, ?, ?, ?)",
        uid,
        id("classification", classUid),
        parentUid == null ? null : id("classification_value", parentUid),
        name,
        hidden);
    return uid;
  }

  private JsonNode send(HttpRequest.Builder b, int expectedStatus) throws Exception {
    HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    assertEquals(expectedStatus, r.statusCode(), r.body());
    String logged = logBuffer.toString(StandardCharsets.UTF_8);
    assertFalse(logged.contains("CANARY"), "log must not contain a canary");
    return json.readTree(r.body());
  }

  private JsonNode get(String path, int expectedStatus) throws Exception {
    return send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path)),
        expectedStatus);
  }

  private JsonNode post(String path, String body, int expectedStatus) throws Exception {
    return send(
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body)),
        expectedStatus);
  }

  private static String enc(String s) {
    return URLEncoder.encode(s, StandardCharsets.UTF_8);
  }

  private static List<String> names(JsonNode array, String field) {
    List<String> out = new ArrayList<>();
    array.forEach(n -> out.add(n.get(field).asText()));
    return out;
  }

  // ---- payees ----

  @Test
  void payeeSearchMatchesNamesAndAliasesPrefixFirstAndSkipsHidden() throws Exception {
    String bakery = payee("CANARY_Bakery", 0);
    String cafe = payee("The CANARY_Bake House", 0);
    String shop = payee("CANARY_Shop", 0);
    payee("CANARY_Bake_Hidden", 1);
    alias(shop, "CANARY_BAKESTREET", 5);
    alias(shop, "CANARY_BAKE LONGER", 5);
    alias(shop, "CANARY_BAKE", 1);
    payee("CANARY_Other", 0);

    JsonNode body = get("/api/payees?q=" + enc("canary_bake"), 200);
    JsonNode payees = body.get("payees");

    // Name starts with the search first, then name contains it, then alias-only matches.
    assertEquals(
        List.of("CANARY_Bakery", "CANARY_Shop", "The CANARY_Bake House"),
        names(payees, "name").stream().sorted(String::compareToIgnoreCase).toList());
    assertEquals(bakery, payees.get(0).get("uid").asText());
    assertTrue(payees.get(0).get("matchedAlias").isNull());
    assertEquals(shop, payees.get(1).get("uid").asText());
    assertEquals(cafe, payees.get(2).get("uid").asText());
    JsonNode shopNode = null;
    for (JsonNode p : payees) {
      if (p.get("uid").asText().equals(shop)) {
        shopNode = p;
      }
    }
    assertNotNull(shopNode);
    // The alias is reported: lowest priority number wins.
    assertEquals("CANARY_BAKE", shopNode.get("matchedAlias").asText());

    // includeHidden brings the hidden one back.
    assertEquals(
        4,
        get("/api/payees?q=" + enc("canary_bake") + "&includeHidden=true", 200)
            .get("payees")
            .size());
  }

  @Test
  void payeeLettersSayWhereEachInitialStartsInTheListsOrder() throws Exception {
    // Synthetic names: the canary follows the initial under test.
    for (String name :
        List.of("zCANARY", "Émile CANARY", "{CANARY", "_CANARY", "1 CANARY", "aCANARY")) {
      payee(name, 0);
    }
    payee("ACANARY two", 0);
    payee("Bee CANARY", 1);

    JsonNode letters = get("/api/payees/letters", 200).get("letters");
    assertEquals(28, letters.size());
    assertEquals("#", letters.get(0).get("letter").asText());
    assertEquals("~", letters.get(27).get("letter").asText());
    assertLetter(letters.get(0), "#", 0, 2);
    assertLetter(letters.get(1), "A", 2, 2);
    assertLetter(letters.get(2), "B", 4, 0);
    assertLetter(letters.get(26), "Z", 4, 1);
    assertLetter(letters.get(27), "~", 5, 2);

    // Each offset is where the list itself has that group.
    for (JsonNode letter : letters) {
      if (letter.get("count").asInt() > 0) {
        int offset = letter.get("offset").asInt();
        String first =
            get("/api/payees?limit=1&offset=" + offset, 200)
                .get("payees")
                .get(0)
                .get("name")
                .asText();
        String group = letter.get("letter").asText();
        switch (group) {
          case "#" -> assertEquals("1 CANARY", first);
          case "A" -> assertTrue(first.regionMatches(true, 0, "a", 0, 1), first);
          case "Z" -> assertEquals("zCANARY", first);
          default -> assertEquals("{CANARY", first);
        }
      }
    }

    JsonNode withHidden = get("/api/payees/letters?includeHidden=true", 200).get("letters");
    assertLetter(withHidden.get(2), "B", 4, 1);
    assertLetter(withHidden.get(26), "Z", 5, 1);
    get("/api/payees/letters?includeHidden=maybe", 400);
  }

  private static void assertLetter(JsonNode node, String letter, int offset, int count) {
    assertEquals(letter, node.get("letter").asText());
    assertEquals(offset, node.get("offset").asInt());
    assertEquals(count, node.get("count").asInt());
  }

  @Test
  void payeeListWithoutSearchIsAllVisibleByNameAndLimited() throws Exception {
    payee("CANARY_B", 0);
    payee("CANARY_a", 0);
    payee("CANARY_C", 0);
    JsonNode all = get("/api/payees", 200).get("payees");
    assertEquals(List.of("CANARY_a", "CANARY_B", "CANARY_C"), names(all, "name"));
    assertEquals(2, get("/api/payees?limit=2", 200).get("payees").size());
    get("/api/payees?limit=0", 400);
    get("/api/payees?limit=abc", 400);
    get("/api/payees?limit=201", 400);
    JsonNode err = get("/api/payees?includeHidden=maybe", 400);
    assertEquals("BAD_REQUEST", err.get("code").asText());
    assertEquals("includeHidden", err.get("params").get("field").asText());
  }

  @Test
  void payeeListOffsetPagesWithoutOverlapAfterFilteringAndOrdering() throws Exception {
    payee("CANARY_E", 0);
    payee("CANARY_B", 0);
    payee("CANARY_D", 0);
    payee("CANARY_A", 0);
    payee("CANARY_BB_Hidden", 1);
    payee("CANARY_C", 0);

    List<String> paged = new ArrayList<>();
    for (int offset : new int[] {0, 2, 4}) {
      paged.addAll(names(get("/api/payees?limit=2&offset=" + offset, 200).get("payees"), "name"));
    }
    assertEquals(List.of("CANARY_A", "CANARY_B", "CANARY_C", "CANARY_D", "CANARY_E"), paged);
    assertEquals(0, get("/api/payees?offset=5", 200).get("payees").size());

    // The offset counts matches of the search, in its order: names starting with it first.
    payee("Z CANARY_A", 0);
    assertEquals(
        List.of("Z CANARY_A"),
        names(get("/api/payees?q=" + enc("canary_a") + "&offset=1", 200).get("payees"), "name"));
  }

  @Test
  void payeeListRefusesABadOffset() throws Exception {
    for (String bad : new String[] {"-1", "abc", "1.5"}) {
      JsonNode err = get("/api/payees?offset=" + bad, 400);
      assertEquals("BAD_REQUEST", err.get("code").asText());
      assertEquals("offset", err.get("params").get("field").asText());
    }
  }

  @Test
  void searchTreatsPercentAndUnderscoreAsPlainText() throws Exception {
    payee("CANARY_100% Cotton", 0);
    payee("CANARY_100 Cotton", 0);
    payee("CANARY_A_B", 0);
    payee("CANARY_AXB", 0);
    assertEquals(1, get("/api/payees?q=" + enc("100%"), 200).get("payees").size());
    assertEquals(1, get("/api/payees?q=" + enc("A_B"), 200).get("payees").size());
  }

  @Test
  void createPayeeInlineWithDefaultCategory() throws Exception {
    String cat = category(null, "CANARY_CAT", "expense", 0);
    JsonNode created =
        post(
            "/api/payees",
            "{\"name\":\"  CANARY_New Payee \",\"defaultCategoryUid\":\"" + cat + "\"}",
            201);
    assertEquals("CANARY_New Payee", created.get("name").asText());
    assertEquals(cat, created.get("defaultCategoryUid").asText());
    String uid = created.get("uid").asText();
    assertEquals(1, count("select count(*) from payee where uid = '" + uid + "'"));
    assertEquals(1, get("/api/payees?q=" + enc("canary_new payee"), 200).get("payees").size());

    // Names are not unique.
    post("/api/payees", "{\"name\":\"CANARY_New Payee\"}", 201);
    assertEquals(2, count("select count(*) from payee where name = 'CANARY_New Payee'"));
  }

  @Test
  void createPayeeRejectsBadInput() throws Exception {
    long before = count("select count(*) from payee");
    assertEquals(
        "name", post("/api/payees", "{\"name\":\"  \"}", 400).get("params").get("field").asText());
    post("/api/payees", "{}", 400);
    post("/api/payees", "{\"name\":\"" + "x".repeat(201) + "\"}", 400);
    post("/api/payees", "not json", 400);
    JsonNode e =
        post("/api/payees", "{\"name\":\"CANARY_X\",\"defaultCategoryUid\":\"nope\"}", 400);
    assertEquals("defaultCategoryUid", e.get("params").get("field").asText());
    assertEquals(before, count("select count(*) from payee"));
    assertFalse(e.toString().contains("CANARY"));
  }

  // ---- categories ----

  @Test
  void categoriesListThreeLevelsWithPathsAndSearchByPath() throws Exception {
    String top = category(null, "CANARY_Food", "expense", 0);
    String mid = category(top, "CANARY_Groceries", "expense", 0);
    String leaf = category(mid, "CANARY_Fruit", "expense", 0);
    category(top, "CANARY_Hidden", "expense", 1);
    category(null, "CANARY_Food", "income", 0);

    JsonNode all = get("/api/categories?q=" + enc("canary_"), 200).get("categories");
    // Two tops (one per kind), mid, leaf; the hidden one is left out.
    assertEquals(4, all.size());
    JsonNode leafNode = null;
    for (JsonNode c : all) {
      if (c.get("uid").asText().equals(leaf)) {
        leafNode = c;
      }
    }
    assertNotNull(leafNode);
    assertEquals(2, leafNode.get("depth").asInt());
    assertEquals(mid, leafNode.get("parentUid").asText());
    assertEquals("expense", leafNode.get("kind").asText());
    assertEquals(List.of("CANARY_Food", "CANARY_Groceries", "CANARY_Fruit"), pathOf(leafNode));

    // A search on the path finds the child by its parent's name.
    JsonNode byPath =
        get("/api/categories?q=" + enc("canary_food:canary_groc"), 200).get("categories");
    // The category and its descendant, whose paths both contain the text.
    assertEquals(2, byPath.size());
    assertTrue(names(byPath, "uid").containsAll(List.of(mid, leaf)));

    assertEquals(1, get("/api/categories?q=canary_food&kind=income", 200).get("categories").size());
    assertEquals(
        5, get("/api/categories?q=canary_&includeHidden=true", 200).get("categories").size());
    get("/api/categories?kind=other", 400);
  }

  @Test
  void categoryListOffsetPagesWithoutOverlapAfterFilteringAndOrdering() throws Exception {
    String top = category(null, "CANARY_Food", "expense", 0);
    category(top, "CANARY_Bread", "expense", 0);
    category(top, "CANARY_Hidden", "expense", 1);
    category(null, "CANARY_Auto", "expense", 0);
    category(null, "CANARY_Pay", "income", 0);

    List<String> paged = new ArrayList<>();
    for (int offset : new int[] {0, 2}) {
      paged.addAll(
          names(
              get("/api/categories?kind=expense&limit=2&offset=" + offset, 200).get("categories"),
              "name"));
    }
    assertEquals(List.of("CANARY_Auto", "CANARY_Food", "CANARY_Bread"), paged);
    assertEquals(0, get("/api/categories?offset=99", 200).get("categories").size());
  }

  @Test
  void categoryListRefusesABadOffset() throws Exception {
    for (String bad : new String[] {"-1", "abc", "1.5"}) {
      JsonNode err = get("/api/categories?offset=" + bad, 400);
      assertEquals("BAD_REQUEST", err.get("code").asText());
      assertEquals("offset", err.get("params").get("field").asText());
    }
  }

  private static List<String> pathOf(JsonNode category) {
    List<String> out = new ArrayList<>();
    category.get("path").forEach(n -> out.add(n.asText()));
    return out;
  }

  @Test
  void createCategoryInline() throws Exception {
    JsonNode top = post("/api/categories", "{\"name\":\"CANARY_Top\",\"kind\":\"expense\"}", 201);
    assertEquals(0, top.get("depth").asInt());
    assertEquals(List.of("CANARY_Top"), pathOf(top));
    String topUid = top.get("uid").asText();

    JsonNode mid =
        post("/api/categories", "{\"name\":\"CANARY_Mid\",\"parentUid\":\"" + topUid + "\"}", 201);
    assertEquals("expense", mid.get("kind").asText());
    assertEquals(1, mid.get("depth").asInt());
    assertEquals(List.of("CANARY_Top", "CANARY_Mid"), pathOf(mid));

    JsonNode leaf =
        post(
            "/api/categories",
            "{\"name\":\"CANARY_Leaf\",\"parentUid\":\"" + mid.get("uid").asText() + "\"}",
            201);
    assertEquals(2, leaf.get("depth").asInt());
    assertEquals(List.of("CANARY_Top", "CANARY_Mid", "CANARY_Leaf"), pathOf(leaf));

    // It is in the list, and stored as the schema requires.
    assertEquals(
        1,
        get("/api/categories?q=" + enc("canary_top:canary_mid:canary_leaf"), 200)
            .get("categories")
            .size());
    assertEquals(
        1,
        count(
            "select count(*) from category where uid = '"
                + leaf.get("uid").asText()
                + "' and depth = 2 and kind = 'expense'"));

    // Same name at a top level in the other kind is allowed (Money keeps separate roots).
    post("/api/categories", "{\"name\":\"CANARY_Top\",\"kind\":\"income\"}", 201);
  }

  @Test
  void createRefusesTrailingContentAndDuplicatePropertiesAndUnknownOnes() throws Exception {
    long payees = count("select count(*) from payee");
    long categories = count("select count(*) from category");
    String[] bodies = {
      "{\"name\":\"CANARY_A\",\"kind\":\"expense\"} CANARY_TRAILING",
      "{\"name\":\"CANARY_A\",\"kind\":\"expense\"}{}",
      "{\"name\":\"CANARY_A\",\"name\":\"CANARY_B\",\"kind\":\"expense\"}",
      "{\"name\":\"CANARY_A\",\"kind\":\"expense\",\"CANARY_PROP\":1}"
    };
    for (String path : new String[] {"/api/payees", "/api/categories"}) {
      for (String bad : bodies) {
        if (path.equals("/api/payees")) {
          bad = bad.replace(",\"kind\":\"expense\"", ""); // payees have no kind
        }
        JsonNode e = post(path, bad, 400);
        assertEquals("BAD_REQUEST", e.get("code").asText(), path + " " + bad);
        assertEquals("body", e.get("params").get("field").asText(), path + " " + bad);
        assertFalse(e.toString().contains("CANARY"));
      }
    }
    assertEquals(payees, count("select count(*) from payee"));
    assertEquals(categories, count("select count(*) from category"));
  }

  @Test
  void createCategoryRejectsBadInputAndDuplicates() throws Exception {
    String top =
        post("/api/categories", "{\"name\":\"CANARY_Top\",\"kind\":\"expense\"}", 201)
            .get("uid")
            .asText();
    String mid =
        post("/api/categories", "{\"name\":\"CANARY_Mid\",\"parentUid\":\"" + top + "\"}", 201)
            .get("uid")
            .asText();
    String leaf =
        post("/api/categories", "{\"name\":\"CANARY_Leaf\",\"parentUid\":\"" + mid + "\"}", 201)
            .get("uid")
            .asText();
    long before = count("select count(*) from category");

    // Duplicates, ignoring case, at the top level and under a parent.
    assertEquals(
        "CONFLICT",
        post("/api/categories", "{\"name\":\"canary_top\",\"kind\":\"expense\"}", 409)
            .get("code")
            .asText());
    post("/api/categories", "{\"name\":\"CANARY_MID\",\"parentUid\":\"" + top + "\"}", 409);
    // A fourth level.
    assertEquals(
        "parentUid",
        post("/api/categories", "{\"name\":\"CANARY_Deep\",\"parentUid\":\"" + leaf + "\"}", 400)
            .get("params")
            .get("field")
            .asText());
    // Unknown parent, kind missing or wrong, blank name, junk.
    post("/api/categories", "{\"name\":\"CANARY_X\",\"parentUid\":\"nope\"}", 400);
    assertEquals(
        "kind",
        post("/api/categories", "{\"name\":\"CANARY_X\"}", 400)
            .get("params")
            .get("field")
            .asText());
    post("/api/categories", "{\"name\":\"CANARY_X\",\"kind\":\"other\"}", 400);
    post(
        "/api/categories",
        "{\"name\":\"CANARY_X\",\"parentUid\":\"" + top + "\",\"kind\":\"income\"}",
        400);
    post("/api/categories", "{\"name\":\" \",\"kind\":\"expense\"}", 400);
    post("/api/categories", "[]", 400);
    assertEquals(before, count("select count(*) from category"));
  }

  // ---- classifications ----

  @Test
  void classificationsListWithValuesAndSearch() throws Exception {
    String project = classification("CANARY_Project", 2);
    String place = classification("CANARY_Place", 1);
    String home = value(place, null, "CANARY_Home", 0);
    value(place, home, "CANARY_Garage", 0);
    value(place, null, "CANARY_Hidden", 1);
    String alpha = value(project, null, "CANARY_Alpha", 0);
    value(project, alpha, "CANARY_Alpha Sub", 0);

    JsonNode all = get("/api/classifications", 200).get("classifications");
    // The seed may add classifications of its own; ours are in sort order among them.
    JsonNode ours = null;
    int placeAt = -1;
    int projectAt = -1;
    for (int i = 0; i < all.size(); i++) {
      String uid = all.get(i).get("uid").asText();
      if (uid.equals(place)) {
        placeAt = i;
        ours = all.get(i);
      }
      if (uid.equals(project)) {
        projectAt = i;
      }
    }
    assertTrue(placeAt >= 0 && placeAt < projectAt);
    // Hidden value left out; the sub-value carries its parent and path.
    assertEquals(List.of("CANARY_Home", "CANARY_Home:CANARY_Garage"), joinedPaths(ours));
    assertEquals(home, ours.get("values").get(1).get("parentUid").asText());

    JsonNode found =
        get("/api/classifications?q=" + enc("canary_home:canary_garage"), 200)
            .get("classifications");
    assertEquals(1, found.size());
    assertEquals(1, found.get(0).get("values").size());

    // A matching classification name keeps all its values.
    JsonNode byName = get("/api/classifications?q=canary_project", 200).get("classifications");
    assertEquals(1, byName.size());
    assertEquals(2, byName.get(0).get("values").size());

    assertEquals(
        0, get("/api/classifications?q=canary_nothing_like_it", 200).get("classifications").size());
    JsonNode withHidden =
        get("/api/classifications?q=canary_hidden&includeHidden=true", 200).get("classifications");
    assertEquals(1, withHidden.size());
  }

  @Test
  void createClassificationValueInline() throws Exception {
    String project = classification("CANARY_Project", 1);
    String values = "/api/classifications/" + project + "/values";

    JsonNode top = post(values, "{\"name\":\" CANARY_Top \"}", 201);
    assertEquals("CANARY_Top", top.get("name").asText());
    assertTrue(top.get("parentUid").isNull());
    assertEquals(List.of("CANARY_Top"), pathOf(top));
    assertFalse(top.get("hidden").asBoolean());
    String topUid = top.get("uid").asText();

    JsonNode mid = post(values, "{\"name\":\"CANARY_Mid\",\"parentUid\":\"" + topUid + "\"}", 201);
    assertEquals(topUid, mid.get("parentUid").asText());
    JsonNode leaf =
        post(
            values,
            "{\"name\":\"CANARY_Leaf\",\"parentUid\":\"" + mid.get("uid").asText() + "\"}",
            201);
    assertEquals(List.of("CANARY_Top", "CANARY_Mid", "CANARY_Leaf"), pathOf(leaf));

    // It is in the list, under its classification.
    JsonNode listed = get("/api/classifications?q=canary_project", 200).get("classifications");
    assertEquals(
        List.of("CANARY_Top", "CANARY_Top:CANARY_Mid", "CANARY_Top:CANARY_Mid:CANARY_Leaf"),
        joinedPaths(listed.get(0)));

    // The same name is allowed under another parent, and in another classification.
    post(values, "{\"name\":\"CANARY_Top\",\"parentUid\":\"" + topUid + "\"}", 201);
    String place = classification("CANARY_Place", 2);
    post("/api/classifications/" + place + "/values", "{\"name\":\"CANARY_Top\"}", 201);
  }

  @Test
  void createClassificationValueRejectsBadInputAndDuplicates() throws Exception {
    String project = classification("CANARY_Project", 1);
    String place = classification("CANARY_Place", 2);
    String top = value(project, null, "CANARY_Top", 0);
    value(project, top, "CANARY_Mid", 0);
    value(project, null, "CANARY_Hidden", 1);
    String elsewhere = value(place, null, "CANARY_Elsewhere", 0);
    String values = "/api/classifications/" + project + "/values";
    long before = count("select count(*) from classification_value");

    // Duplicates, ignoring case, at the top level (hidden ones too) and under a parent.
    JsonNode dup = post(values, "{\"name\":\"canary_top\"}", 409);
    assertEquals("CONFLICT", dup.get("code").asText());
    assertEquals("name", dup.get("params").get("field").asText());
    post(values, "{\"name\":\"CANARY_HIDDEN\"}", 409);
    post(values, "{\"name\":\"CANARY_MID\",\"parentUid\":\"" + top + "\"}", 409);

    // Unknown parent, or a parent from another classification.
    for (String parent : new String[] {"nope", elsewhere}) {
      JsonNode e = post(values, "{\"name\":\"CANARY_X\",\"parentUid\":\"" + parent + "\"}", 400);
      assertEquals("parentUid", e.get("params").get("field").asText());
    }
    assertEquals("name", post(values, "{\"name\":\" \"}", 400).get("params").get("field").asText());
    post(values, "{}", 400);
    post(values, "{\"name\":\"" + "x".repeat(201) + "\"}", 400);
    post(values, "{\"name\":\"CANARY_X\",\"CANARY_PROP\":1}", 400);
    post(values, "[]", 400);
    assertEquals(
        "NOT_FOUND",
        post("/api/classifications/nope/values", "{\"name\":\"CANARY_X\"}", 404)
            .get("code")
            .asText());
    assertEquals(before, count("select count(*) from classification_value"));
  }

  private static List<String> joinedPaths(JsonNode classification) {
    List<String> out = new ArrayList<>();
    classification.get("values").forEach(v -> out.add(String.join(":", pathOf(v))));
    return out;
  }

  @Test
  void errorsAreCodesNotSentences() throws Exception {
    JsonNode e = get("/api/payees?limit=0", 400);
    assertEquals("BAD_REQUEST", e.get("code").asText());
    assertEquals(2, e.size());
  }
}
