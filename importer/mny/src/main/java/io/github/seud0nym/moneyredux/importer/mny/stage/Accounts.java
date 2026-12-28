package io.github.seud0nym.moneyredux.importer.mny.stage;

import io.github.seud0nym.moneyredux.importer.mny.Reason;
import io.github.seud0nym.moneyredux.importer.mny.Step;
import io.github.seud0nym.moneyredux.importer.mny.StepFailure;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** ACCT rows to staging accounts. Pure: no I/O, no logging. */
public final class Accounts {

  /** Name of an old special ACCT row that holds a key, not an account (see docs/money-notes.md). */
  static final String TWILITE_ROW = "_Twilite";

  /** One ACCT row, as read from the raw archive. */
  public record Row(
      long hacct,
      String name,
      Long at,
      String dtOpen,
      String amtOpen,
      boolean closed,
      Long hacctRel,
      Long hfi,
      boolean favourite,
      String amtLimit,
      String comment) {}

  /** First and last usable transaction dates of one account. */
  public record TxnSpan(LocalDate first, LocalDate last) {}

  /**
   * One staging account, plus what was adjusted on the way (for the private report). {@code notes}
   * are those adjustments; {@code comment} is the account's own comment (ACCT.mComment).
   */
  public record Account(
      long id,
      String name,
      AccountKind kind,
      long srcType,
      LocalDate openedOn,
      LocalDate closedOn,
      long openingCents,
      Long relatedId,
      List<Adjustment> notes,
      Long institutionId,
      boolean favourite,
      Long creditLimitCents,
      Long srcLimitCents,
      String comment) {}

  public record Result(
      List<Account> accounts,
      int sourceRows,
      int skipped,
      Tally tally,
      Map<Long, Integer> countByType,
      Map<Long, Integer> unknownTypes) {}

  private Accounts() {}

  /**
   * @param spans usable transaction span per hacct (accounts without transactions are absent)
   * @param fileStart earliest usable transaction date in the file, or null if there are none
   * @param runDate last-resort open date
   * @param institutionIds the staged institutions (FI.hfi)
   */
  public static Result transform(
      List<Row> rows,
      Map<Long, TxnSpan> spans,
      LocalDate fileStart,
      LocalDate runDate,
      Set<Long> institutionIds) {
    List<Row> sorted = new ArrayList<>(rows);
    sorted.sort(Comparator.comparingLong(Row::hacct));
    Tally tally = new Tally();
    Map<Long, Integer> byType = new TreeMap<>();
    Map<Long, Integer> unknown = new TreeMap<>();
    Names names = new Names();
    Set<Long> seen = new HashSet<>();
    List<Row> kept = new ArrayList<>();
    int skipped = 0;

    for (Row r : sorted) {
      if (!seen.add(r.hacct())) {
        throw StepFailure.of(Step.TRANSFORM, Reason.DUPLICATE_ID).id(r.hacct());
      }
      if (TWILITE_ROW.equals(MoneyValues.clean(r.name())) || AccountNumbers.isMarker(r.name())) {
        tally.add(Adjustment.SKIPPED_SPECIAL_ROW);
        skipped++;
        continue;
      }
      long code = r.at() == null ? -1 : r.at();
      if (AccountKind.fromMoneyType(code) == null) {
        unknown.merge(code, 1, Integer::sum);
      } else {
        byType.merge(code, 1, Integer::sum);
      }
      kept.add(r);
    }

    Set<Long> keptIds = new HashSet<>();
    for (Row r : kept) {
      keptIds.add(r.hacct());
    }

    List<Account> out = new ArrayList<>(kept.size());
    for (Row r : kept) {
      List<Adjustment> notes = new ArrayList<>();
      long code = r.at() == null ? -1 : r.at();
      AccountKind kind = AccountKind.fromMoneyType(code);

      String name = MoneyValues.clean(r.name());
      if (name == null) {
        name = "Account " + r.hacct();
        notes.add(Adjustment.NAME_MISSING);
      } else if (!name.equals(r.name())) {
        notes.add(Adjustment.NAME_TRIMMED);
      }
      boolean[] renamed = new boolean[1];
      name = names.claim(name, renamed);
      if (renamed[0]) {
        notes.add(Adjustment.NAME_DUPLICATE_RENAMED);
      }

      TxnSpan span = spans.get(r.hacct());
      LocalDate opened = MoneyValues.usableDate(r.dtOpen());
      if (opened == null) {
        if (span != null) {
          opened = span.first();
          notes.add(Adjustment.OPEN_DATE_FROM_FIRST_TXN);
        } else if (fileStart != null) {
          opened = fileStart;
          notes.add(Adjustment.OPEN_DATE_FROM_FILE_START);
        } else {
          opened = runDate;
          notes.add(Adjustment.OPEN_DATE_FROM_RUN_DATE);
        }
      } else if (span != null && opened.isAfter(span.first())) {
        opened = span.first();
        notes.add(Adjustment.OPEN_DATE_MOVED_TO_FIRST_TXN);
      }

      LocalDate closed = null;
      if (r.closed()) {
        closed = span != null ? span.last() : opened;
        notes.add(Adjustment.CLOSED_ON_FROM_LAST_TXN);
      }

      long cents = 0;
      if (r.amtOpen() == null) {
        notes.add(Adjustment.OPENING_BALANCE_NULL);
      } else {
        try {
          cents = MoneyValues.cents(r.amtOpen());
        } catch (ArithmeticException | NumberFormatException e) {
          throw StepFailure.of(Step.TRANSFORM, Reason.AMOUNT_NOT_WHOLE_CENTS).id(r.hacct());
        }
      }

      Long related = null;
      if (r.hacctRel() != null && r.hacctRel() != -1) {
        if (r.hacctRel() != r.hacct() && keptIds.contains(r.hacctRel())) {
          related = r.hacctRel();
        } else {
          notes.add(Adjustment.RELATED_DANGLING);
        }
      }

      Long institution = null;
      if (r.hfi() != null && r.hfi() != -1) {
        if (institutionIds.contains(r.hfi())) {
          institution = r.hfi();
        } else {
          notes.add(Adjustment.INSTITUTION_DANGLING);
        }
      }

      Long srcLimit = null;
      Long creditLimit = null;
      if (r.amtLimit() != null) {
        try {
          srcLimit = MoneyValues.cents(r.amtLimit());
        } catch (ArithmeticException | NumberFormatException e) {
          throw StepFailure.of(Step.TRANSFORM, Reason.AMOUNT_NOT_WHOLE_CENTS).id(r.hacct());
        }
        if (kind == AccountKind.CREDIT_CARD) {
          // Money stores a card's limit negative: -5000.0000 is a 5,000.00 limit.
          if (srcLimit <= 0) {
            creditLimit = Math.negateExact(srcLimit);
          } else {
            notes.add(Adjustment.CREDIT_LIMIT_POSITIVE_IN_MONEY);
          }
        } else if (srcLimit != 0) {
          notes.add(Adjustment.LIMIT_NOT_CREDIT_CARD);
        }
      }

      notes.forEach(tally::add);
      out.add(
          new Account(
              r.hacct(),
              name,
              kind,
              code,
              opened,
              closed,
              cents,
              related,
              List.copyOf(notes),
              institution,
              r.favourite(),
              creditLimit,
              srcLimit,
              r.comment()));
    }
    return new Result(out, rows.size(), skipped, tally, byType, unknown);
  }
}
