package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.db.Tables.ACCOUNT;
import static io.github.seud0nym.moneyredux.server.db.Tables.BOOK;
import static io.github.seud0nym.moneyredux.server.db.Tables.CATEGORY;
import static io.github.seud0nym.moneyredux.server.db.Tables.DELETED_ROW;
import static io.github.seud0nym.moneyredux.server.db.Tables.PAYEE;
import static io.github.seud0nym.moneyredux.server.db.Tables.SCHEDULE;
import static io.github.seud0nym.moneyredux.server.db.Tables.SCHEDULE_EXCEPTION;
import static io.github.seud0nym.moneyredux.server.db.Tables.SCHEDULE_SPLIT;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN;

import io.github.seud0nym.moneyredux.server.book.Uid;
import io.github.seud0nym.moneyredux.server.db.tables.records.ScheduleExceptionRecord;
import io.github.seud0nym.moneyredux.server.db.tables.records.ScheduleRecord;
import io.github.seud0nym.moneyredux.server.db.tables.records.ScheduleSplitRecord;
import io.github.seud0nym.moneyredux.server.schedule.Frequency;
import io.github.seud0nym.moneyredux.server.schedule.Occurrences;
import io.github.seud0nym.moneyredux.server.schedule.Recurrence;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.Record;
import org.jooq.UpdatableRecord;
import org.jooq.impl.DSL;

/**
 * Creates, edits, ends and deletes schedules, and changes one occurrence, inside the caller's
 * database transaction: every method either completes or throws, and every check comes before the
 * first write but one (an edit's changed amounts are checked against the lines as written, and the
 * caller's rollback undoes the write), so a refused request writes nothing. Rules:
 * docs/schema-design.md, section 3.6 and D6; the shape and the rules that need no book are {@link
 * ScheduleInputParser}'s.
 *
 * <p>Concurrency is optimistic, as for transactions ({@link TxnStore}). A schedule's version is a
 * digest of its row, its lines and its exceptions ({@link #version}), so it moves whenever any of
 * them changes, whoever writes it (entering or skipping a bill, a re-import), with no column of its
 * own and without stamping the schedule row when only a line or an exception changes. A write names
 * the version its editor read, and a different one is refused ({@link ErrorCode#STALE}) before
 * anything is written. A write that changes nothing moves nothing.
 *
 * <p>A schedule's methods {@code card_spending} and {@code loan} are worked out from other data
 * (Money's planner spending, the loan's terms), so they are only kept as imported: a schedule may
 * keep them or switch to {@code fixed} or {@code average}, never take them. A line's loan part is
 * kept with the line while its category and transfer account are unchanged.
 */
final class ScheduleWriter {

  /** Versions fit in a JavaScript number, so a web client compares them exactly. */
  static final long VERSION_MASK = (1L << 53) - 1;

  private final DSLContext dsl;

  ScheduleWriter(DSLContext dsl) {
    this.dsl = dsl;
  }

  /** A request line checked against the book. */
  private record Line(
      ScheduleSplitRecord kept,
      long amount,
      Long categoryId,
      Long transferAccountId,
      String loanPart,
      String memo) {}

  // ---- reads -----------------------------------------------------------------------------------

  ScheduleDetail get(String uid) {
    return detail(schedule(uid));
  }

  // ---- writes ----------------------------------------------------------------------------------

  ScheduleDetail create(ScheduleInput in) {
    lockForWrite();
    Long accountId = payFrom(in);
    Long payeeId = payeeId(in.payeeUid());
    List<Line> lines = resolve(in, accountId, Map.of());
    if (ScheduleInputParser.CARD_SPENDING.equals(in.amountMethod())
        || ScheduleInputParser.LOAN.equals(in.amountMethod())) {
      throw methodNotAllowed();
    }
    if (in.uid() != null) {
      ScheduleRecord existing = dsl.fetchOne(SCHEDULE, SCHEDULE.UID.eq(in.uid()));
      if (existing != null) {
        return replay(existing, in, accountId, payeeId, lines);
      }
      if (dsl.fetchExists(
          DELETED_ROW,
          DELETED_ROW.TABLE_NAME.eq(SCHEDULE.getName()).and(DELETED_ROW.ROW_KEY.eq(in.uid())))) {
        throw conflict(ErrorCode.UID_IN_USE);
      }
    }
    Recurrence rule = rule(in);
    LocalDate start = LocalDate.parse(in.startOn());
    LocalDate next =
        in.nextDueOn() != null ? LocalDate.parse(in.nextDueOn()) : rule.firstOnOrAfter(start);
    requireOccurrence(next, in, 0);
    if (in.newPayeeName() != null) {
      payeeId = newPayee(in.newPayeeName());
    }

    ScheduleRecord s = dsl.newRecord(SCHEDULE);
    s.setUid(in.uid() != null ? in.uid() : Uid.next());
    fields(s, in, accountId, payeeId, next);
    s.setOccurrencesDone(0L);
    s.setIsActive(1L);
    s.insert();
    writeLines(s.getId(), List.of(), lines);
    return detail(s);
  }

