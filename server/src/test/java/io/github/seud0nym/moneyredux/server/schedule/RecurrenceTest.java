package io.github.seud0nym.moneyredux.server.schedule;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Recurrence.next for every frequency. Pure date arithmetic, no data. */
class RecurrenceTest {

  private static LocalDate d(String s) {
    return LocalDate.parse(s);
  }

  private static Recurrence rule(
      Frequency f, int n, Integer monthDay, Integer monthDay2, String startOn) {
    return new Recurrence(f, n, monthDay, monthDay2, d(startOn));
  }

  /** The first count dates of the rule starting at first (inclusive). */
  private static List<String> series(Recurrence r, String first, int count) {
    List<String> out = new ArrayList<>();
    LocalDate on = d(first);
    for (int i = 0; i < count; i++) {
      out.add(on.toString());
      on = r.next(on);
    }
    return out;
  }

  @Test
  void semiMonthlyKeepsAStoredSecondDayWhenTheFirstIsDerived() {
    Recurrence r = rule(Frequency.SEMI_MONTHLY, 1, null, 20, "2025-01-01");

    assertEquals(
        List.of("2025-01-01", "2025-01-20", "2025-02-01", "2025-02-20"),
        series(r, "2025-01-01", 4));
  }

  @Test
  void aStepPastTheLastDateEndsTheRule() {
    assertNull(
        rule(Frequency.YEARLY, Integer.MAX_VALUE, null, null, "2025-01-20").next(d("2025-01-20")));
    assertNull(rule(Frequency.DAILY, 1, null, null, "2025-01-20").next(LocalDate.MAX));
  }

  @Test
  void theRuleEndsAfterTheLastDateABookHolds() {
    Recurrence daily = rule(Frequency.DAILY, 1, null, null, "2025-01-01");
    assertEquals(d("9999-12-31"), daily.next(d("9999-12-30")));
    assertNull(daily.next(d("9999-12-31")));
    assertNull(rule(Frequency.MONTHLY, 1, -1, null, "2025-01-31").next(d("9999-12-31")));
  }

  @Test
  void anIntervalBeyondAnIntIsKeptNotShortened() {
    Recurrence r = new Recurrence(Frequency.DAILY, 2_147_483_648L, null, null, d("2025-01-01"));
    assertEquals(2_147_483_648L, r.intervalCount());
    assertNull(r.next(d("2025-01-01")));
  }

  // ---- Frequency.of ----------------------------------------------------------------------------

  @Test
  void frequencyOfMapsEveryDatabaseValue() {
    assertEquals(Frequency.ONCE, Frequency.of("once"));
    assertEquals(Frequency.DAILY, Frequency.of("daily"));
    assertEquals(Frequency.WEEKLY, Frequency.of("weekly"));
    assertEquals(Frequency.SEMI_MONTHLY, Frequency.of("semi_monthly"));
    assertEquals(Frequency.MONTHLY, Frequency.of("monthly"));
    assertEquals(Frequency.YEARLY, Frequency.of("yearly"));
  }

  @Test
  void frequencyOfRejectsUnknownValues() {
    assertThrows(IllegalArgumentException.class, () -> Frequency.of("fortnightly"));
    assertThrows(IllegalArgumentException.class, () -> Frequency.of(""));
    assertThrows(IllegalArgumentException.class, () -> Frequency.of("semi-monthly"));
  }

  // ---- once ------------------------------------------------------------------------------------

  @Test
  void onceHasNoNextDate() {
    assertNull(rule(Frequency.ONCE, 1, null, null, "2025-01-05").next(d("2025-01-05")));
    assertNull(rule(Frequency.ONCE, 3, null, null, "2025-01-05").next(d("2025-12-31")));
  }

  // ---- daily -----------------------------------------------------------------------------------

  @Test
  void dailyAddsOneDayAcrossMonthYearAndLeapDayEnds() {
    Recurrence r = rule(Frequency.DAILY, 1, null, null, "2025-01-01");
    assertEquals(d("2025-02-01"), r.next(d("2025-01-31")));
    assertEquals(d("2026-01-01"), r.next(d("2025-12-31")));
    assertEquals(d("2024-02-29"), r.next(d("2024-02-28")));
    assertEquals(d("2024-03-01"), r.next(d("2024-02-29")));
    assertEquals(d("2025-03-01"), r.next(d("2025-02-28")));
  }

