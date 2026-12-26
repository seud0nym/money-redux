package io.github.seud0nym.moneyredux.server;

import static io.github.seud0nym.moneyredux.server.db.Tables.CLASSIFICATION;
import static io.github.seud0nym.moneyredux.server.db.Tables.CLASSIFICATION_VALUE;
import static io.github.seud0nym.moneyredux.server.db.Tables.SPLIT_CLASSIFICATION;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN_CLASSIFICATION;
import static io.github.seud0nym.moneyredux.server.db.Tables.TXN_SPLIT;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Record2;
import org.jooq.Table;
import org.jooq.TableField;

/**
 * Reads and writes the classification values of a transaction and of its lines (schema design 3.3),
 * for {@link TxnStore}, which holds the write lock and moves the transaction's version. Each level
 * has at most one value of a classification. A line's value overrides the transaction's when they
 * are read together ({@code v_split_classification}); here each level is its own, so an editor can
 * tell a line's value from one it only takes from the transaction.
 */
final class ClassificationStore {

  /** Bounds the walk up a value's parents; the schema refuses cycles, so this is never reached. */
  private static final int MAX_DEPTH = 64;

  /** One of the two link tables: what it tags, and with which value of which classification. */
  private record Level(
      Table<?> table,
      TableField<?, Long> owner,
      TableField<?, Long> classification,
      TableField<?, Long> value) {}

  private static final Level ON_TXN =
      new Level(
          TXN_CLASSIFICATION,
          TXN_CLASSIFICATION.TXN_ID,
          TXN_CLASSIFICATION.CLASSIFICATION_ID,
          TXN_CLASSIFICATION.VALUE_ID);
  private static final Level ON_LINE =
      new Level(
          SPLIT_CLASSIFICATION,
          SPLIT_CLASSIFICATION.SPLIT_ID,
          SPLIT_CLASSIFICATION.CLASSIFICATION_ID,
          SPLIT_CLASSIFICATION.VALUE_ID);

  private final DSLContext dsl;
  private final Map<String, Long> classificationsByUid = new HashMap<>();
  private final Map<String, Record2<Long, Long>> valuesByUid = new HashMap<>();
  private final Map<Long, List<String>> paths = new HashMap<>();

  ClassificationStore(DSLContext dsl) {
    this.dsl = dsl;
  }

  // ---- reads -----------------------------------------------------------------------------------

  /** The transaction's own values, in the order classifications are listed. */
  List<AssignedClassification> ofTxn(long txnId) {
    return read(ON_TXN, TXN_CLASSIFICATION.TXN_ID.eq(txnId)).getOrDefault(txnId, List.of());
  }

  /** The own values of each of the transaction's lines that has any, by the line's id. */
  Map<Long, List<AssignedClassification>> ofLines(long txnId) {
    return read(
        ON_LINE,
        SPLIT_CLASSIFICATION.SPLIT_ID.in(
            dsl.select(TXN_SPLIT.ID).from(TXN_SPLIT).where(TXN_SPLIT.TXN_ID.eq(txnId))));
  }

  private Map<Long, List<AssignedClassification>> read(Level at, Condition where) {
    Map<Long, List<AssignedClassification>> out = new HashMap<>();
    dsl.select(at.owner(), CLASSIFICATION.UID, CLASSIFICATION_VALUE.ID, CLASSIFICATION_VALUE.UID)
        .from(at.table())
        .join(CLASSIFICATION)
        .on(CLASSIFICATION.ID.eq(at.classification()))
        .join(CLASSIFICATION_VALUE)
        .on(CLASSIFICATION_VALUE.ID.eq(at.value()))
        .where(where)
        .orderBy(CLASSIFICATION.SORT_ORDER, CLASSIFICATION.NAME, CLASSIFICATION.ID)
        .forEach(
            r ->
                out.computeIfAbsent(r.value1(), k -> new ArrayList<>())
                    .add(new AssignedClassification(r.value2(), r.value4(), path(r.value3()))));
    return out;
  }

