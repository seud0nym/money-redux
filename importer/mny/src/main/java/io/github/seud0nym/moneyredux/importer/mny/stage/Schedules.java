package io.github.seud0nym.moneyredux.importer.mny.stage;

import io.github.seud0nym.moneyredux.importer.mny.Reason;
import io.github.seud0nym.moneyredux.importer.mny.Step;
import io.github.seud0nym.moneyredux.importer.mny.StepFailure;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * BILL head rows plus their template transactions to staging schedules and schedule splits. Pure.
 *
 * <p>One schedule per head ({@code hbillHead}). A schedule's rows are its head row ({@code hbill ==
 * hbillHead}, {@code iinst} 0) and later rows recording edits; the <b>latest</b> row (highest
 * {@code iinst}) holds the current status, frequency, end markers and template. Rules found on the
 * real file (2026-12-01), matching the real file's 33 bills exactly by frequency:
 *
 * <ul>
 *   <li>frequency from the latest row's {@code frq} and {@code cFrqInst} ({@link ScheduleRules});
 *   <li>next due (segment rule): the row with the greatest {@code iinst} not above the head's
 *       {@code iinstNextUnpaid} carries the date of that occurrence; advance from it by the
 *       remaining occurrences. Matches 32 of the real file's 33 bills (Money records a date change
 *       as a new row from that occurrence on);
 *   <li>ended: {@code cInstMax} set and reached by the head's {@code iinstNextUnpaid} (a later
 *       row's own is out of date), or {@code dtMax} before today. Money ends a deleted bill that
 *       has payments this way;
 *   <li>entered automatically: the latest row's {@code cDaysAutoEnter} is 0 or more, the number of
 *       days before the due date;
 *   <li>active: not ended and next due no more than {@link #OVERDUE_DAYS} days ago (abandoned
 *       schedules are years overdue; live ones are in the future).
 * </ul>
 *
 * Account, payee, amount, memo and category come from the template transaction ({@code lHtrn}, an
 * excluded TRN row); its split children become schedule splits; a TRN_XFER partner gives the
 * transfer account, of the schedule or of the split line it is the partner of (a loan payment's
 * principal).
 */
public final class Schedules {

  /**
   * How far in the past a next due date may be for the schedule to count as active (overdue but
   * live).
   */
  public static final int OVERDUE_DAYS = 90;

  public record Schedule(
      long id,
      Long accountId,
      Long transferAccountId,
      Long payeeId,
      String memo,
      long amountCents,
      String frequency,
      int intervalCount,
      Integer monthDay,
      Integer monthDay2,
      LocalDate startOn,
      LocalDate nextDueOn,
      LocalDate endOn,
      Integer maxOccurrences,
      int occurrencesDone,
      boolean autoEnter,
      int autoEnterDays,
      boolean active,
      Long srcFrq,
      Double srcFrqInst,
      String amountMethod,
      Integer estimateCount,
      Long srcEstInst,
      Long srcCcPmt) {}

  /**
   * @param transferAccountId the account a transfer line's other side is in, or null
   */
  public record Split(
      long scheduleId,
      int splitNo,
      Long categoryId,
      long amountCents,
      String memo,
      Long transferAccountId) {}

  public record Result(
      List<Schedule> schedules,
      List<Split> splits,
      int heads,
      int skipped,
      Tally tally,
      Map<String, Integer> activeByFrequency) {}

  private Schedules() {}

  public static Result transform(
      List<BillProfile.Row> bills,
      List<Transactions.Row> trn,
      List<Transactions.SplitLink> splitLinks,
      List<Transactions.XferLink> xferLinks,
      Set<Long> accountIds,
      Set<Long> payeeIds,
      Set<Long> categoryIds,
      LocalDate today) {
    return transform(
        bills, trn, splitLinks, xferLinks, accountIds, Set.of(), payeeIds, categoryIds, today);
  }

