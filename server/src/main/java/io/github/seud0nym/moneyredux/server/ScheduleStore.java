package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT;
import static io.github.seud0nym.moneyredux.server.db.Tables.CATEGORY;
import static io.github.seud0nym.moneyredux.server.db.Tables.LOAN;
import static io.github.seud0nym.moneyredux.server.db.Tables.LOAN_RATE;
import static io.github.seud0nym.moneyredux.server.db.Tables.PAYEE;
import static io.github.seud0nym.moneyredux.server.db.Tables.SCHEDULE;
import static io.github.seud0nym.moneyredux.server.db.Tables.SCHEDULE_EXCEPTION;
import static io.github.seud0nym.moneyredux.server.db.Tables.SCHEDULE_SPLIT;
import static io.github.seud0nym.moneyredux.server.db.Tables.STATEMENT;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN_SPLIT;

import io.github.seud0nym.moneyredux.server.db.tables.Account;
import io.github.seud0nym.moneyredux.server.db.tables.Category;
import io.github.seud0nym.moneyredux.server.db.tables.Txn;
import io.github.seud0nym.moneyredux.server.db.tables.TxnSplit;
import io.github.seud0nym.moneyredux.server.schedule.Frequency;
import io.github.seud0nym.moneyredux.server.schedule.Occurrences;
import io.github.seud0nym.moneyredux.server.schedule.Recurrence;
import java.math.BigInteger;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.Record;
import org.jooq.impl.DSL;

/**
 * Reads schedules with their lines, exceptions and loans, ready for {@link Occurrences}. Shared by
 * the bills and forecast endpoints, and by the Money import's checks (the next bill it reads must
 * be staging's).
 */
public final class ScheduleStore {

  /** The most days before its due date that a bill is entered automatically, as in Money. */
  public static final int MAX_AUTO_ENTER_DAYS = 31;

  /** The {@code account.payment_rule} of a card paid its statement balance. */
  public static final String STATEMENT_BALANCE = "statement_balance";

  /**
   * How long after a statement its minimum is still the one to pay: a payment due later is for the
   * next statement, whose minimum is not known (docs/schema-design.md, D20).
   */
  private static final int MINIMUM_DAYS = 31;

  private ScheduleStore() {}

  /**
   * One split line with what the API shows of it. {@code id} and {@code uid} are null for the
   * single uncategorised line of a schedule with no stored lines.
   */
  public record LineInfo(
      Long id,
      String uid,
      long lineNo,
      long amountCents,
      Long categoryId,
      String categoryUid,
      List<String> categoryPath,
      Long transferAccountId,
      String transferAccountUid,
      String transferAccountName,
      String transferCurrency,
      String loanPart,
      String memo) {}

  /** A schedule as read, with the plan its occurrences come from. */
  public record Loaded(
      long id,
      String uid,
      boolean active,
      Long accountId,
      String accountUid,
      String accountName,
      String currency,
      Long payeeId,
      String payeeUid,
      String payeeName,
      String memo,
      String number,
      String amountMethod,
      String frequency,
      long intervalCount,
      boolean autoEnter,
      long autoEnterDays,
      List<LineInfo> lines,
      Occurrences.Plan plan) {

    private Loaded withPlan(Occurrences.Plan other) {
      return new Loaded(
          id,
          uid,
          active,
          accountId,
          accountUid,
          accountName,
          currency,
          payeeId,
          payeeUid,
          payeeName,
          memo,
          number,
          amountMethod,
          frequency,
          intervalCount,
          autoEnter,
          autoEnterDays,
          lines,
          other);
    }
  }

  /** Every schedule that is active and has a next date, in id order. */
  public static List<Loaded> active(DSLContext dsl) {
    return read(dsl, SCHEDULE.IS_ACTIVE.eq(1L).and(SCHEDULE.NEXT_DUE_ON.isNotNull()));
  }

  /** The schedule with this uid, active or not; null when there is none. */
  static Loaded byUid(DSLContext dsl, String uid) {
    List<Loaded> found = read(dsl, SCHEDULE.UID.eq(uid));
    if (found.isEmpty()) {
      return null;
    }
    Loaded alone = found.get(0);
    if (alone.plan().minimums().isEmpty()) {
      return alone;
    }
    // It pays a card's statement minimum unless another bill pays the card first, which only
    // reading them all tells. It is active: an ended schedule has no occurrences.
    return active(dsl).stream().filter(l -> l.id() == alone.id()).findFirst().orElseThrow();
  }

