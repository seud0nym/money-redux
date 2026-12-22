package io.github.seud0nym.moneyredux.importer.mny.stage;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * How each credit card is paid (ACCT.cpm) and the day its statement closes, from the statement it
 * was last balanced against (ACCT.dtOpenRec, dtEndRec); see docs/money-notes.md. Pure: no I/O, no
 * logging.
 */
public final class CardPayments {

  /** {@code statement_day} of a card whose statement closes on the last day of every month. */
  static final int LAST_DAY = -1;

  /** One ACCT row; the columns are null when the file does not have them. */
  public record Row(long hacct, Long cpm, String dtOpenRec, String dtEndRec) {}

  /**
   * One account's staged values. All but {@code srcCpm} are null unless it is a credit card.
   *
   * @param paidInFull null when Money's code is absent or not known
   * @param statementDay 1 to 31 or {@link #LAST_DAY}; null when the card was never balanced
   * @param lastStatementOn the end date {@code statementDay} comes from
   */
  public record Card(
      Boolean paidInFull, Integer statementDay, LocalDate lastStatementOn, Long srcCpm) {}

  /** The credit cards holding one raw code. */
  public record CodeCount(int cards, int withSpending, int withStatementDay) {}

  /**
   * @param cards per staged account id
   * @param byCode per raw ACCT.cpm of the credit cards (-1 for null)
   */
  public record Result(Map<Long, Card> cards, Map<Long, CodeCount> byCode, Tally tally) {}

  private CardPayments() {}

  /**
   * @param spending the planner's estimated spending per hacct (ACCT.amtSpending), only to count
   */
  public static Result transform(
      List<Row> rows, List<Accounts.Account> accounts, Map<Long, Long> spending) {
    Map<Long, Row> byId = new HashMap<>();
    rows.forEach(r -> byId.put(r.hacct(), r));
    Map<Long, Card> out = new HashMap<>();
    Map<Long, CodeCount> byCode = new TreeMap<>();
    Tally tally = new Tally();
    for (Accounts.Account a : accounts) {
      Row r = byId.get(a.id());
      if (r == null) {
        continue;
      }
      if (a.kind() != AccountKind.CREDIT_CARD) {
        out.put(a.id(), new Card(null, null, null, r.cpm()));
        continue;
      }
      Boolean paidInFull = null;
      if (r.cpm() != null) {
        if (r.cpm() == 0 || r.cpm() == 1) {
          paidInFull = r.cpm() == 1;
        } else {
          tally.add(Adjustment.CARD_PAYMENT_CODE_UNKNOWN);
        }
      }
      LocalDate end = MoneyValues.usableDate(r.dtEndRec());
      Integer day = end == null ? null : closingDay(MoneyValues.usableDate(r.dtOpenRec()), end);
      if (Boolean.TRUE.equals(paidInFull) && day == null) {
        tally.add(Adjustment.CARD_STATEMENT_DAY_UNKNOWN);
      }
      out.put(a.id(), new Card(paidInFull, day, end, r.cpm()));
      byCode.merge(
          r.cpm() == null ? -1 : r.cpm(),
          new CodeCount(1, spending.containsKey(a.id()) ? 1 : 0, day == null ? 0 : 1),
          (x, y) ->
              new CodeCount(
                  x.cards() + y.cards(),
                  x.withSpending() + y.withSpending(),
                  x.withStatementDay() + y.withStatementDay()));
    }
    return new Result(out, byCode, tally);
  }

  /**
   * The day a statement ending on {@code end} closes each month. The last day of a month is
   * ambiguous (28 February: the 28th, or the end of the month?), so the start decides: Money starts
   * a statement the day after the one before it, so one that starts on the 1st runs to the end of
   * the month. Without a start, the end of the month is the likelier.
   */
  private static int closingDay(LocalDate start, LocalDate end) {
    boolean monthEnd =
        end.getDayOfMonth() == end.lengthOfMonth() && (start == null || start.getDayOfMonth() == 1);
    return monthEnd ? LAST_DAY : end.getDayOfMonth();
  }
}
