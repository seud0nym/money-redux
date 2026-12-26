package io.github.seud0nym.moneyredux.importer.mny.stage;

import io.github.seud0nym.moneyredux.common.fs.OwnerOnly;
import io.github.seud0nym.moneyredux.importer.mny.Reason;
import io.github.seud0nym.moneyredux.importer.mny.Step;
import io.github.seud0nym.moneyredux.importer.mny.StepFailure;
import java.io.BufferedWriter;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Writes {@code report.txt} into the private directory: the full account list and category tree,
 * for the user to compare with Money by eye. This is the only output that contains names and
 * amounts. It is never written to the console or the logs, and its location is never logged.
 */
final class PrivateReport {

  static final String FILE_NAME = "report.txt";

  private PrivateReport() {}

  /**
   * @return the number of lines written
   */
  static int write(
      Path privateDir,
      String extractedAt,
      boolean published,
      Accounts.Result accounts,
      Categories.Result categories,
      Payees.Result payees,
      BalanceCheck.Outcome balances,
      Map<Long, Long> unvaluedBalances,
      Classifications.Result classes,
      Transactions.Result txns,
      Loyalty.Result loyalty,
      Map<Long, Map<BalanceComponents.Key, BalanceComponents.Sum>> components,
      List<BalanceSearch.ActRule> actRules,
      List<BalanceSearch.RowCandidate> candidates,
      List<BalanceSearch.ScheduleCandidate> scheduleCandidates,
      Investments.Result invest,
      BalanceCheck.Outcome values,
      Map<Long, Long> unvaluedValues,
      List<ValueSearch.Rule> qtyRules,
      Schedules.Result schedules,
      LocalDate today,
      ScheduleCheck.Outcome check)
      throws IOException {
    createPrivateDir(privateDir);
    List<String> lines = new ArrayList<>();
    lines.add("money-redux Money import staging report");
    lines.add(
        "PRIVATE: contains account names, category names and amounts. Do not paste it anywhere.");
    lines.add(
        "Written "
            + Instant.now().truncatedTo(ChronoUnit.SECONDS)
            + ", Money file read "
            + extractedAt);
    lines.add(
        published
            ? "staging.sqlite was published."
            : "staging.sqlite was NOT published (a check failed; see the log). This report shows the attempt.");
    lines.add("");

    Map<Long, String> accountNames = new HashMap<>();
    accounts.accounts().forEach(a -> accountNames.put(a.id(), a.name()));
    lines.add(
        "ACCOUNTS ("
            + accounts.accounts().size()
            + ", sorted by name; "
            + accounts.skipped()
            + " special row(s) skipped)");
    lines.add(
        String.format(
            "%-40s %-12s %4s %-10s %-10s %16s  %-30s %s",
            "Name", "Kind", "at", "Opened", "Closed", "Opening bal", "Related account", "Notes"));
    List<Accounts.Account> byName = new ArrayList<>(accounts.accounts());
    byName.sort(Comparator.comparing(a -> a.name().toLowerCase(java.util.Locale.ROOT)));
    for (Accounts.Account a : byName) {
      lines.add(
          String.format(
              "%-40s %-12s %4d %-10s %-10s %16s  %-30s %s",
              a.name(),
              a.kind() == null ? "?" : a.kind().sql(),
              a.srcType(),
              a.openedOn(),
              a.closedOn() == null ? "" : a.closedOn(),
              money(a.openingCents()),
              a.relatedId() == null
                  ? ""
                  : accountNames.getOrDefault(a.relatedId(), "#" + a.relatedId()),
              notes(a.notes())));
    }
    lines.add("");

    if (balances != null) {
      balances(lines, byName, balances, unvaluedBalances);
      components(lines, byName, balances, components);
      searches(lines, accountNames, actRules, candidates);
      dueSchedules(lines, accountNames, scheduleCandidates, schedules);
    }

    investments(lines, accountNames, invest, values, unvaluedValues, qtyRules);
    schedules(lines, accountNames, payees, schedules, today);
    if (check != null) {
      lines.add(
          "SCHEDULE CHECK ("
              + ScheduleCheck.FILE_NAME
              + ": Money's next date and amount vs each candidate rule)");
      for (ScheduleCheck.Expected e : check.expected()) {
        lines.add(
            "  id "
                + e.id()
                + "  Money: "
                + e.date()
                + (e.cents() == null ? "" : "  " + money(e.cents())));
        check
            .dates()
            .getOrDefault(e.id(), Map.of())
            .forEach(
                (rule, d) ->
                    lines.add(
                        String.format(
                            "      %-24s %s%s",
                            rule, d, d.equals(e.date()) ? "   <-- matches" : "")));
        check
            .amounts()
            .getOrDefault(e.id(), Map.of())
            .forEach(
                (rule, c) ->
                    lines.add(
                        String.format(
                            "      %-24s %s%s",
                            rule,
                            money(c),
                            e.cents() != null && Math.abs(c) == Math.abs(e.cents())
                                ? "   <-- matches"
                                : "")));
      }
      lines.add("");
    }

    lines.add(
        "CATEGORIES (" + categories.categories().size() + ", as a tree; [h] = hidden in Money)");
    Map<Long, List<Categories.Category>> children = new HashMap<>();
    List<Categories.Category> roots = new ArrayList<>();
    for (Categories.Category c : categories.categories()) {
      if (c.parentId() == null) {
        roots.add(c);
      } else {
        children.computeIfAbsent(c.parentId(), k -> new ArrayList<>()).add(c);
      }
    }
    Comparator<Categories.Category> byCatName =
        Comparator.comparing(c -> c.name().toLowerCase(java.util.Locale.ROOT));
    roots.sort(byCatName);
    for (Categories.Category r : roots) {
      tree(lines, r, children, byCatName, 0);
    }
    lines.add("");

    lines.add("CLASSIFICATIONS (" + classes.classifications().size() + ")");
    Map<Long, Integer> uses = new HashMap<>();
    txns.classifications().forEach(c -> uses.merge(c.valueId(), 1, Integer::sum));
    txns.splitClassifications().forEach(c -> uses.merge(c.valueId(), 1, Integer::sum));
    for (Classifications.Classification c : classes.classifications()) {
      lines.add("  " + c.name() + "   (Money fldTrn " + c.srcFld() + ")");
      for (Classifications.Value v : classes.values()) {
        if (Long.valueOf(c.id()).equals(v.classificationId())) {
          lines.add(
              "      "
                  + v.name()
                  + "   used by "
                  + uses.getOrDefault(v.id(), 0)
                  + " transaction(s) or split line(s)");
        }
      }
    }
    for (Classifications.Value v : classes.values()) {
      if (v.classificationId() == null) {
        lines.add(
            "  (classification unknown) "
                + v.name()
                + "   used by "
                + uses.getOrDefault(v.id(), 0)
                + " transaction(s)");
      }
    }
    lines.add("");

    if (!txns.splitMismatches().isEmpty()) {
      lines.add(
          "SPLIT TRANSACTIONS WHOSE LINES DID NOT ADD UP ("
              + txns.splitMismatches().size()
              + "; an uncategorised remainder line was added; Money id, date, account, total, lines, remainder)");
      Map<Long, Transactions.Txn> byId = new HashMap<>();
      txns.txns().forEach(x -> byId.put(x.id(), x));
      for (Transactions.SplitMismatch m : txns.splitMismatches()) {
        Transactions.Txn x = byId.get(m.txnId());
        lines.add(
            String.format(
                "  id %-8d %s  %-30s total %14s  lines %14s  remainder %14s",
                m.txnId(),
                x.postedOn(),
                accountNames.getOrDefault(x.accountId(), "#" + x.accountId()),
                money(x.amountCents()),
                money(x.amountCents() + m.diff()),
                money(-m.diff())));
      }
      lines.add("");
    }

    lines.add("LOYALTY PROGRAMS (" + loyalty.programs().size() + ")");
    Map<Long, Integer> awardsPer = new HashMap<>();
    loyalty.awards().forEach(a -> awardsPer.merge(a.programId(), 1, Integer::sum));
    for (Loyalty.Program pg : loyalty.programs()) {
      lines.add(
          "  "
              + pg.name()
              + (pg.closed() ? " [closed]" : "")
              + "   "
              + awardsPer.getOrDefault(pg.id(), 0)
              + " award entries");
    }
    lines.add("");

    lines.add("PAYEES (" + payees.payees().size() + ")");
    for (Payees.Payee p : payees.payees()) {
      if (!p.notes().isEmpty()) {
        lines.add(String.format("  id %-8d %-40s %s", p.id(), p.name(), notes(p.notes())));
      }
    }
    lines.add("  (only payees with notes are listed)");

    Path tmp = privateDir.resolve(FILE_NAME + ".tmp");
    Files.deleteIfExists(tmp);
    try (BufferedWriter w =
        new BufferedWriter(
            java.nio.channels.Channels.newWriter(openPrivateFile(tmp), StandardCharsets.UTF_8))) {
      for (String l : lines) {
        w.write(l);
        w.newLine();
      }
    }
    Files.move(
        tmp,
        privateDir.resolve(FILE_NAME),
        StandardCopyOption.REPLACE_EXISTING,
        StandardCopyOption.ATOMIC_MOVE);
    return lines.size();
  }

