package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.db.Tables.INVESTMENT_LOT;
import static io.github.seud0nym.moneyredux.server.db.Tables.INVESTMENT_TXN;
import static io.github.seud0nym.moneyredux.server.db.Tables.LOT_DISPOSAL;
import static io.github.seud0nym.moneyredux.server.db.Tables.SECURITY_SPLIT;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN;

import io.github.seud0nym.moneyredux.server.InvestmentValues.Key;
import io.github.seud0nym.moneyredux.server.book.Uid;
import io.github.seud0nym.moneyredux.server.db.tables.records.InvestmentLotRecord;
import io.github.seud0nym.moneyredux.server.db.tables.records.LotDisposalRecord;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.Record1;
import org.jooq.Select;
import org.jooq.impl.DSL;

/**
 * Keeps the tax lots of a holding in step with the activities entered in the app
 * (docs/schema-design.md, D24). An activity that adds units opens a lot; one that removes units
 * closes the oldest open ones first, in whole or in part.
 *
 * <p>The app's lots are worked out from the holding's activities in date order, not from the order
 * they were typed in, so any change works them out again; only the rows that differ are written.
 * Lots from Money stay as Money matched them while only the app's own activities change. A changed
 * activity from Money makes its matching untrue, so then all the holding's lots are the app's.
 *
 * <p>Lots are kept only for a holding that they accounted for before the write, or that had none of
 * its units moved yet: any other is costed by average (D23) and stays so. Its lots are removed, so
 * that they cannot come to match by accident and give the gain of a part of its sales. That is also
 * so after a stock split, across which a lot and its disposals are in different units.
 */
public final class LotStore {

  /** An activity, not void, that moves units held long. */
  record Move(long txnId, boolean fromMoney, String postedOn, boolean adds, long quantityE8) {

    /** The order of units within a day, for which no times are recorded: adds first. */
    private static final Comparator<Move> ORDER =
        Comparator.comparing(Move::postedOn)
            .thenComparing(Move::adds, Comparator.reverseOrder())
            .thenComparingLong(Move::txnId);

    /**
     * What the activity moves, or null when it moves no units held long.
     *
     * @param txnId 0 for one not written yet
     */
    static Move of(
        long txnId,
        boolean fromMoney,
        String postedOn,
        boolean voided,
        String activity,
        Long quantityE8) {
      boolean adds = Holdings.LONG_ADDS.contains(activity);
      return voided
              || quantityE8 == null
              || quantityE8 == 0
              || !(adds || Holdings.LONG_REMOVES.contains(activity))
          ? null
          : new Move(txnId, fromMoney, postedOn, adds, quantityE8);
    }
  }

  /**
   * A holding before a write.
   *
   * @param lotted its lots account for its units, so they are kept up
   */
  record Holding(Key key, List<Move> moves, List<Holdings.Split> splits, boolean lotted) {}

  /** A lot while disposals are matched to it: a stored one, or one that {@code opener} opens. */
  private static final class Open {
    private final Long id;
    private final Long opener;
    private final String openedOn;
    private final long quantity;
    private long left;

    Open(Long id, Long opener, String openedOn, long quantity, long left) {
      this.id = id;
      this.opener = opener;
      this.openedOn = openedOn;
      this.quantity = quantity;
      this.left = left;
    }
  }

  private record Close(Open lot, Move by, long quantity) {}

  /** The app's lots and disposals of a holding. */
  private record Plan(List<Open> opened, List<Close> closed) {
    private static final Plan NONE = new Plan(List.of(), List.of());
  }

  private final DSLContext dsl;

  LotStore(DSLContext dsl) {
    this.dsl = dsl;
  }

  /** Reads a holding before a write. The caller holds the write lock. */
  Holding read(Key key) {
    List<Move> moves = moves(key);
    List<Holdings.Split> splits =
        dsl.select(SECURITY_SPLIT.EFFECTIVE_ON, SECURITY_SPLIT.NEW_UNITS, SECURITY_SPLIT.OLD_UNITS)
            .from(SECURITY_SPLIT)
            .where(SECURITY_SPLIT.SECURITY_ID.eq(key.securityId()))
            .fetch(r -> new Holdings.Split(r.value1(), r.value2(), r.value3()));
    return new Holding(key, moves, splits, splits.isEmpty() && accountedFor(key, moves));
  }