  /**
   * The answer to a create whose uid the schedule {@code s} already has: {@code s} itself when the
   * request would write it as it is, so nothing is made twice, else {@link ErrorCode#UID_IN_USE}.
   * Writes nothing.
   */
  private ScheduleDetail replay(
      ScheduleRecord s, ScheduleInput in, Long accountId, Long payeeId, List<Line> lines) {
    LocalDate next =
        in.nextDueOn() != null
            ? LocalDate.parse(in.nextDueOn())
            : rule(in).firstOnOrAfter(LocalDate.parse(in.startOn()));
    // Sets the record in memory only: a column the request would change is then marked touched.
    // A new payee has no uid to compare: the schedule's own must have its name (the first request
    // made it).
    boolean samePayee = true;
    if (in.newPayeeName() != null) {
      payeeId = s.getPayeeId();
      samePayee = payeeId != null && in.newPayeeName().equals(payeeName(payeeId));
    }
    fields(s, in, accountId, payeeId, next);
    List<ScheduleSplitRecord> old = linesOf(s.getId());
    boolean same =
        samePayee
            && !s.touched()
            && s.getIsActive() == 1L
            && s.getOccurrencesDone() == 0L
            && old.size() == lines.size();
    for (int i = 0; same && i < old.size(); i++) {
      ScheduleSplitRecord o = old.get(i);
      Line l = lines.get(i);
      same =
          o.getAmountCents() == l.amount()
              && Objects.equals(o.getCategoryId(), l.categoryId())
              && Objects.equals(o.getTransferAccountId(), l.transferAccountId())
              && Objects.equals(o.getMemo(), l.memo());
    }
    if (!same) {
      throw conflict(ErrorCode.UID_IN_USE);
    }
    return detail(s);
  }

  /**
   * Replaces the schedule's fields and lines, if it is still at the version given and has not
   * ended. Exceptions the new rule no longer reaches (on or after the next date, not one of its
   * dates) are deleted; those before the next date are kept.
   */
  ScheduleDetail update(String uid, long version, ScheduleInput in) {
    lockForWrite();
    ScheduleRecord s = schedule(uid);
    requireVersion(s, version);
    requireActive(s);
    Long accountId = payFrom(in);
    Long payeeId = payeeId(in.payeeUid());
    List<ScheduleSplitRecord> old = linesOf(s.getId());
    Map<String, ScheduleSplitRecord> oldByUid = new HashMap<>();
    old.forEach(l -> oldByUid.put(l.getUid(), l));
    List<Line> lines = resolve(in, accountId, oldByUid);
    String method = in.amountMethod();
    if ((ScheduleInputParser.CARD_SPENDING.equals(method)
            || ScheduleInputParser.LOAN.equals(method))
        && !method.equals(s.getAmountMethod())) {
      throw methodNotAllowed();
    }
    if (ScheduleInputParser.LOAN.equals(method)
        && lines.stream().noneMatch(l -> Occurrences.PRINCIPAL.equals(l.loanPart()))) {
      throw methodNotAllowed();
    }
    Recurrence rule = rule(in);
    LocalDate next;
    if (in.nextDueOn() != null) {
      next = LocalDate.parse(in.nextDueOn());
      if (dsl.fetchExists(
          TXN, TXN.SCHEDULE_ID.eq(s.getId()).and(TXN.SCHEDULE_OCCURRENCE_ON.eq(in.nextDueOn())))) {
        throw RequestBody.badRequest("nextDueOn");
      }
    } else if (sameRule(s, in)) {
      next = date(s.getNextDueOn());
    } else {
      LocalDate stored = date(s.getNextDueOn());
      next = rule.firstOnOrAfter(stored != null ? stored : LocalDate.parse(in.startOn()));
    }
    requireOccurrence(next, in, s.getOccurrencesDone());
    if (in.newPayeeName() != null) {
      payeeId = newPayee(in.newPayeeName());
    }

    fields(s, in, accountId, payeeId, next);
    if (s.touched()) {
      s.update();
    }
    writeLines(s.getId(), old, lines);
    dropUnreachableExceptions(s, rule, next, in);
    requireEnterableChanges(s.getUid());
    return detail(s);
  }

