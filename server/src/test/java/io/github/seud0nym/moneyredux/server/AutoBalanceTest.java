package io.github.seud0nym.moneyredux.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The search behind auto-balancing a statement (issue #535, decision D22): everything up to the
 * statement date, then an earlier cut-off, then the fewest transactions, at most three, of the last
 * 7 days to leave out. Synthetic amounts.
 */
class AutoBalanceTest {

  private static final LocalDate ON = LocalDate.parse("2024-12-31");
  private static final long MAX_CENTS = (1L << 53) - 1;

  /** Items in register order: the n-th has id n, counting from 1. */
  private static final class Items {
    private final List<AutoBalance.Item> list = new ArrayList<>();

    Items add(String postedOn, long cents) {
      long id = list.size() + 1;
      list.add(new AutoBalance.Item(id, "uid-" + id, postedOn, cents));
      return this;
    }
  }

  /** All of them on one day of the last 7. */
  private static List<AutoBalance.Item> week(long... cents) {
    Items items = new Items();
    for (long c : cents) {
      items.add("2024-12-28", c);
    }
    return items.list;
  }

  private static long total(List<AutoBalance.Item> items) {
    long sum = 0;
    for (AutoBalance.Item i : items) {
      sum = Math.addExact(sum, i.amountCents());
    }
    return sum;
  }

  /** Searches for what to leave out so that the rest adds up to everything less the excess. */
  private static AutoBalance.Result leavingOut(List<AutoBalance.Item> items, long excess) {
    return AutoBalance.find(items, ON, Math.subtractExact(total(items), excess));
  }

  /** The ids left out, answer by answer. */
  private static List<List<Long>> ids(AutoBalance.Result r) {
    return r.answers().stream().map(a -> a.stream().map(AutoBalance.Item::id).toList()).toList();
  }

  private static void assertAnswers(AutoBalance.Result r, List<List<Long>> expected) {
    assertEquals(expected, ids(r));
    assertTrue(r.complete());
  }

  // ---- everything up to the date ---------------------------------------------------------------

  @Test
  void nothingIsLeftOutWhenEverythingAddsUp() {
    assertAnswers(leavingOut(week(100, 5, -5), 0), List.of(List.of()));
  }

  @Test
  void anEmptyListThatNeedsNothingHasTheEmptyAnswer() {
    assertAnswers(AutoBalance.find(List.of(), ON, 0), List.of(List.of()));
  }

  @Test
  void anEmptyListThatNeedsSomethingHasNoAnswer() {
    assertAnswers(AutoBalance.find(List.of(), ON, 5), List.of());
  }

  // ---- the cut-off -----------------------------------------------------------------------------

  @Test
  void aCutOffLeavesOutTheLastTransactions() {
    assertAnswers(leavingOut(week(100, 30, 5, 7), 12), List.of(List.of(3L, 4L)));
  }

  @Test
  void theLatestOfSeveralCutOffsIsTaken() {
    // Leaving out the last one, or the last three, gives the same balance.
    assertAnswers(leavingOut(week(100, 8, -8, 20), 20), List.of(List.of(4L)));
  }

  @Test
  void aCutOffCanFallBetweenTwoTransactionsOfOneDay() {
    Items items = new Items().add("2024-12-30", 100).add("2024-12-31", 30).add("2024-12-31", 7);

    assertAnswers(leavingOut(items.list, 7), List.of(List.of(3L)));
  }

  @Test
  void aCutOffCanLeaveOutEveryTransactionOfTheSevenDays() {
    Items items = new Items().add("2024-12-01", 100).add("2024-12-24", 30).add("2024-12-31", 7);

    assertAnswers(leavingOut(items.list, 37), List.of(List.of(2L, 3L)));
  }

  @Test
  void aCutOffIsTakenBeforeASmallerSetElsewhere() {
    assertAnswers(leavingOut(week(30, 10, 20), 30), List.of(List.of(2L, 3L)));
  }

  @Test
  void aCutOffThatFitsIsTheOnlyAnswerThoughAnEqualAmountWouldFitToo() {
    assertAnswers(leavingOut(week(20, 20), 20), List.of(List.of(2L)));
  }

  // ---- the 7 days ------------------------------------------------------------------------------

  @Test
  void aTransactionSevenDaysBeforeCanBeLeftOut() {
    Items items = new Items().add("2024-12-24", 40).add("2024-12-30", 7);

    assertAnswers(leavingOut(items.list, 40), List.of(List.of(1L)));
  }

  @Test
  void aTransactionEightDaysBeforeIsNeverLeftOut() {
    Items items = new Items().add("2024-12-23", 40).add("2024-12-30", 7);

    assertAnswers(leavingOut(items.list, 40), List.of());
    assertAnswers(leavingOut(items.list, 47), List.of());
  }

  @Test
  void theSevenDaysReachBackOverAYearEnd() {
    Items items = new Items().add("2024-12-26", 9).add("2024-12-27", 40).add("2025-01-03", 7);
    LocalDate on = LocalDate.parse("2025-01-03");

    assertAnswers(AutoBalance.find(items.list, on, 16), List.of(List.of(2L)));
    assertAnswers(AutoBalance.find(items.list, on, 47), List.of());
  }

  @Test
  void theSevenDaysReachBackOverALeapDay() {
    Items items = new Items().add("2024-02-22", 9).add("2024-02-23", 40).add("2024-03-01", 7);
    LocalDate on = LocalDate.parse("2024-03-01");

    // 7 days before 1 March 2024 is 23 February.
    assertAnswers(AutoBalance.find(items.list, on, 16), List.of(List.of(2L)));
    assertAnswers(AutoBalance.find(items.list, on, 47), List.of());
  }

  // ---- the fewest ------------------------------------------------------------------------------

  @Test
  void severalSingleTransactionsAreAllAnswersLatestFirst() {
    assertAnswers(leavingOut(week(40, 1, 40, 2), 40), List.of(List.of(3L), List.of(1L)));
  }

  @Test
  void severalPairsAreAllAnswersLatestFirst() {
    assertAnswers(
        leavingOut(week(60, 40, 1, 70, 30, 2), 100), List.of(List.of(4L, 5L), List.of(1L, 2L)));
  }

  @Test
  void severalSetsOfThreeAreAllAnswersLatestFirst() {
    assertAnswers(
        leavingOut(week(50, 30, 20, 61, 26, 13, 3), 100),
        List.of(List.of(4L, 5L, 6L), List.of(1L, 2L, 3L)));
  }

  @Test
  void aSingleTransactionIsTakenBeforeAnyPair() {
    assertAnswers(leavingOut(week(60, 40, 100, 1), 100), List.of(List.of(3L)));
  }

  @Test
  void aPairIsTakenBeforeAnySetOfThree() {
    assertAnswers(leavingOut(week(50, 30, 20, 60, 40, 1), 100), List.of(List.of(4L, 5L)));
  }

  @Test
  void fourTransactionsAreNeverLeftOut() {
    assertAnswers(leavingOut(week(25, 25, 25, 25, 1), 100), List.of());
  }

  @Test
  void transactionsOfNothingAreNotAddedToAnAnswer() {
    assertAnswers(leavingOut(week(0, 100, 0, 5), 100), List.of(List.of(2L)));
  }

  @Test
  void negativeAndMixedAmountsAreSearched() {
    assertAnswers(leavingOut(week(-500, 200, -300, 10), -800), List.of(List.of(1L, 3L)));
    assertAnswers(leavingOut(week(-500, 200, -300, 10), -290), List.of(List.of(3L, 4L)));
  }

  @Test
  void amountsNearTheLimitAreExactToTheCent() {
    List<AutoBalance.Item> near = week(MAX_CENTS, MAX_CENTS - 1, 1);
    List<AutoBalance.Item> past = week(MAX_CENTS, -MAX_CENTS, MAX_CENTS, 3);

    assertAnswers(leavingOut(near, MAX_CENTS - 1), List.of(List.of(2L)));
    assertAnswers(leavingOut(past, MAX_CENTS + 1), List.of());
  }

  // ---- the number of answers -------------------------------------------------------------------

  /** n transactions of 40, then one of 1 so that no cut-off leaves out 40 or 120. */
  private static List<AutoBalance.Item> forties(int n) {
    Items items = new Items();
    for (int i = 0; i < n; i++) {
      items.add("2024-12-28", 40);
    }
    return items.add("2024-12-31", 1).list;
  }

  @Test
  void tenAnswersAreAllReturnedAndTheSearchIsComplete() {
    AutoBalance.Result r = leavingOut(forties(AutoBalance.MAX_ANSWERS), 40);

    assertEquals(10, r.answers().size());
    assertTrue(r.complete());
  }

  @Test
  void anEleventhAnswerIsNotReturnedAndTheSearchSaysSo() {
    AutoBalance.Result r = leavingOut(forties(AutoBalance.MAX_ANSWERS + 1), 40);

    assertEquals(10, new HashSet<>(ids(r)).size());
    assertEquals(10, r.answers().size());
    assertFalse(r.complete());
  }

  @Test
  void exactlyTenSetsOfThreeAreComplete() {
    AutoBalance.Result r = leavingOut(forties(5), 120);

    assertEquals(10, new HashSet<>(ids(r)).size());
    assertTrue(r.complete());
  }

  @Test
  void moreThanTenSetsOfThreeAreCutShort() {
    AutoBalance.Result r = leavingOut(forties(6), 120);

    assertEquals(10, new HashSet<>(ids(r)).size());
    assertFalse(r.complete());
  }

  // ---- a very busy week ------------------------------------------------------------------------

  /** 5,000 distinct even amounts, the largest first: 10000, 2, 4, ... 9998. */
  private static List<AutoBalance.Item> busyWeek() {
    Items items = new Items().add("2024-12-24", 10_000);
    for (long c = 2; c < 10_000; c += 2) {
      items.add("2024-12-28", c);
    }
    return items.list;
  }

  @Test
  void aBusyWeekWithNoAnswerIsCutShortInGoodTime() {
    List<AutoBalance.Item> items = busyWeek();

    AutoBalance.Result r =
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> leavingOut(items, 15_001));

    assertEquals(List.of(), r.answers());
    assertFalse(r.complete());
  }

  @Test
  void aBusyWeekIsStillSearchedFullyForPairs() {
    List<AutoBalance.Item> items = busyWeek();

    AutoBalance.Result r =
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> leavingOut(items, 19_998));

    assertAnswers(r, List.of(List.of(1L, 5_000L)));
  }

  @Test
  void aBusyWeekOfEqualAmountsReturnsTenAnswersInGoodTime() {
    List<AutoBalance.Item> items = forties(5_000);

    AutoBalance.Result r =
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> leavingOut(items, 120));

    assertEquals(10, new HashSet<>(ids(r)).size());
    assertFalse(r.complete());
  }

  // ---- against brute force ---------------------------------------------------------------------

  /** The sets of the given size, from those at or after from, that add up to the excess. */
  private static void sets(
      List<AutoBalance.Item> window,
      int from,
      int size,
      long excess,
      List<Long> chosen,
      Set<List<Long>> out) {
    if (size == 0) {
      if (excess == 0) {
        out.add(List.copyOf(chosen));
      }
      return;
    }
    for (int i = from; i < window.size(); i++) {
      chosen.add(window.get(i).id());
      sets(window, i + 1, size - 1, excess - window.get(i).amountCents(), chosen, out);
      chosen.remove(chosen.size() - 1);
    }
  }

  @Test
  void manySmallCasesMatchBruteForce() {
    Random random = new Random(535);
    int fewest = 0;
    for (int run = 0; run < 5_000; run++) {
      int n = random.nextInt(13);
      int[] daysBefore = random.ints(n, 0, 11).sorted().toArray();
      Items items = new Items();
      for (int i = n - 1; i >= 0; i--) {
        items.add(ON.minusDays(daysBefore[i]).toString(), random.nextInt(13) - 6);
      }
      long excess = random.nextInt(31) - 15;
      String context = "run " + run + ", excess " + excess + ", " + items.list;
      List<AutoBalance.Item> window =
          items.list.stream()
              .filter(i -> !LocalDate.parse(i.postedOn()).isBefore(ON.minusDays(7)))
              .toList();

      AutoBalance.Result r = leavingOut(items.list, excess);

      List<Long> cutOff = null;
      long tail = 0;
      for (int k = 0; k <= window.size() && cutOff == null; k++) {
        tail += k == 0 ? 0 : window.get(window.size() - k).amountCents();
        if (tail == excess) {
          cutOff =
              window.subList(window.size() - k, window.size()).stream()
                  .map(AutoBalance.Item::id)
                  .toList();
        }
      }
      if (cutOff != null) {
        assertEquals(List.of(cutOff), ids(r), context);
        assertTrue(r.complete(), context);
        continue;
      }
      Set<List<Long>> expected = new HashSet<>();
      for (int size = 1; size <= 3 && expected.isEmpty(); size++) {
        sets(window, 0, size, excess, new ArrayList<>(), expected);
      }
      fewest += expected.isEmpty() ? 0 : 1;
      Set<List<Long>> found = new HashSet<>(ids(r));
      assertEquals(found.size(), r.answers().size(), context);
      assertEquals(Math.min(expected.size(), AutoBalance.MAX_ANSWERS), found.size(), context);
      assertTrue(expected.containsAll(found), context);
      assertEquals(expected.size() <= AutoBalance.MAX_ANSWERS, r.complete(), context);
      // Those leaving out the latest transactions come first.
      List<Long> latest = ids(r).stream().map(a -> a.get(a.size() - 1)).toList();
      assertEquals(latest.stream().sorted((a, b) -> Long.compare(b, a)).toList(), latest, context);
    }
    assertTrue(fewest > 500, "cases that reach the third step: " + fewest);
  }
}