  /** As above; a schedule on a closed account (or transferring to one) is staged but not active. */
  public static Result transform(
      List<BillProfile.Row> bills,
      List<Transactions.Row> trn,
      List<Transactions.SplitLink> splitLinks,
      List<Transactions.XferLink> xferLinks,
      Set<Long> accountIds,
      Set<Long> closedAccountIds,
      Set<Long> payeeIds,
      Set<Long> categoryIds,
      LocalDate today) {
    return transform(
        bills,
        trn,
        splitLinks,
        xferLinks,
        accountIds,
        closedAccountIds,
        payeeIds,
        categoryIds,
        List.of(),
        today);
  }

  /**
   * As above; {@code payments} (bill payments, TRN.hbillHead) give estimated bills their amount.
   */
  public static Result transform(
      List<BillProfile.Row> bills,
      List<Transactions.Row> trn,
      List<Transactions.SplitLink> splitLinks,
      List<Transactions.XferLink> xferLinks,
      Set<Long> accountIds,
      Set<Long> closedAccountIds,
      Set<Long> payeeIds,
      Set<Long> categoryIds,
      List<ScheduleCheck.Payment> payments,
      LocalDate today) {
    return transform(
        bills,
        trn,
        splitLinks,
        xferLinks,
        accountIds,
        closedAccountIds,
        payeeIds,
        categoryIds,
        payments,
        Map.of(),
        today);
  }

  /**
   * As above; {@code cardSpending} (ACCT.amtSpending in cents, by hacct: the Debt Reduction
   * Planner's "Estimated spending") gives a transfer bill whose template holds 0.00 its amount, as
   * Money's bill list shows for a credit card payment with "Pay balance each period".
   */
  public static Result transform(
      List<BillProfile.Row> bills,
      List<Transactions.Row> trn,
      List<Transactions.SplitLink> splitLinks,
      List<Transactions.XferLink> xferLinks,
      Set<Long> accountIds,
      Set<Long> closedAccountIds,
      Set<Long> payeeIds,
      Set<Long> categoryIds,
      List<ScheduleCheck.Payment> payments,
      Map<Long, Long> cardSpending,
      LocalDate today) {
    return transform(
        bills,
        trn,
        splitLinks,
        xferLinks,
        accountIds,
        closedAccountIds,
        payeeIds,
        categoryIds,
        payments,
        cardSpending,
        Map.of(),
        (acct, on) -> 0L,
        today);
  }

  /**
   * As above; {@code loans} and {@code loanBalances} work out a loan payment's principal and
   * interest for its next due date ({@link Loans}), where the template holds a 0.00 interest line.
   */
  public static Result transform(
      List<BillProfile.Row> bills,
      List<Transactions.Row> trn,
      List<Transactions.SplitLink> splitLinks,
      List<Transactions.XferLink> xferLinks,
      Set<Long> accountIds,
      Set<Long> closedAccountIds,
      Set<Long> payeeIds,
      Set<Long> categoryIds,
      List<ScheduleCheck.Payment> payments,
      Map<Long, Long> cardSpending,
      Map<Long, Loans.Loan> loans,
      Loans.Balances loanBalances,
      LocalDate today) {
    return transform(
        bills,
        trn,
        splitLinks,
        xferLinks,
        accountIds,
        closedAccountIds,
        payeeIds,
        categoryIds,
        payments,
        cardSpending,
        loans,
        loanBalances,
        Set.of(),
        today);
  }

