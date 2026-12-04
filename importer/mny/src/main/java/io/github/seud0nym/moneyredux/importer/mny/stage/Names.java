package io.github.seud0nym.moneyredux.importer.mny.stage;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/** Hands out names that are unique ignoring case, adding " (2)", " (3)", ... to later duplicates. */
final class Names {
    private final Set<String> used = new HashSet<>();

    /** @return the name to use; {@code renamed[0]} is set to whether a suffix was added */
    String claim(String name, boolean[] renamed) {
        String candidate = name;
        int n = 1;
        while (!used.add(fold(candidate))) {
            n++;
            candidate = name + " (" + n + ")";
        }
        renamed[0] = n > 1;
        return candidate;
    }

    static String fold(String s) {
        return s.toLowerCase(Locale.ROOT);
    }
}
