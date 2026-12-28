package io.github.seud0nym.moneyredux.importer.mny.stage;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Unscrambles account numbers (ACCT.mNum) with the marker account the user adds in Money
 * (docs/schema-design.md, D11a). Money XORs each UTF-16 unit of a number with a key that all of a
 * file's accounts share, so the one number that is known gives the key (docs/money-notes.md). Pure:
 * no I/O, no logging. Only the last four characters leave this class; neither they, the numbers nor
 * the key may be logged.
 */
public final class AccountNumbers {

  /** The marker account's name in Money. It is not an account, so it is never staged. */
  public static final String MARKER_NAME = "_MoneyRedux";

  /**
   * The number the user gives the marker account. Longer than any number Money is known to hold:
   * Money may keep only the start of it, which then still covers every other account's number.
   */
  public static final String MARKER_NUMBER = "01234567890123456789012345678901234567890123456789";

  /**
   * Punctuation a real number can have. {@code :;<=>?} are left out on purpose: a digit unscrambled
   * with a wrong key turns into one of them, or into another digit.
   */
  private static final String PUNCTUATION = " -./()#*_,+&\\'";

  private static final int KEPT = 4;

  /** What became of the file's account numbers as a whole. */
  public enum Outcome {
    /** No marker account in the file. */
    NO_MARKER,
    /** The marker account has no number, so there is no key. */
    MARKER_WITHOUT_NUMBER,
    /** The marker's number is not the one given: some other number unscrambles to nonsense. */
    MARKER_NUMBER_WRONG,
    UNLOCKED
  }

  /** What is known of one account's number. */
  public enum State {
    /** Money has no number for the account. */
    NONE,
    DECODED,
    /** Money has a number, but it could not be unscrambled (up to its end). */
    LOCKED;

    String sql() {
      return name().toLowerCase(Locale.ROOT);
    }
  }

  /**
   * @param last4 the number's last four letters and digits (fewer if it has fewer), when decoded
   */
  record Number(State state, String last4) {
    static final Number NONE = new Number(State.NONE, null);
    static final Number LOCKED = new Number(State.LOCKED, null);

    @Override
    public String toString() {
      return "Number[]"; // never in a log or an error, even by accident
    }
  }

  /** {@code byAccount} has every account but the key holders, by hacct. */
  record Result(Outcome outcome, Map<Long, Number> byAccount) {
    int count(State state) {
      return (int) byAccount.values().stream().filter(n -> n.state() == state).count();
    }
  }

  private AccountNumbers() {}

  static boolean isMarker(String name) {
    String clean = MoneyValues.clean(name);
    return clean != null && clean.equalsIgnoreCase(MARKER_NAME);
  }

  /**
   * @param scrambled ACCT.mNum by hacct, every 16-bit unit as Money stores it; an account without a
   *     number is absent
   * @param markerNumber the number the marker account was given ({@link #MARKER_NUMBER})
   */
  static Result decode(List<Accounts.Row> rows, Map<Long, String> scrambled, String markerNumber) {
    boolean marker = false;
    String key = null;
    Map<Long, Number> out = new HashMap<>();
    for (Accounts.Row r : rows) {
      if (Accounts.TWILITE_ROW.equals(MoneyValues.clean(r.name()))) {
        continue;
      }
      String number = scrambled.getOrDefault(r.hacct(), "");
      if (isMarker(r.name())) {
        marker = true;
        if (key == null && !number.isEmpty()) {
          key = number;
        }
      } else {
        out.put(r.hacct(), number.isEmpty() ? Number.NONE : Number.LOCKED);
      }
    }
    if (key == null) {
      return new Result(marker ? Outcome.MARKER_WITHOUT_NUMBER : Outcome.NO_MARKER, out);
    }
    if (key.length() > markerNumber.length()) {
      return new Result(Outcome.MARKER_NUMBER_WRONG, out);
    }
    key = xor(key, markerNumber);
    Map<Long, Number> decoded = new HashMap<>();
    for (Map.Entry<Long, Number> e : out.entrySet()) {
      if (e.getValue().state() == State.NONE) {
        decoded.put(e.getKey(), Number.NONE);
        continue;
      }
      String number = scrambled.get(e.getKey());
      String plain = xor(number, key);
      if (!plausible(plain)) {
        // One that is nonsense means the key is wrong, so the others cannot be trusted either.
        return new Result(Outcome.MARKER_NUMBER_WRONG, out);
      }
      decoded.put(e.getKey(), number.length() > key.length() ? Number.LOCKED : last4(plain));
    }
    return new Result(Outcome.UNLOCKED, decoded);
  }

  private static Number last4(String plain) {
    StringBuilder kept = new StringBuilder();
    plain.chars().filter(Character::isLetterOrDigit).forEach(c -> kept.append((char) c));
    return kept.isEmpty()
        ? Number.NONE
        : new Number(State.DECODED, kept.substring(Math.max(0, kept.length() - KEPT)));
  }

  private static boolean plausible(String plain) {
    return plain
        .chars()
        .allMatch(c -> (c < 0x100 && Character.isLetterOrDigit(c)) || PUNCTUATION.indexOf(c) >= 0);
  }

  /** As long as the shorter of the two. */
  private static String xor(String a, String b) {
    StringBuilder out = new StringBuilder();
    for (int i = 0; i < Math.min(a.length(), b.length()); i++) {
      out.append((char) (a.charAt(i) ^ b.charAt(i)));
    }
    return out.toString();
  }
}