  private static void balances(
      List<String> lines,
      List<Accounts.Account> byName,
      BalanceCheck.Outcome b,
      Map<Long, Long> unvalued) {
    lines.add(
        "BALANCES (staged balance = opening balance + all non-void transactions, every date)");
    if (!b.inputPresent()) {
      lines.add(
          "  No "
              + BalanceCheck.FILE_NAME
              + " in this directory. To compare automatically, create it with");
      lines.add("  one line per account: <id or name>,<balance from Money>   e.g.  12,-1234.56");
    } else {
      lines.add(
          "  Compared with "
              + BalanceCheck.FILE_NAME
              + ": "
              + b.compared()
              + " compared, "
              + b.mismatches()
              + " differ, "
              + b.notInInput()
              + " not in the file, "
              + b.unmatchedLines()
              + " line(s) matched no account "
              + b.unmatchedLineNumbers()
              + ", bad lines: "
              + b.badLines());
    }
    lines.add(
        String.format(
            "  %-6s %-40s %-12s %16s %16s %16s",
            "Id", "Name", "Kind", "Staged", "Money", "Difference"));
    for (Accounts.Account a : byName) {
      BalanceCheck.Line l = b.byAccount().get(a.id());
      if (l == null) {
        if (unvalued.containsKey(a.id())) {
          // Not cash alone: the balance is unknown, so the account was not compared.
          lines.add(
              String.format(
                  "  %-6d %-40s %-12s %16s %16s %16s   <-- not compared: %d holding(s) with no usable value",
                  a.id(), a.name(), a.kind().sql(), "unknown", "", "", unvalued.get(a.id())));
        }
        continue;
      }
      lines.add(
          String.format(
              "  %-6d %-40s %-12s %16s %16s %16s%s",
              a.id(),
              a.name(),
              a.kind().sql(),
              money(l.stagedCents()),
              l.moneyCents() == null ? "" : money(l.moneyCents()),
              l.diff() == null ? "" : money(l.diff()),
              l.diff() != null && l.diff() != 0 ? "   <-- differs" : ""));
    }
    lines.add(
        "  Investment accounts: own cash + holdings at the latest price, as Money's Account Balances shows them; with the linked cash account too, under ACCOUNT VALUES.");
    lines.add("");
  }

