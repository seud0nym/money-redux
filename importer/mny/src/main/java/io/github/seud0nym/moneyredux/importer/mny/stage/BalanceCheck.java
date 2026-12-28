package io.github.seud0nym.moneyredux.importer.mny.stage;

import io.github.seud0nym.moneyredux.common.log.Log;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Compares staged account balances with balances the user supplies in the balances input file in
 * the private directory. Two layouts are accepted:
 *
 * <ul>
 *   <li>Money's <i>Account Balances</i> report exported as CSV: title and blank lines, a two-row
 *       header, then one row per account. The account name is column 1 and the amount is the
 *       <i>Current Balance</i> column (not Opening). Accounts are matched by name.
 *   <li>One simple line per account: {@code <hacct or account name>,<balance>}, e.g. {@code
 *       12,-1234.56} or {@code Everyday,1234.56}, with standard CSV quoting. The balance is the
 *       last field; a leading {@code $} and commas inside it are ignored. Lines starting with
 *       {@code #} and blank lines are ignored.
 * </ul>
 *
 * The same code reads the values input file: there the report is Money's <i>Portfolio Value by
 * Investment Account</i>, whose {@code Total <account>} rows carry the <i>Value</i> column. The
 * file is private: only line numbers, ids, pass/fail, the sign and the digit count of a difference
 * are logged.
 */
final class BalanceCheck {

  static final String FILE_NAME = "money-balances.csv";

  /** One compared account. {@code moneyCents} is null when the input has no line for it. */
  record Line(long accountId, Long moneyCents, long stagedCents) {
    Long diff() {
      return moneyCents == null ? null : stagedCents - moneyCents;
    }
  }

  /**
   * @param unmatchedLines input lines not matched to exactly one staged account (not found, plus
   *     ambiguous)
   * @param unmatchedLineNumbers lines whose account name is not a staged account
   * @param ambiguousLineNumbers lines whose account name fits more than one staged account; never
   *     guessed
   */
  record Outcome(
      boolean inputPresent,
      Map<Long, Line> byAccount,
      List<Integer> badLines,
      int unmatchedLines,
      List<Integer> unmatchedLineNumbers,
      List<Integer> ambiguousLineNumbers,
      List<Integer> uncomparedLineNumbers) {

    /** Every line was usable and every account named was compared. */
    boolean inputClean() {
      return badLines.isEmpty() && unmatchedLines == 0 && uncomparedLineNumbers.isEmpty();
    }

    int compared() {
      return (int) byAccount.values().stream().filter(l -> l.moneyCents() != null).count();
    }

    int mismatches() {
      return (int)
          byAccount.values().stream().filter(l -> l.diff() != null && l.diff() != 0).count();
    }

    int notInInput() {
      return (int) byAccount.values().stream().filter(l -> l.moneyCents() == null).count();
    }
  }

  private BalanceCheck() {}

  /**
   * @param staged staged balance per account id
   * @param names staged account name per id (for name-keyed lines)
   */
  static Outcome run(Path privateDir, Map<Long, Long> staged, Map<Long, String> names, Log log) {
    return run(privateDir, FILE_NAME, CheckInput.Which.BALANCES, staged, names, names, log);
  }

  /** As above, with Money's own names for exports and the unique staged names for simple lines. */
  static Outcome run(
      Path privateDir,
      Map<Long, Long> staged,
      Map<Long, String> names,
      Map<Long, String> stagedNames,
      Log log) {
    return run(privateDir, FILE_NAME, CheckInput.Which.BALANCES, staged, names, stagedNames, log);
  }

  /** Same, for another input file of the same formats (the values file for account values). */
  static Outcome run(
      Path privateDir,
      String fileName,
      CheckInput.Which which,
      Map<Long, Long> staged,
      Map<Long, String> names,
      Log log) {
    return run(privateDir, fileName, which, staged, names, names, log);
  }

  /** Account ids by exact name and by lower-cased name. */
  private record NameIndex(Map<String, List<Long>> exact, Map<String, List<Long>> folded) {
    static NameIndex of(Map<Long, String> names) {
      Map<String, List<Long>> exact = new HashMap<>();
      Map<String, List<Long>> folded = new HashMap<>();
      names.forEach(
          (id, name) -> {
            exact.computeIfAbsent(name, k -> new ArrayList<>()).add(id);
            folded.computeIfAbsent(name.toLowerCase(Locale.ROOT), k -> new ArrayList<>()).add(id);
          });
      return new NameIndex(exact, folded);
    }
  }

  /**
   * @param privateDir the folder the input file is in, or null for no input
   * @param names account name per id as Money has it, for the report exports (repeated names stay
   *     repeated, so they are reported as ambiguous)
   * @param stagedNames the unique staged names, for the simple layout
   */
  static Outcome run(
      Path privateDir,
      String fileName,
      CheckInput.Which which,
      Map<Long, Long> staged,
      Map<Long, String> names,
      Map<Long, String> stagedNames,
      Log log) {
    Map<Long, Line> out = new TreeMap<>();
    Path file = privateDir == null ? null : privateDir.resolve(fileName);
    if (file == null || !Files.isRegularFile(file)) {
      staged.forEach((id, cents) -> out.put(id, new Line(id, null, cents)));
      return new Outcome(false, out, List.of(), 0, List.of(), List.of(), List.of());
    }
    NameIndex exportNames = NameIndex.of(names);
    NameIndex stagedNameIndex = NameIndex.of(stagedNames);
    Map<Long, Long> money = new HashMap<>();
    List<Integer> bad = new ArrayList<>();
    List<Integer> unmatchedNos = new ArrayList<>();
    List<Integer> ambiguousNos = new ArrayList<>();
    List<Integer> uncomparedNos = new ArrayList<>();
    List<String> lines = CheckInput.readLines(file, which, log);
    List<List<String>> rows = new ArrayList<>(lines.size());
    for (String l : lines) {
      rows.add(l.isBlank() ? List.of() : csvFields(l.strip()));
    }
    Report report = Report.find(rows, which);
    for (int i = report == null ? 0 : report.headerRow() + 1; i < lines.size(); i++) {
      String line = lines.get(i).strip();
      if (line.isEmpty() || (report == null && line.startsWith("#"))) {
        continue;
      }
      List<String> fields = rows.get(i);
      String key;
      String amount;
      if (report != null) {
        if (fields == null) {
          bad.add(i + 1);
          continue;
        }
        key = fields.get(0).strip();
        if (report.totalsOnly()) {
          // Portfolio report: only "Total <account>" rows carry an account's value; section
          // headings, securities and the grand total are not accounts.
          // A one-field line is a section heading, even if an account is named "Total ...".
          if (!key.startsWith("Total ") || fields.size() == 1) {
            continue;
          }
          if (fields.size() <= report.amountColumn()) {
            // A truncated total row is rejected, not skipped: no value would be compared.
            bad.add(i + 1);
            continue;
          }
          key = key.substring("Total ".length()).strip();
        } else if (key.isEmpty()) {
          continue;
        } else if (fields.size() <= report.amountColumn()) {
          bad.add(i + 1);
          continue;
        }
        amount = fields.get(report.amountColumn()).strip();
      } else {
        if (line.lastIndexOf(',') <= 0 || fields == null || fields.size() < 2) {
          bad.add(i + 1);
          continue;
        }
        // The balance is the last field; anything before it is the id or name (an unquoted name
        // may hold commas).
        key = String.join(",", fields.subList(0, fields.size() - 1)).strip();
        amount = fields.get(fields.size() - 1).strip();
      }
      if (report != null && AccountNumbers.isMarker(key)) {
        continue; // Money reports the marker account, which is never staged
      }
      Long cents = cents(amount);
      if (cents == null) {
        bad.add(i + 1);
        continue;
      }
      Long id = null;
      boolean ambiguous = false;
      // The simple layout names an account by id or by name. An id names a known account even
      // when that account is left out of the comparison (an unpriced investment account): that
      // line is not "no such account".
      Long byId = report == null ? idOf(key) : null;
      if (byId != null && !staged.containsKey(byId) && !names.containsKey(byId)) {
        byId = null;
      }
      // An exact name wins; otherwise a name that differs only in case. A name that fits two
      // staged accounts is reported, not guessed.
      // An export carries Money's original names; the simple layout uses the staged (unique)
      // names that the private report shows.
      NameIndex index = report != null ? exportNames : stagedNameIndex;
      List<Long> hits = index.exact().getOrDefault(key, List.of());
      if (hits.isEmpty()) {
        hits = index.folded().getOrDefault(key.toLowerCase(Locale.ROOT), List.of());
      }
      if (byId != null) {
        // A key that is one account's id and another account's name is reported, not guessed.
        if (hits.isEmpty() || hits.equals(List.of(byId))) {
          id = byId;
        } else {
          ambiguous = true;
        }
      } else if (hits.size() == 1) {
        id = hits.get(0);
      } else if (hits.size() > 1) {
        ambiguous = true;
      }
      if (ambiguous) {
        ambiguousNos.add(i + 1);
      } else if (id == null) {
        unmatchedNos.add(i + 1);
      } else if (!staged.containsKey(id)) {
        // A known account the caller could not compare (an unpriced investment account).
        uncomparedNos.add(i + 1);
      } else {
        money.put(id, cents);
      }
    }
    staged.forEach((id, c) -> out.put(id, new Line(id, money.get(id), c)));
    return new Outcome(
        true,
        out,
        bad,
        unmatchedNos.size() + ambiguousNos.size(),
        unmatchedNos,
        ambiguousNos,
        uncomparedNos);
  }

  /** Where the amounts are in one of Money's report exports. */
  private record Report(int headerRow, int amountColumn, boolean totalsOnly) {

    /**
     * Finds the report's header: a row starting with {@code Account} (balances) or {@code
     * Investment} (values) that has the wanted column, labelled by this row alone or together with
     * the row above it (Money writes two header rows: {@code Current} over {@code Balance}).
     * Returns null if there is none, i.e. the file is in the simple layout.
     */
    static Report find(List<List<String>> rows, CheckInput.Which which) {
      boolean values = which == CheckInput.Which.VALUES;
      String first = values ? "Investment" : "Account";
      String column = values ? "Value" : "Current Balance";
      for (int h = 0; h < rows.size(); h++) {
        List<String> cur = rows.get(h);
        if (cur == null || cur.isEmpty() || !cur.get(0).strip().equalsIgnoreCase(first)) {
          continue;
        }
        List<String> prev = h > 0 ? rows.get(h - 1) : null;
        for (int i = 1; i < cur.size(); i++) {
          String own = cur.get(i).strip();
          String above = prev != null && i < prev.size() ? prev.get(i).strip() : "";
          if (own.equalsIgnoreCase(column)
              || (above + " " + own).strip().equalsIgnoreCase(column)) {
            return new Report(h, i, values);
          }
        }
      }
      return null;
    }
  }

  /**
   * The account id a simple-layout key spells (digits, an optional minus sign, leading zeros
   * allowed), or null when it is not one or is too large to be an id.
   */
  static Long idOf(String key) {
    if (!key.matches("-?\\d+")) {
      return null;
    }
    BigInteger v = new BigInteger(key);
    return v.bitLength() < Long.SIZE ? v.longValue() : null;
  }

  /** The cents in a decimal amount (a leading {@code $} and commas ignored), or null. */
  private static Long cents(String text) {
    String amount = text.replace(",", "");
    if (amount.startsWith("$")) {
      amount = amount.substring(1);
    } else if (amount.startsWith("-$")) {
      amount = "-" + amount.substring(2);
    }
    try {
      return new BigDecimal(amount).movePointRight(2).longValueExact();
    } catch (ArithmeticException | NumberFormatException e) {
      return null;
    }
  }

  /**
   * Splits one CSV line into fields, removing double quotes as spreadsheets write them: a quoted
   * field may hold commas, and a doubled quote inside it stands for one quote. Returns null if a
   * quote is left open.
   */
  static List<String> csvFields(String line) {
    List<String> out = new ArrayList<>();
    StringBuilder cur = new StringBuilder();
    boolean quoted = false;
    for (int i = 0; i < line.length(); i++) {
      char ch = line.charAt(i);
      if (quoted) {
        if (ch == '"' && i + 1 < line.length() && line.charAt(i + 1) == '"') {
          cur.append('"');
          i++;
        } else if (ch == '"') {
          quoted = false;
        } else {
          cur.append(ch);
        }
      } else if (ch == '"') {
        quoted = true;
      } else if (ch == ',') {
        out.add(cur.toString());
        cur.setLength(0);
      } else {
        cur.append(ch);
      }
    }
    if (quoted) {
      return null;
    }
    out.add(cur.toString());
    return out;
  }

  /** Number of decimal digits in |cents| (0 for zero). */
  static int digits(long cents) {
    return cents == 0 ? 0 : Long.toString(Math.abs(cents)).length();
  }
}