  /** Whether the lots account for the units held, by the rule the investments page follows. */
  private boolean accountedFor(Key key, List<Move> moves) {
    Map<Long, List<Holdings.Disposal>> disposals = new HashMap<>();
    dsl.select(LOT_DISPOSAL.LOT_ID, LOT_DISPOSAL.CLOSED_ON, LOT_DISPOSAL.QUANTITY_E8, TXN.IS_VOID)
        .from(LOT_DISPOSAL)
        .join(INVESTMENT_LOT)
        .on(INVESTMENT_LOT.ID.eq(LOT_DISPOSAL.LOT_ID))
        .leftJoin(TXN)
        .on(TXN.ID.eq(LOT_DISPOSAL.CLOSE_TXN_ID))
        .where(INVESTMENT_LOT.ACCOUNT_ID.eq(key.accountId()))
        .and(INVESTMENT_LOT.SECURITY_ID.eq(key.securityId()))
        .forEach(
            r ->
                Holdings.add(
                    disposals,
                    r.get(LOT_DISPOSAL.LOT_ID),
                    new Holdings.Disposal(
                        r.get(LOT_DISPOSAL.CLOSED_ON),
                        r.get(LOT_DISPOSAL.QUANTITY_E8),
                        null,
                        isVoid(r),
                        null,
                        null)));
    List<Holdings.Lot> lots = new ArrayList<>();
    for (Record r : lotsWithOpener(key)) {
      if (!isVoid(r)) {
        lots.add(
            new Holdings.Lot(
                r.get(INVESTMENT_LOT.OPENED_ON),
                r.get(INVESTMENT_LOT.QUANTITY_E8),
                null,
                disposals.getOrDefault(r.get(INVESTMENT_LOT.ID), List.of())));
      }
    }
    return (moves.isEmpty() && lots.isEmpty())
        || Holdings.lotsAccountFor(
            moves.stream()
                .map(
                    m ->
                        new Holdings.Activity(
                            m.postedOn(),
                            m.adds() ? "add_shares" : "remove_shares",
                            BigInteger.valueOf(m.quantityE8()),
                            BigInteger.ZERO))
                .toList(),
            lots,
            List.of());
  }

  private static boolean isVoid(Record r) {
    return Objects.equals(r.get(TXN.IS_VOID), 1L);
  }

  /** The holding's lots, each with whether its opening activity is void. */
  private List<? extends Record> lotsWithOpener(Key key) {
    return dsl.select(
            INVESTMENT_LOT.ID,
            INVESTMENT_LOT.OPEN_TXN_ID,
            INVESTMENT_LOT.OPENED_ON,
            INVESTMENT_LOT.QUANTITY_E8,
            INVESTMENT_LOT.MNY_ID,
            TXN.IS_VOID)
        .from(INVESTMENT_LOT)
        .leftJoin(TXN)
        .on(TXN.ID.eq(INVESTMENT_LOT.OPEN_TXN_ID))
        .where(INVESTMENT_LOT.ACCOUNT_ID.eq(key.accountId()))
        .and(INVESTMENT_LOT.SECURITY_ID.eq(key.securityId()))
        .orderBy(INVESTMENT_LOT.OPENED_ON, INVESTMENT_LOT.ID)
        .fetch();
  }

  private List<Move> moves(Key key) {
    Set<String> movers = new HashSet<>(Holdings.LONG_ADDS);
    movers.addAll(Holdings.LONG_REMOVES);
    return dsl
        .select(
            TXN.ID, TXN.MNY_ID, TXN.POSTED_ON, INVESTMENT_TXN.ACTIVITY, INVESTMENT_TXN.QUANTITY_E8)
        .from(INVESTMENT_TXN)
        .join(TXN)
        .on(TXN.ID.eq(INVESTMENT_TXN.TXN_ID))
        .where(INVESTMENT_TXN.SECURITY_ID.eq(key.securityId()))
        .and(TXN.ACCOUNT_ID.eq(key.accountId()))
        .and(TXN.IS_VOID.eq(0L))
        .and(INVESTMENT_TXN.ACTIVITY.in(movers))
        .fetch(
            r ->
                Move.of(
                    r.get(TXN.ID),
                    r.get(TXN.MNY_ID) != null,
                    r.get(TXN.POSTED_ON),
                    false,
                    r.get(INVESTMENT_TXN.ACTIVITY),
                    r.get(INVESTMENT_TXN.QUANTITY_E8)))
        .stream()
        .filter(Objects::nonNull)
        .toList();
  }