  /**
   * As above; {@code cardPaymentTrn} (htrn of TRN rows with {@code fCCPmt} set; null when the file
   * has no such column) marks a credit card payment's template. One whose template holds 0.00 is
   * worked out from the card planner ({@code card_spending}); one with an amount is {@code fixed}
   * (Money lists the template amount).
   *
   * <p>Each schedule's {@code amountMethod}: {@code card_spending} when its amount came from the
   * planner, {@code loan} when its principal and interest were worked out from the loan, {@code
   * average} (Money's average of the last {@code cEstInst} payments) when estimated, {@code
   * card_spending} for a card payment template of 0.00, else {@code fixed}.
   */
  public static Result transform(
      List<BillProfile.Row> bills,
      List<Transactions.Row> trn,
      List<Transactions.SplitLink> splitLinks,
      List<Transactions.XferLink> xferLinks,
      Set<Long> accountIds,
      Set<Long> closedAccountIds,
      Set<Long> payeeIds,
      Set<Long> categoryIds,
      List<ScheduleCheck.Payment> payments,
      Map<Long, Long> cardSpending,
      Map<Long, Loans.Loan> loans,
      Loans.Balances loanBalances,
      Set<Long> cardPaymentTrn,
      LocalDate today) {
    Map<Long, List<ScheduleCheck.Payment>> paidByHead = new HashMap<>();
    payments.forEach(p -> paidByHead.computeIfAbsent(p.head(), k -> new ArrayList<>()).add(p));
    Map<Long, Transactions.Row> trnById = new HashMap<>();
    trn.forEach(r -> trnById.put(r.htrn(), r));
    Map<Long, List<Transactions.SplitLink>> children = new HashMap<>();
    for (Transactions.SplitLink l : splitLinks) {
      children.computeIfAbsent(l.parent(), k -> new ArrayList<>()).add(l);
    }
    Map<Long, Long> partner = new HashMap<>();
    for (Transactions.XferLink x : xferLinks) {
      partner.putIfAbsent(x.from(), x.link());
      partner.putIfAbsent(x.link(), x.from());
    }

    Tally tally = new Tally();
    List<Schedule> out = new ArrayList<>();
    List<Split> splits = new ArrayList<>();
    Map<String, Integer> active = new TreeMap<>();
    Set<Long> seen = new HashSet<>();
    int heads = 0;
    int skipped = 0;
    Map<Long, BillProfile.Row> latestRow = new HashMap<>();
    Map<Long, List<BillProfile.Row>> rowsByHead = new HashMap<>();
    for (BillProfile.Row b : bills) {
      if (b.hbillHead() == null) {
        continue;
      }
      rowsByHead.computeIfAbsent(b.hbillHead(), k -> new ArrayList<>()).add(b);
      BillProfile.Row prev = latestRow.get(b.hbillHead());
      if (prev == null || nz(b.iinst()) > nz(prev.iinst())) {
        latestRow.put(b.hbillHead(), b);
      }
    }
    List<BillProfile.Row> sorted = new ArrayList<>(bills);
    sorted.sort(Comparator.comparingLong(BillProfile.Row::hbill));
    for (BillProfile.Row head : sorted) {
      if (head.hbillHead() == null || head.hbill() != head.hbillHead()) {
        continue;
      }
      heads++;
      if (!seen.add(head.hbill())) {
        throw StepFailure.of(Step.TRANSFORM, Reason.DUPLICATE_ID).id(head.hbill());
      }
      BillProfile.Row b = latestRow.getOrDefault(head.hbill(), head);
      ScheduleRules.Frequency f = ScheduleRules.frequency(b.frq(), b.cFrqInst());
      LocalDate start = MoneyValues.usableDate(head.dt());
      Transactions.Row t = b.lHtrn() == null ? null : trnById.get(b.lHtrn());
      if (t == null && head.lHtrn() != null) {
        t = trnById.get(head.lHtrn());
      }
      Adjustment skip = null;
      if (f == null) {
        skip = Adjustment.SCHEDULE_FREQUENCY_UNSUPPORTED;
      } else if (start == null) {
        skip = Adjustment.SKIPPED_DATE_UNUSABLE;
      } else if (t == null) {
        skip = Adjustment.SCHEDULE_TEMPLATE_MISSING;
      } else if (t.hacct() != null && t.hacct() != -1 && !accountIds.contains(t.hacct())) {
        skip = Adjustment.SKIPPED_ACCOUNT_NOT_STAGED;
      }
      if (skip != null) {
        tally.add(skip);
        skipped++;
        continue;
      }

      // A template with no account is a bill with no "pay from" account chosen (Money's list shows
      // it, e.g. a
      // card payment reminder): staged with no account.
      Long account = t.hacct() == null || t.hacct() == -1 ? null : t.hacct();
      if (account == null) {
        tally.add(Adjustment.SCHEDULE_NO_ACCOUNT);
      }
      long st = b.st() == null ? -1 : b.st();
      // Segment rule (matches 32 of the real file's 33 bills): the row with the greatest iinst not
      // above the head's
      // next unpaid instance holds the date of that occurrence; advance from it by the remaining
      // occurrences.
      List<BillProfile.Row> billRows = rowsByHead.getOrDefault(head.hbill(), List.of(head));
      // Only the head's count is kept up to date: a later row's is not (an estimated bill with 3
      // payments has 1 on its latest row), so a deleted bill would never reach its limit by it.
      long nextUnpaid = nz(head.iinstNextUnpaid());
      LocalDate next = fromSegment(head, billRows, nextUnpaid, f);
      countEdits(billRows, tally);
      LocalDate end = MoneyValues.usableDate(b.dtMax());
      Integer max = nz(b.cInstMax()) > 0 ? (int) nz(b.cInstMax()) : null;
      boolean ended = (max != null && nextUnpaid >= max) || (end != null && end.isBefore(today));
      boolean isActive = !ended && !next.isBefore(today.minusDays(OVERDUE_DAYS));
      if (f.frequency().equals("once")) {
        isActive = !ended && st == 3 && !next.isBefore(today.minusDays(OVERDUE_DAYS));
      }
      if (end != null && end.isBefore(start)) {
        end = null;
        tally.add(Adjustment.SCHEDULE_END_BEFORE_START);
      }

      long amount = expectedCents(t.amt(), head.hbill(), tally);
      long templateCents = amount;
      boolean cardPayment = cardPaymentTrn != null && cardPaymentTrn.contains(t.htrn());
      boolean fromPlanner = false;
      boolean loanWorked = false;
      long est = nz(b.cEstInst()) > 0 ? nz(b.cEstInst()) : nz(head.cEstInst());
      Long estimate =
          estimatedAmount(amount, est, paidByHead.getOrDefault(head.hbill(), List.of()));
      if (estimate != null) {
        amount = estimate;
        tally.add(Adjustment.SCHEDULE_AMOUNT_ESTIMATED);
      }
      Long payee = t.lHpay() != null && payeeIds.contains(t.lHpay()) ? t.lHpay() : null;
      Long transferAccount = null;
      Long p = partner.get(t.htrn());
      if (p != null) {
        Transactions.Row pr = trnById.get(p);
        Long spend =
            amount != 0 || pr == null ? null : cardAmount(cardSpending, t.hacct(), pr.hacct());
        if (spend != null) {
          amount = spend;
          fromPlanner = true;
          tally.add(Adjustment.SCHEDULE_AMOUNT_CARD_SPENDING);
        }
        if (pr != null
            && pr.hacct() != null
            && accountIds.contains(pr.hacct())
            && !pr.hacct().equals(t.hacct())) {
          transferAccount = pr.hacct();
          tally.add(Adjustment.SCHEDULE_TRANSFER);
        } else {
          tally.add(Adjustment.TRANSFER_SIDE_NOT_STAGED);
        }
      }

      if (isActive
          && (closedAccountIds.contains(t.hacct())
              || (transferAccount != null && closedAccountIds.contains(transferAccount)))) {
        isActive = false;
        tally.add(Adjustment.SCHEDULE_ACCOUNT_CLOSED);
      }

      Integer monthDay = null;
      Integer monthDay2 = null;
      if (f.frequency().equals("monthly")) {
        monthDay = start.getDayOfMonth() == start.lengthOfMonth() ? -1 : start.getDayOfMonth();
      } else if (f.frequency().equals("semi_monthly")) {
        int first =
            start.getDayOfMonth() <= 15 ? start.getDayOfMonth() : start.getDayOfMonth() - 15;
        monthDay = first;
        monthDay2 = first == 15 ? -1 : first + 15;
      }

      LocalDate nextDue = next.isBefore(start) ? start : next;

      // Splits: template children in iSplit order, else one split with the template's own category.
      if (transferAccount == null) {
        List<Transactions.SplitLink> kids = children.getOrDefault(t.htrn(), List.of());
        kids = new ArrayList<>(kids);
        kids.sort(
            Comparator.comparingLong(Transactions.SplitLink::iSplit)
                .thenComparingLong(Transactions.SplitLink::child));
        long sum = 0;
        int no = 0;
        List<Long> cents = new ArrayList<>();
        List<Transactions.Row> rows = new ArrayList<>();
        List<Long> transfers = new ArrayList<>();
        int principal = -1;
        Loans.Loan loan = null;
        for (Transactions.SplitLink l : kids) {
          Transactions.Row c = trnById.get(l.child());
          if (c == null) {
            continue;
          }
          Long cp = partner.get(c.htrn());
          Transactions.Row cpr = cp == null ? null : trnById.get(cp);
          Long to = null;
          if (cpr != null
              && cpr.hacct() != null
              && accountIds.contains(cpr.hacct())
              && !cpr.hacct().equals(t.hacct())) {
            to = cpr.hacct();
            tally.add(Adjustment.SCHEDULE_LINE_TRANSFER);
          } else if (cp != null) {
            tally.add(Adjustment.TRANSFER_SIDE_NOT_STAGED);
          }
          if (to != null && loans.containsKey(to) && loan == null) {
            loan = loans.get(to);
            principal = rows.size();
          }
          rows.add(c);
          transfers.add(to);
          cents.add(expectedCents(c.amt(), head.hbill(), tally));
        }
        int interest = -1;
        for (int i = 0; loan != null && i < rows.size(); i++) {
          if (i != principal
              && cents.get(i) == 0
              && loan.interestCategoryId() != null
              && loan.interestCategoryId().equals(rows.get(i).hcat())) {
            interest = i;
          }
        }
        if (loan != null && interest >= 0) {
          List<Long> worked =
              Loans.split(
                  cents,
                  principal,
                  interest,
                  loan,
                  loanBalances.before(loan.accountId(), nextDue),
                  f.frequency(),
                  f.intervalCount());
          if (worked == null) {
            tally.add(Adjustment.LOAN_SPLIT_UNSUPPORTED);
          } else {
            cents = worked;
            loanWorked = true;
            tally.add(Adjustment.LOAN_INTEREST_COMPUTED);
          }
        }
        for (int i = 0; i < rows.size(); i++) {
          Transactions.Row c = rows.get(i);
          splits.add(
              new Split(
                  head.hbill(),
                  no++,
                  category(c.hcat(), categoryIds),
                  cents.get(i),
                  c.memo(),
                  transfers.get(i)));
          sum += cents.get(i);
        }
        if (no == 0) {
          splits.add(
              new Split(head.hbill(), 0, category(t.hcat(), categoryIds), amount, null, null));
        } else if (sum != amount) {
          splits.add(new Split(head.hbill(), no, null, amount - sum, null, null));
          tally.add(Adjustment.SPLIT_REMAINDER_ADDED);
        }
      }

      // Null: the user enters it. Money holds -1 for that, else how many days before the due date
      // it
      // enters the bill, 0 on the date itself.
      Integer autoEnterDays =
          b.cDaysAutoEnter() == null || b.cDaysAutoEnter() < 0
              ? null
              : Math.toIntExact(b.cDaysAutoEnter());

      String method;
      Integer estimateCount = null;
      if (fromPlanner) {
        method = "card_spending";
      } else if (loanWorked) {
        method = "loan";
      } else if (estimate != null) { // averaged here from payments (template 0.00)
        method = "average";
        estimateCount = (int) est;
      } else if (nz(b.cEstInst()) > 0) { // the latest row holds the current setting
        method = "average";
        estimateCount = (int) nz(b.cEstInst());
      } else if (cardPayment && templateCents == 0) {
        method = "card_spending";
      } else {
        method = "fixed";
      }
      out.add(
          new Schedule(
              head.hbill(),
              account,
              transferAccount,
              payee,
              t.memo(),
              amount,
              f.frequency(),
              f.intervalCount(),
              monthDay,
              monthDay2,
              start,
              nextDue,
              end,
              max,
              (int) Math.max(0, nextUnpaid),
              autoEnterDays != null,
              autoEnterDays == null ? 0 : autoEnterDays,
              isActive,
              b.frq(),
              b.cFrqInst(),
              method,
              estimateCount,
              b.cEstInst(),
              cardPaymentTrn == null ? null : cardPayment ? 1L : 0L));
      if (isActive) {
        active.merge(f.frequency() + "x" + f.intervalCount(), 1, Integer::sum);
      }
    }
    return new Result(out, splits, heads, skipped, tally, active);
  }