  private static void components(
      List<String> lines,
      List<Accounts.Account> byName,
      BalanceCheck.Outcome b,
      Map<Long, Map<BalanceComponents.Key, BalanceComponents.Sum>> comps) {
    boolean any = false;
    for (Accounts.Account a : byName) {
      BalanceCheck.Line l = b.byAccount().get(a.id());
      if (l == null || l.diff() == null || l.diff() == 0) {
        continue;
      }
      if (!any) {
        lines.add(
            "WHY BALANCES DIFFER (groups of Money rows per differing account; 'explains' = removing or adding"
                + " the group would make the balances equal)");
        any = true;
      }
      lines.add(String.format("  id %d  %s  difference %s", a.id(), a.name(), money(l.diff())));
      for (Map.Entry<BalanceComponents.Key, BalanceComponents.Sum> e :
          comps.getOrDefault(a.id(), Map.of()).entrySet()) {
        BalanceComponents.Explains ex =
            BalanceComponents.explains(e.getKey(), e.getValue(), l.diff());
        lines.add(
            String.format(
                "      %-28s %-6s %6d rows  %16s%s",
                e.getKey().component(),
                e.getKey().bit() >= 0 ? "bit " + e.getKey().bit() : "",
                e.getValue().count,
                money(e.getValue().cents),
                ex == BalanceComponents.Explains.NO ? "" : "   <-- explains (" + ex + ")"));
      }
    }
    if (any) {
      lines.add("");
    }
  }

