package io.github.seud0nym.moneyredux.importer.mny.stage;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Unscrambles account numbers (ACCT.mNum) with the marker account the user adds in Money
 * (docs/schema-design.md, D11a). Money XORs each UTF-16 unit of a number with a key that all of a
 * file's accounts share, so the one number that is known gives the key (docs/money-notes.md). Pure:
 * no I/O, no logging. Neither a number, a part of one nor the key may be logged; {@link Stager}
 * stages the last four characters, and the full number only when it is asked to.
 */
public final class AccountNumbers {

  /** The marker account's name in Money. It is not an account, so it is never staged. */
  public static final String MARKER_NAME = "_MoneyRedux";

  /**
   * The number the user gives the marker account: 40 digits, the most Money keeps, so it covers
   * every other account's number.
   */
  public static final String MARKER_NUMBER = "0123456789012345678901234567890123456789";

  /**
   * What a digit turns into when unscrambled with a wrong digit in the key, if not into another
   * digit.
   */
  private static final String KEY_SYMBOLS = ":;<=>?";

  private static final int KEPT = 4;

  /** What became of the file's account numbers as a whole. */
  public enum Outcome {
    /** No marker account in the file. */
    NO_MARKER,
    /** The marker account has no number, so there is no key. */
    MARKER_WITHOUT_NUMBER,
    /** The marker's number is not the one given: half the numbers or more turn to nonsense. */
    MARKER_NUMBER_WRONG,
    UNLOCKED
  }

  /** What is known of one account's number. */
  public enum State {
    /** Money has no number for the account. */
    NONE,
    DECODED,
    /** Money has a number, but it could not be read (up to its end). */
    LOCKED;

    String sql() {
      return name().toLowerCase(Locale.ROOT);
    }
  }

  /**
   * @param last4 the number's last four letters and digits (fewer if it has fewer), when decoded
   * @param full the whole number as Money shows it, with its dashes and spaces, when decoded
   */
  record Number(State state, String last4, String full) {
    static final Number NONE = new Number(State.NONE, null, null);
    static final Number LOCKED = new Number(State.LOCKED, null, null);

    @Override
    public String toString() {
      return "Number[]"; // never in a log or an error, even by accident
    }
  }

  /**
   * Why numbers were not read, though there is a key: counts, to tell the causes apart from a log.
   *
   * @param tooLong longer than the marker's number
   * @param keySymbols with one of {@link #KEY_SYMBOLS}, as a wrong key gives
   * @param notLatin with a character outside Latin-1, as another way of scrambling would give
   */
  record Unread(int tooLong, int keySymbols, int notLatin) {
    static final Unread NONE = new Unread(0, 0, 0);
  }

  /** {@code byAccount} has every account but the key holders, by hacct. */
  record Result(Outcome outcome, Map<Long, Number> byAccount, Unread unread) {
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
      return new Result(
          marker ? Outcome.MARKER_WITHOUT_NUMBER : Outcome.NO_MARKER, out, Unread.NONE);
    }
    if (key.length() > markerNumber.length()) {
      return new Result(Outcome.MARKER_NUMBER_WRONG, out, Unread.NONE);
    }
    key = xor(key, markerNumber);
    Map<Long, Number> decoded = new HashMap<>();
    int scrambledNumbers = 0;
    int tooLong = 0;
    int keySymbols = 0;
    int notLatin = 0;
    for (Map.Entry<Long, Number> e : out.entrySet()) {
      if (e.getValue().state() == State.NONE) {
        decoded.put(e.getKey(), Number.NONE);
        continue;
      }
      scrambledNumbers++;
      String number = scrambled.get(e.getKey());
      String plain = xor(number, key);
      Number read = Number.LOCKED;
      if (plain.chars().anyMatch(c -> c > 0xFF)) {
        notLatin++;
      } else if (plain.chars().anyMatch(c -> KEY_SYMBOLS.indexOf(c) >= 0)) {
        keySymbols++;
      } else if (number.length() > key.length()) {
        tooLong++;
      } else {
        read = decoded(plain);
      }
      decoded.put(e.getKey(), read);
    }
    Unread unread = new Unread(tooLong, keySymbols, notLatin);
    // One number of nonsense is that number's own oddity. With a wrong key most are nonsense, and
    // those that are not cannot be trusted either.
    int nonsense = keySymbols + notLatin;
    return nonsense > 0 && nonsense * 2 >= scrambledNumbers
        ? new Result(Outcome.MARKER_NUMBER_WRONG, out, unread)
        : new Result(Outcome.UNLOCKED, decoded, unread);
  }

  private static Number decoded(String plain) {
    StringBuilder kept = new StringBuilder();
    plain.chars().filter(Character::isLetterOrDigit).forEach(c -> kept.append((char) c));
    if (kept.isEmpty()) {
      return Number.NONE;
    }
    StringBuilder full = new StringBuilder();
    plain.chars().filter(c -> !Character.isISOControl(c)).forEach(c -> full.append((char) c));
    return new Number(
        State.DECODED, kept.substring(Math.max(0, kept.length() - KEPT)), full.toString().strip());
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