  /**
   * The date a schedule's rule gives occurrence {@code iinst} (0 the first), by the segment rule:
   * of the schedule's rows with a usable date and an {@code iinst} not above it, the one with the
   * greatest {@code iinst} carries the date of its own occurrence; advance from it by the rest.
   * Money records a payment's occurrence as this number (TRN.iinst), not as a date. Null when
   * {@code iinst} is negative, no row starts on or before it, or that row's frequency is
   * unsupported.
   */
  public static LocalDate occurrenceOn(List<BillProfile.Row> rowsOfSchedule, long iinst) {
    if (iinst < 0) {
      return null;
    }
    List<BillProfile.Row> rows = new ArrayList<>();
    for (BillProfile.Row r : rowsOfSchedule) {
      if (r.iinst() != null && r.iinst() >= 0) {
        rows.add(r);
      }
    }
    try {
      return fromSegment(null, rows, iinst, null, MAX_ADVANCE);
    } catch (java.time.DateTimeException e) {
      return null;
    }
  }

  /**
   * Most occurrences {@link #occurrenceOn} advances from its segment row: beyond it (a corrupt
   * TRN.iinst), the date is unknown rather than slow to work out or out of the calendar. A date
   * after year 9999 is unknown too.
   */
  static final long MAX_ADVANCE = 100_000;