  private static List<Loaded> read(DSLContext dsl, Condition which) {
    List<? extends Record> heads =
        dsl.select(
                SCHEDULE.ID,
                SCHEDULE.UID,
                SCHEDULE.IS_ACTIVE,
                SCHEDULE.ACCOUNT_ID,
                ACCOUNT.UID,
                ACCOUNT.NAME,
                ACCOUNT.CURRENCY_CODE,
                SCHEDULE.PAYEE_ID,
                PAYEE.UID,
                PAYEE.NAME,
                SCHEDULE.MEMO,
                SCHEDULE.NUMBER,
                SCHEDULE.AMOUNT_CENTS,
                SCHEDULE.AMOUNT_METHOD,
                SCHEDULE.FREQUENCY,
                SCHEDULE.INTERVAL_COUNT,
                SCHEDULE.MONTH_DAY,
                SCHEDULE.MONTH_DAY_2,
                SCHEDULE.START_ON,
                SCHEDULE.NEXT_DUE_ON,
                SCHEDULE.END_ON,
                SCHEDULE.MAX_OCCURRENCES,
                SCHEDULE.OCCURRENCES_DONE,
                SCHEDULE.AUTO_ENTER,
                SCHEDULE.AUTO_ENTER_DAYS)
            .from(SCHEDULE)
            .leftJoin(ACCOUNT)
            .on(ACCOUNT.ID.eq(SCHEDULE.ACCOUNT_ID))
            .leftJoin(PAYEE)
            .on(PAYEE.ID.eq(SCHEDULE.PAYEE_ID))
            .where(which)
            .orderBy(SCHEDULE.ID)
            .fetch();
    if (heads.isEmpty()) {
      return List.of();
    }
    List<Long> ids = heads.stream().map(r -> r.get(SCHEDULE.ID)).toList();
    Map<Long, List<LineInfo>> lines = lines(dsl, ids);
    Map<Long, Map<LocalDate, Occurrences.Change>> changes = changes(dsl, ids);
    Map<Long, Occurrences.Loan> loans = loans(dsl, lines);
    Map<Long, Set<LocalDate>> entered = enteredDates(dsl, which);
    Map<Long, Integer> cards = statementBalanceCards(dsl);
    Map<Long, StatementMinimum> minimums = statementMinimums(dsl);
    Set<Long> paidCards = new HashSet<>(cards.keySet());
    paidCards.addAll(minimums.keySet());

    List<Loaded> out = new ArrayList<>(heads.size());
    List<List<CardLine>> cardLines = new ArrayList<>(heads.size());
    for (Record r : heads) {
      long id = r.get(SCHEDULE.ID);
      List<LineInfo> stored = lines.getOrDefault(id, List.of());
      long amount = r.get(SCHEDULE.AMOUNT_CENTS);
      Frequency frequency = Frequency.of(r.get(SCHEDULE.FREQUENCY));
      Recurrence rule =
          new Recurrence(
              frequency,
              ruleInterval(frequency, r.get(SCHEDULE.INTERVAL_COUNT)),
              toInt(r.get(SCHEDULE.MONTH_DAY)),
              toInt(r.get(SCHEDULE.MONTH_DAY_2)),
              LocalDate.parse(r.get(SCHEDULE.START_ON)));
      Occurrences.Loan loan = null;
      for (LineInfo l : stored) {
        if (Occurrences.PRINCIPAL.equals(l.loanPart()) && l.transferAccountId() != null) {
          loan = loans.get(l.transferAccountId());
          if (loan != null) {
            break;
          }
        }
      }
      boolean active = r.get(SCHEDULE.IS_ACTIVE) == 1L;
      String next = r.get(SCHEDULE.NEXT_DUE_ON);
      String currency = r.get(ACCOUNT.CURRENCY_CODE);
      // Only a bill that can be entered moves money: one from an account, every transfer to
      // another account in that account's currency (entry refuses the whole bill otherwise).
      Long ownAccount = r.get(SCHEDULE.ACCOUNT_ID);
      boolean enterable = enterable(ownAccount, currency, stored);
      List<CardLine> pays =
          enterable && loan == null ? cardLines(ownAccount, stored, paidCards) : List.of();
      cardLines.add(pays);
      Occurrences.Plan plan =
          new Occurrences.Plan(
              rule,
              active && next != null ? LocalDate.parse(next) : null,
              date(r.get(SCHEDULE.END_ON)),
              r.get(SCHEDULE.MAX_OCCURRENCES),
              r.get(SCHEDULE.OCCURRENCES_DONE),
              amount,
              stored.stream()
                  .map(
                      l ->
                          new Occurrences.Line(
                              l.amountCents(),
                              l.transferAccountId(),
                              l.loanPart(),
                              enterable && l.transferAccountId() != null))
                  .toList(),
              changes.getOrDefault(id, Map.of()),
              loan,
              entered.getOrDefault(id, Set.of()),
              ownAccount,
              pays.stream()
                  .filter(c -> cards.containsKey(c.accountId()))
                  .map(
                      c ->
                          new Occurrences.CardPayment(
                              c.accountId(), cards.get(c.accountId()), c.line(), c.fromCard()))
                  .toList(),
              List.of());
      List<LineInfo> shown =
          stored.isEmpty()
              ? List.of(
                  new LineInfo(
                      null, null, 0, amount, null, null, List.of(), null, null, null, null, null,
                      null))
              : stored;
      out.add(
          new Loaded(
              id,
              r.get(SCHEDULE.UID),
              active,
              r.get(SCHEDULE.ACCOUNT_ID),
              r.get(ACCOUNT.UID),
              r.get(ACCOUNT.NAME),
              r.get(ACCOUNT.CURRENCY_CODE),
              r.get(SCHEDULE.PAYEE_ID),
              r.get(PAYEE.UID),
              r.get(PAYEE.NAME),
              r.get(SCHEDULE.MEMO),
              r.get(SCHEDULE.NUMBER),
              r.get(SCHEDULE.AMOUNT_METHOD),
              r.get(SCHEDULE.FREQUENCY),
              r.get(SCHEDULE.INTERVAL_COUNT),
              r.get(SCHEDULE.AUTO_ENTER) == 1L,
              r.get(SCHEDULE.AUTO_ENTER_DAYS),
              shown,
              plan));
    }
    minimums.forEach((card, minimum) -> payMinimum(dsl, card, minimum, out, cardLines));
    return out;
  }

