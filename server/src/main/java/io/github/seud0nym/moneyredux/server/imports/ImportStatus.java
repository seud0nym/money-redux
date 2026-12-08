package io.github.seud0nym.moneyredux.server.imports;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Where the one import run stands, as the API and the WebSocket report it. Nothing here is user
 * content: states, steps, reason codes, counts and ids.
 *
 * @param state {@code IDLE} (nothing run yet), {@code RUNNING}, {@code DONE} or {@code FAILED}
 * @param step while running, {@code EXTRACTING} or {@code IMPORTING}; else null
 * @param reason when failed, an {@link ImportException.Reason} name, {@code EXTRACT_FAILED}, {@code
 *     EXTRACT_VERIFY_FAILED} or {@code INTERNAL_ERROR}; else null. The book is unchanged.
 * @param mnyId when failed, the Money id of the staged row that stopped the import, if known
 * @param result when done, what was imported
 */
public record ImportStatus(String state, String step, String reason, Long mnyId, Summary result) {

  public static final String IDLE = "IDLE";
  public static final String RUNNING = "RUNNING";
  public static final String DONE = "DONE";
  public static final String FAILED = "FAILED";
  public static final String EXTRACTING = "EXTRACTING";
  public static final String IMPORTING = "IMPORTING";

  /**
   * A finished import.
   *
   * @param importRunId the run's id in the book
   * @param reimport whether it was a re-import (only changes applied, Money wins)
   * @param identityAdopted whether the book took this Money file's identity (issue #109)
   * @param checksPassed always true: the import's own checks run inside it, and one that fails
   *     stops it with reason {@code CHECK_FAILED} or the specific mismatch
   * @param counts what Money holds, by {@link ImportCount} name
   * @param replacedAppEdits for a re-import, rows where Money's values replaced edits made in the
   *     app
   * @param synced for a re-import, per table, what was done to the book's rows by {@link
   *     SyncAction} name
   */
  public record Summary(
      long importRunId,
      boolean reimport,
      boolean identityAdopted,
      boolean checksPassed,
      Map<String, Long> counts,
      long replacedAppEdits,
      Map<String, Map<String, Long>> synced) {}

  static ImportStatus idle() {
    return new ImportStatus(IDLE, null, null, null, null);
  }

  static ImportStatus running(String step) {
    return new ImportStatus(RUNNING, step, null, null, null);
  }

  static ImportStatus done(ImportResult r) {
    Map<String, Long> counts = new LinkedHashMap<>();
    r.counts().forEach((k, v) -> counts.put(k.name(), v));
    Map<String, Map<String, Long>> synced = new LinkedHashMap<>();
    r.synced()
        .forEach(
            (table, actions) -> {
              Map<String, Long> m = new LinkedHashMap<>();
              actions.forEach((a, n) -> m.put(a.name(), n));
              synced.put(table, m);
            });
    return new ImportStatus(
        DONE,
        null,
        null,
        null,
        new Summary(
            r.importRunId(),
            r.reimport(),
            r.identityAdopted(),
            true,
            counts,
            r.synced(SyncAction.REPLACED_APP_EDITS),
            synced));
  }

  static ImportStatus failed(String reason, Long mnyId) {
    return new ImportStatus(FAILED, null, reason, mnyId, null);
  }
}
