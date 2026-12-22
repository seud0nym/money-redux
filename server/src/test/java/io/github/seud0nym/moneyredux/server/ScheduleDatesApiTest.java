package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** {@code GET /api/schedule-dates}: the preview of a rule's coming dates. */
class ScheduleDatesApiTest extends ScheduleApiTestBase {

  private HttpResponse<String> call(String query) throws Exception {
    URI uri = URI.create("http://127.0.0.1:" + app.port() + "/api/schedule-dates?" + query);
    HttpResponse<String> r =
        http.send(HttpRequest.newBuilder(uri).build(), HttpResponse.BodyHandlers.ofString());
    assertErrorBodyHasNoCanary(r);
    assertLogHasNoCanary();
    return r;
  }

  private List<String> dates(String query) throws Exception {
    HttpResponse<String> r = call(query);
    assertEquals(200, r.statusCode());
    List<String> out = new ArrayList<>();
    json.readTree(r.body()).get("dates").forEach(d -> out.add(d.asText()));
    return out;
  }

  private void refused(String query, String field) throws Exception {
    HttpResponse<String> r = call(query);
    assertEquals(400, r.statusCode());
    JsonNode body = json.readTree(r.body());
    assertEquals("BAD_REQUEST", body.get("code").asText());
    assertEquals(field, body.get("params").get("field").asText());
  }

  @Test
  void monthlyDatesKeepTheirDayThroughShortMonths() throws Exception {
    assertEquals(
        List.of("2025-01-31", "2025-02-28", "2025-03-31"),
        dates("frequency=monthly&startOn=2025-01-31&count=3"));
  }

  @Test
  void startsAtTheRulesFirstDateFromTheGivenOne() throws Exception {
    assertEquals(
        List.of("2025-02-15", "2025-02-28"),
        dates(
            "frequency=semi_monthly&monthDay=15&monthDay2=-1&startOn=2025-01-15"
                + "&from=2025-02-01&count=2"));
  }

  @Test
  void aStoredNextDateComesFirstEvenOffTheRule() throws Exception {
    assertEquals(
        List.of("2025-02-03", "2025-02-17"),
        dates("frequency=weekly&intervalCount=2&startOn=2025-01-06&nextDueOn=2025-02-03&count=2"));
  }

  @Test
  void aOneOffScheduleHasOneDate() throws Exception {
    assertEquals(List.of("2025-03-01"), dates("frequency=once&startOn=2025-03-01"));
  }

  @Test
  void refusesWhatARuleCannotBe() throws Exception {
    refused("startOn=2025-01-01", "frequency");
    refused("frequency=hourly&startOn=2025-01-01", "frequency");
    refused("frequency=CANARY_MEMO&startOn=2025-01-01", "frequency");
    refused("frequency=daily", "startOn");
    refused("frequency=daily&startOn=CANARY_MEMO", "startOn");
    refused("frequency=daily&startOn=2025-02-30", "startOn");
    refused("frequency=daily&startOn=2025-01-01&intervalCount=0", "intervalCount");
    refused("frequency=monthly&startOn=2025-01-01&monthDay=0", "monthDay");
    refused("frequency=semi_monthly&startOn=2025-01-01&monthDay=3&monthDay2=3", "monthDay2");
    refused("frequency=daily&startOn=2025-01-01&count=25", "count");
  }
}