  private static boolean enterable(Long ownAccount, String currency, List<LineInfo> lines) {
    return currency != null
        && lines.stream()
            .allMatch(
                l ->
                    l.transferAccountId() == null
                        || (!l.transferAccountId().equals(ownAccount)
                            && currency.equals(l.transferCurrency())));
  }

  /**
   * The index of the line with which a schedule pays {@code card}, by the rule for which bills pay
   * a card (docs/schema-design.md, D20), whatever the card's payment rule; -1 when it does not.
   */
  static int payingLine(Loaded s, long card) {
    if (s.plan().loan() != null || !enterable(s.plan().accountId(), s.currency(), s.lines())) {
      return -1;
    }
    List<CardLine> pays = cardLines(s.plan().accountId(), s.lines(), Set.of(card));
    return pays.isEmpty() ? -1 : pays.get(0).line();
  }

  /**
   * What has been paid to a card after a day, as a statement's minimum counts it ({@link
   * #paymentsSince}).
   */
  static BigInteger paidSince(DSLContext dsl, long card, LocalDate after) {
    BigInteger paid = BigInteger.ZERO;
    for (BookedPayment b : paymentsSince(dsl, card, after)) {
      paid = paid.add(BigInteger.valueOf(b.amountCents()));
    }
    return paid;
  }

  /** A line of a schedule that pays a card; {@code fromCard}: the schedule is the card's own. */
  private record CardLine(long accountId, int line, boolean fromCard) {}

  /** The minimum payment on a card's latest finished statement. */
  private record StatementMinimum(LocalDate statementOn, long amountCents) {}

