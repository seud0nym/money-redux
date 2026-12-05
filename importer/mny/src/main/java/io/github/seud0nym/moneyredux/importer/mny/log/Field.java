package io.github.seud0nym.moneyredux.importer.mny.log;

import com.healthmarketscience.jackcess.DataType;
import com.healthmarketscience.jackcess.Database;
import io.github.seud0nym.moneyredux.importer.mny.Command;
import io.github.seud0nym.moneyredux.importer.mny.Reason;
import io.github.seud0nym.moneyredux.importer.mny.Result;
import io.github.seud0nym.moneyredux.importer.mny.Step;
import io.github.seud0nym.moneyredux.importer.mny.stage.AccountKind;
import io.github.seud0nym.moneyredux.importer.mny.stage.Adjustment;
import io.github.seud0nym.moneyredux.importer.mny.stage.BalanceComponents;
import io.github.seud0nym.moneyredux.importer.mny.stage.Effect;
import io.github.seud0nym.moneyredux.importer.mny.stage.Entity;
import io.github.seud0nym.moneyredux.importer.mny.stage.ScheduleCheck;
import io.github.seud0nym.moneyredux.importer.mny.stage.ValueSearch;
import io.github.seud0nym.moneyredux.importer.mny.stage.Sign;

/**
 * Every field that may appear in a log line, with its type. There is no free-text kind: a value is a number, a boolean,
 * a constant of one declared enum, a schema {@link Ident}, or an exception (logged as its class names only).
 */
public enum Field {
    // Declaration order is the order fields appear in a log line.
    COMMAND(Command.class),
    STEP(Step.class),
    REASON(Reason.class),
    EXCEPTION(Kind.EXCEPTION),
    ENTITY(Entity.class),
    ADJUSTMENT(Adjustment.class),
    CHECK(Kind.IDENT),
    PASSWORD_SET(Kind.BOOL),
    SIZE_DIGITS(Kind.NUM),
    FORMAT(Database.FileFormat.class),
    TABLE(Kind.IDENT),
    TABLE_NO(Kind.NUM),
    COLUMN(Kind.IDENT),
    COLUMN_NO(Kind.NUM),
    ACCESS_TYPE(DataType.class),
    ROW(Kind.NUM),
    ID(Kind.NUM),
    TXN_ID(Kind.NUM),
    SECURITY_ID(Kind.NUM),
    RANK(Kind.NUM),
    COMPONENT(BalanceComponents.Component.class),
    DEPTH(Kind.NUM),
    BIT(Kind.NUM),
    FEATURE(io.github.seud0nym.moneyredux.importer.mny.stage.FlagProfile.Feature.class),
    OTHER_BIT(Kind.NUM),
    LINE(Kind.NUM),
    SRC_TYPE(Kind.NUM),
    EFFECT(Effect.class),
    PRICE_SOURCE(ValueSearch.PriceSource.class),
    QTY_SIGN(Sign.class),
    QTY_DIGITS(Kind.NUM),
    PRICED(Kind.BOOL),
    IS_DEFAULT(Kind.BOOL),
    DATE_RULE(ScheduleCheck.DateRule.class),
    AMOUNT_RULE(ScheduleCheck.AmountRule.class),
    KIND(AccountKind.class),
    FORMAT_VERSION(Kind.NUM),
    EXPECTED(Kind.NUM),
    TABLES(Kind.NUM),
    COLUMNS(Kind.NUM),
    COLUMNS_WRITTEN(Kind.NUM),
    ROWS(Kind.NUM),
    ROWS_DECLARED(Kind.NUM),
    ROWS_READ(Kind.NUM),
    ROWS_WRITTEN(Kind.NUM),
    NULLS(Kind.NUM),
    DISTINCT(Kind.NUM),
    MINUS_ONE(Kind.NUM),
    COUNT(Kind.NUM),
    VOID_COUNT(Kind.NUM),
    ROWS_SOURCE(Kind.NUM),
    ROWS_STAGED(Kind.NUM),
    ROWS_SKIPPED(Kind.NUM),
    MATCH(Kind.BOOL),
    COMPARED(Kind.NUM),
    EXPLAINED(Kind.NUM),
    DIFFERING(Kind.NUM),
    MISMATCHES(Kind.NUM),
    CHECKS_FAILED(Kind.NUM),
    DIFF_SIGN(Sign.class),
    DIFF_DIGITS(Kind.NUM),
    MATCH_WITHOUT_VOID(Kind.BOOL),
    EXPLAINS(BalanceComponents.Explains.class),
    NOT_IN_INPUT(Kind.NUM),
    INPUT_UNMATCHED(Kind.NUM),
    PUBLISHED(Kind.BOOL),
    INTEGRITY_OK(Kind.BOOL),
    RESULT(Result.class),
    CHILDREN(Kind.NUM),
    KEY_COLUMN(Kind.IDENT),
    SIDE(io.github.seud0nym.moneyredux.importer.mny.stage.ScheduleCheck.Side.class),
    XFER(Kind.BOOL),
    LATEST_ABOVE_NEXT(Kind.BOOL),
    EST_LATEST(Kind.NUM),
    EST_HEAD(Kind.NUM),
    TEMPLATE_ZERO(Kind.BOOL),
    HEAD_TEMPLATE_ZERO(Kind.BOOL),
    MS(Kind.NUM);

    public enum Kind { NUM, BOOL, ENUM, IDENT, EXCEPTION }

    final Kind kind;
    final Class<? extends Enum<?>> enumType;

    Field(Kind kind) {
        this.kind = kind;
        this.enumType = null;
    }

    Field(Class<? extends Enum<?>> enumType) {
        this.kind = Kind.ENUM;
        this.enumType = enumType;
    }

    /** The key as written in the log line. */
    String key() {
        return name().toLowerCase(java.util.Locale.ROOT);
    }
}