  @Test
  void dailyEveryThreeDaysAddsThree() {
    Recurrence r = rule(Frequency.DAILY, 3, null, null, "2024-12-30");
    assertEquals(d("2025-01-02"), r.next(d("2024-12-30")));
    assertEquals(d("2025-01-05"), r.next(d("2025-01-02")));
  }

  // ---- weekly ----------------------------------------------------------------------------------

  @Test
  void weeklyAddsSevenDaysAcrossMonthAndYearEnds() {
    Recurrence r = rule(Frequency.WEEKLY, 1, null, null, "2025-12-28");
    assertEquals(d("2026-01-04"), r.next(d("2025-12-28")));
    assertEquals(d("2025-03-07"), r.next(d("2025-02-28")));
  }

  @Test
  void everyTwoWeeksIsFortnightly() {
    Recurrence r = rule(Frequency.WEEKLY, 2, null, null, "2025-01-10");
    assertEquals(
        List.of("2025-01-10", "2025-01-24", "2025-02-07", "2025-02-21"),
        series(r, "2025-01-10", 4));
  }

  // ---- semi-monthly ----------------------------------------------------------------------------

  @Test
  void semiMonthlyFirstAndSixteenth() {
    Recurrence r = rule(Frequency.SEMI_MONTHLY, 1, 1, 16, "2025-01-01");
    assertEquals(
        List.of("2025-01-01", "2025-01-16", "2025-02-01", "2025-02-16", "2025-03-01"),
        series(r, "2025-01-01", 5));
  }

  @Test
  void semiMonthlyFifteenthAndLastDayIncludingFebruary() {
    Recurrence r = rule(Frequency.SEMI_MONTHLY, 1, 15, -1, "2025-01-15");
    assertEquals(
        List.of("2025-02-15", "2025-02-28", "2025-03-15", "2025-03-31", "2025-04-15", "2025-04-30"),
        series(r, "2025-02-15", 6));
  }

  @Test
  void semiMonthlyLastDayInALeapFebruaryIsTheTwentyNinth() {
    Recurrence r = rule(Frequency.SEMI_MONTHLY, 1, 15, -1, "2024-01-15");
    assertEquals(d("2024-02-29"), r.next(d("2024-02-15")));
    assertEquals(d("2024-03-15"), r.next(d("2024-02-29")));
  }

  @Test
  void semiMonthlyRollsOverTheYearEnd() {
    Recurrence r = rule(Frequency.SEMI_MONTHLY, 1, 15, -1, "2025-01-15");
    assertEquals(d("2026-01-15"), r.next(d("2025-12-31")));
    assertEquals(d("2025-12-31"), r.next(d("2025-12-15")));
  }

  @Test
  void semiMonthlyDayPastTheMonthEndIsClampedToTheLastDay() {
    Recurrence r = rule(Frequency.SEMI_MONTHLY, 1, 14, 30, "2025-01-14");
    assertEquals(d("2025-02-28"), r.next(d("2025-02-14")));
    assertEquals(d("2025-03-14"), r.next(d("2025-02-28")));
    assertEquals(d("2025-03-30"), r.next(d("2025-03-14")));
  }

