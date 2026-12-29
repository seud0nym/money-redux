package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.imports.ExtractFailed;
import io.github.seud0nym.moneyredux.server.imports.ImportService;
import io.github.seud0nym.moneyredux.server.imports.ImportStatus;
import io.github.seud0nym.moneyredux.server.imports.MnyImport;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Bills marked to be entered automatically (issues #604 and #605), over a seeded book whose today
 * is 2025-01-10. Each is entered by the first book request that finds it due, or as many days
 * before as it asks for. Synthetic data, canary strings.
 */
class AutoEnterTest extends ScheduleApiTestBase {

  private final CountDownLatch extract = new CountDownLatch(1);
  private ImportService imports;

  @Override
  ImportService importService(Log log) {
    imports =
        new ImportService(
            book,
            (money, password, fullNumbers, workDir) -> {
              try {
                extract.await(20, TimeUnit.SECONDS);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
              throw new ExtractFailed(ExtractFailed.Kind.FAILED);
            },
            tmp.resolve("imports"),
            log);
    return imports;
  }

  // Repeated, as JUnit does not run an override without it.
  @AfterEach
  @Override
  void stop() throws Exception {
    extract.countDown();
    imports.close();
    super.stop();
  }

  private String automatic(String account, long cents, String frequency, String nextDueOn)
      throws SQLException {
    String s = schedule(account, cents, frequency, 1, nextDueOn, nextDueOn);
    setSchedule(s, "auto_enter", 1);
    return s;
  }

  /** An automatic bill entered {@code days} days before it is due. */
  private String early(String account, long cents, String frequency, String nextDueOn, int days)
      throws SQLException {
    String s = automatic(account, cents, frequency, nextDueOn);
    setSchedule(s, "auto_enter_days", days);
    return s;
  }

  /** Every transaction as "date amount", in the order written. */
  private List<String> written() throws SQLException {
    try (PreparedStatement ps =
            conn.prepareStatement("select posted_on, amount_cents from txn order by id");
        ResultSet rs = ps.executeQuery()) {
      List<String> out = new ArrayList<>();
      while (rs.next()) {
        out.add(rs.getString(1) + " " + rs.getLong(2));
      }
      return out;
    }
  }

  private String nextDue(String schedule) throws SQLException {
    return queryString("select next_due_on from schedule where uid = ?", schedule);
  }

  private JsonNode bills() throws Exception {
    return get("/api/bills", 200).get("bills");
  }

  private String logged() {
    return logBuffer.toString(StandardCharsets.UTF_8);
  }

  @Test
  void theFirstRequestEntersABillDueTodayAndShowsTheNextOccurrence() throws Exception {
    String s = automatic(account("CANARY_CHEQUE", "bank"), -100, "monthly", TODAY);

    JsonNode bill = bills().get(0);

    assertEquals("2025-02-10", bill.get("dueOn").asText());
    assertFalse(bill.get("overdue").asBoolean());
    assertEquals(List.of("2025-01-10 -100"), written());
    assertEquals(
        id("schedule", s),
        queryLong("select schedule_id from txn where schedule_occurrence_on = '2025-01-10'"));
    assertTrue(logged().contains("event=bill.auto_entered count=1"), logged());
  }

  @Test
  void aRequestThatReadsNoBillsEntersThemToo() throws Exception {
    automatic(account("CANARY_CHEQUE", "bank"), -100, "monthly", TODAY);

    get("/api/accounts", 200);

    assertEquals(List.of("2025-01-10 -100"), written());
  }

  @Test
  void everyMissedOccurrenceIsEnteredOldestFirstOverAllTheBills() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    automatic(a, -100, "weekly", "2024-12-26");
    automatic(a, -200, "weekly", "2024-12-31");

    bills();

    assertEquals(
        List.of(
            "2024-12-26 -100",
            "2024-12-31 -200",
            "2025-01-02 -100",
            "2025-01-07 -200",
            "2025-01-09 -100"),
        written());
  }

  @Test
  void onlyDueBillsMarkedAutomaticAreEntered() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    schedule(a, -100, "monthly", 1, "2025-01-05", "2025-01-05");
    automatic(a, -200, "monthly", "2025-01-11");
    setSchedule(automatic(a, -300, "monthly", "2025-01-05"), "is_active", 0);

    assertEquals(2, bills().size());

    assertEquals(List.of(), written());
  }

  @Test
  void aBillEndsAtItsLastOccurrence() throws Exception {
    String s = automatic(account("CANARY_CHEQUE", "bank"), -100, "weekly", "2024-12-20");
    setSchedule(s, "end_on", "2024-12-31");

    assertEquals(0, bills().size());

    assertEquals(List.of("2024-12-20 -100", "2024-12-27 -100"), written());
    assertEquals(0, queryLong("select is_active from schedule where uid = ?", s));
  }

  @Test
  void changedAndSkippedOccurrencesAreFollowed() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String early = automatic(a, -100, "monthly", "2025-01-20");
    changeException(early, "2025-01-20", "2025-01-08", -150L);
    String late = automatic(a, -200, "monthly", "2025-01-09");
    changeException(late, "2025-01-09", "2025-01-14", null);
    String skipped = automatic(a, -300, "weekly", "2025-01-01");
    skipException(skipped, "2025-01-01");

    bills();

    assertEquals(List.of("2025-01-08 -150", "2025-01-08 -300"), written());
    assertEquals("2025-01-09", nextDue(late));
  }

  @Test
  void aTransferIsWrittenOnBothSides() throws Exception {
    String s = automatic(account("CANARY_CHEQUE", "bank"), -500, "monthly", "2025-01-09");
    line(s, 0, -500, null, account("CANARY_SAVINGS", "bank"), null, null);

    bills();

    assertEquals(List.of("2025-01-09 -500", "2025-01-09 500"), written());
    assertEquals(0, count("v_chk_transfers"));
  }

  @Test
  void aBillThatCannotBeEnteredStaysOverdueAndDoesNotStopTheOthers() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String reminder = automatic(null, -1, "monthly", "2025-01-01");
    String mismatch = automatic(a, -1_000, "monthly", "2025-01-02");
    line(mismatch, 0, -600, null, null, null, null);
    line(mismatch, 1, -300, null, null, null, null);
    String closed = account("CANARY_CLOSED", "bank");
    exec("update account set closed_on = '2024-12-31' where uid = ?", closed);
    String fromClosed = automatic(closed, -2, "monthly", "2025-01-03");
    String intoClosed = automatic(a, -3, "monthly", "2025-01-04");
    line(intoClosed, 0, -3, null, closed, null, null);
    automatic(a, -100, "monthly", "2025-01-05");

    JsonNode list = bills();

    assertEquals(List.of("2025-01-05 -100"), written());
    assertEquals(
        List.of(reminder, mismatch, fromClosed, intoClosed),
        texts(list, "scheduleUid").subList(0, 4));
    for (int i = 0; i < 4; i++) {
      assertTrue(list.get(i).get("overdue").asBoolean());
    }
    assertTrue(
        logged().contains("event=bill.auto_enter_refused error_code=BILL_SPLITS_MISMATCH"),
        logged());
  }

  @Test
  void aFailureEnteringABillIsLoggedWithoutItsDataAndDoesNotStopTheOthers() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String failing = automatic(a, -1, "monthly", "2025-01-05");
    setSchedule(failing, "payee_id", id("payee", payee("CANARY_PAYEE")));
    setSchedule(failing, "memo", "CANARY_MEMO");
    setSchedule(failing, "number", "CANARY_NUMBER");
    automatic(a, -100, "monthly", "2025-01-06");
    exec(
        "create trigger refuse before insert on txn when new.amount_cents = -1"
            + " begin select raise(abort, 'CANARY_MEMO'); end");

    // Every request also checks that no canary is in the log.
    JsonNode list = bills();

    assertEquals(List.of("2025-01-06 -100"), written());
    assertEquals(failing, list.get(0).get("scheduleUid").asText());
    assertEquals("2025-01-05", nextDue(failing));
    assertTrue(logged().contains("event=bill.auto_enter_failed"), logged());
  }

  @Test
  void aBillChangedDuringThePassIsCheckedAgainBeforeItIsEntered() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String b = account("CANARY_SAVINGS", "bank");
    automatic(a, -100, "monthly", "2025-01-05");
    String manual = automatic(a, -200, "monthly", "2025-01-06");
    String later = automatic(a, -300, "monthly", "2025-01-07");
    automatic(b, -400, "monthly", "2025-01-08");
    // As an edit would between two entries: the first one entered sets it off.
    exec(
        "create trigger edit after insert on txn when new.amount_cents = -100 begin"
            + " update schedule set auto_enter = 0 where id = "
            + id("schedule", manual)
            + "; update schedule set next_due_on = '2025-02-07' where id = "
            + id("schedule", later)
            + "; update account set closed_on = '2025-01-09' where id = "
            + id("account", b)
            + "; end");

    bills();

    assertEquals(List.of("2025-01-05 -100"), written());
  }

  @Test
  void anOccurrenceMovedPastTheNextHoldsItBackAsForTheEnterButton() throws Exception {
    String s = automatic(account("CANARY_CHEQUE", "bank"), -100, "weekly", "2025-01-01");
    changeException(s, "2025-01-01", "2025-01-12", null);
    bills();
    assertEquals(List.of(), written());

    setToday("2025-01-12");
    bills();

    assertEquals(List.of("2025-01-12 -100", "2025-01-08 -100"), written());
  }

  @Test
  void anotherDayEntersWhatFallsDueThen() throws Exception {
    automatic(account("CANARY_CHEQUE", "bank"), -100, "weekly", "2025-01-13");
    bills();
    assertEquals(List.of(), written());

    setToday("2025-01-20");
    bills();

    assertEquals(List.of("2025-01-13 -100", "2025-01-20 -100"), written());
  }

  @Test
  void aBillSavedWhenAlreadyDueIsEnteredByTheNextRequest() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    bills();
    ObjectNode in = json.createObjectNode();
    in.put("accountUid", a)
        .put("currencyCode", "AUD")
        .put("amountCents", -100)
        .put("amountMethod", "fixed")
        .put("frequency", "monthly")
        .put("startOn", "2025-01-09")
        .put("autoEnter", true);
    in.putArray("lines").addObject().put("amountCents", -100);

    post("/api/schedules", in.toString(), 201);
    assertEquals(List.of(), written());
    bills();

    assertEquals(List.of("2025-01-09 -100"), written());
  }

  @Test
  void requestsAtTheSameTimeEnterABillOnce() throws Exception {
    automatic(account("CANARY_CHEQUE", "bank"), -100, "daily", "2024-12-12");

    List<CompletableFuture<HttpResponse<String>>> all = new ArrayList<>();
    try (HttpClient client = HttpClient.newHttpClient()) {
      for (int i = 0; i < 12; i++) {
        URI bills = URI.create("http://127.0.0.1:" + app.port() + "/api/bills");
        all.add(
            client.sendAsync(
                HttpRequest.newBuilder(bills).build(), HttpResponse.BodyHandlers.ofString()));
      }
      for (CompletableFuture<HttpResponse<String>> r : all) {
        JsonNode bill = json.readTree(r.get(20, TimeUnit.SECONDS).body()).get("bills").get(0);
        assertEquals("2025-01-11", bill.get("dueOn").asText());
      }
    }

    assertEquals(30, count("txn"));
  }

  @Test
  void aWriteCommittedMeanwhileDoesNotStopABillFromBeingEntered() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    automatic(a, -100, "monthly", TODAY);
    exec("begin immediate");
    txn(a, "2025-01-02", -5);

    CompletableFuture<HttpResponse<String>> request =
        http.sendAsync(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + "/api/bills"))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    // Long enough for the pass to reach the bill, and to wait for this write.
    Thread.sleep(700);
    exec("commit");
    assertEquals(200, request.get(20, TimeUnit.SECONDS).statusCode());

    assertEquals(List.of("2025-01-02 -5", "2025-01-10 -100"), written());
  }

  @Test
  void enteringByHandWaitsForAnotherWriteInsteadOfFailing() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String s = schedule(a, -100, "monthly", 1, "2025-01-05", "2025-01-05");
    String body = billBody("2025-01-05", null, billVersion(s));
    exec("begin immediate");
    txn(a, "2025-01-02", -5);

    CompletableFuture<HttpResponse<String>> request =
        http.sendAsync(
            HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + app.port() + "/api/bills/" + s + "/enter"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    Thread.sleep(700);
    exec("commit");

    assertEquals(201, request.get(20, TimeUnit.SECONDS).statusCode());
    assertEquals(List.of("2025-01-02 -5", "2025-01-05 -100"), written());
  }

  @Test
  void anImportStartedDuringAnEntryWaitsForIt() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    automatic(a, -100, "weekly", "2025-01-03");
    exec("begin immediate");
    CompletableFuture<HttpResponse<String>> request =
        http.sendAsync(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + "/api/bills"))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    // The pass is now in its first entry, waiting for this write.
    Thread.sleep(700);
    CompletableFuture<ImportStatus> started =
        CompletableFuture.supplyAsync(
            () ->
                imports.start(
                    new ByteArrayInputStream(new byte[1]), 1, null, MnyImport.Confirmed.NONE));
    Thread.sleep(200);
    assertFalse(started.isDone());
    exec("commit");

    assertEquals(ImportStatus.RUNNING, started.get(20, TimeUnit.SECONDS).state());
    assertEquals(200, request.get(20, TimeUnit.SECONDS).statusCode());
    assertTrue(written().contains("2025-01-03 -100"));
  }

  @Test
  void nothingIsEnteredWhileAnImportRuns() throws Exception {
    automatic(account("CANARY_CHEQUE", "bank"), -100, "monthly", TODAY);
    imports.start(new ByteArrayInputStream(new byte[1]), 1, null, MnyImport.Confirmed.NONE);

    bills();
    assertEquals(List.of(), written());

    extract.countDown();
    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    while (ImportStatus.RUNNING.equals(imports.status().state()) && System.nanoTime() < end) {
      Thread.sleep(10);
    }
    bills();
    assertEquals(List.of("2025-01-10 -100"), written());
  }

  @Test
  void aBillIsEnteredItsNumberOfDaysEarlyAndDatedTheDueDate() throws Exception {
    String s = early(account("CANARY_CHEQUE", "bank"), -100, "monthly", "2025-01-13", 3);

    bills();

    assertEquals(List.of("2025-01-13 -100"), written());
    assertEquals(
        id("schedule", s),
        queryLong("select schedule_id from txn where schedule_occurrence_on = '2025-01-13'"));
    assertEquals("2025-02-13", nextDue(s));
  }

  @Test
  void aBillIsNotEnteredADayBeforeItsDaysBegin() throws Exception {
    early(account("CANARY_CHEQUE", "bank"), -100, "monthly", "2025-01-14", 3);

    bills();
    assertEquals(List.of(), written());

    setToday("2025-01-11");
    bills();
    assertEquals(List.of("2025-01-14 -100"), written());
  }

  @Test
  void theDaysAreCountedAcrossTheEndOfAYear() throws Exception {
    early(account("CANARY_CHEQUE", "bank"), -1, "monthly", "2025-01-02", 2);
    setToday("2024-12-30");
    bills();
    assertEquals(List.of(), written());

    setToday("2024-12-31");
    bills();
    assertEquals(List.of("2025-01-02 -1"), written());
  }

  @Test
  void everyOccurrenceWithinTheDaysIsEntered() throws Exception {
    String s = early(account("CANARY_CHEQUE", "bank"), -100, "weekly", "2025-01-12", 10);

    bills();

    assertEquals(List.of("2025-01-12 -100", "2025-01-19 -100"), written());
    assertEquals("2025-01-26", nextDue(s));
  }

  @Test
  void theDaysOfAMovedOccurrenceCountFromTheDateItWasMovedTo() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    String sooner = early(a, -100, "monthly", "2025-01-20", 3);
    changeException(sooner, "2025-01-20", "2025-01-13", null);
    String later = early(a, -200, "monthly", "2025-01-12", 3);
    changeException(later, "2025-01-12", "2025-01-14", null);

    bills();

    assertEquals(List.of("2025-01-13 -100"), written());
    assertEquals("2025-01-12", nextDue(later));
  }

  @Test
  void aTransferEnteredEarlyIsDatedTheDueDateOnBothSides() throws Exception {
    String s = early(account("CANARY_CHEQUE", "bank"), -500, "monthly", "2025-01-12", 2);
    line(s, 0, -500, null, account("CANARY_SAVINGS", "bank"), null, null);

    bills();

    assertEquals(List.of("2025-01-12 -500", "2025-01-12 500"), written());
    assertEquals(0, count("v_chk_transfers"));
  }

  @Test
  void aBillThatPaysAStatementBalanceWaitsForTheStatementToClose() throws Exception {
    String bank = account("CANARY_CHEQUE", "bank");
    String card = account("CANARY_CARD", "credit_card");
    exec(
        "update account set statement_day = 11, payment_rule = 'statement_balance' where uid = ?",
        card);
    String s = early(bank, -100, "monthly", "2025-01-20", 15);
    line(s, 0, -100, null, card, null, null);
    // Its amount was typed in, so it does not wait.
    String changed = early(bank, -100, "monthly", "2025-01-21", 15);
    line(changed, 0, -100, null, card, null, null);
    changeException(changed, "2025-01-21", null, -300L);

    bills();
    assertEquals(List.of("2025-01-21 -300", "2025-01-21 300"), written());

    // The day it closes is still part of the statement.
    setToday("2025-01-11");
    bills();
    assertEquals("2025-01-20", nextDue(s));

    setToday("2025-01-12");
    bills();
    assertEquals("2025-02-20", nextDue(s));
  }

  @Test
  void aBillWithNoDaysIsEnteredOnItsDueDateAndNotBefore() throws Exception {
    String a = account("CANARY_CHEQUE", "bank");
    early(a, -100, "monthly", TODAY, 0);
    early(a, -200, "monthly", "2025-01-11", 0);

    bills();

    assertEquals(List.of("2025-01-10 -100"), written());
  }

  @Test
  void raisingTheDaysEntersTheBillAtTheNextRequest() throws Exception {
    ObjectNode in = json.createObjectNode();
    in.put("accountUid", account("CANARY_CHEQUE", "bank"))
        .put("currencyCode", "AUD")
        .put("amountCents", -100)
        .put("amountMethod", "fixed")
        .put("frequency", "monthly")
        .put("startOn", "2025-01-15")
        .put("autoEnter", true);
    in.putArray("lines").addObject().put("amountCents", -100);
    JsonNode d = post("/api/schedules", in.toString(), 201);
    bills();
    assertEquals(List.of(), written());

    in.put("autoEnterDays", 5);
    URI uri =
        URI.create(
            "http://127.0.0.1:"
                + app.port()
                + "/api/schedules/"
                + d.get("uid").asText()
                + "?version="
                + d.get("version").asLong());
    HttpResponse<String> r =
        http.send(
            HttpRequest.newBuilder(uri)
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(in.toString()))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertEquals(200, r.statusCode(), r.body());
    bills();

    assertEquals(List.of("2025-01-15 -100"), written());
  }
}
