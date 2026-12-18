package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * {@link ForecastHandler#lowPoints(List)}: the same rules, and the same cases, as the web's {@code
 * lowPoints} in {@code web/src/bills/forecast.ts}. Synthetic balances only.
 */
class ForecastLowPointsTest {

  private static ForecastBalance day(String on, long cents) {
    return new ForecastBalance(on, cents);
  }

  private static List<String> ons(List<ForecastBalance> days) {
    return days.stream().map(ForecastBalance::on).toList();
  }

  @Test
  void isEmptyWithoutDays() {
    assertEquals(List.of(), ForecastHandler.lowPoints(List.of()));
  }

  @Test
  void isEmptyForAFlatForecast() {
    assertEquals(
        List.of(), ForecastHandler.lowPoints(List.of(day("2030-01-01", 5), day("2030-01-02", 5))));
  }

  @Test
  void isEmptyForARisingForecast() {
    assertEquals(
        List.of(), ForecastHandler.lowPoints(List.of(day("2030-01-01", 5), day("2030-01-02", 9))));
  }

  @Test
  void isEmptyForASingleDay() {
    assertEquals(List.of(), ForecastHandler.lowPoints(List.of(day("2030-01-01", -700))));
  }

  @Test
  void marksEachDipThatRecoversAndTheLowestDay() {
    List<ForecastBalance> days =
        List.of(
            day("2030-01-01", 1000),
            day("2030-01-02", 400),
            day("2030-01-03", 1400),
            day("2030-01-04", 900),
            day("2030-01-05", 1900),
            day("2030-01-06", -50));

    assertEquals(
        List.of("2030-01-02", "2030-01-04", "2030-01-06"), ons(ForecastHandler.lowPoints(days)));
  }

  @Test
  void returnsTheOriginalBalancesInDateOrder() {
    List<ForecastBalance> days =
        List.of(day("2030-01-01", 1000), day("2030-01-02", 400), day("2030-01-03", 1400));

    assertEquals(List.of(day("2030-01-02", 400)), ForecastHandler.lowPoints(days));
  }

  @Test
  void countsAFlatStretchOnceOnItsFirstDay() {
    List<ForecastBalance> days =
        List.of(
            day("2030-01-01", 1000),
            day("2030-01-02", 300),
            day("2030-01-03", 300),
            day("2030-01-04", 800));

    assertEquals(List.of("2030-01-02"), ons(ForecastHandler.lowPoints(days)));
  }

  @Test
  void marksTheEndOfASteadyDeclineAsTheLowestDay() {
    List<ForecastBalance> days =
        List.of(day("2030-01-01", 900), day("2030-01-02", 500), day("2030-01-03", 100));

    assertEquals(List.of("2030-01-03"), ons(ForecastHandler.lowPoints(days)));
  }

  @Test
  void marksTheFirstDayOfAFlatLowestStretchAtTheEnd() {
    List<ForecastBalance> days =
        List.of(day("2030-01-01", 900), day("2030-01-02", 500), day("2030-01-03", 500));

    assertEquals(List.of("2030-01-02"), ons(ForecastHandler.lowPoints(days)));
  }

  @Test
  void marksALowestLastDayThatIsNotADip() {
    List<ForecastBalance> days =
        List.of(day("2030-01-01", 500), day("2030-01-02", 900), day("2030-01-03", 200));

    assertEquals(List.of("2030-01-03"), ons(ForecastHandler.lowPoints(days)));
  }

  @Test
  void marksEveryDipWhenSeveralAreEquallyLow() {
    List<ForecastBalance> days =
        List.of(
            day("2030-01-01", 1000),
            day("2030-01-02", 100),
            day("2030-01-03", 500),
            day("2030-01-04", 100),
            day("2030-01-05", 900));

    assertEquals(List.of("2030-01-02", "2030-01-04"), ons(ForecastHandler.lowPoints(days)));
  }

  @Test
  void handlesNegativeBalances() {
    List<ForecastBalance> days =
        List.of(day("2030-01-01", -100), day("2030-01-02", -900), day("2030-01-03", -200));

    assertEquals(List.of("2030-01-02"), ons(ForecastHandler.lowPoints(days)));
  }
}
