package io.github.seud0nym.moneyredux.server.imports;

import java.util.Locale;

/**
 * What a re-import did to a table's rows (docs/schema-design.md, D15): logged, returned and stored
 * in {@code import_run.counts_json}.
 */
public enum SyncAction {
  /** In Money, not in the book: added. */
  INSERTED,
  /** In both, different: set to Money's values. */
  UPDATED,
  /** Gone from Money: deleted. */
  DELETED,
  /** Gone from Money but still used by rows made in the app: hidden instead of deleted. */
  HIDDEN,
  /**
   * Made in the app and not in Money: removed. Every entry in an account from Money, with the other
   * side of its transfers, every statement of such an account, the app's prices of Money's
   * securities, and the app's payees and categories that nothing uses any more.
   */
  APP_REMOVED,
  /**
   * A finished statement of an account made in the app that no longer balances, as the re-import
   * removed the side of a transfer that was on it: unfinished again.
   */
  MADE_UNFINISHED,
  /**
   * Of the rows updated or deleted, those edited in the app since the previous import: the app's
   * edit was replaced by Money's values.
   */
  REPLACED_APP_EDITS;

  /**
   * The key in {@code counts_json}. The log ({@code import.synced}) writes the constant's name
   * instead, such as {@code REPLACED_APP_EDITS}.
   */
  public String key() {
    return name().toLowerCase(Locale.ROOT);
  }
}
