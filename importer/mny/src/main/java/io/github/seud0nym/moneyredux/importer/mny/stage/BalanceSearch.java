package io.github.seud0nym.moneyredux.importer.mny.stage;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Searches for the mapping rule or the individual rows behind balance differences, without amounts
 * leaving the private side. Pure.
 */
public final class BalanceSearch {

  public static final long GRFTT_INVESTMENT = Transactions.GRFTT_INVESTMENT;
  private static final int MAX_ACT_CODES = 16;
  private static final int MAX_CANDIDATES = 10;

  /**
   * A set of investment activity codes whose rows, if counted as cash in their own account, would
   * make {@code explained} of the differing accounts match, while every account that already
   * matches stays matching. Investment rows are left out of cash by default; a rule here would mean
   * some activities do move cash there (expected only in an investment account that holds cash).
   */
  public record ActRule(List<Long> acts, List<Long> explainedAccounts, int differing) {}

  /** A single row whose inclusion or exclusion would explain an account's difference on its own. */
  public record RowCandidate(
      long accountId, BalanceComponents.RowView row, BalanceComponents.Explains explains) {}

  /**
   * A due schedule whose one occurrence, entered by Money when the file was opened after it was
   * copied, would explain an account's difference on its own.
   */
  public record ScheduleCandidate(long accountId, long scheduleId) {}

  private BalanceSearch() {}

  /**
   * Active schedules due on or before {@code today}. Opening the file in Money enters (or offers to
   * enter) these, so Money's reports read after opening it can include a payment the copy lacks.
   */
  public static List<Schedules.Schedule> due(List<Schedules.Schedule> schedules, LocalDate today) {
    return schedules.stream()
        .filter(s -> s.active() && s.nextDueOn() != null && !s.nextDueOn().isAfter(today))
        .toList();
  }

  /**
   * Due schedules whose next occurrence alone explains a differing account: Money counts it and the
   * copy does not, so staged minus Money is minus the amount in the schedule's own account, and the
   * amount in its transfer account.
   */
  public static List<ScheduleCandidate> dueSchedules(
      Map<Long, Long> diffs, List<Schedules.Schedule> due) {
    List<ScheduleCandidate> out = new ArrayList<>();
    for (Schedules.Schedule s : due) {
      if (s.accountId() != null && explainsDiff(diffs.get(s.accountId()), -s.amountCents())) {
        out.add(new ScheduleCandidate(s.accountId(), s.id()));
      }
      if (s.transferAccountId() != null
          && explainsDiff(diffs.get(s.transferAccountId()), s.amountCents())) {
        out.add(new ScheduleCandidate(s.transferAccountId(), s.id()));
      }
    }
    out.sort(
        Comparator.comparingLong(ScheduleCandidate::accountId)
            .thenComparingLong(ScheduleCandidate::scheduleId));
    return out;
  }

  private static boolean explainsDiff(Long diff, long expected) {
    return diff != null && diff != 0 && diff == expected;
  }

  /** Sum of non-void investment rows per account and activity code (-1 for null). */
  public static Map<Long, Map<Long, Long>> actSums(List<BalanceComponents.RowView> views) {
    Map<Long, Map<Long, Long>> out = new TreeMap<>();
    for (BalanceComponents.RowView v : views) {
      if (v.component() == BalanceComponents.Component.INVESTMENT) {
        out.computeIfAbsent(v.accountId(), k -> new TreeMap<>())
            .merge(v.act() == null ? -1L : v.act(), v.cents(), Long::sum);
      }
    }
    return out;
  }

  /** Row counts per account and activity code, for the same rows. */
  public static Map<Long, Map<Long, Integer>> actCounts(List<BalanceComponents.RowView> views) {
    Map<Long, Map<Long, Integer>> out = new TreeMap<>();
    for (BalanceComponents.RowView v : views) {
      if (v.component() == BalanceComponents.Component.INVESTMENT) {
        out.computeIfAbsent(v.accountId(), k -> new TreeMap<>())
            .merge(v.act() == null ? -1L : v.act(), 1, Integer::sum);
      }
    }
    return out;
  }

  /**
   * @param diffs staged minus Money, for every account that was compared (0 for those that match)
   * @return the best rules (most accounts explained, then fewest codes), at most {@code top}; empty
   *     if none explains any account
   */
  public static List<ActRule> actRules(
      Map<Long, Long> diffs, Map<Long, Map<Long, Long>> actSums, int top) {
    TreeSet<Long> codes = new TreeSet<>();
    diffs.keySet().forEach(a -> codes.addAll(actSums.getOrDefault(a, Map.of()).keySet()));
    List<Long> list = new ArrayList<>(codes);
    if (list.isEmpty() || list.size() > MAX_ACT_CODES) {
      return List.of();
    }
    int differing = (int) diffs.values().stream().filter(d -> d != 0).count();
    Map<Long, Long> sortedDiffs = new TreeMap<>(diffs);
    List<ActRule> rules = new ArrayList<>();
    for (int mask = 1; mask < (1 << list.size()); mask++) {
      List<Long> chosen = new ArrayList<>();
      for (int i = 0; i < list.size(); i++) {
        if ((mask & (1 << i)) != 0) {
          chosen.add(list.get(i));
        }
      }
      List<Long> explained = new ArrayList<>();
      boolean breaks = false;
      for (Map.Entry<Long, Long> d : sortedDiffs.entrySet()) {
        long sum = 0;
        for (Long c : chosen) {
          sum += actSums.getOrDefault(d.getKey(), Map.of()).getOrDefault(c, 0L);
        }
        if (d.getValue() == 0 && sum != 0) {
          breaks = true;
          break;
        }
        if (d.getValue() != 0 && sum == -d.getValue()) {
          explained.add(d.getKey());
        }
      }
      if (!breaks && !explained.isEmpty()) {
        rules.add(new ActRule(chosen, explained, differing));
      }
    }
    rules.sort(
        Comparator.<ActRule>comparingInt(r -> -r.explainedAccounts().size())
            .thenComparingInt(r -> r.acts().size()));
    return rules.subList(0, Math.min(top, rules.size()));
  }

  /**
   * Single rows of a differing account that explain its difference on their own: an included row
   * whose amount equals the difference (REMOVE), or a left-out row whose amount equals minus the
   * difference (ADD).
   */
  public static List<RowCandidate> singleRows(
      Map<Long, Long> diffs, List<BalanceComponents.RowView> views) {
    List<RowCandidate> out = new ArrayList<>();
    Map<Long, Integer> perAccount = new TreeMap<>();
    for (BalanceComponents.RowView v : views) {
      Long diff = diffs.get(v.accountId());
      if (diff == null || diff == 0 || v.component() == null) {
        continue;
      }
      BalanceComponents.Explains e = BalanceComponents.Explains.NO;
      if (v.included() && v.cents() == diff) {
        e = BalanceComponents.Explains.REMOVE;
      } else if (!v.included() && v.cents() == -diff) {
        e = BalanceComponents.Explains.ADD;
      }
      if (e != BalanceComponents.Explains.NO
          && perAccount.merge(v.accountId(), 1, Integer::sum) <= MAX_CANDIDATES) {
        out.add(new RowCandidate(v.accountId(), v, e));
      }
    }
    return out;
  }
}