  @Test
  void semiMonthlyDaysComeFromStartOnWhenMonthDayIsNull() {
    // Start on the 1st: 1 and 16.
    Recurrence first = rule(Frequency.SEMI_MONTHLY, 1, null, null, "2025-01-01");
    assertEquals(d("2025-01-16"), first.next(d("2025-01-01")));
    assertEquals(d("2025-02-01"), first.next(d("2025-01-16")));
    // Start on the 16th: also 1 and 16.
    Recurrence sixteenth = rule(Frequency.SEMI_MONTHLY, 1, null, null, "2025-01-16");
    assertEquals(d("2025-02-01"), sixteenth.next(d("2025-01-16")));
    assertEquals(d("2025-01-16"), sixteenth.next(d("2025-01-01")));
    // Start on the 15th: 15 and the last day.
    Recurrence fifteenth = rule(Frequency.SEMI_MONTHLY, 1, null, null, "2025-02-15");
    assertEquals(d("2025-02-28"), fifteenth.next(d("2025-02-15")));
    assertEquals(d("2025-03-15"), fifteenth.next(d("2025-02-28")));
    // Start on the 31st: 16 and 31 (clamped).
    Recurrence thirtyFirst = rule(Frequency.SEMI_MONTHLY, 1, null, null, "2025-01-31");
    assertEquals(d("2025-02-16"), thirtyFirst.next(d("2025-01-31")));
    assertEquals(d("2025-02-28"), thirtyFirst.next(d("2025-02-16")));
  }

  @Test
  void semiMonthlySecondDayIsDerivedWhenOnlyMonthDay2IsNull() {
    // d1 = 10 -> d2 = 25.
    Recurrence ten = rule(Frequency.SEMI_MONTHLY, 1, 10, null, "2025-01-10");
    assertEquals(d("2025-01-25"), ten.next(d("2025-01-10")));
    assertEquals(d("2025-02-10"), ten.next(d("2025-01-25")));
    // d1 >= 15 -> d2 = last day.
    Recurrence twenty = rule(Frequency.SEMI_MONTHLY, 1, 20, null, "2025-01-20");
    assertEquals(d("2025-01-31"), twenty.next(d("2025-01-20")));
    assertEquals(d("2025-02-20"), twenty.next(d("2025-01-31")));
    // d1 = -1 -> d2 = last day too.
    Recurrence last = rule(Frequency.SEMI_MONTHLY, 1, -1, null, "2025-01-31");
    assertEquals(d("2025-02-28"), last.next(d("2025-01-31")));
  }

  @Test
  void semiMonthlyEveryTwoMonthsSkipsAMonth() {
    Recurrence r = rule(Frequency.SEMI_MONTHLY, 2, 1, 16, "2025-01-01");
    assertEquals(d("2025-01-16"), r.next(d("2025-01-01")));
    assertEquals(d("2025-03-01"), r.next(d("2025-01-16")));
  }

  // ---- monthly ---------------------------------------------------------------------------------

  @Test
  void monthlyEveryMonthKeepsTheDay() {
    Recurrence r = rule(Frequency.MONTHLY, 1, null, null, "2025-01-15");
    assertEquals(
        List.of("2025-01-15", "2025-02-15", "2025-03-15", "2025-04-15"),
        series(r, "2025-01-15", 4));
    assertEquals(d("2026-01-15"), r.next(d("2025-12-15")));
  }

  @Test
  void monthlyAnchoredOnThe31stDoesNotDrift() {
    Recurrence r = rule(Frequency.MONTHLY, 1, null, null, "2025-01-31");
    assertEquals(
        List.of("2025-01-31", "2025-02-28", "2025-03-31", "2025-04-30", "2025-05-31"),
        series(r, "2025-01-31", 5));
  }

  @Test
  void monthlyAnchoredOnThe31stGivesTheTwentyNinthInALeapFebruary() {
    Recurrence r = rule(Frequency.MONTHLY, 1, null, null, "2024-01-31");
    assertEquals(d("2024-02-29"), r.next(d("2024-01-31")));
    assertEquals(d("2024-03-31"), r.next(d("2024-02-29")));
  }

  @Test
  void monthlyMinusOneIsTheLastDayOfEachMonth() {
    Recurrence r = rule(Frequency.MONTHLY, 1, -1, null, "2025-01-31");
    assertEquals(
        List.of("2025-01-31", "2025-02-28", "2025-03-31", "2025-04-30"),
        series(r, "2025-01-31", 4));
    assertEquals(d("2024-03-31"), r.next(d("2024-02-29")));
  }

  @Test
  void monthlyMonthDayOverridesTheDayOfStartOn() {
    Recurrence r = rule(Frequency.MONTHLY, 1, 10, null, "2025-01-05");
    assertEquals(d("2025-02-10"), r.next(d("2025-01-10")));
  }

