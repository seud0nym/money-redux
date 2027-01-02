package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.seud0nym.moneyredux.server.book.Uid;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The change message of a transaction write (issue #695): one for each write, naming the row only,
 * and none for a refused request or a retry that writes nothing. Synthetic data, canary strings.
 */
class TransactionChangeApiTest extends ScheduleApiTestBase {

  private static final String DAY = "2024-03-15";

  private String chq;
  private String sav;
  private final List<String> messages = new CopyOnWriteArrayList<>();
  private WebSocket socket;

  @BeforeEach
  void seedBook() throws SQLException {
    exec(
        "insert or ignore into currency(code, minor_units, is_historic, is_enabled)"
            + " values ('AUD', 2, 0, 1)");
    exec(
        "insert into book(id, uid, name, base_currency_code) values (1, ?, 'Synthetic', 'AUD')",
        Uid.next());
    chq = account("CANARY_CHEQUE", "bank");
    sav = account("CANARY_SAVINGS", "bank");
  }

  @AfterEach
  void closeSocket() {
    if (socket != null) {
      socket.abort();
    }
  }

  @Test
  void eachTransactionWriteSendsOneMessage() throws Exception {
    connect();
    String uid = Uid.next();
    ObjectNode entry = entry(-500).put("uid", uid);
    String create = "/api/accounts/" + chq + "/transactions";

    send("POST", create, entry, 201);
    expect(uid, "created");
    // A retry is answered and writes nothing; another request under the uid is refused.
    send("POST", create, entry, 201);
    send("POST", create, entry(-600).put("uid", uid), 409);

    String item = "/api/transactions/" + uid;
    send("PUT", item + "?version=0", entry(-700), 200);
    expect(uid, "updated");
    send("PUT", item + "?version=0", entry(-800), 409);
    // The same fields and line again write nothing.
    JsonNode read = send("GET", item, null, 200);
    ObjectNode same = entry(-700);
    same.withArray("splits")
        .removeAll()
        .addObject()
        .put("uid", read.at("/splits/0/uid").asText())
        .put("amountCents", -700);
    send("PUT", item + "?version=" + versionOf(item), same, 200);

    ObjectNode to = json.createObjectNode().put("accountUid", sav);
    String move = item + "/move?version=" + versionOf(item);
    send("POST", move, to, 200);
    expect(uid, "updated");
    // There already.
    send("POST", move, to, 200);

    send("DELETE", item + "?version=0", null, 409);
    send("DELETE", item + "?version=" + versionOf(item), null, 204);
    expect(uid, "deleted");
    assertNoMore();
  }

  @Test
  void eachInvestmentTransactionWriteSendsOneMessage() throws Exception {
    String shares = account("CANARY_OTHER shares", "investment");
    connect();
    String uid = Uid.next();
    ObjectNode dividend =
        json.createObjectNode()
            .put("postedOn", DAY)
            .put("activity", "dividend")
            .put("currencyCode", "AUD")
            .put("cashAccountUid", chq)
            .put("totalCents", 4200);
    String create = "/api/accounts/" + shares + "/investment-transactions";

    send("POST", create, dividend.deepCopy().put("uid", uid), 201);
    expect(uid, "created");
    send("POST", create, dividend.deepCopy().put("uid", uid), 201);
    send("POST", create, dividend.deepCopy().put("uid", uid).put("totalCents", 4300), 409);

    String item = "/api/investment-transactions/" + uid;
    send("PUT", item + "?version=0", dividend.deepCopy().put("totalCents", 4300), 200);
    expect(uid, "updated");
    // The same again writes nothing.
    send(
        "PUT",
        item + "?version=" + versionOf(item),
        dividend.deepCopy().put("totalCents", 4300),
        200);
    send("DELETE", item + "?version=0", null, 409);
    send("DELETE", item + "?version=" + versionOf(item), null, 204);
    expect(uid, "deleted");
    assertNoMore();
  }

  @Test
  void aValuationSendsOneMessage() throws Exception {
    String home = account("CANARY_OTHER home", "asset");
    exec("update account set is_value_only = 1 where uid = ?", home);
    connect();
    String uid = Uid.next();
    ObjectNode valuation =
        json.createObjectNode()
            .put("uid", uid)
            .put("postedOn", DAY)
            .put("valueCents", 120_000)
            .put("currencyCode", "AUD");
    String path = "/api/accounts/" + home + "/valuations";

    send("POST", path, valuation, 201);
    expect(uid, "created");
    send("POST", path, valuation, 201);
    send("POST", path, valuation.deepCopy().put("valueCents", 130_000), 409);
    assertNoMore();
  }

  private long versionOf(String item) throws Exception {
    return send("GET", item, null, 200).get("version").asLong();
  }

  private ObjectNode entry(long cents) {
    ObjectNode in =
        json.createObjectNode()
            .put("postedOn", DAY)
            .put("amountCents", cents)
            .put("currencyCode", "AUD")
            .put("memo", "CANARY_MEMO");
    in.putArray("splits").addObject().put("amountCents", cents);
    return in;
  }

  private JsonNode send(String method, String path, ObjectNode body, int status) throws Exception {
    HttpResponse<String> r =
        http.send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path))
                .header("Content-Type", "application/json")
                .method(
                    method,
                    body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body.toString()))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(status, r.statusCode(), method + " " + path + ": " + r.body());
    assertLogHasNoCanary();
    return r.body().isEmpty() ? json.createObjectNode() : json.readTree(r.body());
  }

  private void connect() throws Exception {
    socket =
        TestSocket.open(
                http.newWebSocketBuilder(),
                URI.create("ws://127.0.0.1:" + app.port() + ServerApp.WS_PATH),
                messages)
            .ws;
  }

  /** The change messages heard, each once read, in order. */
  private List<JsonNode> changes() throws Exception {
    List<JsonNode> out = new ArrayList<>();
    for (String m : messages) {
      assertFalse(m.contains("CANARY"), "a message must not contain a canary");
      JsonNode n = json.readTree(m);
      if ("change".equals(n.path("type").asText())) {
        out.add(n);
      }
    }
    return out;
  }

  private int expected;

  /** Waits for the next change message and checks it. */
  private void expect(String uid, String action) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
    while (changes().size() <= expected && System.nanoTime() < deadline) {
      Thread.sleep(10);
    }
    JsonNode message =
        json.createObjectNode()
            .put("type", "change")
            .put("entity", "transaction")
            .put("uid", uid)
            .put("action", action);
    assertEquals(message, changes().get(expected++), messages.toString());
  }

  /**
   * Nothing was sent beyond what was expected. One more write is made, and its message awaited:
   * messages arrive in order, so any sent for the requests before it would have arrived by then.
   */
  private void assertNoMore() throws Exception {
    String last = Uid.next();
    send("POST", "/api/accounts/" + chq + "/transactions", entry(-1).put("uid", last), 201);
    expect(last, "created");
    assertEquals(expected, changes().size(), messages.toString());
  }
}
