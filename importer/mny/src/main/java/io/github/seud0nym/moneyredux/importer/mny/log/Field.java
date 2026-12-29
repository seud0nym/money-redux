package io.github.seud0nym.moneyredux.importer.mny.log;

import com.healthmarketscience.jackcess.DataType;
import com.healthmarketscience.jackcess.Database;
import io.github.seud0nym.moneyredux.common.log.FieldKind;
import io.github.seud0nym.moneyredux.common.log.Ident;
import io.github.seud0nym.moneyredux.common.log.LogField;
import io.github.seud0nym.moneyredux.importer.mny.Command;
import io.github.seud0nym.moneyredux.importer.mny.Reason;
import io.github.seud0nym.moneyredux.importer.mny.Result;
import io.github.seud0nym.moneyredux.importer.mny.Step;
import io.github.seud0nym.moneyredux.importer.mny.stage.AccountKind;
import io.github.seud0nym.moneyredux.importer.mny.stage.AccountNumbers;
import io.github.seud0nym.moneyredux.importer.mny.stage.Adjustment;
import io.github.seud0nym.moneyredux.importer.mny.stage.BalanceComponents;
import io.github.seud0nym.moneyredux.importer.mny.stage.Effect;
import io.github.seud0nym.moneyredux.importer.mny.stage.Entity;
import io.github.seud0nym.moneyredux.importer.mny.stage.ScheduleCheck;
import io.github.seud0nym.moneyredux.importer.mny.stage.Sign;
import io.github.seud0nym.moneyredux.importer.mny.stage.ValueSearch;

/**
 * Every field that may appear in a log line, with its type. There is no free-text kind: a value is
 * a number, a boolean, a constant of one declared enum, a schema {@link Ident}, or an exception
 * (logged as its class names only).
 */
public enum Field implements LogField {
  // Declaration order is the order fields appear in a log line.
  COMMAND(Command.class),
  STEP(Step.class),
  REASON(Reason.class),
  EXCEPTION(FieldKind.EXCEPTION),
  ENTITY(Entity.class),
  ADJUSTMENT(Adjustment.class),
  CHECK(FieldKind.IDENT),
  CHECK_INPUT(io.github.seud0nym.moneyredux.importer.mny.stage.CheckInput.Which.class),
  ENCODING(io.github.seud0nym.moneyredux.importer.mny.stage.CheckInput.Encoding.class),
  MISS(ScheduleCheck.Miss.class),
  PASSWORD_SET(FieldKind.BOOL),
  ENCRYPTED(FieldKind.BOOL),
  SIZE_DIGITS(FieldKind.NUM),
  FORMAT(Database.FileFormat.class),
  TABLE(FieldKind.IDENT),
  TABLE_NO(FieldKind.NUM),
  COLUMN(FieldKind.IDENT),
  COLUMN_NO(FieldKind.NUM),
  ACCESS_TYPE(DataType.class),
  ROW(FieldKind.NUM),
  ID(FieldKind.NUM),
  TXN_ID(FieldKind.NUM),
  SCHEDULE_ID(FieldKind.NUM),
  SECURITY_ID(FieldKind.NUM),
  RANK(FieldKind.NUM),
  COMPONENT(BalanceComponents.Component.class),
  DEPTH(FieldKind.NUM),
  BIT(FieldKind.NUM),
  FEATURE(io.github.seud0nym.moneyredux.importer.mny.stage.FlagProfile.Feature.class),
  OTHER_BIT(FieldKind.NUM),
  LINE(FieldKind.NUM),
  SRC_TYPE(FieldKind.NUM),
  EFFECT(Effect.class),
  PRICE_SOURCE(ValueSearch.PriceSource.class),
  QTY_SIGN(Sign.class),
  QTY_DIGITS(FieldKind.NUM),
  PRICED(FieldKind.BOOL),
  IS_DEFAULT(FieldKind.BOOL),
  DATE_RULE(ScheduleCheck.DateRule.class),
  AMOUNT_RULE(ScheduleCheck.AmountRule.class),
  KIND(AccountKind.class),
  FORMAT_VERSION(FieldKind.NUM),
  EXPECTED(FieldKind.NUM),
  TABLES(FieldKind.NUM),
  COLUMNS(FieldKind.NUM),
  COLUMNS_WRITTEN(FieldKind.NUM),
  ROWS(FieldKind.NUM),
  ROWS_DECLARED(FieldKind.NUM),
  ROWS_READ(FieldKind.NUM),
  ROWS_WRITTEN(FieldKind.NUM),
  NULLS(FieldKind.NUM),
  DISTINCT(FieldKind.NUM),
  MINUS_ONE(FieldKind.NUM),
  COUNT(FieldKind.NUM),
  ACCOUNT_NUMBERS(AccountNumbers.Outcome.class),
  DECODED(FieldKind.NUM),
  LOCKED(FieldKind.NUM),
  TOO_LONG(FieldKind.NUM),
  KEY_SYMBOLS(FieldKind.NUM),
  NOT_LATIN(FieldKind.NUM),
  WITH_SPENDING(FieldKind.NUM),
  WITH_STATEMENT_DAY(FieldKind.NUM),
  VOID_COUNT(FieldKind.NUM),
  ROWS_SOURCE(FieldKind.NUM),
  ROWS_STAGED(FieldKind.NUM),
  ROWS_SKIPPED(FieldKind.NUM),
  MATCH(FieldKind.BOOL),
  COMPARED(FieldKind.NUM),
  EXPLAINED(FieldKind.NUM),
  DIFFERING(FieldKind.NUM),
  MISMATCHES(FieldKind.NUM),
  CHECKS_FAILED(FieldKind.NUM),
  DIFF_SIGN(Sign.class),
  DIFF_DIGITS(FieldKind.NUM),
  MATCH_WITHOUT_VOID(FieldKind.BOOL),
  EXPLAINS(BalanceComponents.Explains.class),
  NOT_IN_INPUT(FieldKind.NUM),
  INPUT_UNMATCHED(FieldKind.NUM),
  PUBLISHED(FieldKind.BOOL),
  INTEGRITY_OK(FieldKind.BOOL),
  RESULT(Result.class),
  CHILDREN(FieldKind.NUM),
  KEY_COLUMN(FieldKind.IDENT),
  SIDE(io.github.seud0nym.moneyredux.importer.mny.stage.ScheduleCheck.Side.class),
  XFER(FieldKind.BOOL),
  LATEST_ABOVE_NEXT(FieldKind.BOOL),
  EST_LATEST(FieldKind.NUM),
  EST_HEAD(FieldKind.NUM),
  TEMPLATE_ZERO(FieldKind.BOOL),
  HEAD_TEMPLATE_ZERO(FieldKind.BOOL),
  MS(FieldKind.NUM);

  private final FieldKind kind;
  private final Class<? extends Enum<?>> enumType;

  Field(FieldKind kind) {
    this.kind = kind;
    this.enumType = null;
  }

  Field(Class<? extends Enum<?>> enumType) {
    this.kind = FieldKind.ENUM;
    this.enumType = enumType;
  }

  @Override
  public String key() {
    return name().toLowerCase(java.util.Locale.ROOT);
  }

  @Override
  public FieldKind kind() {
    return kind;
  }

  @Override
  public Class<? extends Enum<?>> enumType() {
    return enumType;
  }

  @Override
  public int order() {
    return ordinal();
  }
}
