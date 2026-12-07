package io.github.seud0nym.moneyredux.server.imports;

import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;

/**
 * A finished import: the run's id in the book, and every count (zeros included).
 *
 * @param counts in {@link ImportCount} order
 */
public record ImportResult(long importRunId, Map<ImportCount, Long> counts) {
  public ImportResult {
    EnumMap<ImportCount, Long> all = new EnumMap<>(ImportCount.class);
    for (ImportCount c : ImportCount.values()) {
      all.put(c, counts.getOrDefault(c, 0L));
    }
    counts = Collections.unmodifiableMap(all);
  }

  public long count(ImportCount c) {
    return counts.getOrDefault(c, 0L);
  }
}
