package io.github.seud0nym.moneyredux.importer.mny.stage;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Compares staged account balances with balances the user copies from Money into {@code money-balances.csv} in the
 * private directory. One line per account: {@code <hacct or account name>,<balance>}, e.g. {@code 12,-1234.56} or
 * {@code Everyday,1234.56}. Standard CSV quoting is accepted, as spreadsheets write it: {@code "Savings, joint",1234.56}
 * or {@code 12,"-1,234.56"}. The balance is the last field; a leading {@code $} and commas inside it are ignored. Lines
 * starting with {@code #} and blank lines are ignored.
 * The file is private: only ids, pass/fail, the sign and the digit count of a difference are logged.
 */
final class BalanceCheck {

    static final String FILE_NAME = "money-balances.csv";

    /** One compared account. {@code moneyCents} is null when the input has no line for it. */
    record Line(long accountId, Long moneyCents, long stagedCents) {
        Long diff() {
            return moneyCents == null ? null : stagedCents - moneyCents;
        }
    }

    record Outcome(boolean inputPresent, Map<Long, Line> byAccount, List<Integer> badLines, int unmatchedLines,
                   List<Integer> unmatchedLineNumbers) {
        int compared() {
            return (int) byAccount.values().stream().filter(l -> l.moneyCents() != null).count();
        }

        int mismatches() {
            return (int) byAccount.values().stream().filter(l -> l.diff() != null && l.diff() != 0).count();
        }

        int notInInput() {
            return (int) byAccount.values().stream().filter(l -> l.moneyCents() == null).count();
        }
    }

    private BalanceCheck() {
    }

    /**
     * @param staged   staged balance per account id
     * @param names    staged account name per id (for name-keyed lines)
     */
    static Outcome run(Path privateDir, Map<Long, Long> staged, Map<Long, String> names) throws IOException {
        return run(privateDir, FILE_NAME, staged, names);
    }

    /** Same, for another input file of the same format (e.g. money-values.csv for account values). */
    static Outcome run(Path privateDir, String fileName, Map<Long, Long> staged, Map<Long, String> names)
            throws IOException {
        Map<Long, Line> out = new TreeMap<>();
        Path file = privateDir.resolve(fileName);
        if (!Files.isRegularFile(file)) {
            staged.forEach((id, cents) -> out.put(id, new Line(id, null, cents)));
            return new Outcome(false, out, List.of(), 0, List.of());
        }
        Map<String, Long> idByName = new HashMap<>();
        names.forEach((id, name) -> idByName.put(name.toLowerCase(Locale.ROOT), id));
        Map<Long, Long> money = new HashMap<>();
        List<Integer> bad = new ArrayList<>();
        List<Integer> unmatchedNos = new ArrayList<>();
        int unmatched = 0;
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i).strip();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            int comma = line.lastIndexOf(',');
            if (comma <= 0) {
                bad.add(i + 1);
                continue;
            }
            List<String> fields = csvFields(line);
            if (fields == null || fields.size() < 2) {
                bad.add(i + 1);
                continue;
            }
            // The balance is the last field; anything before it is the id or name (an unquoted name may hold commas).
            String key = String.join(",", fields.subList(0, fields.size() - 1)).strip();
            String amount = fields.get(fields.size() - 1).strip().replace(",", "");
            if (amount.startsWith("$")) {
                amount = amount.substring(1);
            } else if (amount.startsWith("-$")) {
                amount = "-" + amount.substring(2);
            }
            long cents;
            try {
                cents = new BigDecimal(amount).movePointRight(2).longValueExact();
            } catch (ArithmeticException | NumberFormatException e) {
                bad.add(i + 1);
                continue;
            }
            Long id = null;
            if (key.matches("-?\\d+") && staged.containsKey(Long.parseLong(key))) {
                id = Long.parseLong(key);
            } else {
                id = idByName.get(key.toLowerCase(Locale.ROOT));
            }
            if (id == null) {
                unmatched++;
                unmatchedNos.add(i + 1);
            } else {
                money.put(id, cents);
            }
        }
        staged.forEach((id, cents) -> out.put(id, new Line(id, money.get(id), cents)));
        return new Outcome(true, out, bad, unmatched, unmatchedNos);
    }

    /**
     * Splits one CSV line into fields, removing double quotes as spreadsheets write them: a quoted field may hold
     * commas, and a doubled quote inside it stands for one quote. Returns null if a quote is left open.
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