  @Test
  void monthlyEveryThreeMonthsAddsThree() {
    Recurrence r = rule(Frequency.MONTHLY, 3, null, null, "2025-01-15");
    assertEquals(
        List.of("2025-01-15", "2025-04-15", "2025-07-15", "2025-10-15", "2026-01-15"),
        series(r, "2025-01-15", 5));
    assertEquals(d("2026-02-15"), r.next(d("2025-11-15")));
  }

  @Test
  void monthlyEveryFourMonthsFromThe31stDoesNotDrift() {
    Recurrence r = rule(Frequency.MONTHLY, 4, null, null, "2025-01-31");
    assertEquals(
        List.of("2025-01-31", "2025-05-31", "2025-09-30", "2026-01-31"),
        series(r, "2025-01-31", 4));
  }

  @Test
  void monthlyEveryTwelveMonthsFromFebruary29GivesTheTwentyEighth() {
    Recurrence r = rule(Frequency.MONTHLY, 12, null, null, "2024-02-29");
    assertEquals(d("2025-02-28"), r.next(d("2024-02-29")));
  }

  // ---- yearly ----------------------------------------------------------------------------------

  @Test
  void yearlyEveryYearKeepsMonthAndDay() {
    Recurrence r = rule(Frequency.YEARLY, 1, null, null, "2025-03-15");
    assertEquals(d("2026-03-15"), r.next(d("2025-03-15")));
    assertEquals(d("2027-03-15"), r.next(d("2026-03-15")));
  }

  @Test
  void yearlyEveryTwoYearsAddsTwo() {
    Recurrence r = rule(Frequency.YEARLY, 2, null, null, "2025-03-15");
    assertEquals(List.of("2025-03-15", "2027-03-15", "2029-03-15"), series(r, "2025-03-15", 3));
  }

  @Test
  void yearlyOnFebruary29UsesThe28thInCommonYearsAndReturnsToThe29th() {
    Recurrence r = rule(Frequency.YEARLY, 1, null, null, "2024-02-29");
    assertEquals(
        List.of("2024-02-29", "2025-02-28", "2026-02-28", "2027-02-28", "2028-02-29"),
        series(r, "2024-02-29", 5));
  }

  @Test
  void yearlyEveryFourYearsFromFebruary29StaysOnThe29th() {
    Recurrence r = rule(Frequency.YEARLY, 4, null, null, "2024-02-29");
    assertEquals(d("2028-02-29"), r.next(d("2024-02-29")));
  }

  @Test
  void yearlyMonthDayOverridesTheDay() {
    Recurrence r = rule(Frequency.YEARLY, 1, 1, null, "2025-06-20");
    assertEquals(d("2026-06-01"), r.next(d("2025-06-20")));
  }

  @Test
  void yearlyOnTheLastDayOfDecemberRollsTheYear() {
    Recurrence r = rule(Frequency.YEARLY, 1, null, null, "2025-12-31");
    assertEquals(d("2026-12-31"), r.next(d("2025-12-31")));
  }

  // ---- firstOnOrAfter ---------------------------------------------------------------------------

  @Test
  void firstOnOrAfterBeforeTheStartIsTheStart() {
    Recurrence r = rule(Frequency.WEEKLY, 2, null, null, "2025-01-15");
    assertEquals(d("2025-01-15"), r.firstOnOrAfter(d("2024-06-01")));
  }

  @Test
  void firstOnOrAfterDailyAndWeeklyStepFromTheStart() {
    assertEquals(
        d("2025-01-18"),
        rule(Frequency.DAILY, 3, null, null, "2025-01-15").firstOnOrAfter(d("2025-01-17")));
    assertEquals(
        d("2025-02-19"),
        rule(Frequency.WEEKLY, 1, null, null, "2025-01-15").firstOnOrAfter(d("2025-02-15")));
    assertEquals(
        d("2025-02-12"),
        rule(Frequency.WEEKLY, 2, null, null, "2025-01-15").firstOnOrAfter(d("2025-02-12")));
  }

