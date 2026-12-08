package io.github.seud0nym.moneyredux.server.imports;

import io.github.seud0nym.moneyredux.common.log.Ident;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.server.imports.ImportException.Reason;
import io.github.seud0nym.moneyredux.server.log.Code;
import io.github.seud0nym.moneyredux.server.log.Field;
import java.util.EnumMap;
import org.jooq.DSLContext;
import org.jooq.Table;

/**
 * What every part of one import shares: the book's transaction, the run, the counts and the way a
 * check failure is logged (a check's name, a count and at most one Money id; never a value).
 */
final class Ctx {

  final DSLContext db;
  final Log log;
  final long runId;
  final String baseCurrency;
  private final EnumMap<ImportCount, Long> counts;

  Ctx(DSLContext db, Log log, long runId, String baseCurrency, EnumMap<ImportCount, Long> counts) {
    this.db = db;
    this.log = log;
    this.runId = runId;
    this.baseCurrency = baseCurrency;
    this.counts = counts;
  }

  void add(ImportCount c) {
    counts.merge(c, 1L, Long::sum);
  }

  long count(ImportCount c) {
    return counts.getOrDefault(c, 0L);
  }

  /** True when the app's row count is the staged one; else logs the table and the difference. */
  boolean same(Table<?> table, long staged, long app) {
    if (staged == app) {
      return true;
    }
    log.event(Code.IMPORT_CHECK_FAILED)
        .with(Field.CHECK, Ident.of(table.getName(), 1))
        .with(Field.COUNT, Math.abs(staged - app))
        .emit();
    return false;
  }

  /**
   * Logs a failed check, its number of failing rows and the Money id of the first, and returns the
   * exception that stops the import.
   */
  ImportException checkFailed(String check, long failing, Long firstMnyId, Reason reason) {
    var event =
        log.event(Code.IMPORT_CHECK_FAILED)
            .with(Field.CHECK, Ident.of(check, 1))
            .with(Field.COUNT, failing);
    if (firstMnyId != null) {
      event.with(Field.MNY_ID, firstMnyId);
    }
    event.emit();
    return new ImportException(reason);
  }

  static ImportException stop(Reason reason, long mnyId) {
    return new ImportException(reason, null, mnyId);
  }
}