  /** Ends the schedule: inactive, with no next date, kept with its lines and history. */
  ScheduleDetail end(String uid, long version) {
    lockForWrite();
    ScheduleRecord s = schedule(uid);
    requireVersion(s, version);
    requireActive(s);
    s.setIsActive(0L);
    s.setNextDueOn(null);
    s.update();
    return detail(s);
  }

  /** Deletes the schedule with its lines and exceptions, if no transaction was entered from it. */
  void delete(String uid, long version) {
    lockForWrite();
    ScheduleRecord s = schedule(uid);
    requireVersion(s, version);
    if (hasEntries(s.getId())) {
      throw conflict(ErrorCode.SCHEDULE_HAS_ENTRIES);
    }
    dsl.deleteFrom(SCHEDULE).where(SCHEDULE.ID.eq(s.getId())).execute();
  }

  /**
   * Skips or changes one coming occurrence: {@code occurrenceOn} must be one of the schedule's rule
   * dates from its next date, within its end date and maximum. Replaces any change already made to
   * it.
   */
  ScheduleDetail putException(
      String uid, long version, LocalDate occurrenceOn, ScheduleExceptionInput in) {
    lockForWrite();
    ScheduleRecord s = schedule(uid);
    requireVersion(s, version);
    requireActive(s);
    ScheduleStore.Loaded loaded = ScheduleStore.byUid(dsl, uid);
    Occurrences.Plan plan = loaded.plan();
    if (!isRuleDate(plan, occurrenceOn)) {
      throw new ApiException(400, ErrorCode.NOT_AN_OCCURRENCE, Map.of("field", "occurrenceOn"));
    }
    boolean skip = ScheduleInputParser.SKIP.equals(in.action());
    LocalDate movedTo = date(in.movedToOn());
    if (in.amountCents() != null) {
      // The lines must take the new amount, or the occurrence could never be entered.
      Map<LocalDate, Occurrences.Change> changes = new HashMap<>(plan.changes());
      changes.put(occurrenceOn, new Occurrences.Change(false, movedTo, in.amountCents()));
      Occurrences.Plan changed = plan.withChanges(changes);
      Occurrences.Occurrence o =
          Occurrences.entry(changed, occurrenceOn, ScheduleStore.booked(dsl), LocalDate.MIN);
      if (o == null || !o.linesMatch()) {
        throw new ApiException(400, ErrorCode.SPLITS_DO_NOT_SUM, Map.of("field", "amountCents"));
      }
      for (int i = 0; i < plan.lines().size(); i++) {
        if (plan.lines().get(i).transferAccountId() != null
            && o.lineAmounts().get(i) == Long.MIN_VALUE) {
          throw RequestBody.badRequest("amountCents");
        }
      }
    }
    // Plain statements: the table is WITHOUT ROWID, which a record's insert cannot read back.
    String action = in.action();
    String moved = skip ? null : in.movedToOn();
    Long amount = skip ? null : in.amountCents();
    ScheduleExceptionRecord e =
        dsl.fetchOne(
            SCHEDULE_EXCEPTION,
            SCHEDULE_EXCEPTION
                .SCHEDULE_ID
                .eq(s.getId())
                .and(SCHEDULE_EXCEPTION.OCCURRENCE_ON.eq(occurrenceOn.toString())));
    if (e == null) {
      dsl.insertInto(SCHEDULE_EXCEPTION)
          .set(SCHEDULE_EXCEPTION.SCHEDULE_ID, s.getId())
          .set(SCHEDULE_EXCEPTION.OCCURRENCE_ON, occurrenceOn.toString())
          .set(SCHEDULE_EXCEPTION.ACTION, action)
          .set(SCHEDULE_EXCEPTION.MOVED_TO_ON, moved)
          .set(SCHEDULE_EXCEPTION.AMOUNT_CENTS, amount)
          .execute();
    } else if (!action.equals(e.getAction())
        || !Objects.equals(moved, e.getMovedToOn())
        || !Objects.equals(amount, e.getAmountCents())) {
      dsl.update(SCHEDULE_EXCEPTION)
          .set(SCHEDULE_EXCEPTION.ACTION, action)
          .set(SCHEDULE_EXCEPTION.MOVED_TO_ON, moved)
          .set(SCHEDULE_EXCEPTION.AMOUNT_CENTS, amount)
          .where(SCHEDULE_EXCEPTION.SCHEDULE_ID.eq(s.getId()))
          .and(SCHEDULE_EXCEPTION.OCCURRENCE_ON.eq(occurrenceOn.toString()))
          .execute();
    }
    return detail(s);
  }