  /**
   * Refuses a write that would leave less than nothing held at the end of a day, and less than
   * before it. A holding that is short already, as one from Money can be, may be put right a step
   * at a time.
   *
   * @param without the activity that changes or goes, or null
   * @param with what it then moves, or null
   */
  static void requireEnough(Holding before, Long without, Move with) {
    Holdings.Units units = new Holdings.Units(before.splits());
    // Each day's change, before and after the write.
    TreeMap<String, BigInteger[]> days = new TreeMap<>();
    for (Move m : before.moves()) {
      boolean stays = without == null || m.txnId() != without;
      count(days, units, m, true, stays);
    }
    if (with != null) {
      count(days, units, with, false, true);
    }
    BigInteger was = BigInteger.ZERO;
    BigInteger is = BigInteger.ZERO;
    for (BigInteger[] day : days.values()) {
      was = was.add(day[0]);
      is = is.add(day[1]);
      if (is.signum() < 0 && is.compareTo(was) < 0) {
        throw new ApiException(409, ErrorCode.HOLDING_TOO_SMALL, Map.of());
      }
    }
  }

  private static void count(
      Map<String, BigInteger[]> days, Holdings.Units units, Move m, boolean before, boolean after) {
    BigInteger moved = units.scaled(m.quantityE8(), m.postedOn());
    BigInteger change = m.adds() ? moved : moved.negate();
    BigInteger[] day =
        days.computeIfAbsent(
            m.postedOn(), d -> new BigInteger[] {BigInteger.ZERO, BigInteger.ZERO});
    if (before) {
      day[0] = day[0].add(change);
    }
    if (after) {
      day[1] = day[1].add(change);
    }
  }

  /** Whether a lot or a disposal names the activity, so that it cannot be deleted. */
  boolean names(long txnId) {
    return dsl.fetchExists(INVESTMENT_LOT, INVESTMENT_LOT.OPEN_TXN_ID.eq(txnId))
        || dsl.fetchExists(LOT_DISPOSAL, LOT_DISPOSAL.CLOSE_TXN_ID.eq(txnId));
  }

  /**
   * Makes a holding's lots those of its activities as they are stored now.
   *
   * @param without activities about to be deleted, which no lot names afterwards
   * @param moneysChanged an activity from Money was changed or is among those about to be deleted
   */
  void rebuild(Holding before, Collection<Long> without, boolean moneysChanged) {
    Key key = before.key();
    Plan plan = null;
    boolean moneysStay = false;
    if (before.lotted()) {
      List<Move> moves =
          moves(key).stream().filter(m -> !without.contains(m.txnId())).sorted(Move.ORDER).toList();
      List<Open> moneys = moneysChanged ? List.of() : moneysLots(key);
      if (!moneys.isEmpty()) {
        plan = plan(moves.stream().filter(m -> !m.fromMoney()).toList(), moneys);
        moneysStay = plan != null;
      }
      if (plan == null) {
        plan = plan(moves, List.of());
      }
    }
    if (moneysStay) {
      // What a void activity closed counts nowhere, and its units may just have been given out.
      dsl.deleteFrom(LOT_DISPOSAL)
          .where(
              LOT_DISPOSAL.LOT_ID.in(
                  DSL.select(INVESTMENT_LOT.ID)
                      .from(INVESTMENT_LOT)
                      .where(INVESTMENT_LOT.ACCOUNT_ID.eq(key.accountId()))
                      .and(INVESTMENT_LOT.SECURITY_ID.eq(key.securityId()))))
          .and(LOT_DISPOSAL.CLOSE_TXN_ID.in(DSL.select(TXN.ID).from(TXN).where(TXN.IS_VOID.eq(1L))))
          .execute();
    } else {
      dsl.deleteFrom(INVESTMENT_LOT)
          .where(INVESTMENT_LOT.ACCOUNT_ID.eq(key.accountId()))
          .and(INVESTMENT_LOT.SECURITY_ID.eq(key.securityId()))
          .and(INVESTMENT_LOT.MNY_ID.isNotNull())
          .execute();
    }
    write(key, plan == null ? Plan.NONE : plan);
  }