  /**
   * Segment rule from {@code seg} (null: none yet) or a later row; {@code fallback} stands in for
   * an unsupported frequency on the segment row.
   */
  private static LocalDate fromSegment(
      BillProfile.Row seg,
      List<BillProfile.Row> rows,
      long iinst,
      ScheduleRules.Frequency fallback) {
    return fromSegment(seg, rows, iinst, fallback, Long.MAX_VALUE);
  }

  /** As above; null when more than {@code maxAdvance} occurrences past the segment row. */
  private static LocalDate fromSegment(
      BillProfile.Row seg,
      List<BillProfile.Row> rows,
      long iinst,
      ScheduleRules.Frequency fallback,
      long maxAdvance) {
    for (BillProfile.Row r : rows) {
      if (nz(r.iinst()) <= iinst
          && (seg == null || nz(r.iinst()) >= nz(seg.iinst()))
          && MoneyValues.usableDate(r.dt()) != null) {
        seg = r;
      }
    }
    if (seg == null) {
      return null;
    }
    ScheduleRules.Frequency f = ScheduleRules.frequency(seg.frq(), seg.cFrqInst());
    if (f == null) {
      f = fallback;
    }
    if (f == null || iinst - nz(seg.iinst()) > maxAdvance) {
      return null;
    }
    LocalDate on =
        ScheduleRules.advance(
            MoneyValues.usableDate(seg.dt()), f, (int) Math.max(0, iinst - nz(seg.iinst())));
    // Staging dates are YYYY-MM-DD: a year beyond 9999 is not one (only a corrupt ordinal gets
    // there).
    return maxAdvance != Long.MAX_VALUE && on.getYear() > 9999 ? null : on;
  }