  /**
   * The minimum on the latest finished statement of every open card that is not paid its statement
   * balance, by account id. A card whose latest one gives no minimum is left out.
   */
  private static Map<Long, StatementMinimum> statementMinimums(DSLContext dsl) {
    Map<Long, StatementMinimum> out = new HashMap<>();
    dsl.select(STATEMENT.ACCOUNT_ID, STATEMENT.STATEMENT_ON, STATEMENT.MINIMUM_PAYMENT_CENTS)
        .from(STATEMENT)
        .join(ACCOUNT)
        .on(ACCOUNT.ID.eq(STATEMENT.ACCOUNT_ID))
        .where(ACCOUNT.KIND.eq("credit_card"))
        .and(ACCOUNT.CLOSED_ON.isNull())
        .and(ACCOUNT.PAYMENT_RULE.isNull().or(ACCOUNT.PAYMENT_RULE.ne(STATEMENT_BALANCE)))
        .and(STATEMENT.STATUS.eq("done"))
        .orderBy(STATEMENT.STATEMENT_ON)
        .fetch()
        .forEach(
            r -> {
              // In date order, so the latest is what stays.
              if (r.value3() == null) {
                out.remove(r.value1());
              } else {
                out.put(r.value1(), new StatementMinimum(LocalDate.parse(r.value2()), r.value3()));
              }
            });
    return out;
  }

  /**
   * Gives the first payment of a card after its statement the statement's minimum, less the
   * payments booked since, never below zero (docs/schema-design.md, D20). First by due date, then
   * in the order of {@code schedules}, which is id order; nothing changes when a payment before it
   * has been entered, as that one was the first.
   */
  private static void payMinimum(
      DSLContext dsl,
      long card,
      StatementMinimum minimum,
      List<Loaded> schedules,
      List<List<CardLine>> cardLines) {
    LocalDate from = minimum.statementOn();
    LocalDate until = from.plusDays(MINIMUM_DAYS);
    int first = -1;
    CardLine line = null;
    Occurrences.Occurrence payment = null;
    for (int i = 0; i < schedules.size(); i++) {
      for (CardLine c : cardLines.get(i)) {
        if (c.accountId() != card) {
          continue;
        }
        Occurrences.Occurrence o =
            Occurrences.firstPayment(schedules.get(i).plan(), c.line(), c.fromCard(), from, until);
        if (o != null && (payment == null || o.dueOn().isBefore(payment.dueOn()))) {
          first = i;
          line = c;
          payment = o;
        }
      }
    }
    if (payment == null) {
      return;
    }
    Loaded schedule = schedules.get(first);
    BigInteger left = BigInteger.valueOf(minimum.amountCents());
    for (BookedPayment b : paymentsSince(dsl, card, from)) {
      if (b.isBefore(payment.dueOn(), schedule.id()) && b.dueOn().isAfter(from)) {
        return;
      }
      if (!b.postedOn().isAfter(until)) {
        left = left.subtract(BigInteger.valueOf(b.amountCents()));
      }
    }
    long pays = left.max(BigInteger.ZERO).longValueExact();
    schedules.set(
        first,
        schedule.withPlan(
            schedule
                .plan()
                .withMinimum(
                    new Occurrences.Minimum(
                        payment.occurrenceOn(), line.line(), line.fromCard() ? pays : -pays))));
  }

  /**
   * A booked payment of a card.
   *
   * @param dueOn when the bill it was entered from was due, or null when it is from no bill
   */
  private record BookedPayment(
      LocalDate postedOn, long amountCents, Long scheduleId, LocalDate dueOn) {

    /** It was entered from a bill that comes before the one given. */
    boolean isBefore(LocalDate due, long schedule) {
      return dueOn != null
          && (dueOn.isBefore(due) || (dueOn.equals(due) && scheduleId <= schedule));
    }
  }

