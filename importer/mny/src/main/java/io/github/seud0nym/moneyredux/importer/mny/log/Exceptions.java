package io.github.seud0nym.moneyredux.importer.mny.log;

import io.github.seud0nym.moneyredux.importer.mny.StepFailure;

/** Describes exceptions by class name only. Messages are never read: library and SQL errors can echo values. */
public final class Exceptions {

    private static final int MAX_DEPTH = 8;

    private Exceptions() {
    }

    /**
     * Class names of an exception and its causes, outermost first, joined by {@code >}. For a {@link StepFailure} the
     * wrapped original exception's chain is used.
     */
    public static String classChain(Throwable t) {
        if (t == null) {
            return "none";
        }
        StringBuilder sb = new StringBuilder();
        int depth = 0;
        Throwable c = t instanceof StepFailure sf && sf.original() != null ? sf.original() : t;
        for (; c != null && depth < MAX_DEPTH; depth++) {
            if (depth > 0) {
                sb.append('>');
            }
            sb.append(c.getClass().getName());
            Throwable next = c instanceof StepFailure sf2 ? sf2.original() : c.getCause();
            if (next == c) {
                break;
            }
            c = next;
        }
        return sb.toString();
    }
}