  /**
   * Removes the change made to one occurrence that is still to come. A date before the next due
   * date, or one already entered, is history: removing its change would bring nothing back.
   */
  ScheduleDetail deleteException(String uid, long version, LocalDate occurrenceOn) {
    lockForWrite();
    ScheduleRecord s = schedule(uid);
    requireVersion(s, version);
    requireActive(s);
    int deleted =
        dsl.deleteFrom(SCHEDULE_EXCEPTION)
            .where(SCHEDULE_EXCEPTION.SCHEDULE_ID.eq(s.getId()))
            .and(SCHEDULE_EXCEPTION.OCCURRENCE_ON.eq(occurrenceOn.toString()))
            .execute();
    if (deleted == 0) {
      throw notFound();
    }
    // Thrown after the delete, so a date with no change stays a 404; the transaction rolls back.
    if (occurrenceOn.isBefore(date(s.getNextDueOn()))
        || dsl.fetchExists(
            TXN,
            TXN.SCHEDULE_ID
                .eq(s.getId())
                .and(TXN.SCHEDULE_OCCURRENCE_ON.eq(occurrenceOn.toString())))) {
      throw new ApiException(
          409, ErrorCode.SCHEDULE_OCCURRENCE_PASSED, Map.of("field", "occurrenceOn"));
    }
    return detail(s);
  }

  // ---- version ---------------------------------------------------------------------------------

  /**
   * The schedule's version: the first 53 bits of a SHA-256 digest of every column of its row, its
   * lines and its exceptions, the row times included. Any change to any of them, by any writer,
   * gives another version (a collision is a 1 in 2^53 chance); a write that changes nothing keeps
   * it. It only says whether anything changed, to a client that may read the rows anyway; but it is
   * a digest of data values, so it is never logged (docs/privacy-and-logging.md).
   */
  static long version(DSLContext dsl, long scheduleId) {
    MessageDigest md = sha256();
    digest(md, 's', dsl.selectFrom(SCHEDULE).where(SCHEDULE.ID.eq(scheduleId)).fetchSingle());
    for (Record r :
        dsl.selectFrom(SCHEDULE_SPLIT)
            .where(SCHEDULE_SPLIT.SCHEDULE_ID.eq(scheduleId))
            .orderBy(SCHEDULE_SPLIT.ID)
            .fetch()) {
      digest(md, 'l', r);
    }
    for (Record r :
        dsl.selectFrom(SCHEDULE_EXCEPTION)
            .where(SCHEDULE_EXCEPTION.SCHEDULE_ID.eq(scheduleId))
            .orderBy(SCHEDULE_EXCEPTION.OCCURRENCE_ON)
            .fetch()) {
      digest(md, 'e', r);
    }
    return version(md);
  }

  /** The first 53 bits of the digest. */
  static long version(MessageDigest md) {
    byte[] h = md.digest();
    long v = 0;
    for (int i = 0; i < Long.BYTES; i++) {
      v = (v << 8) | (h[i] & 0xff);
    }
    return v & VERSION_MASK;
  }

