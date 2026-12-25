package io.github.seud0nym.moneyredux.server;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Works out which transactions are not on a statement, from the amounts alone (decision D22). In
 * turn, each step only if the one before finds nothing:
 *
 * <ol>
 *   <li>none: everything up to the statement date is on it;
 *   <li>the last ones of the 7 days before the statement date, from some point on;
 *   <li>the fewest transactions of those 7 days, at most three, wherever they are.
 * </ol>
 *
 * <p>The work is bounded. The first two steps, and sets of one and two, take time in proportion to
 * the number of transactions; sets of three, to its square, so those stop after {@link
 * #MAX_LOOKUPS}. That is a count and not a time, so the same statement always gets the same answer.
 */
final class AutoBalance {

  /** How long before the statement date a transaction can be and not be on the statement yet. */
  static final int DAYS = 7;

  /** The most answers given. */
  static final int MAX_ANSWERS = 10;

  /**
   * The most pairs tried when looking for sets of three: well under a second, and enough for every
   * pair of about 3,000 transactions in the 7 days.
   */
  static final int MAX_LOOKUPS = 5_000_000;

  /** A transaction that can be on the statement. */
  record Item(long id, String uid, String postedOn, long amountCents) {}

  /**
   * What was found.
   *
   * @param answers for each answer, the transactions to leave out, in register order; those that
   *     leave out the latest transactions first
   * @param complete whether these are all the answers of their size, or there is none; false when
   *     the search was cut short
   */
  record Result(List<List<Item>> answers, boolean complete) {}

  /** The transactions of the 7 days, the latest first. */
  private final List<Item> recent;

  /** Where each amount is in {@link #recent}, ascending. */
  private final Map<Long, List<Integer>> byAmount = new HashMap<>();

  private final List<List<Item>> answers = new ArrayList<>();
  private boolean complete = true;

  private AutoBalance(List<Item> recent) {
    this.recent = recent;
    for (int i = 0; i < recent.size(); i++) {
      byAmount.computeIfAbsent(amount(i), _ -> new ArrayList<>()).add(i);
    }
  }

  /**
   * Finds what to leave out.
   *
   * @param items transactions dated on or before the statement date, in register order
   * @param neededCents what those on the statement add up to
   */
  static Result find(List<Item> items, LocalDate statementOn, long neededCents) {
    long excess = Math.negateExact(neededCents);
    for (Item i : items) {
      excess = Math.addExact(excess, i.amountCents());
    }
    if (excess == 0) {
      return new Result(List.of(List.of()), true);
    }

    String from = statementOn.minusDays(DAYS).toString();
    int first = items.size();
    while (first > 0 && items.get(first - 1).postedOn().compareTo(from) >= 0) {
      first--;
    }
    long left = excess;
    for (int i = items.size() - 1; i >= first; i--) {
      left = Math.subtractExact(left, items.get(i).amountCents());
      if (left == 0) {
        return new Result(List.of(List.copyOf(items.subList(i, items.size()))), true);
      }
    }

    AutoBalance search = new AutoBalance(items.subList(first, items.size()).reversed());
    search.fewest(excess);
    return new Result(search.answers, search.complete);
  }

  private void fewest(long excess) {
    last(excess, -1);
    if (answers.isEmpty()) {
      for (int i = 0; i < recent.size() && complete; i++) {
        last(Math.subtractExact(excess, amount(i)), i, i);
      }
    }
    if (answers.isEmpty()) {
      triples(excess);
    }
  }

  private void triples(long excess) {
    int lookups = 0;
    for (int i = 0; i < recent.size(); i++) {
      long rest = Math.subtractExact(excess, amount(i));
      for (int j = i + 1; j < recent.size(); j++) {
        if (++lookups > MAX_LOOKUPS) {
          complete = false;
          return;
        }
        last(Math.subtractExact(rest, amount(j)), j, i, j);
        if (!complete) {
          return;
        }
      }
    }
  }

  /**
   * Adds an answer for each transaction of this amount that comes after the position given, beside
   * those chosen already. One answer too many ends the search.
   */
  private void last(long amount, int after, int... chosen) {
    List<Integer> at = byAmount.get(amount);
    if (at == null) {
      return;
    }
    int next = Collections.binarySearch(at, after + 1);
    for (int n = next < 0 ? -next - 1 : next; n < at.size(); n++) {
      if (answers.size() == MAX_ANSWERS) {
        complete = false;
        return;
      }
      List<Item> answer = new ArrayList<>();
      answer.add(recent.get(at.get(n)));
      for (int c = chosen.length - 1; c >= 0; c--) {
        answer.add(recent.get(chosen[c]));
      }
      answers.add(List.copyOf(answer));
    }
  }

  private long amount(int i) {
    return recent.get(i).amountCents();
  }
}