  private static void dueSchedules(
      List<String> lines,
      Map<Long, String> accountNames,
      List<BalanceSearch.ScheduleCandidate> candidates,
      Schedules.Result schedules) {
    if (candidates.isEmpty()) {
      return;
    }
    Map<Long, Schedules.Schedule> byId = new HashMap<>();
    schedules.schedules().forEach(s -> byId.put(s.id(), s));
    lines.add(
        "DUE SCHEDULED BILLS THAT WOULD EXPLAIN A DIFFERENCE (Money enters a due bill when the file is opened: run"
            + " Money's reports first, close Money, then copy the file)");
    for (BalanceSearch.ScheduleCandidate c : candidates) {
      Schedules.Schedule s = byId.get(c.scheduleId());
      lines.add(
          String.format(
              "  %-30s schedule %-8d next due %s  %14s",
              accountNames.getOrDefault(c.accountId(), "#" + c.accountId()),
              c.scheduleId(),
              s == null ? "?" : s.nextDueOn(),
              s == null ? "?" : money(s.amountCents())));
    }
    lines.add("");
  }

  private static void searches(
      List<String> lines,
      Map<Long, String> accountNames,
      List<BalanceSearch.ActRule> rules,
      List<BalanceSearch.RowCandidate> candidates) {
    if (!rules.isEmpty()) {
      lines.add(
          "INVESTMENT CASH RULES THAT FIT (count investment rows with these Money activity codes as cash in their own account)");
      int rank = 0;
      for (BalanceSearch.ActRule r : rules) {
        rank++;
        lines.add(
            "  "
                + rank
                + ". act codes "
                + r.acts()
                + " explain "
                + r.explainedAccounts().size()
                + " of "
                + r.differing()
                + " differing accounts: "
                + r.explainedAccounts().stream()
                    .map(a -> accountNames.getOrDefault(a, "#" + a))
                    .toList());
      }
      lines.add("");
    }
    if (!candidates.isEmpty()) {
      lines.add(
          "SINGLE TRANSACTIONS THAT WOULD EXPLAIN A DIFFERENCE ON THEIR OWN (find them in Money by date and amount)");
      for (BalanceSearch.RowCandidate c : candidates) {
        BalanceComponents.RowView v = c.row();
        lines.add(
            String.format(
                "  %-30s Money id %-8d %s  %14s  flags 0x%x  %s, so %s it",
                accountNames.getOrDefault(c.accountId(), "#" + c.accountId()),
                v.htrn(),
                v.date() == null
                    ? "(no date)"
                    : v.date().substring(0, Math.min(10, v.date().length())),
                money(v.cents()),
                v.grftt(),
                v.included() ? "counted now" : "not counted now (" + v.component() + ")",
                c.explains() == BalanceComponents.Explains.REMOVE
                    ? "Money may not count"
                    : "Money may count"));
      }
      lines.add("");
    }
  }