  /** A value's names from the top level down. */
  List<String> path(long valueId) {
    List<String> known = paths.get(valueId);
    if (known != null) {
      return known;
    }
    List<String> path = new ArrayList<>();
    Long id = valueId;
    for (int i = 0; id != null && i < MAX_DEPTH; i++) {
      Record2<Long, String> v =
          dsl.select(CLASSIFICATION_VALUE.PARENT_ID, CLASSIFICATION_VALUE.NAME)
              .from(CLASSIFICATION_VALUE)
              .where(CLASSIFICATION_VALUE.ID.eq(id))
              .fetchSingle();
      path.add(0, v.value2());
      id = v.value1();
    }
    paths.put(valueId, List.copyOf(path));
    return paths.get(valueId);
  }

  /** The value of each classification the transaction itself has, as ids. */
  Map<Long, Long> idsOnTxn(long txnId) {
    return ids(ON_TXN, txnId);
  }

  /** The value of each classification the line itself has, as ids. */
  Map<Long, Long> idsOnLine(long splitId) {
    return ids(ON_LINE, splitId);
  }

  private Map<Long, Long> ids(Level at, long owner) {
    return dsl.select(at.classification(), at.value())
        .from(at.table())
        .where(at.owner().eq(owner))
        .fetchMap(at.classification(), at.value());
  }

  // ---- writes ----------------------------------------------------------------------------------

  /**
   * The value the request gives each classification, as ids, checked against the book; null when it
   * says nothing about them.
   *
   * @param at the path of the object holding the list, ending in a dot, or empty for the body
   */
  Map<Long, Long> resolve(List<AssignedClassificationInput> in, String at) {
    if (in == null) {
      return null;
    }
    Set<String> seen = new HashSet<>();
    Map<Long, Long> out = new LinkedHashMap<>();
    for (int i = 0; i < in.size(); i++) {
      AssignedClassificationInput c = in.get(i);
      String item = at + "classifications[" + i + "].";
      if (!seen.add(c.classificationUid())) {
        throw TxnInputParser.badRequest(item + "classificationUid");
      }
      Long classificationId =
          classificationsByUid.computeIfAbsent(
              c.classificationUid(),
              uid ->
                  dsl.select(CLASSIFICATION.ID)
                      .from(CLASSIFICATION)
                      .where(CLASSIFICATION.UID.eq(uid))
                      .fetchOne(CLASSIFICATION.ID));
      if (classificationId == null) {
        throw TxnStore.unknown(item + "classificationUid");
      }
      Record2<Long, Long> value =
          valuesByUid.computeIfAbsent(
              c.valueUid(),
              uid ->
                  dsl.select(CLASSIFICATION_VALUE.ID, CLASSIFICATION_VALUE.CLASSIFICATION_ID)
                      .from(CLASSIFICATION_VALUE)
                      .where(CLASSIFICATION_VALUE.UID.eq(uid))
                      .fetchOne());
      if (value == null || !value.value2().equals(classificationId)) {
        throw TxnStore.unknown(item + "valueUid");
      }
      out.put(classificationId, value.value1());
    }
    return out;
  }

  /**
   * Gives the transaction exactly these values, or leaves the ones it has when {@code wanted} is
   * null. A value that stays is not written again.
   *
   * @return whether one was removed, which leaves no row to carry the edit
   */
  boolean putOnTxn(long txnId, Map<Long, Long> wanted) {
    return put(ON_TXN, txnId, wanted);
  }

  /** As {@link #putOnTxn}, for a line. */
  boolean putOnLine(long splitId, Map<Long, Long> wanted) {
    return put(ON_LINE, splitId, wanted);
  }

  private boolean put(Level at, long owner, Map<Long, Long> wanted) {
    if (wanted == null) {
      return false;
    }
    Map<Long, Long> had = ids(at, owner);
    wanted.forEach(
        (classification, value) -> {
          Long old = had.remove(classification);
          if (old == null) {
            dsl.insertInto(at.table())
                .set(at.owner(), owner)
                .set(at.classification(), classification)
                .set(at.value(), value)
                .execute();
          } else if (!old.equals(value)) {
            dsl.update(at.table())
                .set(at.value(), value)
                .where(at.owner().eq(owner))
                .and(at.classification().eq(classification))
                .execute();
          }
        });
    if (had.isEmpty()) {
      return false;
    }
    dsl.deleteFrom(at.table())
        .where(at.owner().eq(owner))
        .and(at.classification().in(had.keySet()))
        .execute();
    return true;
  }
}