  /**
   * What has been paid to a card after a day: transfers and uncategorised amounts that do not take
   * money out of it. A credit with a category is a refund, which does not pay a minimum. The bill a
   * payment was entered from is read from either side of the transfer: editing the paying side can
   * replace the card's transaction with one that names no bill.
   */
  private static List<BookedPayment> paymentsSince(DSLContext dsl, long card, LocalDate after) {
    TxnSplit otherSplit = TXN_SPLIT.as("other_split");
    Txn other = TXN.as("other");
    Field<Long> amount = DSL.coalesce(TXN_SPLIT.AMOUNT_CENTS, TXN.AMOUNT_CENTS);
    Field<Long> bill = DSL.coalesce(TXN.SCHEDULE_ID, other.SCHEDULE_ID);
    Field<String> occurrenceOn =
        DSL.coalesce(TXN.SCHEDULE_OCCURRENCE_ON, other.SCHEDULE_OCCURRENCE_ON);
    Field<String> dueOn = DSL.coalesce(SCHEDULE_EXCEPTION.MOVED_TO_ON, occurrenceOn);
    return dsl.select(TXN.POSTED_ON, amount, bill, dueOn, TXN_SPLIT.TRANSFER_SPLIT_ID)
        .from(TXN)
        .leftJoin(TXN_SPLIT)
        .on(TXN_SPLIT.TXN_ID.eq(TXN.ID))
        .leftJoin(otherSplit)
        .on(otherSplit.ID.eq(TXN_SPLIT.TRANSFER_SPLIT_ID))
        .leftJoin(other)
        .on(other.ID.eq(otherSplit.TXN_ID))
        .leftJoin(SCHEDULE_EXCEPTION)
        .on(SCHEDULE_EXCEPTION.SCHEDULE_ID.eq(bill))
        .and(SCHEDULE_EXCEPTION.OCCURRENCE_ON.eq(occurrenceOn))
        .where(TXN.ACCOUNT_ID.eq(card))
        .and(TXN.IS_VOID.eq(0L))
        .and(TXN.POSTED_ON.gt(after.toString()))
        .and(TXN_SPLIT.CATEGORY_ID.isNull())
        .and(amount.ge(0L))
        .fetch(
            r ->
                new BookedPayment(
                    LocalDate.parse(r.value1()),
                    r.value2(),
                    r.value3(),
                    r.value3() == null || r.value5() == null ? null : date(r.value4())));
  }

  /**
   * The statement day of every open card that is paid its statement balance ({@code payment_rule}),
   * by account id.
   */
  static Map<Long, Integer> statementBalanceCards(DSLContext dsl) {
    return dsl.select(ACCOUNT.ID, ACCOUNT.STATEMENT_DAY)
        .from(ACCOUNT)
        .where(ACCOUNT.PAYMENT_RULE.eq(STATEMENT_BALANCE))
        .and(ACCOUNT.CLOSED_ON.isNull())
        .fetchMap(r -> r.get(ACCOUNT.ID), r -> toInt(r.get(ACCOUNT.STATEMENT_DAY)));
  }

  /**
   * The lines of an enterable schedule that pay one of {@code cards} (docs/schema-design.md, D20):
   * for each card with exactly one line, that line, if it does not take money out of the card; else
   * the schedule's own card, when its one line is a transfer from another account that does not
   * take money out of the card.
   */
  private static List<CardLine> cardLines(Long ownAccount, List<LineInfo> lines, Set<Long> cards) {
    List<CardLine> out = new ArrayList<>();
    for (int i = 0; i < lines.size(); i++) {
      LineInfo l = lines.get(i);
      Long to = l.transferAccountId();
      if (to != null
          && cards.contains(to)
          && l.amountCents() <= 0
          && lines.stream().filter(o -> to.equals(o.transferAccountId())).count() == 1) {
        out.add(new CardLine(to, i, false));
      }
    }
    if (out.isEmpty()
        && cards.contains(ownAccount)
        && lines.size() == 1
        && lines.get(0).transferAccountId() != null
        && lines.get(0).amountCents() >= 0) {
      out.add(new CardLine(ownAccount, 0, true));
    }
    return out;
  }

  private static Map<Long, Set<LocalDate>> enteredDates(DSLContext dsl, Condition schedules) {
    Map<Long, Set<LocalDate>> entered = new HashMap<>();
    dsl.selectDistinct(TXN.SCHEDULE_ID, TXN.SCHEDULE_OCCURRENCE_ON)
        .from(SCHEDULE)
        .join(TXN)
        .on(TXN.SCHEDULE_ID.eq(SCHEDULE.ID))
        .and(TXN.SCHEDULE_OCCURRENCE_ON.ge(SCHEDULE.NEXT_DUE_ON))
        .where(schedules)
        .fetch()
        .forEach(
            r ->
                entered
                    .computeIfAbsent(r.value1(), id -> new HashSet<>())
                    .add(LocalDate.parse(r.value2())));
    return entered;
  }

