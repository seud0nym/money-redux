package io.github.seud0nym.moneyredux.server.imports;

import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A finished import: the run's id in the book, and every count (zeros included).
 *
 * @param counts in {@link ImportCount} order. For a re-import, what Money holds: the counts of a
 *     fresh import of the same staging file, except {@link
 *     ImportCount#CARD_PAID_IN_FULL_NO_STATEMENT_DAY}, which leaves out cards already set in the
 *     book
 * @param synced for a re-import, by table name in the order the tables are written, then the app's
 *     statements, what was done to the book's rows (every action, zeros included); empty for a
 *     first import
 * @param identityAdopted for a re-import, whether the book had no recorded Money file identity and
 *     took the staging file's, on the user's confirmation that it is the book's own file (issue
 *     #109); false for a first import, which always records it
 * @param appAccounts for a re-import, the names of the accounts made only in the app, which it
 *     leaves alone ({@link AppRemoval#appAccounts()}); empty for a first import. Never logged
 */
public record ImportResult(
    long importRunId,
    Map<ImportCount, Long> counts,
    Map<String, Map<SyncAction, Long>> synced,
    boolean identityAdopted,
    List<String> appAccounts) {
  public ImportResult {
    EnumMap<ImportCount, Long> all = new EnumMap<>(ImportCount.class);
    for (ImportCount c : ImportCount.values()) {
      all.put(c, counts.getOrDefault(c, 0L));
    }
    counts = Collections.unmodifiableMap(all);
    Map<String, Map<SyncAction, Long>> tables = new LinkedHashMap<>();
    for (Map.Entry<String, Map<SyncAction, Long>> e : synced.entrySet()) {
      EnumMap<SyncAction, Long> actions = new EnumMap<>(SyncAction.class);
      for (SyncAction a : SyncAction.values()) {
        actions.put(a, e.getValue().getOrDefault(a, 0L));
      }
      tables.put(e.getKey(), Collections.unmodifiableMap(actions));
    }
    synced = Collections.unmodifiableMap(tables);
    appAccounts = List.copyOf(appAccounts);
  }

  @Override
  public String toString() {
    // Account names are the user's: never in a log or an error, even by accident.
    return "ImportResult[]";
  }

  /** A first import. */
  public ImportResult(long importRunId, Map<ImportCount, Long> counts) {
    this(importRunId, counts, Map.of(), false, List.of());
  }

  public long count(ImportCount c) {
    return counts.getOrDefault(c, 0L);
  }

  /** Whether this was a re-import. */
  public boolean reimport() {
    return !synced.isEmpty();
  }

  /** A re-import's count of one action on one table; 0 for a table not synced. */
  public long synced(String table, SyncAction action) {
    Map<SyncAction, Long> actions = synced.get(table);
    return actions == null ? 0L : actions.get(action);
  }

  /** A re-import's count of one action over every table. */
  public long synced(SyncAction action) {
    return synced.values().stream().mapToLong(m -> m.get(action)).sum();
  }
}
