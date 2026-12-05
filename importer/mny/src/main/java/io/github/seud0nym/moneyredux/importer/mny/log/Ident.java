package io.github.seud0nym.moneyredux.importer.mny.log;

import java.util.regex.Pattern;

/**
 * A table or column name from Money's schema, ready to be logged.
 *
 * <p>Names that look like ordinary schema identifiers (letters, digits, space, {@code _ . -}, at most 64 characters, no
 * leading or trailing space) are logged as they are. Anything else is logged by its position only, as {@code #n}, so an
 * unexpected name can never carry content into a log.
 */
public final class Ident {

    private static final Pattern SAFE = Pattern.compile("[A-Za-z0-9_.\\-](?:[A-Za-z0-9_.\\- ]{0,62}[A-Za-z0-9_.\\-])?");

    private final String text;

    private Ident(String text) {
        this.text = text;
    }

    /**
     * @param name    the schema name
     * @param ordinal its 1-based position (table number, or column number within its table), used when the name is not
     *                safe to log
     */
    public static Ident of(String name, int ordinal) {
        if (name != null && SAFE.matcher(name).matches()) {
            return new Ident(name);
        }
        return new Ident("#" + ordinal);
    }

    static boolean isSafe(String name) {
        return name != null && SAFE.matcher(name).matches();
    }

    /** The log form: the name, quoted if it contains a space, or {@code #n}. */
    String logForm() {
        return text.indexOf(' ') >= 0 ? '"' + text + '"' : text;
    }

    @Override
    public String toString() {
        return logForm();
    }
}