  private static Map<Long, List<LineInfo>> lines(DSLContext dsl, List<Long> scheduleIds) {
    Category c0 = CATEGORY.as("c0");
    Category c1 = CATEGORY.as("c1");
    Category c2 = CATEGORY.as("c2");
    Account to = ACCOUNT.as("to_account");
    Map<Long, List<LineInfo>> out = new HashMap<>();
    dsl.select(
            SCHEDULE_SPLIT.ID,
            SCHEDULE_SPLIT.UID,
            SCHEDULE_SPLIT.SCHEDULE_ID,
            SCHEDULE_SPLIT.LINE_NO,
            SCHEDULE_SPLIT.AMOUNT_CENTS,
            SCHEDULE_SPLIT.CATEGORY_ID,
            SCHEDULE_SPLIT.TRANSFER_ACCOUNT_ID,
            SCHEDULE_SPLIT.LOAN_PART,
            SCHEDULE_SPLIT.MEMO,
            c0.UID,
            c0.NAME,
            c1.NAME,
            c2.NAME,
            to.UID,
            to.NAME,
            to.CURRENCY_CODE)
        .from(SCHEDULE_SPLIT)
        .leftJoin(c0)
        .on(c0.ID.eq(SCHEDULE_SPLIT.CATEGORY_ID))
        .leftJoin(c1)
        .on(c1.ID.eq(c0.PARENT_ID))
        .leftJoin(c2)
        .on(c2.ID.eq(c1.PARENT_ID))
        .leftJoin(to)
        .on(to.ID.eq(SCHEDULE_SPLIT.TRANSFER_ACCOUNT_ID))
        .where(SCHEDULE_SPLIT.SCHEDULE_ID.in(scheduleIds))
        .orderBy(SCHEDULE_SPLIT.SCHEDULE_ID, SCHEDULE_SPLIT.LINE_NO)
        .fetch()
        .forEach(
            r -> {
              String categoryUid = r.get(c0.UID);
              List<String> path =
                  categoryUid == null
                      ? List.of()
                      : Stream.of(r.get(c2.NAME), r.get(c1.NAME), r.get(c0.NAME))
                          .filter(Objects::nonNull)
                          .toList();
              out.computeIfAbsent(r.get(SCHEDULE_SPLIT.SCHEDULE_ID), k -> new ArrayList<>())
                  .add(
                      new LineInfo(
                          r.get(SCHEDULE_SPLIT.ID),
                          r.get(SCHEDULE_SPLIT.UID),
                          r.get(SCHEDULE_SPLIT.LINE_NO),
                          r.get(SCHEDULE_SPLIT.AMOUNT_CENTS),
                          r.get(SCHEDULE_SPLIT.CATEGORY_ID),
                          categoryUid,
                          path,
                          r.get(SCHEDULE_SPLIT.TRANSFER_ACCOUNT_ID),
                          r.get(to.UID),
                          r.get(to.NAME),
                          r.get(to.CURRENCY_CODE),
                          r.get(SCHEDULE_SPLIT.LOAN_PART),
                          r.get(SCHEDULE_SPLIT.MEMO)));
            });
    return out;
  }

  private static Map<Long, Map<LocalDate, Occurrences.Change>> changes(
      DSLContext dsl, List<Long> scheduleIds) {
    Map<Long, Map<LocalDate, Occurrences.Change>> out = new HashMap<>();
    dsl.select(
            SCHEDULE_EXCEPTION.SCHEDULE_ID,
            SCHEDULE_EXCEPTION.OCCURRENCE_ON,
            SCHEDULE_EXCEPTION.ACTION,
            SCHEDULE_EXCEPTION.MOVED_TO_ON,
            SCHEDULE_EXCEPTION.AMOUNT_CENTS)
        .from(SCHEDULE_EXCEPTION)
        .where(SCHEDULE_EXCEPTION.SCHEDULE_ID.in(scheduleIds))
        .fetch()
        .forEach(
            r ->
                out.computeIfAbsent(r.get(SCHEDULE_EXCEPTION.SCHEDULE_ID), k -> new HashMap<>())
                    .put(
                        LocalDate.parse(r.get(SCHEDULE_EXCEPTION.OCCURRENCE_ON)),
                        new Occurrences.Change(
                            "skip".equals(r.get(SCHEDULE_EXCEPTION.ACTION)),
                            date(r.get(SCHEDULE_EXCEPTION.MOVED_TO_ON)),
                            r.get(SCHEDULE_EXCEPTION.AMOUNT_CENTS))));
    return out;
  }