  private static void investments(
      List<String> lines,
      Map<Long, String> accountNames,
      Investments.Result iv,
      BalanceCheck.Outcome values,
      Map<Long, Long> unvalued,
      List<ValueSearch.Rule> rules) {
    if (iv == null) {
      return;
    }
    Map<Long, String> secNames = new HashMap<>();
    iv.securities().forEach(x -> secNames.put(x.id(), x.name()));
    Map<Long, Long> latest =
        ValueSearch.latestPrices(
            iv.prices(), Map.of(), Map.of(), ValueSearch.PriceSource.PRICE_LIST);
    lines.add(
        "HOLDINGS ("
            + iv.holdings().size()
            + "; quantity from investment transactions, default activity rule;"
            + " value at the latest price in Money's price list)");
    for (Investments.Holding h : iv.holdings()) {
      Long p = latest.get(h.securityId());
      lines.add(
          String.format(
              "  %-30s %-36s qty %18s  price %14s  value %16s",
              accountNames.getOrDefault(h.accountId(), "#" + h.accountId()),
              secNames.getOrDefault(h.securityId(), "#" + h.securityId()),
              BigDecimal.valueOf(h.quantityE6(), 6).stripTrailingZeros().toPlainString(),
              p == null ? "(none)" : BigDecimal.valueOf(p, 6).stripTrailingZeros().toPlainString(),
              p == null ? "" : money(Math.round(h.quantityE6() * 1.0 * p / 1e10))));
    }
    for (Investments.Holding h : iv.negativeHoldings()) {
      lines.add(
          String.format(
              "  %-30s %-36s qty %18s  NEGATIVE, not staged",
              accountNames.getOrDefault(h.accountId(), "#" + h.accountId()),
              secNames.getOrDefault(h.securityId(), "#" + h.securityId()),
              BigDecimal.valueOf(h.quantityE6(), 6).stripTrailingZeros().toPlainString()));
    }
    lines.add("");
    if (values != null) {
      lines.add("ACCOUNT VALUES (cash + holdings) vs " + ValueCheck.FILE_NAME);
      if (!values.inputPresent()) {
        lines.add(
            "  No "
                + ValueCheck.FILE_NAME
                + ". To compare, create it like "
                + BalanceCheck.FILE_NAME
                + ", with the value Money shows for each investment account.");
      } else {
        lines.add(
            "  "
                + values.compared()
                + " compared, "
                + values.mismatches()
                + " differ, unmatched lines "
                + values.unmatchedLineNumbers()
                + ", bad lines "
                + values.badLines());
        for (BalanceCheck.Line l : values.byAccount().values()) {
          if (l.moneyCents() != null) {
            lines.add(
                String.format(
                    "  %-30s staged %16s  Money %16s  difference %16s%s",
                    accountNames.getOrDefault(l.accountId(), "#" + l.accountId()),
                    money(l.stagedCents()),
                    money(l.moneyCents()),
                    money(l.diff()),
                    l.diff() != 0 ? "   <-- differs" : ""));
          }
        }
      }
      unvalued.forEach(
          (id, n) ->
              lines.add(
                  String.format(
                      "  %-30s staged %16s  not compared: %d holding(s) with no usable value",
                      accountNames.getOrDefault(id, "#" + id), "unknown", n)));
      lines.add("");
    }
    if (!rules.isEmpty()) {
      lines.add(
          "QUANTITY RULES (activity code -> +1 adds shares, -1 removes, 0 no effect; first line is the default)");
      for (ValueSearch.Rule r : rules) {
        lines.add(
            "  "
                + (r.isDefault() ? "default " : "found   ")
                + r.signs()
                + "  prices: "
                + r.prices()
                + (r.per100Types().isEmpty() ? "" : "  per-100 types " + r.per100Types())
                + "  matches "
                + r.matchedAccounts().size()
                + " of "
                + r.compared()
                + ": "
                + r.matchedAccounts().stream()
                    .map(a -> accountNames.getOrDefault(a, "#" + a))
                    .toList());
      }
      lines.add("");
    }
  }