  /** The lots from Money, less what Money's own activities, void ones aside, took out of them. */
  private List<Open> moneysLots(Key key) {
    List<Open> out = new ArrayList<>();
    Map<Long, Long> taken = new HashMap<>();
    dsl.select(LOT_DISPOSAL.LOT_ID, LOT_DISPOSAL.QUANTITY_E8)
        .from(LOT_DISPOSAL)
        .join(INVESTMENT_LOT)
        .on(INVESTMENT_LOT.ID.eq(LOT_DISPOSAL.LOT_ID))
        .leftJoin(TXN)
        .on(TXN.ID.eq(LOT_DISPOSAL.CLOSE_TXN_ID))
        .where(INVESTMENT_LOT.ACCOUNT_ID.eq(key.accountId()))
        .and(INVESTMENT_LOT.SECURITY_ID.eq(key.securityId()))
        .and(LOT_DISPOSAL.CLOSE_TXN_ID.isNull().or(TXN.MNY_ID.isNotNull().and(TXN.IS_VOID.eq(0L))))
        .forEach(
            r ->
                taken.merge(
                    r.get(LOT_DISPOSAL.LOT_ID), r.get(LOT_DISPOSAL.QUANTITY_E8), Math::addExact));
    for (Record r : lotsWithOpener(key)) {
      if (r.get(INVESTMENT_LOT.MNY_ID) != null) {
        long id = r.get(INVESTMENT_LOT.ID);
        long quantity = r.get(INVESTMENT_LOT.QUANTITY_E8);
        // One opened by a void activity holds nothing.
        long left = isVoid(r) ? 0 : Math.subtractExact(quantity, taken.getOrDefault(id, 0L));
        out.add(new Open(id, null, r.get(INVESTMENT_LOT.OPENED_ON), quantity, left));
      }
    }
    return out;
  }

  /**
   * The lots these activities open, and what they close of them and of the stored ones; null when
   * an activity removes more than was open on its day.
   *
   * @param moves in the order of {@link Move#ORDER}
   * @param stored by the day they were opened
   */
  private static Plan plan(List<Move> moves, List<Open> stored) {
    List<Open> opened = new ArrayList<>();
    for (Move m : moves) {
      if (m.adds()) {
        opened.add(new Open(null, m.txnId(), m.postedOn(), m.quantityE8(), m.quantityE8()));
      }
    }
    List<Open> all = new ArrayList<>(stored);
    all.addAll(opened);
    // A stable sort: on one day, the stored ones first, then the order they were entered in.
    all.sort(Comparator.comparing(lot -> lot.openedOn));
    List<Close> closed = new ArrayList<>();
    // The first lot with units left. No later activity can use the ones before it.
    int first = 0;
    for (Move m : moves) {
      if (m.adds()) {
        continue;
      }
      long due = m.quantityE8();
      while (due != 0
          && first < all.size()
          && all.get(first).openedOn.compareTo(m.postedOn()) <= 0) {
        Open lot = all.get(first);
        long taken = Math.min(due, lot.left);
        if (taken > 0) {
          lot.left -= taken;
          due -= taken;
          closed.add(new Close(lot, m, taken));
        }
        if (lot.left <= 0) {
          first++;
        }
      }
      if (due != 0) {
        return null;
      }
    }
    return new Plan(opened, closed);
  }

