package io.github.seud0nym.moneyredux.server.imports;

import java.util.EnumMap;
import java.util.Map;
import java.util.Set;

/**
 * Money's two category headings, INCOME and EXPENSE, by Money id. The app has none: they say what
 * {@code category.kind} does, so the categories under them are its top level
 * (docs/schema-design.md, D4). What names one directly is read as having no category, and counted.
 */
final class Groupings {

  private final Set<Long> ids;
  private final Map<ImportCount, Long> uses = new EnumMap<>(ImportCount.class);

  Groupings(Set<Long> ids) {
    this.ids = Set.copyOf(ids);
  }

  Set<Long> ids() {
    return ids;
  }

  boolean contains(Long categoryId) {
    return categoryId != null && ids.contains(categoryId);
  }

  /** The category, or null for one of the headings, which is counted as {@code use}. */
  Long drop(Long categoryId, ImportCount use) {
    if (!contains(categoryId)) {
      return categoryId;
    }
    uses.merge(use, 1L, Long::sum);
    return null;
  }

  /** How often {@link #drop} dropped one, by use. */
  Map<ImportCount, Long> uses() {
    return uses;
  }
}