  /** The loans that principal lines transfer to, by loan account id. */
  private static Map<Long, Occurrences.Loan> loans(
      DSLContext dsl, Map<Long, List<LineInfo>> lines) {
    Set<Long> accountIds = new HashSet<>();
    lines.values().stream()
        .flatMap(List::stream)
        .filter(l -> Occurrences.PRINCIPAL.equals(l.loanPart()) && l.transferAccountId() != null)
        .forEach(l -> accountIds.add(l.transferAccountId()));
    Map<Long, Occurrences.Loan> out = new HashMap<>();
    if (accountIds.isEmpty()) {
      return out;
    }
    Map<Long, NavigableMap<LocalDate, Long>> rates = new HashMap<>();
    dsl.select(LOAN_RATE.ACCOUNT_ID, LOAN_RATE.EFFECTIVE_ON, LOAN_RATE.ANNUAL_RATE_E6)
        .from(LOAN_RATE)
        .where(LOAN_RATE.ACCOUNT_ID.in(accountIds))
        .fetch()
        .forEach(
            r ->
                rates
                    .computeIfAbsent(r.get(LOAN_RATE.ACCOUNT_ID), k -> new TreeMap<>())
                    .put(
                        LocalDate.parse(r.get(LOAN_RATE.EFFECTIVE_ON)),
                        r.get(LOAN_RATE.ANNUAL_RATE_E6)));
    dsl.select(LOAN.ACCOUNT_ID, LOAN.INTEREST_RULE)
        .from(LOAN)
        .where(LOAN.ACCOUNT_ID.in(accountIds))
        .fetch()
        .forEach(
            r -> {
              long accountId = r.get(LOAN.ACCOUNT_ID);
              out.put(
                  accountId,
                  new Occurrences.Loan(
                      accountId,
                      "manual".equals(r.get(LOAN.INTEREST_RULE)),
                      rates.getOrDefault(accountId, new TreeMap<>())));
            });
    return out;
  }

  /** The sum of an account's non-void transactions dated before {@code on}. */
  static long balanceBefore(DSLContext dsl, long accountId, LocalDate on) {
    return dsl.select(DSL.coalesce(DSL.sum(TXN.AMOUNT_CENTS).coerce(Long.class), 0L))
        .from(TXN)
        .where(TXN.ACCOUNT_ID.eq(accountId))
        .and(TXN.IS_VOID.eq(0L))
        .and(TXN.POSTED_ON.lt(on.toString()))
        .fetchSingle()
        .value1();
  }

  /** The plans of the given schedules, in the same order. */
  static List<Occurrences.Plan> plans(List<Loaded> schedules) {
    return schedules.stream().map(Loaded::plan).toList();
  }

  /** Booked balances and movements read in the given (transaction's) context. */
  public static Occurrences.BookedBalance booked(DSLContext dsl) {
    return new Occurrences.BookedBalance() {
      @Override
      public long before(long accountId, LocalDate on) {
        return balanceBefore(dsl, accountId, on);
      }

      @Override
      public List<Occurrences.Movement> from(long accountId, LocalDate on) {
        return dsl.select(TXN.POSTED_ON, TXN.AMOUNT_CENTS)
            .from(TXN)
            .where(TXN.ACCOUNT_ID.eq(accountId))
            .and(TXN.IS_VOID.eq(0L))
            .and(TXN.POSTED_ON.ge(on.toString()))
            .fetch(r -> new Occurrences.Movement(LocalDate.parse(r.value1()), r.value2()));
      }
    };
  }

  /**
   * The interval the rule steps by: as stored, except for a one-off schedule, which never steps, so
   * its stored interval is not read.
   */
  static long ruleInterval(Frequency frequency, long stored) {
    return frequency == Frequency.ONCE ? 1 : stored;
  }

  private static LocalDate date(String v) {
    return v == null ? null : LocalDate.parse(v);
  }

  private static Integer toInt(Long v) {
    return v == null ? null : Math.toIntExact(v);
  }
}