  /**
   * Counts a schedule's later rows (iinst above 0), each an edit from that occurrence on or of that
   * occurrence alone (not yet told apart, so none is staged as an exception): on the date the
   * series gives it, or moved. A schedule with a skipped occurrence recorded is counted once.
   */
  private static void countEdits(List<BillProfile.Row> rows, Tally tally) {
    boolean skip = false;
    for (BillProfile.Row r : rows) {
      if (r.iinstLastSkipped() != null && r.iinstLastSkipped() >= 0) {
        skip = true;
      }
      if (r.iinst() == null || r.iinst() <= 0) {
        continue;
      }
      List<BillProfile.Row> before = new ArrayList<>();
      for (BillProfile.Row o : rows) {
        if (o.iinst() != null && o.iinst() >= 0 && o.iinst() < r.iinst()) {
          before.add(o);
        }
      }
      LocalDate onRule = occurrenceOn(before, r.iinst());
      LocalDate own = MoneyValues.usableDate(r.dt());
      tally.add(
          own != null && own.equals(onRule)
              ? Adjustment.SCHEDULE_EDIT_ON_RULE
              : Adjustment.SCHEDULE_EDIT_MOVED);
    }
    if (skip) {
      tally.add(Adjustment.SCHEDULE_SKIP_RECORDED);
    }
  }