  @Test
  void firstOnOrAfterMonthlyUsesTheDayInTheStartsMonthWhenNotBeforeTheStart() {
    Recurrence r = rule(Frequency.MONTHLY, 1, 20, null, "2025-01-15");
    assertEquals(d("2025-01-20"), r.firstOnOrAfter(d("2025-01-15")));
    assertEquals(d("2025-02-20"), r.firstOnOrAfter(d("2025-02-15")));
    assertEquals(d("2025-02-20"), r.firstOnOrAfter(d("2025-02-20")));
    // A day before the start in the start's month is not a date of the rule.
    Recurrence late = rule(Frequency.MONTHLY, 1, 10, null, "2025-01-15");
    assertEquals(d("2025-02-10"), late.firstOnOrAfter(d("2025-01-15")));
  }

  @Test
  void firstOnOrAfterMonthlyKeepsTheIntervalAndTheLastDay() {
    Recurrence quarterly = rule(Frequency.MONTHLY, 3, -1, null, "2025-01-31");
    assertEquals(d("2025-04-30"), quarterly.firstOnOrAfter(d("2025-02-01")));
    assertEquals(d("2025-07-31"), quarterly.firstOnOrAfter(d("2025-05-01")));
  }

  @Test
  void firstOnOrAfterSemiMonthlyTakesTheEarlierOfThePairNotBeforeTheFloor() {
    Recurrence r = rule(Frequency.SEMI_MONTHLY, 1, 1, 16, "2025-01-01");
    assertEquals(d("2025-01-16"), r.firstOnOrAfter(d("2025-01-02")));
    assertEquals(d("2025-02-01"), r.firstOnOrAfter(d("2025-01-17")));
    Recurrence derived = rule(Frequency.SEMI_MONTHLY, 1, null, null, "2025-01-15");
    assertEquals(d("2025-01-31"), derived.firstOnOrAfter(d("2025-01-16")));
  }

  @Test
  void firstOnOrAfterYearlyStaysInTheStartsMonth() {
    Recurrence r = rule(Frequency.YEARLY, 1, null, null, "2024-02-29");
    assertEquals(d("2025-02-28"), r.firstOnOrAfter(d("2024-03-01")));
    assertEquals(
        d("2028-02-29"),
        rule(Frequency.YEARLY, 4, null, null, "2024-02-29").firstOnOrAfter(d("2024-03-01")));
    Recurrence day = rule(Frequency.YEARLY, 1, 1, null, "2025-06-20");
    assertEquals(d("2026-06-01"), day.firstOnOrAfter(d("2025-06-20")));
  }

  @Test
  void firstOnOrAfterAgreesWithNext() {
    Recurrence r = rule(Frequency.SEMI_MONTHLY, 2, 5, 25, "2025-01-05");
    LocalDate on = d("2025-01-05");
    for (int i = 0; i < 12; i++) {
      assertEquals(on, r.firstOnOrAfter(on));
      assertEquals(r.next(on), r.firstOnOrAfter(on.plusDays(1)));
      on = r.next(on);
    }
  }

  @Test
  void firstOnOrAfterOnceIsTheStartOrNothing() {
    Recurrence r = rule(Frequency.ONCE, 1, null, null, "2025-03-01");
    assertEquals(d("2025-03-01"), r.firstOnOrAfter(d("2025-02-01")));
    assertNull(r.firstOnOrAfter(d("2025-03-02")));
  }

  @Test
  void firstOnOrAfterPastTheLastDateIsNull() {
    Recurrence r = rule(Frequency.YEARLY, 5000, null, null, "9000-01-01");
    assertNull(r.firstOnOrAfter(d("9000-01-02")));
  }

  @Test
  void firstOnOrAfterTheStartNeedsNoStepEvenWithTheLargestInterval() {
    for (Frequency f : List.of(Frequency.DAILY, Frequency.WEEKLY, Frequency.YEARLY)) {
      Recurrence r = new Recurrence(f, Long.MAX_VALUE, null, null, d("2025-01-15"));
      assertEquals(d("2025-01-15"), r.firstOnOrAfter(d("2025-01-15")), f.name());
      assertNull(r.firstOnOrAfter(d("2025-01-16")), f.name());
    }
  }
}
