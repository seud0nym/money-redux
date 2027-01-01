package io.github.seud0nym.moneyredux.importer.mny;

import com.healthmarketscience.jackcess.DataType;
import io.github.seud0nym.moneyredux.common.log.FailureWrapper;
import io.github.seud0nym.moneyredux.common.log.Ident;
import io.github.seud0nym.moneyredux.common.log.Log;
import io.github.seud0nym.moneyredux.importer.mny.log.Code;
import io.github.seud0nym.moneyredux.importer.mny.log.Field;
import io.github.seud0nym.moneyredux.importer.mny.stage.CheckInput;
import java.util.concurrent.Callable;

/**
 * The only exception that crosses a module boundary. It carries a step, a reason and the ids
 * involved, never text.
 *
 * <p>The original exception is kept for its class names but is deliberately not set as the {@link
 * #getCause() cause}, so that nothing that prints exceptions (a default handler, a test framework)
 * can reach its message.
 */
public final class StepFailure extends RuntimeException implements FailureWrapper {

  private final Step step;
  private final Reason reason;
  private final transient Throwable original;
  private Ident table;
  private int tableNo;
  private Ident column;
  private int columnNo;
  private long row = -1;
  private long id = Long.MIN_VALUE;
  private DataType accessType;
  private CheckInput.Which checkInput;

  private StepFailure(Step step, Reason reason, Throwable original) {
    super(null, null, false, true);
    this.step = step;
    this.reason = reason;
    this.original = original;
  }

  public static StepFailure of(Step step, Reason reason) {
    return new StepFailure(step, reason, null);
  }

  /** As {@link #of(Step, Reason)}, keeping the exception that led to it for its class names. */
  public static StepFailure of(Step step, Reason reason, Throwable original) {
    return new StepFailure(step, reason, original);
  }

  public static StepFailure wrap(Step step, Throwable t) {
    if (t instanceof StepFailure sf) {
      return sf;
    }
    return new StepFailure(step, Reason.EXCEPTION, t);
  }

  /** Runs {@code body}; any exception other than a StepFailure is wrapped with {@code step}. */
  public static <T> T guard(Step step, Callable<T> body) {
    try {
      return body.call();
    } catch (Throwable t) {
      throw wrap(step, t);
    }
  }

  public StepFailure table(Ident table, int tableNo) {
    this.table = table;
    this.tableNo = tableNo;
    return this;
  }

  public StepFailure column(Ident column, int columnNo, DataType accessType) {
    this.column = column;
    this.columnNo = columnNo;
    this.accessType = accessType;
    return this;
  }

  public StepFailure row(long row) {
    this.row = row;
    return this;
  }

  /** A Money id (hacct, hcat, ...) involved in the failure. */
  public StepFailure id(long id) {
    this.id = id;
    return this;
  }

  /** Which check input file failed (never its name or path). */
  public StepFailure checkInput(CheckInput.Which which) {
    this.checkInput = which;
    return this;
  }

  public Step step() {
    return step;
  }

  public Reason reason() {
    return reason;
  }

  /** The wrapped exception, for its class names only. */
  @Override
  public Throwable original() {
    return original;
  }

  /**
   * Fills in context this failure does not yet have (an inner layer knows more than an outer one).
   */
  public StepFailure tableIfAbsent(Ident table, int tableNo) {
    if (this.table == null) {
      table(table, tableNo);
    }
    return this;
  }

  public void log(Log log) {
    Log.Event e = log.event(Code.RUN_FAILED).with(Field.STEP, step).with(Field.REASON, reason);
    if (original != null) {
      e.with(Field.EXCEPTION, original);
    }
    if (table != null) {
      e.with(Field.TABLE, table).with(Field.TABLE_NO, tableNo);
    }
    if (column != null) {
      e.with(Field.COLUMN, column).with(Field.COLUMN_NO, columnNo);
      if (accessType != null) {
        e.with(Field.ACCESS_TYPE, accessType);
      }
    }
    if (row >= 0) {
      e.with(Field.ROW, row);
    }
    if (id != Long.MIN_VALUE) {
      e.with(Field.ID, id);
    }
    if (checkInput != null) {
      e.with(Field.CHECK_INPUT, checkInput);
    }
    e.emit();
  }

  /** Safe by construction: enum names and ids only. */
  @Override
  public String getMessage() {
    return "step="
        + step
        + " reason="
        + reason
        + (table != null ? " table=" + table + " table_no=" + tableNo : "")
        + (row >= 0 ? " row=" + row : "");
  }

  @Override
  public String getLocalizedMessage() {
    return getMessage();
  }
}