  /**
   * Amount of a transfer bill whose template holds 0.00, from the card account's planner "Estimated
   * spending": negative when the template's partner is the card (paying it), positive when the
   * template sits on the card. Null when neither account has one.
   */
  static Long cardAmount(Map<Long, Long> cardSpending, Long ownAccount, Long partnerAccount) {
    Long toCard = partnerAccount == null ? null : cardSpending.get(partnerAccount);
    if (toCard != null && toCard != 0) {
      return -Math.abs(toCard);
    }
    Long fromCard = ownAccount == null ? null : cardSpending.get(ownAccount);
    if (fromCard != null && fromCard != 0) {
      return Math.abs(fromCard);
    }
    return null;
  }

  /**
   * Money's estimated amount for a bill whose template holds none: the average of its last {@code
   * est} payments, half-even to cents. Null when the template has an amount, the bill is not
   * estimated, or it has no payments. (Matches the one such bill in the real file's list; the other
   * 32 use their template amount.)
   */
  static Long estimatedAmount(long templateCents, long est, List<ScheduleCheck.Payment> payments) {
    if (templateCents != 0 || est <= 0 || payments.isEmpty()) {
      return null;
    }
    List<ScheduleCheck.Payment> ps = new ArrayList<>(payments);
    ps.sort(
        Comparator.comparing(ScheduleCheck.Payment::date)
            .thenComparingLong(ScheduleCheck.Payment::htrn));
    List<ScheduleCheck.Payment> last = ps.subList(Math.max(0, ps.size() - (int) est), ps.size());
    long sum = 0;
    for (ScheduleCheck.Payment p : last) {
      sum += p.cents();
    }
    return java.math.BigDecimal.valueOf(sum)
        .divide(java.math.BigDecimal.valueOf(last.size()), 0, java.math.RoundingMode.HALF_EVEN)
        .longValueExact();
  }

  /**
   * A schedule amount in cents. Money can set a bill's amount to an estimate (the average of recent
   * payments), which may have fractional cents; those are rounded half-even and counted.
   * Unparseable amounts still stop the run.
   */
  static long expectedCents(String amt, long hbill, Tally tally) {
    if (amt == null) {
      return 0;
    }
    try {
      return MoneyValues.cents(amt);
    } catch (ArithmeticException e) {
      tally.add(Adjustment.SCHEDULE_AMOUNT_ROUNDED);
      return new java.math.BigDecimal(amt)
          .movePointRight(2)
          .setScale(0, java.math.RoundingMode.HALF_EVEN)
          .longValueExact();
    } catch (NumberFormatException e) {
      throw StepFailure.of(Step.TRANSFORM, Reason.AMOUNT_NOT_WHOLE_CENTS).id(hbill);
    }
  }

  private static Long category(Long hcat, Set<Long> categoryIds) {
    return hcat != null && categoryIds.contains(hcat) ? hcat : null;
  }

  private static long nz(Long v) {
    return v == null ? -1 : v;
  }
}