  private static void schedules(
      List<String> lines,
      Map<Long, String> accountNames,
      Payees.Result payees,
      Schedules.Result r,
      LocalDate today) {
    if (r == null) {
      return;
    }
    Map<Long, String> payeeNames = new HashMap<>();
    payees.payees().forEach(p -> payeeNames.put(p.id(), p.name()));
    List<Schedules.Schedule> active =
        r.schedules().stream().filter(Schedules.Schedule::active).toList();
    LocalDate until = today.plusMonths(3);
    lines.add(
        "ACTIVE SCHEDULES ("
            + active.size()
            + " of "
            + r.schedules().size()
            + " staged; dates due from "
            + today
            + " to "
            + until
            + "; compare with Money's bill list)");
    List<Schedules.Schedule> sorted = new ArrayList<>(active);
    sorted.sort(Comparator.comparing(Schedules.Schedule::nextDueOn));
    for (Schedules.Schedule s : sorted) {
      List<String> dates = new ArrayList<>();
      ScheduleRules.Frequency f = new ScheduleRules.Frequency(s.frequency(), s.intervalCount());
      LocalDate d = s.nextDueOn();
      for (int i = 0; i < 200 && !d.isAfter(until); i++) {
        if (s.endOn() != null && d.isAfter(s.endOn())) {
          break;
        }
        dates.add(d.toString());
        if (s.frequency().equals("once")) {
          break;
        }
        d = ScheduleRules.advance(s.nextDueOn(), f, i + 1);
      }
      lines.add(
          String.format(
              "  id %-6d %-28s %-28s %14s  %-12s x%-2d %s%s",
              s.id(),
              s.accountId() == null
                  ? "(no account)"
                  : accountNames.getOrDefault(s.accountId(), "#" + s.accountId()),
              s.transferAccountId() != null
                  ? "-> " + accountNames.getOrDefault(s.transferAccountId(), "?")
                  : payeeNames.getOrDefault(s.payeeId(), ""),
              money(s.amountCents()),
              s.frequency(),
              s.intervalCount(),
              dates.isEmpty() ? "next " + s.nextDueOn() + " (overdue)" : String.join(" ", dates),
              s.autoEnter() ? "  [auto " + s.autoEnterDays() + "]" : ""));
      List<Schedules.Split> parts =
          r.splits().stream().filter(x -> x.scheduleId() == s.id()).toList();
      if (parts.size() > 1) {
        for (Schedules.Split x : parts) {
          lines.add(
              String.format(
                  "           split %d  %-30s %14s  %s",
                  x.splitNo(),
                  x.categoryId() == null ? "(transfer or none)" : "category #" + x.categoryId(),
                  money(x.amountCents()),
                  x.memo() == null ? "" : x.memo()));
        }
      }
    }
    lines.add("");
  }

  private static void tree(
      List<String> lines,
      Categories.Category c,
      Map<Long, List<Categories.Category>> children,
      Comparator<Categories.Category> order,
      int depth) {
    lines.add(
        "  "
            + "    ".repeat(depth)
            + c.name()
            + (c.hidden() ? " [h]" : "")
            + (depth == 0 ? "  (" + c.kind().sql() + ")" : "")
            + (c.notes().isEmpty() ? "" : "   " + notes(c.notes())));
    List<Categories.Category> kids = new ArrayList<>(children.getOrDefault(c.id(), List.of()));
    kids.sort(order);
    for (Categories.Category k : kids) {
      tree(lines, k, children, order, depth + 1);
    }
  }

  static String money(long cents) {
    return String.format("%,.2f", BigDecimal.valueOf(cents, 2));
  }

  private static String notes(List<Adjustment> notes) {
    return notes.stream()
        .filter(n -> n != Adjustment.HIDDEN_KEPT)
        .map(Enum::name)
        .map(s -> s.toLowerCase(java.util.Locale.ROOT))
        .collect(Collectors.joining(", "));
  }

  /**
   * Creates the private directory (owner-only) or, if it exists, refuses one that is not a real
   * directory, is accessible to others, or is owned by another user: such a directory would let
   * another local user swap the report's temporary file. On Windows, owner-only means an ACL with
   * no allow entry for anyone but the owner, so an existing folder made with Explorer (which also
   * lists SYSTEM and Administrators) is refused: let the importer create it.
   */
  public static void createPrivateDir(Path dir) throws IOException {
    if (Files.exists(dir, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
      checkPrivateDir(dir);
      return;
    }
    try {
      OwnerOnly.createDirectories(dir);
    } catch (java.nio.file.FileAlreadyExistsException raced) {
      // Made by someone else since the check: validate it, never change it.
      checkPrivateDir(dir);
    }
  }

  static void checkPrivateDir(Path dir) throws IOException {
    // Any group or other access, read or traversal included, would let other local users read the
    // private inputs (such as money-balances.csv) and the report.
    if (!OwnerOnly.isPrivateDirectory(dir)) {
      throw StepFailure.of(Step.REPORT, Reason.PRIVATE_DIR_PERMISSIONS);
    }
  }

  /**
   * Creates {@code p} (owner-only) and opens it in one call; fails if anything, a symlink included,
   * is already there.
   */
  private static java.nio.channels.WritableByteChannel openPrivateFile(Path p) throws IOException {
    return OwnerOnly.createAndOpen(p);
  }
}
