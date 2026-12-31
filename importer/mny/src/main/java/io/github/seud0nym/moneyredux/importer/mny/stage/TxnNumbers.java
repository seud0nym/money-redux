package io.github.seud0nym.moneyredux.importer.mny.stage;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A transaction's number as Money shows it, from {@code TRN.szId}: a marker character, then the
 * number ({@code docs/money-notes.md}). Pure.
 */
final class TxnNumbers {

  /** Marker {@code 0}: digits only, padded with spaces on the left to 12 characters. */
  private static final Pattern DIGITS = Pattern.compile("0(?=.{12}$) *([0-9]+)");

  /**
   * Marker {@code 1}: any other text, as typed. Text of digits only is not one: it would be stored
   * under marker 0, and could be a number with no marker, whose first digit must not go.
   */
  private static final Pattern TEXT = Pattern.compile("1(?! *[0-9]*$)(.+)");

  private TxnNumbers() {}

  /**
   * The number as Money shows it, or null for none. A form not understood is kept as it is, but for
   * the spaces around it, and counted.
   */
  static String shown(String szId, Tally tally) {
    String kept = MoneyValues.clean(szId);
    if (kept == null) {
      return null;
    }
    Matcher digits = DIGITS.matcher(szId);
    if (digits.matches()) {
      return digits.group(1);
    }
    Matcher text = TEXT.matcher(szId);
    if (text.matches()) {
      return MoneyValues.clean(text.group(1));
    }
    tally.add(Adjustment.TXN_NUMBER_FORM_UNKNOWN);
    return kept;
  }
}