  /** Writes the app's lots and disposals of a holding, where the stored ones differ. */
  private void write(Key key, Plan plan) {
    Map<Long, InvestmentLotRecord> lots = new LinkedHashMap<>();
    dsl.selectFrom(INVESTMENT_LOT)
        .where(INVESTMENT_LOT.ACCOUNT_ID.eq(key.accountId()))
        .and(INVESTMENT_LOT.SECURITY_ID.eq(key.securityId()))
        .and(INVESTMENT_LOT.MNY_ID.isNull())
        .forEach(r -> lots.put(r.getOpenTxnId(), r));
    record Pair(long lotId, long closer) {}
    Map<Pair, LotDisposalRecord> disposals = new LinkedHashMap<>();
    dsl.select(LOT_DISPOSAL.fields())
        .from(LOT_DISPOSAL)
        .join(INVESTMENT_LOT)
        .on(INVESTMENT_LOT.ID.eq(LOT_DISPOSAL.LOT_ID))
        .join(TXN)
        .on(TXN.ID.eq(LOT_DISPOSAL.CLOSE_TXN_ID))
        .where(INVESTMENT_LOT.ACCOUNT_ID.eq(key.accountId()))
        .and(INVESTMENT_LOT.SECURITY_ID.eq(key.securityId()))
        .and(INVESTMENT_LOT.MNY_ID.isNull().or(TXN.MNY_ID.isNull()))
        .fetchInto(LOT_DISPOSAL)
        .forEach(r -> disposals.put(new Pair(r.getLotId(), r.getCloseTxnId()), r));

    Map<Open, Long> ids = new HashMap<>();
    for (Open lot : plan.opened()) {
      InvestmentLotRecord r = lots.remove(lot.opener);
      if (r == null) {
        r = dsl.newRecord(INVESTMENT_LOT);
        r.setUid(Uid.next());
        r.setAccountId(key.accountId());
        r.setSecurityId(key.securityId());
        r.setOpenTxnId(lot.opener);
      }
      TxnStore.put(r, INVESTMENT_LOT.OPENED_ON, lot.openedOn);
      TxnStore.put(r, INVESTMENT_LOT.QUANTITY_E8, lot.quantity);
      if (r.touched()) {
        r.store();
      }
      ids.put(lot, r.getId());
    }
    for (Close c : plan.closed()) {
      long lotId = c.lot().id != null ? c.lot().id : ids.get(c.lot());
      LotDisposalRecord r = disposals.remove(new Pair(lotId, c.by().txnId()));
      if (r == null) {
        r = dsl.newRecord(LOT_DISPOSAL);
        r.setUid(Uid.next());
        r.setLotId(lotId);
        r.setCloseTxnId(c.by().txnId());
      }
      TxnStore.put(r, LOT_DISPOSAL.CLOSED_ON, c.by().postedOn());
      TxnStore.put(r, LOT_DISPOSAL.QUANTITY_E8, c.quantity());
      if (r.touched()) {
        r.store();
      }
    }
    disposals.values().forEach(LotDisposalRecord::delete);
    // The disposals of one go with it.
    lots.values().forEach(InvestmentLotRecord::delete);
  }

  /**
   * Gives the lots that hold a part of an activity's units their part of its new total, as the
   * import did ({@code cost_cents}); a lot of all of them has no cost of its own.
   */
  void shareCost(long txnId, long totalCents, long quantityE8) {
    for (InvestmentLotRecord lot :
        dsl.fetch(
            INVESTMENT_LOT,
            INVESTMENT_LOT.OPEN_TXN_ID.eq(txnId).and(INVESTMENT_LOT.COST_CENTS.isNotNull()))) {
      long share =
          Holdings.divide(
              BigInteger.valueOf(totalCents).multiply(BigInteger.valueOf(lot.getQuantityE8())),
              BigInteger.valueOf(quantityE8));
      TxnStore.put(lot, INVESTMENT_LOT.COST_CENTS, share);
      if (lot.touched()) {
        lot.update();
      }
    }
  }

  /** Removes the app's lots, and what the app's activities closed, in the accounts from Money. */
  public static void removeApps(DSLContext dsl, Select<Record1<Long>> accounts) {
    dsl.deleteFrom(INVESTMENT_LOT)
        .where(INVESTMENT_LOT.MNY_ID.isNull())
        .and(INVESTMENT_LOT.ACCOUNT_ID.in(accounts))
        .execute();
    dsl.deleteFrom(LOT_DISPOSAL)
        .where(
            LOT_DISPOSAL.LOT_ID.in(
                DSL.select(INVESTMENT_LOT.ID)
                    .from(INVESTMENT_LOT)
                    .where(INVESTMENT_LOT.ACCOUNT_ID.in(accounts))))
        .and(LOT_DISPOSAL.CLOSE_TXN_ID.in(DSL.select(TXN.ID).from(TXN).where(TXN.MNY_ID.isNull())))
        .execute();
  }
}