  static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is missing", e);
    }
  }

  /** Feeds one row to the digest, each value with its length, so no two rows read the same. */
  static void digest(MessageDigest md, char table, Record r) {
    digestValues(md, table, r.intoArray());
  }

  /** As {@link #digest}, for values that are not a whole row. */
  static void digestValues(MessageDigest md, char table, Object... row) {
    StringBuilder b = new StringBuilder().append(table);
    for (Object v : row) {
      if (v == null) {
        b.append("|n");
      } else {
        String t = v.toString();
        b.append("|v").append(t.length()).append(':').append(t);
      }
    }
    b.append('\n');
    md.update(b.toString().getBytes(StandardCharsets.UTF_8));
  }

  // ---- helpers ---------------------------------------------------------------------------------

  /** Checks every line against the book, in request order, before anything is written. */
  private List<Line> resolve(
      ScheduleInput in, Long accountId, Map<String, ScheduleSplitRecord> oldByUid) {
    List<ScheduleLineInput> given = in.lines();
    Set<String> seen = new HashSet<>();
    long sum = 0;
    for (int i = 0; i < given.size(); i++) {
      ScheduleLineInput l = given.get(i);
      if (l.uid() != null && (!oldByUid.containsKey(l.uid()) || !seen.add(l.uid()))) {
        throw RequestBody.badRequest(at(i) + ".uid");
      }
      try {
        sum = Math.addExact(sum, l.amountCents());
      } catch (ArithmeticException e) {
        throw RequestBody.badRequest("amountCents");
      }
    }
    if (sum != in.amountCents()) {
      throw new ApiException(400, ErrorCode.SPLITS_DO_NOT_SUM, Map.of());
    }
    List<Line> out = new ArrayList<>(given.size());
    for (int i = 0; i < given.size(); i++) {
      ScheduleLineInput l = given.get(i);
      Long categoryId = null;
      if (l.categoryUid() != null) {
        categoryId =
            dsl.select(CATEGORY.ID)
                .from(CATEGORY)
                .where(CATEGORY.UID.eq(l.categoryUid()))
                .fetchOne(CATEGORY.ID);
        if (categoryId == null) {
          throw unknown(at(i) + ".categoryUid");
        }
      }
      Long transferId = null;
      if (l.transferAccountUid() != null) {
        if (l.amountCents() == Long.MIN_VALUE) {
          throw RequestBody.badRequest(at(i) + ".amountCents");
        }
        String field = at(i) + ".transferAccountUid";
        transferId = accountId(l.transferAccountUid(), field);
        if (transferId.equals(accountId)) {
          throw new ApiException(400, ErrorCode.TRANSFER_SAME_ACCOUNT, Map.of("field", field));
        }
      }
      ScheduleSplitRecord kept = l.uid() == null ? null : oldByUid.get(l.uid());
      String loanPart =
          kept != null
                  && Objects.equals(kept.getCategoryId(), categoryId)
                  && Objects.equals(kept.getTransferAccountId(), transferId)
              ? kept.getLoanPart()
              : null;
      out.add(new Line(kept, l.amountCents(), categoryId, transferId, loanPart, l.memo()));
    }
    return out;
  }

  /** Sets the schedule's editable columns, each only when it differs. */
  private static void fields(
      ScheduleRecord s, ScheduleInput in, Long accountId, Long payeeId, LocalDate next) {
    put(s, SCHEDULE.ACCOUNT_ID, accountId);
    put(s, SCHEDULE.PAYEE_ID, payeeId);
    put(s, SCHEDULE.MEMO, in.memo());
    put(s, SCHEDULE.NUMBER, in.number());
    put(s, SCHEDULE.AMOUNT_CENTS, in.amountCents());
    put(s, SCHEDULE.AMOUNT_METHOD, in.amountMethod());
    put(s, SCHEDULE.ESTIMATE_COUNT, in.estimateCount());
    put(s, SCHEDULE.FREQUENCY, in.frequency());
    put(s, SCHEDULE.INTERVAL_COUNT, in.intervalCount());
    put(s, SCHEDULE.MONTH_DAY, toLong(in.monthDay()));
    put(s, SCHEDULE.MONTH_DAY_2, toLong(in.monthDay2()));
    put(s, SCHEDULE.START_ON, in.startOn());
    put(s, SCHEDULE.NEXT_DUE_ON, next == null ? null : next.toString());
    put(s, SCHEDULE.END_ON, in.endOn());
    put(s, SCHEDULE.MAX_OCCURRENCES, in.maxOccurrences());
    put(s, SCHEDULE.AUTO_ENTER, Boolean.TRUE.equals(in.autoEnter()) ? 1L : 0L);
    put(s, SCHEDULE.AUTO_ENTER_DAYS, in.autoEnterDays());
  }

  /** Deletes the lines not kept, then writes the request's lines in order. */
  private void writeLines(long scheduleId, List<ScheduleSplitRecord> old, List<Line> lines) {
    Set<Long> keptIds = new HashSet<>();
    lines.stream().filter(l -> l.kept() != null).forEach(l -> keptIds.add(l.kept().getId()));
    List<Long> removed =
        old.stream().map(ScheduleSplitRecord::getId).filter(id -> !keptIds.contains(id)).toList();
    if (!removed.isEmpty()) {
      dsl.deleteFrom(SCHEDULE_SPLIT).where(SCHEDULE_SPLIT.ID.in(removed)).execute();
    }
    // (schedule_id, line_no) is unique, so a kept line that moves first steps past every final
    // number.
    long spare = lines.size();
    for (ScheduleSplitRecord l : old) {
      spare = Math.max(spare, l.getLineNo() + 1);
    }
    for (int i = 0; i < lines.size(); i++) {
      ScheduleSplitRecord k = lines.get(i).kept();
      if (k != null && k.getLineNo() != i) {
        k.setLineNo(spare + i);
        k.update();
      }
    }
    for (int i = 0; i < lines.size(); i++) {
      Line line = lines.get(i);
      ScheduleSplitRecord r = line.kept();
      boolean insert = r == null;
      if (insert) {
        r = dsl.newRecord(SCHEDULE_SPLIT);
        r.setUid(Uid.next());
        r.setScheduleId(scheduleId);
      }
      put(r, SCHEDULE_SPLIT.LINE_NO, (long) i);
      put(r, SCHEDULE_SPLIT.AMOUNT_CENTS, line.amount());
      put(r, SCHEDULE_SPLIT.CATEGORY_ID, line.categoryId());
      put(r, SCHEDULE_SPLIT.TRANSFER_ACCOUNT_ID, line.transferAccountId());
      put(r, SCHEDULE_SPLIT.LOAN_PART, line.loanPart());
      put(r, SCHEDULE_SPLIT.MEMO, line.memo());
      if (insert) {
        r.insert();
      } else if (r.touched()) {
        r.update();
      }
    }
  }

  /**
   * Deletes the exceptions on or after the next date that the rule no longer gives there (a date
   * off the rule, past the end date or past the maximum). Earlier ones, and ones on a date already
   * entered, are history and stay.
   */
  private void dropUnreachableExceptions(
      ScheduleRecord s, Recurrence rule, LocalDate next, ScheduleInput in) {
    Set<LocalDate> entered =
        dsl.selectDistinct(TXN.SCHEDULE_OCCURRENCE_ON)
            .from(TXN)
            .where(TXN.SCHEDULE_ID.eq(s.getId()))
            .and(TXN.SCHEDULE_OCCURRENCE_ON.ge(next.toString()))
            .fetchSet(r -> LocalDate.parse(r.value1()));
    List<LocalDate> later =
        dsl
            .select(SCHEDULE_EXCEPTION.OCCURRENCE_ON)
            .from(SCHEDULE_EXCEPTION)
            .where(SCHEDULE_EXCEPTION.SCHEDULE_ID.eq(s.getId()))
            .and(SCHEDULE_EXCEPTION.OCCURRENCE_ON.ge(next.toString()))
            .fetch(r -> LocalDate.parse(r.value1()))
            .stream()
            .filter(d -> !entered.contains(d))
            .toList();
    if (later.isEmpty()) {
      return;
    }
    LocalDate last = later.stream().max(LocalDate::compareTo).orElseThrow();
    // Only the exceptions' own dates are kept, however many rule dates lie between them.
    Set<LocalDate> wanted = new HashSet<>(later);
    Set<LocalDate> reached = new HashSet<>();
    Iterator<LocalDate> dates =
        Occurrences.comingDates(plan(rule, next, in, s.getOccurrencesDone(), entered));
    while (dates.hasNext() && reached.size() < wanted.size()) {
      LocalDate d = dates.next();
      if (d.isAfter(last)) {
        break;
      }
      if (wanted.contains(d)) {
        reached.add(d);
      }
    }
    List<String> gone =
        later.stream().filter(d -> !reached.contains(d)).map(LocalDate::toString).toList();
    if (!gone.isEmpty()) {
      dsl.deleteFrom(SCHEDULE_EXCEPTION)
          .where(SCHEDULE_EXCEPTION.SCHEDULE_ID.eq(s.getId()))
          .and(SCHEDULE_EXCEPTION.OCCURRENCE_ON.in(gone))
          .execute();
    }
  }

  /**
   * Refuses an edit that leaves a coming occurrence with a changed amount that the new lines cannot
   * take (more than one line, and no loan principal to take the difference): that occurrence could
   * no longer be entered. Read from the rows just written, with the loader the bills use, so it
   * judges exactly as entry will; the caller's rollback undoes the write.
   */
  private void requireEnterableChanges(String uid) {
    Occurrences.Plan plan = ScheduleStore.byUid(dsl, uid).plan();
    if (plan.nextDueOn() == null) {
      return;
    }
    for (Map.Entry<LocalDate, Occurrences.Change> e : plan.changes().entrySet()) {
      if (e.getValue().amountCents() == null
          || e.getKey().isBefore(plan.nextDueOn())
          || plan.enteredDates().contains(e.getKey())) {
        continue;
      }
      Occurrences.Occurrence o =
          Occurrences.entry(plan, e.getKey(), ScheduleStore.booked(dsl), LocalDate.MIN);
      if (o != null && !o.linesMatch()) {
        throw new ApiException(400, ErrorCode.SPLITS_DO_NOT_SUM, Map.of("field", "lines"));
      }
    }
  }

  /** The dates-only plan of a schedule as sent, for its rule dates. */
  private static Occurrences.Plan plan(
      Recurrence rule, LocalDate next, ScheduleInput in, long done, Set<LocalDate> entered) {
    return new Occurrences.Plan(
        rule,
        next,
        date(in.endOn()),
        in.maxOccurrences(),
        done,
        in.amountCents(),
        List.of(),
        Map.of(),
        null,
        entered,
        null,
        List.of(),
        List.of());
  }

  /**
   * Refuses a schedule as sent that has no occurrence to come: no next date, a next date after its
   * end date, or every occurrence done.
   */
  private static void requireOccurrence(LocalDate next, ScheduleInput in, long done) {
    LocalDate end = date(in.endOn());
    if (next == null
        || (end != null && next.isAfter(end))
        || (in.maxOccurrences() != null && done >= in.maxOccurrences())) {
      throw new ApiException(400, ErrorCode.SCHEDULE_NO_OCCURRENCE, Map.of());
    }
  }

  /** Whether {@code on} is one of the plan's coming occurrences, as the bills count them. */
  private static boolean isRuleDate(Occurrences.Plan plan, LocalDate on) {
    Iterator<LocalDate> dates = Occurrences.comingDates(plan);
    while (dates.hasNext()) {
      LocalDate d = dates.next();
      if (!d.isBefore(on)) {
        return d.equals(on);
      }
    }
    return false;
  }

  private static Recurrence rule(ScheduleInput in) {
    Frequency f = Frequency.of(in.frequency());
    return new Recurrence(
        f,
        ScheduleStore.ruleInterval(f, in.intervalCount()),
        in.monthDay(),
        in.monthDay2(),
        LocalDate.parse(in.startOn()));
  }

  /** Whether the request keeps the stored rule: frequency, interval, days and start. */
  private static boolean sameRule(ScheduleRecord s, ScheduleInput in) {
    return s.getFrequency().equals(in.frequency())
        && s.getIntervalCount().equals(in.intervalCount())
        && Objects.equals(s.getMonthDay(), toLong(in.monthDay()))
        && Objects.equals(s.getMonthDay_2(), toLong(in.monthDay2()))
        && s.getStartOn().equals(in.startOn());
  }

  private ScheduleDetail detail(ScheduleRecord s) {
    ScheduleRecord r = dsl.fetchSingle(SCHEDULE, SCHEDULE.ID.eq(s.getId()));
    ScheduleStore.Loaded loaded = ScheduleStore.byUid(dsl, r.getUid());
    List<ScheduleLineDetail> lines = new ArrayList<>();
    for (ScheduleStore.LineInfo l : loaded.lines()) {
      if (l.id() == null) {
        // The single uncategorised line shown for a schedule with no stored lines.
        continue;
      }
      lines.add(
          new ScheduleLineDetail(
              l.uid(),
              l.amountCents(),
              l.categoryUid(),
              l.categoryPath(),
              l.transferAccountUid(),
              l.transferAccountName(),
              l.loanPart(),
              l.memo()));
    }
    List<ScheduleExceptionDetail> exceptions =
        dsl.selectFrom(SCHEDULE_EXCEPTION)
            .where(SCHEDULE_EXCEPTION.SCHEDULE_ID.eq(r.getId()))
            .orderBy(SCHEDULE_EXCEPTION.OCCURRENCE_ON)
            .fetch(
                e ->
                    new ScheduleExceptionDetail(
                        e.getOccurrenceOn(), e.getAction(), e.getMovedToOn(), e.getAmountCents()));
    return new ScheduleDetail(
        r.getUid(),
        version(dsl, r.getId()),
        r.getIsActive() == 1L,
        r.getMnyId() != null,
        hasEntries(r.getId()),
        loaded.accountUid(),
        loaded.accountName(),
        loaded.currency() != null ? loaded.currency() : baseCurrency(),
        loaded.payeeUid(),
        loaded.payeeName(),
        r.getMemo(),
        r.getNumber(),
        r.getAmountCents(),
        r.getAmountMethod(),
        r.getEstimateCount(),
        r.getFrequency(),
        r.getIntervalCount(),
        toInt(r.getMonthDay()),
        toInt(r.getMonthDay_2()),
        r.getStartOn(),
        r.getNextDueOn(),
        r.getEndOn(),
        r.getMaxOccurrences(),
        r.getOccurrencesDone(),
        r.getAutoEnter() == 1L,
        r.getAutoEnterDays(),
        List.copyOf(lines),
        exceptions);
  }

  /** What the amounts of a reminder with no account are in: nothing else says. */
  private String baseCurrency() {
    return dsl.select(BOOK.BASE_CURRENCY_CODE).from(BOOK).fetchSingle(BOOK.BASE_CURRENCY_CODE);
  }

  private boolean hasEntries(long scheduleId) {
    return dsl.fetchExists(TXN, TXN.SCHEDULE_ID.eq(scheduleId));
  }

  private List<ScheduleSplitRecord> linesOf(long scheduleId) {
    return dsl.selectFrom(SCHEDULE_SPLIT)
        .where(SCHEDULE_SPLIT.SCHEDULE_ID.eq(scheduleId))
        .orderBy(SCHEDULE_SPLIT.LINE_NO)
        .fetch();
  }

  private ScheduleRecord schedule(String uid) {
    ScheduleRecord s = dsl.fetchOne(SCHEDULE, SCHEDULE.UID.eq(uid));
    if (s == null) {
      throw notFound();
    }
    return s;
  }

  /**
   * The schedule's own account, or null for a reminder with none. Refused when the amounts were
   * entered in a currency it is no longer in. A transfer line has no amount of its own in the other
   * account's currency, so only this account's is checked.
   */
  private Long payFrom(ScheduleInput in) {
    Long id = accountId(in.accountUid(), "accountUid");
    if (id != null) {
      String current =
          dsl.select(ACCOUNT.CURRENCY_CODE)
              .from(ACCOUNT)
              .where(ACCOUNT.ID.eq(id))
              .fetchSingle(ACCOUNT.CURRENCY_CODE);
      AccountStore.requireEntryCurrency(in.currencyCode(), current, "currencyCode");
    }
    return id;
  }

  /** The account with this uid, or null for a null uid; refused when it names none. */
  private Long accountId(String uid, String field) {
    if (uid == null) {
      return null;
    }
    Long id = dsl.select(ACCOUNT.ID).from(ACCOUNT).where(ACCOUNT.UID.eq(uid)).fetchOne(ACCOUNT.ID);
    if (id == null) {
      throw unknown(field);
    }
    return id;
  }

  private Long payeeId(String uid) {
    if (uid == null) {
      return null;
    }
    Long id = dsl.select(PAYEE.ID).from(PAYEE).where(PAYEE.UID.eq(uid)).fetchOne(PAYEE.ID);
    if (id == null) {
      throw unknown("payeeUid");
    }
    return id;
  }

  private String payeeName(long id) {
    return dsl.select(PAYEE.NAME).from(PAYEE).where(PAYEE.ID.eq(id)).fetchSingle(PAYEE.NAME);
  }

  /**
   * Creates the payee a write names. The caller's database transaction holds it with the schedule,
   * so a refusal after this leaves no payee behind.
   */
  private Long newPayee(String name) {
    return dsl.insertInto(PAYEE)
        .set(PAYEE.UID, Uid.next())
        .set(PAYEE.NAME, name)
        .set(PAYEE.IS_HIDDEN, 0L)
        .returning(PAYEE.ID)
        .fetchSingle()
        .getId();
  }

  /**
   * Takes the database's write lock before the version is read, as {@link TxnStore} does: of two
   * writes that read the same version, the second waits for the first and is then refused as stale.
   */
  private void lockForWrite() {
    dsl.update(SCHEDULE).set(SCHEDULE.ID, SCHEDULE.ID).where(DSL.falseCondition()).execute();
  }

  private void requireVersion(ScheduleRecord s, long version) {
    if (version(dsl, s.getId()) != version) {
      throw conflict(ErrorCode.STALE);
    }
  }

  private static void requireActive(ScheduleRecord s) {
    if (s.getIsActive() != 1L) {
      throw conflict(ErrorCode.SCHEDULE_ENDED);
    }
  }

  /** Sets a field only when the value differs, so an unchanged row is not written or re-stamped. */
  private static <T> void put(UpdatableRecord<?> r, Field<T> field, T value) {
    if (!Objects.equals(r.get(field), value)) {
      r.set(field, value);
    }
  }

  private static LocalDate date(String v) {
    return v == null ? null : LocalDate.parse(v);
  }

  private static Long toLong(Integer v) {
    return v == null ? null : v.longValue();
  }

  private static Integer toInt(Long v) {
    return v == null ? null : Math.toIntExact(v);
  }

  private static String at(int i) {
    return "lines[" + i + "]";
  }

  private static ApiException methodNotAllowed() {
    return new ApiException(
        400, ErrorCode.SCHEDULE_METHOD_NOT_ALLOWED, Map.of("field", "amountMethod"));
  }

  private static ApiException notFound() {
    return new ApiException(404, ErrorCode.NOT_FOUND, Map.of());
  }

  private static ApiException conflict(ErrorCode code) {
    return new ApiException(409, code, Map.of());
  }

  private static ApiException unknown(String field) {
    return new ApiException(400, ErrorCode.UNKNOWN_REFERENCE, Map.of("field", field));
  }
}
