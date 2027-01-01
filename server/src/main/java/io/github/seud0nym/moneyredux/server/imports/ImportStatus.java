package io.github.seud0nym.moneyredux.server.imports;

import io.javalin.openapi.OpenApiNullable;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Where the one import run stands, as the API and the WebSocket report it: states, steps, reason
 * codes, counts and ids. The only user content is the names of accounts made in the app, for the
 * user to look over; never logged.
 *
 * @param runNumber which run this describes: each has a higher number than every run before it, in
 *     any book and also before a restart, so that a window can ignore news of an older one. {@code
 *     IDLE} has a number of its own, higher than that of any run before the service was made. An
 *     outcome kept across a lock keeps its run's number. Not {@link Summary#importRunId}, which
 *     only a finished import has
 * @param state {@code IDLE} (nothing run yet), {@code RUNNING}, {@code DONE} or {@code FAILED}
 * @param step while running, {@code EXTRACTING} or {@code IMPORTING}; else null
 * @param reason when failed, an {@link ImportException.Reason} name ({@code OUT_OF_MEMORY} also
 *     where the extract step ran out), {@code EXTRACT_FAILED}, {@code EXTRACT_VERIFY_FAILED} or
 *     {@code INTERNAL_ERROR}; else null. The book is unchanged.
 * @param mnyId when failed, the Money id of the staged row that stopped the import, if known
 * @param result when done, what was imported
 * @param removal when failed with {@code APP_ENTRIES_NOT_CONFIRMED}, what the re-import would
 *     remove, for the user to confirm; else null
 */
public record ImportStatus(
    long runNumber,
    String state,
    String step,
    String reason,
    Long mnyId,
    Summary result,
    @OpenApiNullable AppRemoval removal) {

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
   * @param appAccounts for a re-import, the names of the accounts made only in the app, which it
   *     left alone
   * @param moneyPassword whether the run was given a Money password and wrote to a book file that
   *     was already there, so that a plain one can be offered encryption (design D18.10); the
   *     password itself is not kept
   */
  public record Summary(
      long importRunId,
      boolean reimport,
      boolean identityAdopted,
      boolean checksPassed,
      Map<String, Long> counts,
      long replacedAppEdits,
      Map<String, Map<String, Long>> synced,
      List<String> appAccounts,
      boolean moneyPassword) {
    @Override
    public String toString() {
      // Account names are the user's: never in a log or an error, even by accident.
      return "Summary[]";
    }
  }

  // Static: the OpenAPI description would take an instance method for a property of the status.

  /** The names of accounts the status carries, in its result or its removal. */
  static List<String> appAccounts(ImportStatus s) {
    if (s.result != null) {
      return s.result.appAccounts();
    }
    return s.removal == null ? List.of() : s.removal.appAccounts();
  }

  static boolean namesAccounts(ImportStatus s) {
    return !appAccounts(s).isEmpty();
  }

  /** The status with these names wherever it names accounts; an empty list takes them out. */
  static ImportStatus withAppAccounts(ImportStatus s, List<String> names) {
    return new ImportStatus(
        s.runNumber,
        s.state,
        s.step,
        s.reason,
        s.mnyId,
        s.result == null
            ? null
            : new Summary(
                s.result.importRunId(),
                s.result.reimport(),
                s.result.identityAdopted(),
                s.result.checksPassed(),
                s.result.counts(),
                s.result.replacedAppEdits(),
                s.result.synced(),
                names,
                s.result.moneyPassword()),
        s.removal == null
            ? null
            : new AppRemoval(
                s.removal.total(), s.removal.rows(), s.removal.unfinishedStatements(), names));
  }

  static ImportStatus idle(long runNumber) {
    return new ImportStatus(runNumber, IDLE, null, null, null, null, null);
  }

  static ImportStatus running(long runNumber, String step) {
    return new ImportStatus(runNumber, RUNNING, step, null, null, null, null);
  }

  static ImportStatus done(long runNumber, ImportResult r, boolean moneyPassword) {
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
        runNumber,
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
            synced,
            r.appAccounts(),
            moneyPassword),
        null);
  }

  static ImportStatus failed(long runNumber, String reason, Long mnyId) {
    return new ImportStatus(runNumber, FAILED, null, reason, mnyId, null, null);
  }

  static ImportStatus failed(long runNumber, ImportException e) {
    return new ImportStatus(
        runNumber, FAILED, null, e.reason().name(), e.mnyId(), null, e.removal());
  }
}
