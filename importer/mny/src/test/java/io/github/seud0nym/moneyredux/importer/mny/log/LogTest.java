package io.github.seud0nym.moneyredux.importer.mny.log;

import io.github.seud0nym.moneyredux.importer.mny.Command;
import io.github.seud0nym.moneyredux.importer.mny.Reason;
import io.github.seud0nym.moneyredux.importer.mny.Result;
import io.github.seud0nym.moneyredux.importer.mny.Step;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LogTest {

    final ByteArrayOutputStream buf = new ByteArrayOutputStream();
    final Log log = Log.consoleOnly(new PrintStream(buf, true, StandardCharsets.UTF_8));

    String out() {
        return buf.toString(StandardCharsets.UTF_8);
    }

    @Test
    void writesTypedFieldsInDeclaredOrder() {
        log.event(Code.RAW_TABLE_COPIED)
                .with(Field.ROWS_WRITTEN, 3).with(Field.MATCH, true).with(Field.TABLE, Ident.of("TRN", 4))
                .with(Field.TABLE_NO, 4).with(Field.COLUMNS, 2).with(Field.COLUMNS_WRITTEN, 2)
                .with(Field.ROWS_DECLARED, 3).with(Field.ROWS_READ, 3).emit();
        String line = out().strip();
        assertTrue(line.matches("ts=\\S+Z level=INFO event=raw\\.table_copied table=TRN table_no=4 columns=2"
                + " columns_written=2 rows_declared=3 rows_read=3 rows_written=3 match=true"), line);
    }

    @Test
    void rejectsUndeclaredField() {
        assertThrows(IllegalArgumentException.class, () -> log.event(Code.RUN_DONE).with(Field.ROWS, 1));
    }

    @Test
    void rejectsWrongKind() {
        assertThrows(IllegalArgumentException.class, () -> log.event(Code.RUN_DONE).with(Field.MS, true));
    }

    @Test
    void rejectsEnumOfWrongType() {
        assertThrows(IllegalArgumentException.class, () -> log.event(Code.RUN_DONE).with(Field.RESULT, Step.OPEN));
    }

    @Test
    void rejectsMissingRequiredField() {
        assertThrows(IllegalStateException.class, () -> log.event(Code.RUN_DONE).with(Field.MS, 5).emit());
        assertEquals("", out());
    }

    @Test
    void rejectsDuplicateField() {
        assertThrows(IllegalArgumentException.class,
                () -> log.event(Code.RUN_DONE).with(Field.MS, 5).with(Field.MS, 6));
    }

    @Test
    void optionalFieldsMayBeOmitted() {
        log.event(Code.RUN_FAILED).with(Field.STEP, Step.OPEN).with(Field.REASON, Reason.EXCEPTION).emit();
        assertTrue(out().contains("event=run.failed step=OPEN reason=EXCEPTION"));
    }

    @Test
    void enumsAndBooleans() {
        log.event(Code.RUN_START).with(Field.COMMAND, Command.RAW).with(Field.PASSWORD_SET, false).emit();
        log.event(Code.RUN_DONE).with(Field.RESULT, Result.FAIL).with(Field.MS, 12).emit();
        assertTrue(out().contains("event=run.start command=RAW password_set=false"));
        assertTrue(out().contains("event=run.done result=FAIL ms=12"));
    }

    @Test
    void exceptionIsLoggedAsClassChainOnly() {
        log.event(Code.CLEANUP_FAILED).with(Field.STEP, Step.CLEANUP)
                .with(Field.EXCEPTION, new RuntimeException("CANARY_x", new java.io.IOException("CANARY_y"))).emit();
        assertTrue(out().contains("exception=java.lang.RuntimeException>java.io.IOException"));
        assertFalse(out().contains("CANARY"));
    }

    @Test
    void identsArePlainQuotedOrPositional() {
        assertEquals("TRN_SPLIT", Ident.of("TRN_SPLIT", 1).toString());
        assertEquals("\"Advisor Custom Pool\"", Ident.of("Advisor Custom Pool", 2).toString());
        assertEquals("X-1.2", Ident.of("X-1.2", 3).toString());
        assertEquals("#4", Ident.of("Odd$Name", 4).toString());
        assertEquals("#5", Ident.of(" leading", 5).toString());
        assertEquals("#6", Ident.of("trailing ", 6).toString());
        assertEquals("#7", Ident.of("A".repeat(65), 7).toString());
        assertEquals("A".repeat(64), Ident.of("A".repeat(64), 8).toString());
        assertEquals("#9", Ident.of("quote\"d", 9).toString());
        assertEquals("#10", Ident.of("", 10).toString());
        assertEquals("#11", Ident.of(null, 11).toString());
        assertEquals("#12", Ident.of("new\nline", 12).toString());
    }
}
